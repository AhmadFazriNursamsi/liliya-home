"""Volume speaker yang bisa digeser: suara Budi dan musik/radio, terpisah (tab Radio & perintah suara).

Persen diubah menjadi penguatan dB sebelum limiter, jadi 100% tetap tidak pecah. 80% = setelan
normal tiap jalur; di atasnya menguat sampai batas `maks`. Adzan tidak ikut diatur di sini.
"""
import asyncio
import json
import os
import threading

from aiohttp import web

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
NORMAL = 80
DEFAULTS = {"voice": NORMAL, "music": NORMAL}
DB_PER_STEP = 0.4      # di bawah normal: 1% = 0,4 dB
WIRED = {"voice": (0.0, 12.0), "music": (-9.0, 6.0)}   # speaker kabel: (dB normal, dB maks)
BT_MAX_DB = 15.0


class VolumeStore:
    def __init__(self, path: str | None = None):
        self.path = path or os.path.join(BASE_DIR, "data", "volume.json")
        self._lock = threading.Lock()
        self._levels = dict(DEFAULTS)
        try:
            with open(self.path) as f:
                saved = json.load(f)
            for k in DEFAULTS:
                if k in saved:
                    self._levels[k] = self._clamp(saved[k])
        except FileNotFoundError:
            pass
        except Exception as e:
            print(f"[Volume Warning] {self.path} tidak terbaca, pakai setelan awal: {e}")

    @staticmethod
    def _clamp(value) -> int:
        return max(0, min(100, int(round(float(value)))))

    def all(self) -> dict:
        with self._lock:
            return dict(self._levels)

    def set(self, **levels) -> dict:
        """Ubah satu/lebih volume dan simpan. ValueError/TypeError bila nilainya bukan angka."""
        clean = {k: self._clamp(v) for k, v in levels.items() if k in DEFAULTS}
        with self._lock:
            self._levels.update(clean)
            tmp = self.path + ".tmp"
            with open(tmp, "w") as f:
                json.dump(self._levels, f)
            os.replace(tmp, self.path)
            return dict(self._levels)

    def gain_db(self, kind: str, bt_gain_db: float | None = None) -> float | None:
        """Penguatan dB; None = bisu. bt_gain_db diisi bila keluar di speaker Bluetooth."""
        level = self.all()[kind]
        if level <= 0:
            return None
        normal, top = WIRED[kind] if bt_gain_db is None else (bt_gain_db, max(BT_MAX_DB, bt_gain_db))
        if level >= NORMAL:
            return normal + (top - normal) * (level - NORMAL) / (100 - NORMAL)
        return normal - (NORMAL - level) * DB_PER_STEP

    def audio_filter(self, kind: str, bt_gain_db: float | None = None) -> str:
        """Filter ffmpeg/lavfi: penguat + limiter (cegah suara pecah)."""
        gain = self.gain_db(kind, bt_gain_db)
        if gain is None:
            return "volume=0"
        return f"volume={gain:.1f}dB,alimiter=limit=0.9:level=disabled"


VOLUME = VolumeStore()


class VolumeManager:
    """GET/POST /api/volume untuk slider di tab Radio."""

    def __init__(self, get_bridge):
        self._get_bridge = get_bridge

    def register_routes(self, app: web.Application):
        app.router.add_get("/api/volume", self.handle_get)
        app.router.add_post("/api/volume", self.handle_set)

    async def handle_get(self, request):
        return web.json_response(VOLUME.all())

    async def handle_set(self, request):
        try:
            body = await request.json()
            levels = {k: float(body[k]) for k in DEFAULTS if k in body}
            if not levels or any(not 0 <= v <= 100 for v in levels.values()):
                raise ValueError
        except Exception:
            return web.json_response({"error": "Volume harus angka 0 sampai 100."}, status=400)
        bridge = self._get_bridge()
        loop = asyncio.get_running_loop()
        if bridge:
            result = await loop.run_in_executor(None, lambda: bridge.apply_volume(**levels))
        else:
            result = VOLUME.set(**levels)
        return web.json_response(result)
