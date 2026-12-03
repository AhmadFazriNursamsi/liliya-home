# Liliya / BUDI — panduan untuk Claude Code

Hub rumah pintar berbahasa Indonesia yang berjalan di STB Armbian. Python aiohttp di `core/`, web UI di `web/`, aplikasi Android (WebView) di `android/`, firmware kunci pintu ESP32 di `firmware/door_lock/`.

**Repo ini PUBLIK.** Jangan pernah meng-commit password, token, local_key Tuya, UID kartu RFID, atau isi `config.yaml`. Rahasia hanya ada di STB (`config.yaml`, izin 600) dan `firmware/door_lock/secrets.h` (gitignored).

## Cara kerja dengan user
- Bahasa Indonesia, jelaskan dengan bahasa awam.
- **Setiap revisi: commit + push** ke `main`.
- Tindakan yang mengubah perangkat fisik di rumah (lampu, pintu, speaker kamera) atau server produksi: minta izin dulu.

## Akses STB
- `ssh stb-ts` (lewat Tailscale). Di WiFi rumah, STB juga ada di 192.168.1.5.
- Kode hub ada di `/home/fazri/stb-gemini-assistant` milik user `fazri`. User SSH tidak bisa `cd` ke folder itu, jadi pakai:
  - `sudo -n -u fazri git -C /home/fazri/stb-gemini-assistant <perintah>`
  - Python: `sudo -n -u fazri sh -c "cd /home/fazri/stb-gemini-assistant && ./venv/bin/python -I -"` (skrip lewat stdin)
- Clone di STB punya perubahan lokal yang disengaja (`data/smart_home_db.json`), plus satu stash WIP talk lama. **Jangan `reset --hard`.**
- Saat membaca config, jangan pernah mencetak nilai rahasia.

## Deploy
- **Server:** push ke GitHub, lalu `sudo -n -u fazri git -C /home/fazri/stb-gemini-assistant pull -q && sudo -n systemctl restart stb-assistant`. Tunggu `curl -s -o /dev/null http://127.0.0.1:8080/login` berhasil. File statis `web/` langsung aktif tanpa restart; naikkan `?v=` di `web/index.html` bila JS/CSS berubah.
- **APK:** GitHub Actions membangun otomatis setiap push ke `main` dan menerbitkan Release `apk-vX.Y.Z`. Cek dengan `gh run list` / `gh release list`.
- Layanan terkait: `stb-assistant` (hub, port 8080), `go2rtc` (CCTV, 127.0.0.1:1984 / rtsp 8554), `cloudflared` (tunnel, ingress `localhost:*`), nginx (situs lain di 127.0.0.1:8090–8092).

## Status pekerjaan (update terakhir 20 Nov 2026)

### Selesai
- Hardening keamanan: cek Origin POST/WS, `_safe_next`, field perangkat terlindungi, host ONVIF dikunci, guard tunnel, APK hanya `content://`, header `X-Liliya-Hub`, backup Android dimatikan. Riwayat git sudah ditulis ulang (clone ulang bila punya salinan lama).
- CCTV: **bicara langsung** (tahan = bicara, ketuk = terus) dan **panggilan dua arah** (tombol telepon). Jalurnya: WebSocket `/api/cctv/{cam}/talk/live`, lalu PCM 16 kHz, lalu `/api/cctv-feed/{token}` (hanya loopback), lalu go2rtc, lalu backchannel Tapo. Sambungan pertama ±6 dtk. APK ≥ v1.0.23.
- APK: **pemutar video/musik** (`MediaActivity`, Media3 ExoPlayer 1.4.1). Dari WhatsApp/File Manager, pilih "Buka dengan"/"Bagikan" lalu Liliya, dan file diputar langsung di HP tanpa diunggah. Hanya `content://`. Ide lanjutan: tombol "Putar di TV".
- **Cuaca BMKG** (`skills/weather.py`): prakiraan per kelurahan (bagian `weather.adm4` di config; rumah = desa Pantaihurip, Babelan, Kab. Bekasi, lat/lon hanya di config STB). Peringatan hujan seperti pengingat adzan: suara di speaker pukul 05.00-21.00 dan push ke HP kapan saja, sekali per hujan (`data/weather_state.json`). Peringatan dini BMKG (RSS nowcast + CAP) dicocokkan per kecamatan atau polygon. Kota lain tetap lewat Open-Meteo.
- **Jadwal lampu** (`core/lamp_schedule.py`, bagian `lamp_schedule` di config): setiap hari pukul 17:40 halaman depan + ruang tamu menyala. Perintah tetap dikirim walau database sudah "on" (status lampu BLE tidak dilaporkan balik).
- **Tab Radio** (`core/radio.py`, `/api/radio/top|play|stop`): 20 radio Indonesia terpopuler dari Radio Browser (urut clickcount, cache 6 jam, siaran TV & duplikat disaring), diputar di speaker STB lewat `MediaPlayerSkill.play_stream`. Hanya stasiun dari daftar yang bisa diputar (tidak menerima URL bebas). Catatan: 3 dari 5 URL di `RADIO_STATIONS` (perintah suara) sudah mati (404).
- **Dokumen Markdown/teks/kode** (`core/docs.py` kind `markdown`/`text`, `/api/docs/{id}/text`): tidak dikonversi ke PDF. Penampil `web/docs.html` merender Markdown dengan marked 15.0.12 + DOMPurify 3.2.6 (vendored di `web/static/vendor/`), sehingga emoji tampil. Isi teks selalu dikirim sebagai `text/plain`. Tebakan "txt" hanya untuk file tanpa ekstensi.
- **Arsip ZIP/RAR/7z** (kind `archive`, butuh paket apt `unar` yang menyediakan `lsar`/`unar`): penampil menampilkan daftar isi (`/api/docs/{id}/entries`). Mengetuk satu file akan mengeluarkannya lewat stdout unar (tidak pernah dibongkar ke disk dengan nama dari arsip) lalu membukanya sebagai dokumen baru (`?from=<id arsip>` agar tombol kembali menuju daftar isi). Gambar ditampilkan langsung, jenis lain diunduh. Kata sandi arsip disimpan di memori 30 menit. unar mode stdout keluar dengan kode 0 walau sandi salah, jadi ukuran hasil dicocokkan dengan daftar isi. Masih belum didukung: gambar langsung, epub.
- **APK Hafizh** (3 Des 2026, `android-hafizh/`, package `id.laravelia.hafizh`): aplikasi khusus dokumen (baca saja), **tanpa login dan tanpa merek Liliya**. Server: instans kedua `DocsManager(hafizh=True)` di `/hafizh/api/docs` + penampil `/hafizh/docs/{id}` (jalur publik di WebAuth), data terpisah di `data/hafizh/`. Tiap permintaan wajib membawa kunci aplikasi (`hafizh.app_key` di config STB = secret CI `HAFIZH_APP_KEY`, salinan lokal `~/.config/liliya/hafizh-app-key`) + kunci acak per HP (header `X-Hafizh-*` atau cookie `hafizh_*` path /hafizh). Dokumen hanya terlihat HP pemiliknya; kuota 1 GB total / 300 MB per HP, 60 unggahan/jam per HP & per IP; konversi LibreOffice berbagi antrean dengan Liliya. Beranda APK bernuansa biru (bilah atas biru berlogo keluarga, cari, filter jenis file dengan jumlah, kartu dokumen bergambar mini + status, tombol "Buka file") dan penampil `web/docs.html` ikut bernuansa biru lewat `html.hafizh`. Gambar mini dilayani lewat `/api/docs/{id}/thumb` dan `/hafizh/api/docs/{id}/thumb` (halaman pertama PDF/Office via `pdftoppm` dari paket apt `poppler-utils`, foto, sampul EPUB; dibuat sekali lalu disimpan). Cek pembaruan otomatis + pasang di dalam aplikasi (`AppUpdater.java` via GitHub Releases + `PackageInstaller`). Release `hafizh-v1.0.<run>` (make_latest false).
- **Fidelitas dokumen Office** (3 Des 2026, dibandingkan langsung dengan PDF dari Word/PowerPoint/Excel di Mac lewat AppleScript; Mac punya Office lengkap):
  - Font: `deploy/fonts/pengganti.py` + `pengganti.json` + `pengganti-kern.json.gz` membuat 32 keluarga "... Pengganti" (Franklin Gothic x4, Calibri, Calibri Light, Cambria, Arial, Arial Black/Narrow, Times, Courier, Tahoma, Verdana, Georgia, Trebuchet, Comic Sans, Impact, Gill Sans, Corbel, Candara, Consolas, Tw Cen, Garamond, Perpetua, Goudy, Rockwell, Book Antiqua, Palatino, Bookman, Century Gothic/Schoolbook) dari font OFL/GUST/DejaVu: lebar TIAP huruf = asli (100%), kerning = asli, metrik vertikal (hhea/typo/win) = asli, GSUB (ligatur) dibuang. `ukur` hanya di Mac (font Microsoft dari PowerPoint.app/Supplemental, tak pernah disalin), `buat`/`asli` di mana saja. + 59 Google Fonts asli + Selawik (Segoe UI). fontconfig: `29-` manual, `31-` otomatis (harus setelah 30-metric-aliases), `55-` font tak dikenal -> "Pengganti Umum" (95% Arial).
  - LibreOffice MELEWATI fontconfig untuk Arial/Times/Courier/Calibri/Cambria (pakai Liberation/Carlito/Caladea bawaan), jadi `core/docs.py` `_prepare_profile()` menulis **tabel penggantian font** (Always) ke profil konversi + `PrinterIndependentLayout=1` (Impress, lebar baris 99,5%->100,2% PowerPoint) + locale **id-ID** (angka 125.000.000, 25,12%, "3 Desember 2026").
  - XLSX: `_fix_xlsx()` melengkapi `<font>` tanpa nama/ukuran (openpyxl/PhpSpreadsheet) dengan font bawaan workbook, seperti Excel; tanpa ini LibreOffice jatuh ke serif.
  - Hasil uji: Word 118/118 paragraf (4 selisih <0,3 pt di perbatasan), PowerPoint 100/118 kotak (sisa selisih pembulatan mesin ~0,2%), dokumen nyata SAJADAH pptx & Proses Bisnis docx = sama persis (halaman & pemenggalan). Batas yang tidak bisa dihilangkan: jarak baris PowerPoint 1,185x vs Impress 1,2x ukuran huruf; lebar kolom Excel sendiri beda Mac (6 pt/karakter) vs Windows (rumus 7 px+5) vs LibreOffice (5,54 pt); nama bulan Excel Mac ikut bahasa aplikasi (December), Hafizh id-ID (Desember). Aptos belum terukur.
  - PDF (tanpa konversi, pdf.js 4.10.38): diuji render Chromium vs MuPDF pada 8 PDF pengguna + 10 PDF kasus sulit (font standar/TrueType/CJK tak disematkan, aksara dunia, formulir, anotasi, rotasi, transparansi, pindaian, bersandi) = sama. `useSystemFonts: false` di `web/docs.html` (font standar tak disematkan pakai font bawaan pdf.js, bukan font HP).
  - Server mencatat font tanpa pengganti di `data/docs-font-hilang.json`. Naikkan `RENDER_VERSION` setiap font/profil berubah.
- **Gambar, EPUB, Office bersandi** (3 Des 2026, `core/docs_extra.py`): gambar jpg/png/gif/webp/bmp tampil langsung (`/api/docs/{id}/image`, nosniff + CSP sandbox, divalidasi Pillow; HTML berkedok .jpg ditolak), HEIC/HEIF/TIFF diubah ke `view.jpg` (pillow-heif, orientasi EXIF). EPUB: `/api/docs/{id}/epub` = bab menurut spine + judul dari nav/ncx, skrip dibuang server, DOMPurify di penampil, gambar hanya lewat `/epub-asset?p=` (harus image/* di manifest), DRM (`rights.xml`/encryption.xml non-font) -> pesan jelas. Office bersandi (docx/xlsx/pptx & doc/xls/ppt): status `locked` -> penampil minta sandi -> msoffcrypto membuka ke `terbuka.<ext>` (600, dihapus setelah konversi) -> PDF hasil dikunci pikepdf AES-256 dengan sandi yang sama; sandi hanya di memori 30 menit; tidak ikut konversi ulang RENDER_VERSION. Dependensi pip: msoffcrypto-tool, pikepdf, pillow-heif.
- **Cadangan terenkripsi mingguan** (3 Des 2026, `deploy/cadangan/`): `liliya-cadangan.timer` (Minggu 03:00, Persistent) menjalankan `/usr/local/bin/liliya-cadangan` sebagai fazri: tar config.yaml + data/smart_home_db.json + data/door_lock.json + /etc/budi-cctv langsung dienkripsi `age` ke kunci publik `/etc/liliya-cadangan/penerima.txt`, lalu `rclone copy` ke `gdrive:Liliya-Cadangan` (simpan 90 hari). Kunci pembuka HANYA di Mac: `~/.config/liliya/cadangan-age-key.txt` (X25519; age 1.1 di STB tidak mengenal kunci pq). Pulihkan: `age -d -i <kunci> berkas.tar.gz.age | tar xzf -`. Diuji 3 Des: hash config.yaml hasil pulih = asli.
- **Jadwal lampu** kini juga 05:30 halaman depan + ruang tamu MATI (config STB, backup `config.yaml.bak-20261203-sebelum-jadwal-pagi`). Log journald dibatasi 200M (`liliya-persistent.conf`).
- **Editor video offline** (3 Des 2026, APK Liliya v1.0.27, `android/.../VideoEditorActivity.java`): semua di HP (Media3 Transformer + effect 1.4.1), STB tidak terlibat. Klip video/foto (potong, belah di posisi putar, urut, durasi foto), teks (warna/ukuran/posisi/waktu; ekspor = `TextOverlay` di efek tingkat Composition, waktu global), musik latar (sequence looping) + volume musik/suara video (`ChannelMixingAudioProcessor`), ekspor 720p/1080p 9:16/16:9/1:1 (`Presentation` scale-to-fit) H.264/AAC ke `Movies/Liliya` (MediaStore; Android 8-9 izin WRITE maxSdk 28) + Bagikan. Masuk dari tombol "Edit Video" tab Unduh (`BudiAndroid.openVideoEditor`, hanya di APK) atau "Bagikan" video/foto -> Edit Video. Belum diuji di HP sungguhan saat dibuat (tak ada emulator di Mac).
- Pengecekan status lampu setelah perintah (`core/tuya_bridge.py` `_verify_state`). Diam untuk lampu BLE karena Tuya Cloud tidak melaporkan statusnya.

### Sedang berjalan: lepas dari Tuya Cloud (free tier habis ±Jan 2027)
- **Titik kembali:** tag git `sebelum-tuya-lokal`, dan di STB `config.yaml.bak-20261112-153051` serta `config.yaml.bak-20261112-154550-sebelum-kunci`.
- Gateway Bluetooth Tuya (wg2) ada di LAN 192.168.1.3, protokol 3.4. Kunci lokal gateway dan node_id 4 lampu **sudah disimpan** di `config.yaml` STB, bagian `tuya_local`.
- **Kendali lokal BERHASIL (20 Nov 2026)**: ruang tamu dan halaman depan terbukti mati/nyala dari STB tanpa cloud.
  - Kirim **tanpa menunggu balasan** (`getresponse=False`). Bila menunggu, tiap perintah tertahan 5 dtk dan antre, sehingga lampu terlihat "tidak merespons".
  - Lampu Bluetooth ini memakai **DP 1** (`switch_led`), bukan DP 20. Cek pemetaan DP lewat cloud `/v2.0/cloud/thing/{id}/shadow/properties`.
  - Perintah dikirim sebagai CONTROL_NEW (cmd 13, `protocol:5`, `cid`=node_id). Gateway **tidak pernah membalas** perintah; `status()` sub-device ditolak.
  - Status nyala/mati di Tuya Cloud untuk lampu ini basi/salah, jadi `sync_now` mengabaikan state cloud untuk perangkat di `tuya_local`.
- `core/tuya_bridge.py` sekarang: nyala/mati lewat gateway lokal dulu (coba ulang 3x, `tuya_local.retries`), Tuya Cloud sebagai cadangan. Kecerahan juga lokal: DP 3 `bright_value`, 10-1000 (persen x 10), sudah diuji di ruang tamu. `switch_dp`/`bright_dp` per perangkat bisa diatur di `tuya_local.devices`.
- **Halaman depan sinyal Bluetooth-nya lemah**: Smart Life pun perlu ±3 klik. Di `config.yaml` diberi `repeat: 4`, `repeat_gap: 2` (kirim ulang, berhenti bila ada perintah baru). Backup: `config.yaml.bak-20261120-sebelum-repeat`. Solusi utama: user akan memindahkan gateway lebih dekat ke halaman depan.
- Koneksi STB ke gateway 192.168.1.3 **putus-sambung** (ARP kadang gagal, broadcast UDP tetap terlihat). Perlu cek sinyal WiFi gateway.
- **Langkah berikutnya:**
  1. Kendali lampu sudah lepas dari cloud. Cloud masih dipakai untuk cadangan, daftar perangkat (Tambah Perangkat), dan status online.
  - Catatan: `bright_value_v2` di cloud BENAR (kode standar, diterjemahkan cloud ke DP 3).

### Ditunda (atas keputusan user)
- Pindah penyimpanan perangkat dari `data/smart_home_db.json` ke **SQLite**. Rencananya tabel `devices`, `device_state`, `device_history`, dan `device_secrets` (kunci terpisah, tidak pernah dikirim ke web/Firebase). Kerjakan setelah kendali lokal Tuya berhasil.
- FCM unsubscribe dan hardening LibreOffice: risiko rendah, pemakaian keluarga.

### Tugas user (ingatkan bila relevan)
- Tes panggilan dua arah di rumah (gema, volume, jeda).
- Isi `WIFI_PASS` dan `DEVICE_TOKEN` di `firmware/door_lock/secrets.h` sebelum flash firmware pintu.
- Simpan salinan `config.yaml` STB di tempat aman (kunci lokal Tuya hanya ada di STB).
