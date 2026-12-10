"""
Pindah file HP ke Google Drive lewat STB (APK Liliya, menu "Pindah ke Google Drive").

HP (hanya di WiFi rumah) mengirim file satu per satu ke STB; STB langsung meneruskannya ke Google Drive
dengan `rclone rcat` (tidak disimpan di harddisk STB). Setelah terkirim, STB mencocokkan md5 tiga pihak:
md5 dari HP (header X-Md5) = md5 yang diterima STB = md5 yang dilaporkan Google Drive. Hanya bila cocok,
jawaban `ok` dikirim dan HP boleh menghapus file aslinya.

Config (config.yaml):
  drive_move:
    enabled: true
    remote: "hpdrive:"        # remote rclone (akun Drive tujuan)
    root: "HP Liliya"         # folder induk di Drive; isi: <root>/<nama HP>/<Kamera|WhatsApp|...>/...
    parallel: 4               # kiriman bersamaan dari semua HP (tiap perintah rclone ±1-4 dtk di STB)

Rute (di belakang WebAuth; hanya dari jaringan rumah, bukan lewat Cloudflare yang membatasi 100 MB):
  GET  /api/drive/status                    -> {ok, remote, root, free}
  GET  /api/drive/check?path=&size=&md5=    -> {state: same|absent|different}
  POST /api/drive/upload  (X-Path, X-Md5, X-Mtime, Content-Length) -> {ok, path, md5}
"""
import asyncio
import hashlib
import ipaddress
import json
import re
import shutil
import time
from urllib.parse import unquote

from aiohttp import web

MD5_RE = re.compile(r"^[0-9a-f]{32}$")
MAX_FILE = 20 * 1024 ** 3   # 20 GB per file


def _clean_rel(path: str) -> str:
    """Path relatif yang aman di Drive: tanpa '..', tanpa karakter kendali, tiap bagian maks 200 karakter."""
    parts = []
    for p in (path or "").replace("\\", "/").split("/"):
        p = re.sub(r"[\x00-\x1f\x7f]", "", p).strip()
        if not p or p in (".", ".."):
            continue
        parts.append(p[:200])
    return "/".join(parts[:12])


class DriveMoveManager:
    def __init__(self, config: dict):
        cfg = (config or {}).get("drive_move", {}) or {}
        self.enabled = bool(cfg.get("enabled", False))
        self.remote = cfg.get("remote", "hpdrive:")
        self.root = _clean_rel(cfg.get("root", "HP Liliya"))
        self.rclone = shutil.which("rclone")
        self.parallel = int(cfg.get("parallel", 4))
        self._bg = set()    # tugas latar (atur tanggal file) agar tidak dibuang GC
        self._dirs_ok = set()
        self._mkdir_lock = None
        self._sem = None
        self._free_cache = (0.0, None)

    def register_routes(self, app: web.Application):
        app.router.add_get("/api/drive/status", self.handle_status)
        app.router.add_get("/api/drive/check", self.handle_check)
        app.router.add_post("/api/drive/upload", self.handle_upload)

    # ---------- Pembantu ----------
    @staticmethod
    def _from_home(request) -> bool:
        """Hanya HP di WiFi rumah / Tailscale. Lewat Cloudflare (localhost + header Cf-*) ditolak."""
        if request.headers.get("Cf-Connecting-Ip") or request.headers.get("Cf-Ray"):
            return False
        try:
            ip = ipaddress.ip_address(request.remote or "")
        except ValueError:
            return False
        if ip.is_loopback:
            return False
        return ip.is_private or ip in ipaddress.ip_network("100.64.0.0/10")

    def _not_ready(self, request):
        if not self.enabled:
            return web.json_response({"error": "Fitur Pindah ke Drive belum diaktifkan di STB."}, status=503)
        if not self.rclone:
            return web.json_response({"error": "rclone belum terpasang di STB."}, status=503)
        if not self._from_home(request):
            return web.json_response({"error": "Hanya bisa lewat WiFi rumah."}, status=403)
        return None

    def _target(self, rel: str) -> str:
        return f"{self.remote}{self.root}/{rel}"

    async def _run(self, *args, stdin=None, timeout=120):
        proc = await asyncio.create_subprocess_exec(
            self.rclone, *args, stdin=stdin, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        try:
            out, err = await asyncio.wait_for(proc.communicate(), timeout)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.wait()
            return 124, b"", b"timeout"
        return proc.returncode, out, err

    async def _stat(self, rel: str):
        """{'Size', 'md5'} bila file ada di Drive, None bila tidak ada."""
        code, out, err = await self._run("lsjson", "--stat", "--hash", "--hash-type", "md5", "--files-only",
                                         self._target(rel), timeout=60)
        if code != 0:
            msg = err.decode(errors="replace")
            if code in (3, 4) or "not found" in msg.lower():
                return None
            raise RuntimeError(msg.strip().splitlines()[-1] if msg.strip() else f"rclone keluar {code}")
        d = json.loads(out or b"{}")
        if not d or d.get("IsDir"):
            return None
        return {"Size": d.get("Size"), "md5": (d.get("Hashes") or {}).get("md5", "").lower()}

    # ---------- Rute ----------
    async def handle_status(self, request):
        bad = self._not_ready(request)
        if bad:
            return bad
        stamp, free = self._free_cache
        if time.time() - stamp > 600:
            code, out, _ = await self._run("about", "--json", self.remote, timeout=30)
            try:
                free = json.loads(out).get("free") if code == 0 else None
            except Exception:
                free = None
            self._free_cache = (time.time(), free)
        return web.json_response({"ok": True, "remote": self.remote, "root": self.root, "free": free})

    async def handle_check(self, request):
        bad = self._not_ready(request)
        if bad:
            return bad
        rel = _clean_rel(request.query.get("path", ""))
        md5 = request.query.get("md5", "").lower()
        if not rel or not MD5_RE.match(md5):
            return web.json_response({"error": "path/md5 tidak valid"}, status=400)
        try:
            size = int(request.query.get("size", "-1"))
            st = await self._stat(rel)
        except Exception as e:
            return web.json_response({"error": f"Drive tidak terjangkau: {e}"}, status=502)
        if st is None:
            return web.json_response({"state": "absent"})
        same = st["md5"] == md5 and (size < 0 or st["Size"] == size)
        return web.json_response({"state": "same" if same else "different"})

    async def handle_upload(self, request):
        bad = self._not_ready(request)
        if bad:
            return bad
        rel = _clean_rel(unquote(request.headers.get("X-Path", "")))
        md5_phone = (request.headers.get("X-Md5") or "").lower()
        size = request.content_length
        if not rel or not MD5_RE.match(md5_phone) or size is None or size < 0 or size > MAX_FILE:
            return web.json_response({"error": "Data kiriman tidak lengkap"}, status=400)

        if self._sem is None:
            self._sem = asyncio.Semaphore(max(1, self.parallel))
        async with self._sem:
            # Nama sudah dipakai file lain (isi berbeda): beri akhiran " (2)", " (3)", ...
            # HP baru saja memanggil /check dan hasilnya "absent": tidak perlu cek lagi (hemat ±1,3 dtk/file)
            try:
                st = None if request.headers.get("X-Checked") == "absent" else await self._stat(rel)
                if st and st["md5"] == md5_phone and st["Size"] == size:
                    return web.json_response({"ok": True, "path": rel, "md5": md5_phone, "already": True})
                n = 2
                base, dot, ext = rel.rpartition(".")
                if not dot or "/" in ext:
                    base, ext = rel, ""
                while st is not None and n < 50:
                    rel = f"{base} ({n}).{ext}" if ext else f"{base} ({n})"
                    st = await self._stat(rel)
                    n += 1
            except Exception as e:
                return web.json_response({"error": f"Drive tidak terjangkau: {e}"}, status=502)

            # Folder dibuat dulu satu per satu: kiriman bersamaan ke folder baru yang sama membuat Google Drive
            # menciptakan folder kembar (nama sama), lalu file "hilang" saat diperiksa (diuji 10 Des: 3 dari 4 gagal)
            folder = rel.rpartition("/")[0]
            if folder and folder not in self._dirs_ok:
                if self._mkdir_lock is None:
                    self._mkdir_lock = asyncio.Lock()
                async with self._mkdir_lock:
                    if folder not in self._dirs_ok:
                        code, _, err = await self._run("mkdir", self._target(folder), timeout=120)
                        if code != 0:
                            return web.json_response({"error": "Gagal membuat folder di Drive: "
                                                      + err.decode(errors="replace").strip()[-200:]}, status=502)
                        self._dirs_ok.add(folder)

            proc = await asyncio.create_subprocess_exec(
                self.rclone, "rcat", "--size", str(size), "--drive-chunk-size", "32M", self._target(rel),
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.PIPE)
            md5 = hashlib.md5()
            got = 0
            try:
                async for chunk in request.content.iter_chunked(1024 * 1024):
                    got += len(chunk)
                    md5.update(chunk)
                    proc.stdin.write(chunk)
                    await proc.stdin.drain()
                proc.stdin.close()
                err = await asyncio.wait_for(proc.stderr.read(), 3600)
                code = await proc.wait()
            except (Exception, asyncio.CancelledError) as e:
                if proc.returncode is None:
                    proc.kill()
                    await proc.wait()
                if isinstance(e, asyncio.CancelledError):
                    raise
                return web.json_response({"error": f"Kiriman terputus: {e}"}, status=400)
            if got != size:
                return web.json_response({"error": "Kiriman tidak lengkap"}, status=400)
            if code != 0:
                msg = err.decode(errors="replace").strip().splitlines()
                return web.json_response({"error": "Gagal menyimpan ke Drive: " + (msg[-1] if msg else str(code))},
                                         status=502)
            got_md5 = md5.hexdigest()
            try:
                st = await self._stat(rel)
            except Exception as e:
                return web.json_response({"error": f"Tidak bisa memeriksa hasil di Drive: {e}"}, status=502)
            if got_md5 != md5_phone or not st or st["md5"] != md5_phone or st["Size"] != size:
                await self._run("deletefile", self._target(rel), timeout=60)
                return web.json_response({"error": "Isi file di Drive tidak cocok, dibatalkan (file di HP aman)."},
                                         status=409)
            mtime = request.headers.get("X-Mtime", "")
            if mtime.isdigit():
                ts = time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(int(mtime) / 1000))
                # Tanggal asli (±3 dtk) diatur di latar: jawaban ok tidak perlu menunggu
                task = asyncio.ensure_future(
                    self._run("touch", "--no-create", "--timestamp", ts, self._target(rel), timeout=120))
                self._bg.add(task)
                task.add_done_callback(self._bg.discard)
            print(f"[DriveMove] ☁️  {rel} ({size // 1024} KB) tersimpan & cocok")
            return web.json_response({"ok": True, "path": rel, "md5": got_md5})
