#!/bin/bash
# Hapus pengendali Colab dari server Liliya:  sudo bash hapus.sh
# Menghapus pengguna colab beserta profil Chrome-nya (login Google di server ikut hilang).
set -uo pipefail
systemctl stop colab-layar; KUID=$(id -u colab 2>/dev/null)
rm -f /etc/systemd/system/colab-layar.service /etc/sudoers.d/colab-layar /usr/local/bin/colab-chrome /usr/local/bin/colab-buka /usr/local/bin/colab-mcp-ssh /usr/local/bin/colab-sesi
[ -n "$KUID" ] && { loginctl terminate-user colab; rm -rf "/etc/systemd/system.control/user-$KUID.slice.d"; userdel -r colab; }
systemctl daemon-reload
apt-get remove -y google-chrome-stable tigervnc-standalone-server tigervnc-tools openbox novnc websockify
echo "Selesai. Paket pendukung yang tak terpakai bisa dibersihkan: apt-get autoremove (periksa daftarnya dulu)."
