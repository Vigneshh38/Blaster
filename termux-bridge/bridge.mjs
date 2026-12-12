#!/usr/bin/env node
// The bridge: waits for commands from the Blaster app, runs Claude Code headless for each one,
// and sends Claude's final answer back so Blaster can show and speak it.
//
//   Blaster app  --(GET /next)-->  bridge  --(claude -p ...)-->  Claude Code
//                                                                    | calls phone tools
//   Blaster app  <--(POST /tool)--------  blaster-mcp.mjs  <---------+
//   Blaster app  <--(POST /done)--  bridge   (final answer)
import { spawn } from "node:child_process";
import { readFileSync, mkdirSync, existsSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { api, readToken, BLASTER_URL } from "./common.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const LOCAL_CLAUDE = join(homedir(), ".local", "bin", "claude");
const CLAUDE = process.env.BLASTER_CLAUDE_BIN || (existsSync(LOCAL_CLAUDE) ? LOCAL_CLAUDE : "claude");
const MODEL = process.env.BLASTER_MODEL || "sonnet"; // sonnet = fast; set BLASTER_MODEL=opus for hardest tasks
const JOB_TIMEOUT_MS = 14 * 60_000;
const WEB = process.env.BLASTER_WEB !== "0";        // web search for weather, news, facts (set BLASTER_WEB=0 to turn off)
const WORK_DIR = join(homedir(), ".blaster", "work"); // empty folder, so Claude has no files to wander into
const SYSTEM_PROMPT = readFileSync(join(HERE, "system-prompt.md"), "utf8");

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log(new Date().toLocaleTimeString(), ...a);
const oneLine = (s, n = 140) => String(s).replace(/\s+/g, " ").trim().slice(0, n);

/**
 * The message Claude gets: time, where the command came from, what it knows about you (memory),
 * the last few turns (so follow-ups like "send it to him too" work), then the new command.
 */
export function buildPrompt(job) {
  const c = job.context || {};
  const parts = [];
  if (c.now) parts.push(`Now: ${c.now}`);
  if (c.source === "routine") {
    parts.push("This command comes from a scheduled ROUTINE. The user may not be looking at the phone: do not use ask_user; do what you can and give a short spoken summary.");
  } else if (c.source) {
    parts.push(`The user gave this command by ${c.source === "chat" ? "typing in the Blaster chat screen" : "voice"}.`);
  }
  if (c.voice_language === "ta-IN") parts.push("The user's voice language is set to Tamil.");
  const mem = Array.isArray(c.memory) ? c.memory : [];
  parts.push(mem.length
    ? "What you know about the user (saved memory):\n" + mem.map((f) => "- " + f).join("\n")
    : "What you know about the user: nothing saved yet.");
  const recent = Array.isArray(c.recent) ? c.recent : [];
  if (recent.length) {
    parts.push("Recent conversation, oldest first (use it for follow-ups like \"him\", \"that\", \"again\", \"same for Jeeva\"):\n" +
      recent.map((t) => `User: ${t.user}\nYou: ${t.you}`).join("\n"));
  }
  parts.push(`NEW COMMAND:\n${job.command}`);
  return parts.join("\n\n");
}

/** Flags for one headless Claude Code run. Some can be dropped if an older Claude Code does not know them. */
function claudeArgs(job) {
  const mcp = {
    mcpServers: {
      blaster: {
        command: process.execPath, // the same node that runs this bridge
        args: [join(HERE, "blaster-mcp.mjs")],
        env: {
          BLASTER_JOB_ID: job.id,
          BLASTER_URL,
          BLASTER_TOKEN: readToken(),
          BLASTER_SCREENSHOTS: process.env.BLASTER_SCREENSHOTS || "always",
        },
      },
    },
  };
  return [
    ["-p"],                                // the command itself is sent on stdin (safe for any text)
    ["--output-format", "stream-json"],
    ["--verbose"],
    ["--system-prompt", SYSTEM_PROMPT],
    ["--strict-mcp-config"],
    ["--mcp-config", JSON.stringify(mcp)],
    ["--allowedTools", WEB ? "mcp__blaster WebSearch WebFetch" : "mcp__blaster"],  // phone tools (+ web), nothing else
    ["--tools", WEB ? "WebSearch,WebFetch" : ""],   // no Bash, no file editing; only web search/read
    ["--permission-mode", "dontAsk"],      // anything not allowed above is refused, never asked
    ["--no-session-persistence"],
    ...(MODEL ? [["--model", MODEL]] : []),
  ];
}

/** Runs Claude once. Returns { text, error, unknownOption }. */
function runClaude(job, args, isCancelled) {
  return new Promise((resolve) => {
    const child = spawn(CLAUDE, args.flat(), {
      cwd: WORK_DIR,
      env: { ...process.env, MCP_TOOL_TIMEOUT: "600000", MCP_TIMEOUT: "30000" },
      stdio: ["pipe", "pipe", "pipe"],
    });
    child.stdin.on("error", () => {});
    child.stdin.end(buildPrompt(job));
    let result = null;
    let isError = false;
    let lastText = "";
    let stderr = "";
    let buf = "";
    let stopped = null;

    const stop = (why) => {
      if (stopped) return;
      stopped = why;
      log("  stopping Claude:", why);
      child.kill("SIGTERM");
      setTimeout(() => child.kill("SIGKILL"), 3000);
    };
    const timer = setTimeout(() => stop("took longer than 14 minutes"), JOB_TIMEOUT_MS);
    const watcher = setInterval(async () => {
      try { if (await isCancelled()) stop("user pressed stop"); } catch { /* Blaster busy; try again */ }
    }, 1500);

    child.stdout.on("data", (chunk) => {
      buf += chunk;
      let i;
      while ((i = buf.indexOf("\n")) >= 0) {
        const line = buf.slice(0, i).trim();
        buf = buf.slice(i + 1);
        if (!line) continue;
        let m;
        try { m = JSON.parse(line); } catch { continue; }
        if (m.type === "assistant") {
          for (const c of m.message?.content || []) {
            if (c.type === "text" && c.text.trim()) {
              lastText = c.text;
              api("POST", "/progress", { id: job.id, text: oneLine(c.text) }).catch(() => {});
            } else if (c.type === "tool_use") {
              log("  tool:", c.name.replace("mcp__blaster__", ""), oneLine(JSON.stringify(c.input), 100));
            }
          }
        } else if (m.type === "user") {
          // Tool results: log a short line so problems are easy to see in Termux.
          for (const c of m.message?.content || []) {
            if (c.type !== "tool_result") continue;
            const t = Array.isArray(c.content) ? c.content.filter((x) => x.type === "text").map((x) => x.text).join(" ") : String(c.content ?? "");
            log("    →", oneLine(t.split("NEW SCREEN:")[0], 110));
          }
        } else if (m.type === "system" && m.subtype === "api_retry" && m.attempt === 2) {
          api("POST", "/progress", { id: job.id, text: "Can't reach Claude (no internet?). Retrying…" }).catch(() => {});
        } else if (m.type === "result") {
          result = m.result ?? "";
          isError = !!m.is_error;
        }
      }
    });
    child.stderr.on("data", (d) => { stderr = (stderr + d).slice(-4000); });

    const finish = (text, error, unknownOption = null) => {
      clearTimeout(timer);
      clearInterval(watcher);
      resolve({ text, error, unknownOption });
    };
    child.on("error", (e) => {
      finish("", e.code === "ENOENT"
        ? "Claude Code is not installed here. Run: curl -fsSL https://claude.ai/install.sh | bash"
        : e.message);
    });
    child.on("close", (code) => {
      const unknown = /unknown option '(--[\w-]+)'/.exec(stderr);
      if (unknown && result === null) return finish("", stderr, unknown[1]);
      if (stopped) return finish(stopped === "user pressed stop" ? "Stopped." : `I stopped: Claude ${stopped}.`, null);
      if (result !== null && !isError) return finish(result || lastText || "Done.", null);
      const why = oneLine(result || stderr || `Claude exited with code ${code}`, 300);
      const hint = /login|log in|api key|auth|credential/i.test(why) ? " Open Ubuntu, run claude once and log in." : "";
      finish("", why + hint);
    });
  });
}

async function runJob(job) {
  log(`▶ Command: "${job.command}"`);
  const t0 = Date.now();
  const isCancelled = async () => {
    const s = await api("GET", "/job?id=" + encodeURIComponent(job.id), null, { timeoutMs: 5000 });
    return s.cancelled || !s.active;
  };
  let args = claudeArgs(job);
  let out;
  for (let attempt = 0; attempt < 5; attempt++) {
    out = await runClaude(job, args, isCancelled);
    if (!out.unknownOption) break;
    // Older Claude Code: drop the flag it does not know and try again.
    log(`  this Claude Code does not know ${out.unknownOption}; retrying without it`);
    args = args.filter((a) => a[0] !== out.unknownOption);
  }
  const text = out.error ? `Sorry, Claude had a problem: ${out.error}` : out.text;
  log(`■ Done in ${((Date.now() - t0) / 1000).toFixed(1)}s: ${oneLine(text, 200)}`);
  await api("POST", "/done", { id: job.id, text: oneLine(text, 600) }).catch((e) => log("  could not report result:", e.message));
}

async function main() {
  mkdirSync(WORK_DIR, { recursive: true });
  if (!readToken()) {
    console.log("No Blaster token yet.\nIn the Blaster app tap 'Connect Claude: copy the Termux setup command', paste it here, press Enter, then run blaster-bridge again.");
    process.exit(1);
  }
  log(`Blaster bridge started. Model: ${MODEL || "Claude Code default"}. Web search: ${WEB ? "on" : "off"}. Waiting for commands from ${BLASTER_URL} …`);
  log("Keep this running. Press Ctrl+C to stop.");
  let warned = false;
  for (;;) {
    let job;
    try {
      job = await api("GET", "/next?wait=25", null, { timeoutMs: 35_000 });
      if (warned) { log("Connected to Blaster again ✓"); warned = false; }
    } catch (e) {
      if (!warned) { log("⚠", e.message, "(retrying every 5 s)"); warned = true; }
      if (/token/.test(e.message)) process.exit(1);
      await sleep(5000);
      continue;
    }
    if (job.id) await runJob(job);
  }
}

if (!process.env.BLASTER_NO_MAIN) main();   // tests import this file without starting the loop
