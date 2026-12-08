# PhonePilot (Blaster) — Claude controls your phone

You speak or type a command. **Claude** reads your screen, decides what to do, and PhonePilot taps, types and scrolls for you.
Claude runs as **Claude Code in Termux on the same phone**, so your laptop can stay off. It needs internet (Claude runs on Anthropic's servers).

## How it works

```
You: "Message Amma on WhatsApp I'll be late"
        │
        ▼
 Ears ── on-device speech-to-text (or you type)
        │
        ▼
 PhonePilot app ── simple commands (alarm, flashlight, volume…) are done instantly, no AI
        │          everything else is handed to Claude through a local link (127.0.0.1:8765)
        ▼
 Brain ── Claude Code in Termux (blaster-bridge runs:  claude -p "<command>")
        │   reads the screen as a numbered list + a screenshot:  [7] Button "Send" (tap)
        │   picks ONE tool:  tap(element_id = 7)
        ▼
 Hands ── PhonePilot's Accessibility Service taps / types / scrolls
        │
        ▼
 Sends back the new screen → next step → … → Claude's final sentence is spoken to you
```

**Words used here**
- **Claude Code** – Anthropic's AI agent that runs in a terminal. "Headless" (`claude -p`) means it runs one command and prints the answer, with no chat window.
- **Termux** – an Android app that gives you a Linux terminal. We run Ubuntu inside it with **proot-distro** (no root needed).
- **MCP server** – a small program that gives Claude extra tools. `blaster-mcp.mjs` gives Claude the phone's actions (tap, type_text, open_app…).
- **Bridge** – `bridge.mjs`. It waits for your commands from the app, starts Claude for each one, and sends the answer back.
- **Accessibility Service** – an Android feature that lets an app read the screen and press buttons (screen readers for blind users use it).
- **Token** – a secret password shared by the app and the bridge, so no other app on your phone can control it.

## Parts

| Part | Where | What it does |
|---|---|---|
| `Bridge.kt` | app | Tiny local web server on 127.0.0.1:8765 (token protected): gives commands to the bridge, runs Claude's tool calls |
| `Agent.kt` | app | Runs a command: instant path for simple commands, otherwise sends it to Claude and speaks the answer |
| `Tools.kt` | app | The 24 actions Claude can use, and the code that runs them |
| `ScreenReader.kt` | app | Turns the screen into a numbered list |
| `UiActions.kt` | app | Tap, type, scroll, swipe, keys, screenshot |
| `PhoneActions.kt` | app | Direct actions: apps, alarm, timer, call, SMS, WhatsApp, flashlight, volume, settings, maps |
| `FastCommands.kt` | app | Instant offline commands (no Claude needed) |
| `Overlay.kt` | app | Floating 🎙 bubble, status line, Yes/No panel |
| `Voice.kt` | app | Speech-to-text and text-to-speech |
| `AgentService.kt` | app | The Accessibility Service that ties it together and starts the bridge server |
| `MainActivity.kt` | app | Setup screen |
| `termux-bridge/bridge.mjs` | Termux | Waits for commands, runs `claude -p`, sends back the answer, stops Claude when you press ■ |
| `termux-bridge/blaster-mcp.mjs` | Termux | MCP server: Claude's phone tools → the app |
| `termux-bridge/system-prompt.md` | Termux | Instructions Claude follows (edit this to change its behaviour) |
| `termux-bridge/install.sh` | Termux | One-paste installer: Ubuntu + Claude Code + bridge + the `blaster` command |
| `termux-bridge/setup.sh` | Ubuntu | Installs the bridge packages, creates `blaster-bridge` (used by install.sh) |

## Setup (one time)

**A. The app**
1. Install the APK (GitHub Actions builds it: *Actions → Build APK → PhonePilot-apk*), or build it in Android Studio.
2. Open PhonePilot → **1. Give permissions** → **2. Allow restricted settings** → **3. Turn on PhonePilot in Accessibility**.

**B. Termux + Claude Code (one paste)**
1. Install **Termux from F-Droid** (the Play Store version is old).
2. Open Termux, paste this one line, press Enter, and wait ~10 minutes:
   ```bash
   curl -fsSL https://raw.githubusercontent.com/Vigneshh38/Blaster/claude-brain/termux-bridge/install.sh -o i.sh && bash i.sh
   ```
   It installs Ubuntu, Claude Code (native build), Node.js, this bridge, and a `blaster` command.
3. In the PhonePilot app tap **4. Connect Claude**, paste it in Termux, press Enter.
4. Type `blaster`. The first time it shows a link: log in to your Claude account and paste the code back.
   The app should now show **Claude: ✅ Connected**.

Every day after that: open Termux and type `blaster`.

**Keep it running in the background (OnePlus closes apps aggressively)**
- Settings → Apps → Termux → Battery → **Unrestricted**.
- The `blaster` command runs `termux-wake-lock`, which keeps the processor awake while the bridge runs.

## Options (set before `blaster-bridge`)

| Setting | Default | Meaning |
|---|---|---|
| `BLASTER_MODEL` | `sonnet` | Which Claude model. `sonnet` is fast; `opus` is smarter but slower. Empty = Claude Code's default |
| `BLASTER_SCREENSHOTS` | `always` | `always` = screenshot after each action (most accurate). `auto` = only when Claude asks (faster, uses less data) |

Example (inside Ubuntu): `BLASTER_MODEL=opus BLASTER_SCREENSHOTS=auto blaster-bridge`

## Example, step by step: "Open YouTube and search lo-fi music"
1. You long-press the 🎙 bubble and say the command. Speech-to-text turns it into text.
2. It is not a simple command, so PhonePilot puts it in the queue. The bubble turns red ■.
3. `blaster-bridge` (waiting on `GET /next`) receives it and starts `claude -p` with the phone tools.
4. Claude calls `read_screen` → gets the numbered list of what is on screen + a screenshot.
5. Claude calls `open_app("YouTube")` → PhonePilot opens YouTube and returns the new screen.
6. Claude calls `tap` on the Search icon, then `type_text("lo-fi music", press_enter = true)`.
7. Claude checks the new screen shows results and replies "Showing lo-fi music results on YouTube."
8. The bridge sends that sentence with `POST /done`. PhonePilot shows it and speaks it. The bubble turns blue again.

Press the red ■ any time: PhonePilot refuses further actions and the bridge stops Claude within ~2 seconds.

## Safety and privacy
- The link only listens on 127.0.0.1 (this phone) and needs the token. If you think the token leaked, tap **Make a new secret token** and paste the new setup command in Termux.
- Claude Code runs with **no built-in tools** (no shell, no file editing). It can only use the phone tools.
- "Ask me before sending, paying, deleting or calling" (on by default) shows a Yes/No popup before risky actions.
- While Claude works on a command, the screen text and screenshots are sent to Anthropic. Do not run it on screens with passwords, OTPs or bank details.

## Commands to try
- "Set an alarm for 6:30 am"
- "Turn on the flashlight" / "Set media volume to 40 percent"
- "Call Rahul" (asks Yes/No first)
- "Open YouTube and search lo-fi music"
- "Send a WhatsApp message to Amma saying I'll be late"
- "Turn on Wi-Fi" / "Turn on dark mode"
- "Open Instagram and like the first post"
- "What's my battery?"

## Honest limits
- Needs internet for anything except the instant simple commands.
- Speed: about 2–5 seconds per step (network + Claude). A 5-step task takes ~15–30 s.
- Banking/UPI apps (GPay, PhonePe, bank apps) usually **block** accessibility control on purpose. That is a security feature, not a bug.
- Games and apps drawn without text (maps, some camera screens) rely on screenshots and are less reliable.
- Long tasks across many apps can still go wrong, so check important results.
- Each command uses your Claude plan's usage limits. Screenshots make each step use more.
- It cannot unlock the phone; the screen must be unlocked.

