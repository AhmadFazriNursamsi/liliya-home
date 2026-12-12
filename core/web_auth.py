import asyncio
import hashlib
import hmac
import ipaddress
import json
import os
import time
from urllib.parse import quote

from aiohttp import web

COOKIE_NAME = "budi_session"
# /push/snap/: gambar notifikasi FCM, diakses lewat URL acak sekali pakai (lihat core/push.py)
# /api/voice-worker/: pekerja suara GPU, diperiksa sendiri dengan token khusus (lihat core/remote_tts.py)
# /hafizh/: APK Hafizh (dokumen tanpa login), diperiksa sendiri dengan kunci aplikasi + kunci per HP (lihat core/docs.py)
PUBLIC_PATHS = ("/login", "/logout", "/static/", "/favicon.ico", "/push/snap/", "/api/voice-worker/", "/api/door-device/", "/api/cctv-feed/", "/hafizh/")
def _redirect(location: str) -> web.Response:
    return web.Response(status=302, headers={"Location": location, "Cache-Control": "no-store"})


DEFAULT_TRUSTED_NETWORKS = ["192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12", "100.64.0.0/10"]


class WebAuth:
    """Login berbasis cookie untuk Web UI / APK BUDI.

    - Akses dari jaringan lokal (WiFi rumah / Tailscale) boleh tanpa login (bisa dimatikan).
    - Akses lewat Cloudflare Tunnel selalu datang dari 127.0.0.1, sehingga wajib login.
    - Perangkat IoT / ESP32 bisa memakai header "X-Api-Key" atau "Authorization: Bearer <token>".
    """

    def __init__(self, config: dict, base_dir: str):
        cfg = config.get("web_auth", {}) or {}
        self.enabled = cfg.get("enabled", False)
        self.password = str(cfg.get("password", "") or "")
        self.session_days = int(cfg.get("session_days", 60))
        self.api_tokens = [str(t) for t in (cfg.get("api_tokens") or []) if t]
        nets = cfg.get("trusted_networks", DEFAULT_TRUSTED_NETWORKS) or []
        self.trusted_networks = [ipaddress.ip_network(n, strict=False) for n in nets]
        self.secret = hashlib.sha256(("budi-session:" + self.password).encode()).digest()
        self.login_page = os.path.join(base_dir, "web", "login.html")
        self._failures = {}
        # Sesi yang dibuat sebelum waktu ini ditolak ("Keluarkan semua perangkat")
        self.state_path = os.path.join(base_dir, "data", "web_auth_state.json")
        self.revoked_before = 0
        try:
            with open(self.state_path, encoding="utf-8") as f:
                self.revoked_before = int(json.load(f).get("revoked_before", 0))
        except (OSError, ValueError, TypeError, AttributeError):
            pass

        if self.enabled and not self.password:
            print("[WebAuth Warning] web_auth.enabled = true tapi password kosong. Login dinonaktifkan!")
            self.enabled = False
        if self.enabled:
            print(f"[WebAuth] 🔐 Login aktif. Jaringan tanpa login: {', '.join(str(n) for n in self.trusted_networks) or '-'}")

    # ---------- Session token ----------
    # Format: "<kedaluwarsa>.<dibuat>.<hmac>". Format lama "<kedaluwarsa>.<hmac>" hanya berlaku
    # selama belum pernah ada "Keluarkan semua perangkat".
    def _make_token(self) -> str:
        now = int(time.time())
        payload = f"{now + self.session_days * 86400}.{now}"
        sig = hmac.new(self.secret, payload.encode(), hashlib.sha256).hexdigest()
        return f"{payload}.{sig}"

    def _valid_token(self, token: str) -> bool:
        try:
            payload, sig = token.rsplit(".", 1)
            parts = payload.split(".")
            if len(parts) == 2:
                expiry, issued = int(parts[0]), int(parts[1])
            elif len(parts) == 1:
                expiry, issued = int(parts[0]), 0
            else:
                return False
            good = hmac.new(self.secret, payload.encode(), hashlib.sha256).hexdigest()
            return (hmac.compare_digest(sig, good) and expiry > time.time()
                    and (issued >= self.revoked_before or not self.revoked_before))
        except Exception:
            return False

    def _set_session_cookie(self, request, resp):
        secure = request.secure or request.headers.get("X-Forwarded-Proto") == "https" or "Cf-Connecting-Ip" in request.headers
        resp.set_cookie(COOKIE_NAME, self._make_token(), max_age=self.session_days * 86400,
                        httponly=True, samesite="Lax", secure=secure, path="/")

    # ---------- Checks ----------
    def _is_trusted_peer(self, request) -> bool:
        try:
            ip = ipaddress.ip_address(request.remote or "")
        except ValueError:
            return False
        if ip.is_loopback:
            # Cloudflare Tunnel (cloudflared) terhubung dari localhost -> jangan dipercaya
            return False
        return any(ip in net for net in self.trusted_networks)

    def _has_api_token(self, request) -> bool:
        if not self.api_tokens:
            return False
        tok = request.headers.get("X-Api-Key", "")
        auth = request.headers.get("Authorization", "")
        if auth.lower().startswith("bearer "):
            tok = auth[7:].strip()
        return any(hmac.compare_digest(tok, t) for t in self.api_tokens)

    def is_authenticated(self, request) -> bool:
        if not self.enabled:
            return True
        if self._is_trusted_peer(request) or self._has_api_token(request):
            return True
        return self._valid_token(request.cookies.get(COOKIE_NAME, ""))

    @staticmethod
    def _same_origin(request) -> bool:
        """Tolak permintaan lintas-situs: Origin (jika ada) harus sama dengan Host.
        Klien non-browser (tanpa Origin, mis. APK/ESP32/curl) tetap lolos."""
        from urllib.parse import urlsplit
        origin = request.headers.get("Origin")
        if not origin:
            return request.headers.get("Sec-Fetch-Site", "same-origin") in ("same-origin", "none", "same-site")
        if origin == "null":
            return False
        return urlsplit(origin).netloc.lower() == request.headers.get("Host", "").lower()

    # ---------- Middleware ----------
    @web.middleware
    async def middleware(self, request, handler):
        resp = await self._middleware(request, handler)
        try:
            resp.headers["X-Liliya-Hub"] = "1"
        except Exception:
            pass
        return resp

    async def _middleware(self, request, handler):
        path = request.path
        if self.enabled and request.method in ("POST", "PUT", "PATCH", "DELETE") \
                and not path.startswith(PUBLIC_PATHS) and not self._same_origin(request):
            return web.json_response({"error": "Forbidden (origin)"}, status=403)
        if self.enabled and (path in ("/ws", "/cctv/live/api/ws") or path.endswith("/talk/live")) \
                and not self._same_origin(request):
            return web.json_response({"error": "Forbidden (origin)"}, status=403)
        if not self.enabled or path.startswith(PUBLIC_PATHS) or self.is_authenticated(request):
            return await handler(request)
        if path.startswith("/api/") or path == "/ws" or path.startswith("/cctv/"):
            return web.json_response({"error": "Unauthorized"}, status=401)
        return _redirect("/login?next=" + quote(request.path_qs, safe=""))

    # ---------- Login handlers ----------
    def _client_key(self, request) -> str:
        return request.headers.get("Cf-Connecting-Ip") or request.remote or "?"

    def _locked(self, key: str) -> bool:
        now = time.time()
        fails = [t for t in self._failures.get(key, []) if now - t < 600]
        self._failures[key] = fails
        total = sum(len([t for t in v if now - t < 600]) for v in self._failures.values())
        return len(fails) >= 5 or total >= 30

    async def handle_login_page(self, request):
        if self.is_authenticated(request):
            return _redirect(self._safe_next(request.query.get("next")))
        return web.FileResponse(self.login_page, headers={"Cache-Control": "no-store"})

    async def handle_login_submit(self, request):
        key = self._client_key(request)
        data = await request.post()
        nxt = self._safe_next(data.get("next"))
        if self._locked(key):
            return _redirect("/login?error=locked&next=" + quote(nxt, safe=""))

        if hmac.compare_digest(str(data.get("password", "")).encode(), self.password.encode()):
            self._failures.pop(key, None)
            resp = _redirect(nxt)
            self._set_session_cookie(request, resp)
            print(f"[WebAuth] ✅ Login berhasil dari {key}")
            return resp

        self._failures.setdefault(key, []).append(time.time())
        print(f"[WebAuth] ⚠️ Password salah dari {key}")
        await asyncio.sleep(1.0)
        return _redirect("/login?error=1&next=" + quote(nxt, safe=""))

    async def handle_logout(self, request):
        resp = _redirect("/login")
        resp.del_cookie(COOKIE_NAME, path="/")
        return resp

    async def handle_status(self, request):
        """Untuk menu akun: di jaringan rumah tidak ada login, jadi tombol Keluar disembunyikan."""
        return web.json_response({
            "login": self.enabled,
            "trusted": self.enabled and self._is_trusted_peer(request),
            "session_days": self.session_days,
            "revoked_before": self.revoked_before or None,
        })

    async def handle_revoke_all(self, request):
        """Batalkan semua sesi login (mis. HP hilang). Perangkat yang meminta tetap masuk."""
        if not self.enabled:
            return web.json_response({"error": "Login tidak aktif."}, status=400)
        self.revoked_before = int(time.time())
        tmp = self.state_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"revoked_before": self.revoked_before}, f)
        os.replace(tmp, self.state_path)
        print(f"[WebAuth] 🚪 Semua sesi dikeluarkan oleh {self._client_key(request)}")
        resp = web.json_response({"ok": True})
        if not self._is_trusted_peer(request):
            self._set_session_cookie(request, resp)
        return resp

    @staticmethod
    def _safe_next(nxt) -> str:
        nxt = str(nxt or "/")
        if (not nxt.startswith("/") or nxt.startswith("//") or nxt.startswith("/login")
                or "\\" in nxt or any(ord(c) < 32 for c in nxt)):
            return "/"
        return nxt
