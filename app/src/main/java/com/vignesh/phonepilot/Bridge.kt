package com.vignesh.phonepilot

import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/**
 * The link between Blaster (the "hands") and Claude Code in Termux (the "brain").
 *
 * Blaster runs a tiny web server that only this phone can reach (127.0.0.1 = "this device").
 * The bridge script in Termux:
 *   1. asks  GET  /next   → "is there a new command?"   (waits up to 25 s for one)
 *   2. runs  claude -p "<command>"  with Blaster's actions as tools
 *   3. Claude calls  POST /tool  → Blaster taps / types / scrolls and returns the new screen
 *   4. at the end:   POST /done  → Blaster shows and speaks the answer
 *
 * Every request must carry the secret token (shown in the Blaster app), so other apps
 * on the phone cannot control it.
 */
class Bridge(private val svc: AgentService) {

    companion object {
        const val PORT = 8765
        /** Bridge counts as "connected" if it asked for work in the last 40 s (it asks every ≤25 s). */
        private const val CONNECTED_MS = 40_000L
        /** Longest one command may take before Blaster gives up waiting. */
        private const val JOB_TIMEOUT_MS = 15 * 60_000L

        fun token(ctx: android.content.Context): String {
            val p = Prefs.prefs(ctx)
            p.getString("bridge_token", null)?.let { return it }
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val t = bytes.joinToString("") { "%02x".format(it) }
            p.edit().putString("bridge_token", t).apply()
            return t
        }

        fun resetToken(ctx: android.content.Context) {
            Prefs.prefs(ctx).edit().remove("bridge_token").apply()
        }
    }

    /** One command waiting for / being worked on by Claude. */
    class Task(val id: String, val command: String, val source: String) {
        val result = CompletableDeferred<String>()
        @Volatile var cancelled = false
        @Volatile var picked = false
        @Volatile var steps = 0
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = MutableStateFlow<Task?>(null)
    @Volatile private var current: Task? = null
    @Volatile var lastPollAt = 0L
        private set
    @Volatile var lastError: String? = null
        private set
    private var server: ServerSocket? = null
    private val toolLock = Mutex()
    private val tools by lazy { Tools(svc) }

    val isConnected get() = lastPollAt != 0L && SystemClock.elapsedRealtime() - lastPollAt < CONNECTED_MS

    // ------------------------------------------------------------------ start / stop

    fun start() {
        if (server != null) return
        try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 16)
            server = s
            lastError = null
            Thread({ acceptLoop(s) }, "blaster-bridge").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            lastError = "Could not start on port $PORT: ${e.message}"
        }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        current?.let { it.cancelled = true; it.result.complete("Stopped.") }
        scope.cancel()
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val sock = try { s.accept() } catch (_: Exception) { break }
            scope.launch { handle(sock) }
        }
    }

    // ------------------------------------------------------------------ used by Agent

    /**
     * Gives a command to Claude and waits for the final answer.
     * If the coroutine is cancelled (user pressed ■), the job is marked cancelled so the
     * bridge stops Claude and every later tool call is refused.
     */
    suspend fun submit(command: String, source: String, onWaiting: (String) -> Unit): String {
        val job = Task(UUID.randomUUID().toString().take(8), command, source)
        current = job
        pending.value = job
        // Tell the user if Termux has not picked the command up after a few seconds.
        val watcher = scope.launch {
            delay(8_000)
            if (!job.picked) onWaiting("Waiting for Claude… (is the bridge running in Termux?)")
        }
        try {
            val r = withTimeoutOrNull(JOB_TIMEOUT_MS) { job.result.await() }
            if (r == null) job.cancelled = true
            return r ?: "Claude took too long, so I stopped waiting."
        } catch (c: CancellationException) {
            job.cancelled = true
            throw c
        } finally {
            watcher.cancel()
            pending.compareAndSet(job, null)
            if (current === job) current = null
        }
    }

    // ------------------------------------------------------------------ HTTP

    private suspend fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = 60_000
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val target = parts[1]
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
                }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                if (len > 2_000_000) return respond(s, 413, JSONObject().put("error", "too big"))
                val body = if (len > 0) readBytes(input, len).toString(Charsets.UTF_8) else ""

                val path = target.substringBefore('?')
                val query = parseQuery(target.substringAfter('?', ""))

                if (!authorized(headers["authorization"])) {
                    return respond(s, 401, JSONObject().put("error", "Wrong or missing token. Copy it again from the Blaster app."))
                }
                val json = if (body.isNotBlank()) runCatching { JSONObject(body) }.getOrElse { JSONObject() } else JSONObject()
                val reply = route(method, path, query, json)
                respond(s, if (reply.has("error")) 400 else 200, reply)
            } catch (_: Exception) {
                // client went away or sent garbage: nothing to do
            }
        }
    }

    private suspend fun route(method: String, path: String, q: Map<String, String>, body: JSONObject): JSONObject = when ("$method $path") {
        "GET /ping" -> {
            lastPollAt = SystemClock.elapsedRealtime()
            JSONObject().put("ok", true).put("app", "blaster").put("version", 3).put("busy", current != null)
        }

        "GET /next" -> {
            lastPollAt = SystemClock.elapsedRealtime()
            val waitMs = (q["wait"]?.toLongOrNull() ?: 25L).coerceIn(0, 30) * 1000
            val job = withTimeoutOrNull(waitMs) { pending.first { it != null } }
            lastPollAt = SystemClock.elapsedRealtime()
            if (job != null && pending.compareAndSet(job, null)) {
                job.picked = true
                svc.overlay.status("Claude is thinking…")
                JSONObject().put("id", job.id).put("command", job.command)
                    .put("context", Personal.context(svc, job.source))
            } else JSONObject().put("id", JSONObject.NULL)
        }

        "GET /tools" -> {
            val arr = JSONArray()
            tools.schemas.map { JSONObject(it) }
                .filter { it.getString("name") != "finish" }   // Claude's final reply replaces "finish"
                .forEach { arr.put(it) }
            JSONObject().put("tools", arr)
        }

        "POST /tool" -> runTool(body)

        "POST /progress" -> {
            val job = jobFor(body.optString("id"))
            val text = body.optString("text").trim()
            if (job != null && !job.cancelled && text.isNotEmpty()) svc.overlay.status(text.take(140))
            JSONObject().put("ok", true)
        }

        "POST /done" -> {
            val job = jobFor(body.optString("id"))
            val text = body.optString("text").trim()
            job?.result?.complete(text.ifEmpty { "Done." })
            JSONObject().put("ok", job != null)
        }

        "GET /job" -> {
            val job = jobFor(q["id"].orEmpty())
            JSONObject().put("active", job != null).put("cancelled", job?.cancelled ?: true)
        }

        else -> JSONObject().put("error", "Unknown path $method $path")
    }

    /** Runs one action for Claude. One at a time, on the main thread (like the old agent loop). */
    private suspend fun runTool(body: JSONObject): JSONObject {
        val name = body.optString("name")
        val args = body.optJSONObject("args") ?: JSONObject()
        val id = body.optString("id")
        val job = if (id.isNotEmpty()) jobFor(id) else current

        if (id.isNotEmpty() && job == null) return outcome(Outcome(false, "This task is over (the user stopped it or it timed out). Stop now."), null)
        if (job?.cancelled == true) return outcome(Outcome(false, "The user pressed STOP. Do nothing more. Reply with one short sentence."), null)
        if (name == "finish") return outcome(Outcome(true, "OK. Now reply with your final short sentence."), null)

        return toolLock.withLock {
            withContext(Dispatchers.Main) {
                if (job != null) {
                    job.steps++
                    svc.overlay.status("Step ${job.steps}: ${Agent.describe(name, args)}")
                }
                val o = tools.execute(name, args)
                val img = when {
                    o.image != null -> o.image
                    body.optBoolean("screenshot", false) && o.screen != null -> UiActions.screenshotJpeg(svc)
                    else -> null
                }
                outcome(o, img)
            }
        }
    }

    private fun outcome(o: Outcome, img: ByteArray?): JSONObject = JSONObject().apply {
        put("ok", o.ok)
        put("result", o.result)
        if (o.screen != null) put("new_screen", o.screen)
        if (img != null) put("image_jpeg_base64", Base64.encodeToString(img, Base64.NO_WRAP))
    }

    private fun jobFor(id: String): Task? = current?.takeIf { it.id == id }

    private fun authorized(header: String?): Boolean {
        val given = header?.removePrefix("Bearer ")?.trim() ?: return false
        return MessageDigest.isEqual(given.toByteArray(), token(svc).toByteArray())
    }

    private fun respond(s: Socket, code: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val reason = when (code) { 200 -> "OK"; 401 -> "Unauthorized"; 413 -> "Too Large"; else -> "Bad Request" }
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        val out = s.getOutputStream()
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 16_000) return null
        }
        return buf.toString("UTF-8")
    }

    private fun readBytes(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r == -1) break
            off += r
        }
        return out
    }

    private fun parseQuery(q: String): Map<String, String> = q.split('&').filter { it.contains('=') }.associate {
        java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }
}
