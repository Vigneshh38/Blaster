#!/usr/bin/env bash
# Runs INSIDE Ubuntu (install.sh calls it). Installs Node.js, Claude Code and the bridge,
# and writes /root/.blaster/start.sh, which the Termux 'blaster' command runs.
set -e
BRANCH="${1:-claude-brain}"
export DEBIAN_FRONTEND=noninteractive
export PATH="$HOME/.local/bin:/usr/local/bin:$PATH"

echo "-- Node.js"
command -v node >/dev/null 2>&1 || apt-get install -y nodejs
# Newer Node.js (e.g. from NodeSource) already includes npm and clashes with Ubuntu's npm package.
command -v npm >/dev/null 2>&1 || apt-get install -y npm

echo "-- Claude Code"
# Native build, no Node needed. Big download, so retry on weak connections.
for try in 1 2 3 4 5; do
  command -v claude >/dev/null 2>&1 && break
  [ "$try" -gt 1 ] && { echo "Download failed. Retrying in 10 s (try $try of 5)…"; sleep 10; }
  curl -fsSL --retry 3 https://claude.ai/install.sh | bash || true
done
command -v claude >/dev/null 2>&1 || { echo "Could not download Claude Code. Switch Wi-Fi/mobile data and run the install line again."; exit 1; }

echo "-- Bridge code"
if [ -d "$HOME/Blaster/.git" ]; then
  git -C "$HOME/Blaster" fetch -q origin "$BRANCH"
  git -C "$HOME/Blaster" checkout -q -B "$BRANCH" "origin/$BRANCH"
else
  git clone -q -b "$BRANCH" https://github.com/Vigneshh38/Blaster "$HOME/Blaster"
fi
bash "$HOME/Blaster/termux-bridge/setup.sh" --quiet

mkdir -p "$HOME/.blaster"
cat > "$HOME/.blaster/start.sh" <<'EOF'
#!/usr/bin/env bash
# Called by the Termux 'blaster' command. $1 = token copied from the PhonePilot app.
export PATH="$HOME/.local/bin:/usr/local/bin:$PATH"
if [ -n "$1" ]; then
  mkdir -p "$HOME/.blaster" && printf '%s\n' "$1" > "$HOME/.blaster/token" && chmod 600 "$HOME/.blaster/token"
fi
if [ ! -s "$HOME/.blaster/token" ]; then
  echo "No token yet. In the PhonePilot app tap '4. Connect Claude', paste it in Termux, press Enter, then type: blaster"
  exit 1
fi
# Get the newest bridge code each start (quick; skipped when offline).
if timeout 25 git -C "$HOME/Blaster" pull -q --ff-only 2>/dev/null; then
  ( cd "$HOME/Blaster/termux-bridge" && [ package.json -nt node_modules ] && npm install --omit=dev --no-audit --no-fund -q ) || true
fi
if ! claude auth status >/dev/null 2>&1; then
  echo
  echo "First time only: log in to your Claude account."
  echo "A link will appear. Open it, log in, copy the code, paste it here and press Enter."
  echo
  claude auth login || exit 1
fi
exec blaster-bridge
EOF
chmod +x "$HOME/.blaster/start.sh"
echo "-- Inside Ubuntu: done ✓"
