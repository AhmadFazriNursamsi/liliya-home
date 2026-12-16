#!/bin/bash
# Pengendali Colab di server Liliya: Chrome mode hemat + layar VNC (hanya Tailscale) + colab-mcp.
# Jalankan sebagai root di server:  sudo bash pasang.sh "<kunci publik SSH Mac>"
# Hapus semuanya: lihat hapus.sh
set -euo pipefail
KUNCI="${1:?butuh kunci publik SSH}"
export DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l NEEDRESTART_SUSPEND=1   # jangan restart layanan lain
IPTS=$(tailscale ip -4 | head -1)

apt-get install -y -qq --no-install-recommends tigervnc-standalone-server tigervnc-tools openbox novnc websockify \
  wmctrl xauth dbus-x11 fonts-liberation xdg-utils >/dev/null
if ! command -v google-chrome-stable >/dev/null; then
  curl -fsSL -o /tmp/chrome.deb https://dl.google.com/linux/direct/google-chrome-stable_current_amd64.deb
  apt-get install -y -qq --no-install-recommends /tmp/chrome.deb >/dev/null; rm -f /tmp/chrome.deb
fi

# pengguna terpisah: tanpa sandi, tanpa sudo, masuk hanya dengan kunci SSH
id colab >/dev/null 2>&1 || useradd -m -s /bin/bash colab
passwd -l colab >/dev/null
chmod 750 /home/colab
install -d -m 700 -o colab -g colab /home/colab/.ssh /home/colab/.vnc
printf '%s\n' "$KUNCI" > /home/colab/.ssh/authorized_keys
chown colab:colab /home/colab/.ssh/authorized_keys; chmod 600 /home/colab/.ssh/authorized_keys
KUID=$(id -u colab)

# Chrome mode hemat: satu profil, cache 100 MB, tanpa GPU & tanpa kerja latar
cat > /usr/local/bin/colab-chrome <<'E'
#!/bin/bash
export DISPLAY=:7
exec /usr/bin/google-chrome-stable --user-data-dir=/home/colab/profil --no-first-run --no-default-browser-check --hide-crash-restore-bubble \
  --password-store=basic --disable-gpu --disk-cache-size=104857600 --renderer-process-limit=2 --disable-extensions \
  --disable-background-networking --disable-sync --mute-audio --window-position=0,0 --window-size=1100,760 "$@"
E
# dipanggil colab-mcp untuk membuka tab; diserahkan ke Chrome yang sudah berjalan di layar :7
cat > /usr/local/bin/colab-buka <<'E'
#!/bin/bash
setsid /usr/local/bin/colab-chrome "$@" >/dev/null 2>&1 < /dev/null &
E
# dipanggil dari Mac lewat SSH (stdio MCP)
cat > /usr/local/bin/colab-mcp-ssh <<'E'
#!/bin/bash
export DISPLAY=:7 BROWSER=/usr/local/bin/colab-buka PATH="$HOME/.local/bin:$PATH"
exec uvx --quiet git+https://github.com/googlecolab/colab-mcp
E
cat > /usr/local/bin/colab-sesi <<E
#!/bin/bash
# layar :7 hanya di localhost; noVNC hanya di alamat Tailscale
set -e
export HOME=/home/colab DISPLAY=:7
rm -f /tmp/.X7-lock /tmp/.X11-unix/X7
Xtigervnc :7 -geometry 1100x760 -depth 24 -localhost yes -rfbport 5907 -SecurityTypes VncAuth -PasswordFile /home/colab/.vnc/passwd -AlwaysShared &
for i in \$(seq 1 20); do [ -S /tmp/.X11-unix/X7 ] && break; sleep 0.5; done
openbox &
websockify --web=/usr/share/novnc $IPTS:6087 127.0.0.1:5907 &
/usr/local/bin/colab-chrome https://colab.research.google.com/ &
wait -n
E
chmod 755 /usr/local/bin/colab-chrome /usr/local/bin/colab-buka /usr/local/bin/colab-mcp-ssh /usr/local/bin/colab-sesi

# tidak di-enable: hanya menyala saat render
cat > /etc/systemd/system/colab-layar.service <<E
[Unit]
Description=Layar + Chrome hemat pengendali Colab (nyalakan hanya saat render)
After=tailscaled.service

[Service]
User=colab
ExecStart=/usr/local/bin/colab-sesi
MemoryHigh=1300M
MemoryMax=1500M
MemorySwapMax=512M
CPUQuota=100%
CPUWeight=20
IOWeight=20
Nice=10
OOMScoreAdjust=800
RuntimeMaxSec=6h
KillMode=control-group
E
systemctl daemon-reload
# penghubung yang dijalankan lewat SSH ikut dibatasi
systemctl set-property "user-$KUID.slice" MemoryMax=400M CPUQuota=50%
echo "colab ALL=(root) NOPASSWD: /usr/bin/systemctl start colab-layar, /usr/bin/systemctl stop colab-layar" > /etc/sudoers.d/colab-layar
chmod 440 /etc/sudoers.d/colab-layar; visudo -cf /etc/sudoers.d/colab-layar

if [ ! -s /home/colab/.vnc/passwd ]; then
  S=$(tr -dc 'a-hjkmnp-z2-9' </dev/urandom | head -c 8 || true)
  printf '%s' "$S" | tigervncpasswd -f > /home/colab/.vnc/passwd
  printf '%s\n' "$S" > /home/colab/.vnc/sandi.txt
  chown colab:colab /home/colab/.vnc/passwd /home/colab/.vnc/sandi.txt; chmod 600 /home/colab/.vnc/passwd /home/colab/.vnc/sandi.txt
fi
sudo -u colab -H bash -c 'command -v ~/.local/bin/uvx >/dev/null || curl -LsSf https://astral.sh/uv/install.sh | env UV_NO_MODIFY_PATH=1 sh >/dev/null 2>&1; ~/.local/bin/uvx --version'
google-chrome-stable --version; echo "SELESAI http://$IPTS:6087/vnc.html"
