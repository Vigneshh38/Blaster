#!/data/data/com.termux/files/usr/bin/bash
# PhonePilot + Claude: ONE-TIME installer. Run in plain Termux (not inside Ubuntu):
#   curl -fsSL https://raw.githubusercontent.com/Vigneshh38/Blaster/claude-brain/termux-bridge/install.sh -o i.sh && bash i.sh
# Afterwards, just type:  blaster
set -e
BRANCH="${BLASTER_BRANCH:-claude-brain}"
ROOTFS="$PREFIX/var/lib/proot-distro/installed-rootfs/ubuntu"

say() { printf '\n\033[1;36m== %s ==\033[0m\n' "$1"; }

say "1/4  Updating Termux"
yes | pkg upgrade -y -o Dpkg::Options::="--force-confnew" || true
pkg install -y proot-distro

say "2/4  Installing Ubuntu (takes a few minutes)"
if [ -d "$ROOTFS/root" ]; then echo "Ubuntu already installed ✓"; else proot-distro install ubuntu; fi

say "3/4  Installing Claude Code and the bridge inside Ubuntu"
cat > "$ROOTFS/root/.blaster-install.sh" <<EOF
set -e
export DEBIAN_FRONTEND=noninteractive
export PATH="\$HOME/.local/bin:\$PATH"
apt-get update
apt-get install -y nodejs git curl ca-certificates
# Newer Node.js (e.g. from NodeSource) already includes npm and clashes with Ubuntu's npm package.
command -v npm >/dev/null 2>&1 || apt-get install -y npm
if ! command -v claude >/dev/null 2>&1; then curl -fsSL https://claude.ai/install.sh | bash; fi
if [ -d "\$HOME/Blaster/.git" ]; then
  git -C "\$HOME/Blaster" fetch -q origin $BRANCH
  git -C "\$HOME/Blaster" checkout -q -B $BRANCH origin/$BRANCH
else
  git clone -q -b $BRANCH https://github.com/Vigneshh38/Blaster "\$HOME/Blaster"
fi
bash "\$HOME/Blaster/termux-bridge/setup.sh" --quiet
EOF
proot-distro login ubuntu -- bash /root/.blaster-install.sh
rm -f "$ROOTFS/root/.blaster-install.sh"

say "4/4  Creating the 'blaster' command"
cat > "$PREFIX/bin/blaster" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
# Starts the PhonePilot <-> Claude bridge. Keep Termux open in the background.
ROOTFS="$PREFIX/var/lib/proot-distro/installed-rootfs/ubuntu"
termux-wake-lock 2>/dev/null || true
# The token you paste in Termux is copied into Ubuntu every start.
if [ -s "$HOME/.blaster/token" ]; then
  mkdir -p "$ROOTFS/root/.blaster" && cp "$HOME/.blaster/token" "$ROOTFS/root/.blaster/token"
fi
if [ ! -s "$ROOTFS/root/.blaster/token" ]; then
  echo "No token yet. In the PhonePilot app tap '4. Connect Claude', paste it here, press Enter, then type: blaster"
  exit 1
fi
RUN='export PATH="$HOME/.local/bin:/usr/local/bin:$PATH";'
if ! proot-distro login ubuntu -- bash -c "$RUN claude auth status >/dev/null 2>&1"; then
  echo
  echo "First time only: log in to your Claude account."
  echo "A link will appear. Open it, log in, copy the code, paste it here and press Enter."
  echo
  proot-distro login ubuntu -- bash -c "$RUN claude auth login" || exit 1
fi
exec proot-distro login ubuntu -- bash -c "$RUN exec blaster-bridge"
EOF
chmod +x "$PREFIX/bin/blaster"

printf '\n\033[1;32m✓ All installed.\033[0m\n'
if [ ! -s "$HOME/.blaster/token" ]; then
  echo "Next: in the PhonePilot app tap '4. Connect Claude', paste it here, press Enter."
fi
echo "Then type:  blaster"
