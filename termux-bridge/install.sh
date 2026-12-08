#!/data/data/com.termux/files/usr/bin/bash
# PhonePilot + Claude: ONE-TIME installer. Run in plain Termux (not inside Ubuntu):
#   curl -fsSL https://raw.githubusercontent.com/Vigneshh38/Blaster/claude-brain/termux-bridge/install.sh -o i.sh && bash i.sh
# Afterwards, just type:  blaster
# Works with proot-distro 4.x and 5.x (it never touches Ubuntu's folder directly).
set -e
BRANCH="${BLASTER_BRANCH:-claude-brain}"

say() { printf '\n\033[1;36m== %s ==\033[0m\n' "$1"; }
in_ubuntu() { proot-distro login ubuntu -- "$@"; }

say "1/4  Updating Termux"
yes | pkg upgrade -y -o Dpkg::Options::="--force-confnew" || true
pkg install -y proot-distro

say "2/4  Installing Ubuntu (takes a few minutes)"
if in_ubuntu true >/dev/null 2>&1; then echo "Ubuntu already installed ✓"; else proot-distro install ubuntu; fi

say "3/4  Installing Claude Code and the bridge inside Ubuntu"
in_ubuntu apt-get update
in_ubuntu apt-get install -y curl git ca-certificates
# Fresh copy of the code with git (GitHub's raw file cache can be minutes old).
in_ubuntu rm -rf /root/Blaster
in_ubuntu git clone -q -b "$BRANCH" https://github.com/Vigneshh38/Blaster /root/Blaster
in_ubuntu bash /root/Blaster/termux-bridge/inside.sh "$BRANCH"

say "4/4  Creating the 'blaster' command"
cat > "$PREFIX/bin/blaster" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
# Starts the PhonePilot <-> Claude bridge. Keep Termux open in the background.
termux-wake-lock 2>/dev/null || true
TOKEN="$(tr -dc '0-9a-f' < "$HOME/.blaster/token" 2>/dev/null)"
exec proot-distro login ubuntu -- bash /root/.blaster/start.sh $TOKEN
EOF
chmod +x "$PREFIX/bin/blaster"

printf '\n\033[1;32m✓ All installed.\033[0m\n'
if [ ! -s "$HOME/.blaster/token" ]; then
  echo "Next: in the PhonePilot app tap '4. Connect Claude', paste it here, press Enter."
fi
echo "Then type:  blaster"
