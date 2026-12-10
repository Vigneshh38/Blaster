#!/usr/bin/env node
// MCP server: gives Claude Code the phone's actions as tools (tap, type_text, open_app, ...).
// Claude Code starts this file itself (see bridge.mjs). Each tool call is forwarded to the
// Blaster app, which does the action with Android's Accessibility Service and returns the new screen.
import { Server } from "@modelcontextprotocol/sdk/server/index.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { CallToolRequestSchema, ListToolsRequestSchema } from "@modelcontextprotocol/sdk/types.js";
import { api } from "./common.mjs";

const JOB_ID = process.env.BLASTER_JOB_ID || "";
// "always" = send a screenshot after every action (most accurate). "auto" = only when Claude asks (look_at_screen).
const SCREENSHOTS = (process.env.BLASTER_SCREENSHOTS || "always").toLowerCase();
// Actions that do not change the screen: no need for a screenshot after them.
const NO_PICTURE = new Set([
  "device_info", "set_alarm", "set_timer", "flashlight", "set_volume", "media_control", "send_sms", "ask_user",
  "remember", "forget", "read_notifications", "calendar_events", "add_calendar_event",
  "set_reminder", "list_schedules", "cancel_reminder", "add_routine", "delete_routine",
]);

const server = new Server(
  { name: "blaster", version: "2.0.0" },
  { capabilities: { tools: {} } },
);

server.setRequestHandler(ListToolsRequestSchema, async () => {
  const { tools } = await api("GET", "/tools");
  return {
    tools: tools.map((t) => ({
      name: t.name,
      description: t.description,
      inputSchema: t.parameters || { type: "object", properties: {} },
    })),
  };
});

server.setRequestHandler(CallToolRequestSchema, async (req) => {
  const name = req.params.name;
  const args = req.params.arguments || {};
  let r;
  try {
    r = await api(
      "POST",
      "/tool",
      { id: JOB_ID, name, args, screenshot: SCREENSHOTS === "always" && !NO_PICTURE.has(name) },
      { timeoutMs: 10 * 60_000 }, // ask_user / Yes-No popups can wait for the user
    );
  } catch (e) {
    return { content: [{ type: "text", text: `ok: false\nresult: ${e.message}` }], isError: true };
  }

  let text = `ok: ${r.ok}\nresult: ${r.result}`;
  if (r.new_screen) text += `\n\nNEW SCREEN:\n${r.new_screen}`;
  const content = [{ type: "text", text }];
  if (r.image_jpeg_base64) content.push({ type: "image", data: r.image_jpeg_base64, mimeType: "image/jpeg" });
  return { content };
});

await server.connect(new StdioServerTransport());
