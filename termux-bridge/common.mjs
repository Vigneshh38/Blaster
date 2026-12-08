// Shared settings for the bridge and the MCP server.
import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";

/** Blaster's local server. 127.0.0.1 = "this phone", so nothing outside the phone can reach it. */
export const BLASTER_URL = process.env.BLASTER_URL || "http://127.0.0.1:8765";

/** The secret token, copied from the Blaster app ("Connect Claude" button). */
export function readToken() {
  if (process.env.BLASTER_TOKEN) return process.env.BLASTER_TOKEN.trim();
  try {
    return readFileSync(join(homedir(), ".blaster", "token"), "utf8").trim();
  } catch {
    return "";
  }
}

/** Calls Blaster. Throws with a readable message on failure. */
export async function api(method, path, body, { timeoutMs = 60_000 } = {}) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const res = await fetch(BLASTER_URL + path, {
      method,
      headers: {
        Authorization: "Bearer " + readToken(),
        ...(body ? { "Content-Type": "application/json" } : {}),
      },
      body: body ? JSON.stringify(body) : undefined,
      signal: ctrl.signal,
    });
    const text = await res.text();
    let json;
    try { json = JSON.parse(text); } catch { json = { error: text.slice(0, 200) }; }
    if (res.status === 401) throw new Error("Blaster rejected the token. In the Blaster app tap 'Connect Claude: copy the Termux setup command', paste it here, and try again.");
    if (!res.ok) throw new Error(json.error || `HTTP ${res.status}`);
    return json;
  } catch (e) {
    if (e.name === "AbortError") throw new Error(`Blaster did not answer within ${timeoutMs / 1000}s`);
    if (e.message === "fetch failed" || e.cause?.code === "ECONNREFUSED") throw new Error("Blaster is not reachable. Is PhonePilot turned on in Accessibility settings?");
    throw e;
  } finally {
    clearTimeout(timer);
  }
}
