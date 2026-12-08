#!/usr/bin/env bash
# One-time setup of the Blaster bridge. Run it INSIDE Ubuntu (proot-distro login ubuntu):
#   bash Blaster/termux-bridge/setup.sh
set -e
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "== Blaster bridge setup =="

if ! command -v node >/dev/null 2>&1; then
  echo "Installing Node.js…"
  apt update && apt install -y nodejs npm
fi
NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]')"
if [ "$NODE_MAJOR" -lt 18 ]; then
  echo "Node.js $NODE_MAJOR is too old (need 18 or newer)."; exit 1
fi

if ! command -v claude >/dev/null 2>&1; then
  echo "Installing Claude Code…"
  npm install -g @anthropic-ai/claude-code
fi

echo "Installing bridge packages…"
(cd "$HERE" && npm install --omit=dev --no-audit --no-fund)

mkdir -p "$HOME/.blaster/work"

# The 'blaster-bridge' command.
BIN=/usr/local/bin
[ -w "$BIN" ] || { BIN="$HOME/.local/bin"; mkdir -p "$BIN"; }
cat > "$BIN/blaster-bridge" <<EOF
#!/usr/bin/env bash
exec node "$HERE/bridge.mjs" "\$@"
EOF
chmod +x "$BIN/blaster-bridge"

echo
echo "✓ Done. Next steps:"
if [ ! -s "$HOME/.blaster/token" ]; then
  echo "  1. In the PhonePilot app tap 'Connect Claude: copy the Termux setup command', paste it here, press Enter."
else
  echo "  1. Token already saved ✓"
fi
echo "  2. If you have not logged in yet:  claude   (log in, then type /exit)"
echo "  3. Start it:  blaster-bridge"
echo
echo "Tip: from plain Termux you can start everything with one line:"
echo "  termux-wake-lock; proot-distro login ubuntu -- blaster-bridge"
