"""Tab Server: cek kesehatan server Liliya, layanan systemd, dan situs web yang di-host di server ini.

Hanya membaca (tidak ada tombol restart). Daftar layanan & situs bisa diubah di config.yaml:

server_status:
  services:            # unit systemd -> nama yang tampil
    - {unit: stb-assistant, name: Liliya}
  sites:               # url publik (lewat Cloudflare) + port lokal (nginx/aiohttp) untuk diagnosis
    - {name: OmTep, url: https://laravelia.my.id, local: http://127.0.0.1:8090}

`hosts` = nama domain di log nginx untuk menghitung kunjungan & SEO (core/site_report.py); situs tanpa hosts
(Liliya sendiri) tidak dihitung.

Situs dianggap hidup bila menjawab dengan kode < 500 (302 ke halaman login juga hidup).
Bila situs publik mati tapi port lokal hidup, berarti masalahnya di tunnel/Cloudflare, bukan di situsnya.
"""
import asyncio
import glob
import os
import shutil
import time

import aiohttp
from aiohttp import web

from core.site_report import SiteReport

DEFAULT_SERVICES = [
    {"unit": "stb-assistant", "name": "Liliya", "desc": "Asisten, dashboard & APK"},
    {"unit": "go2rtc", "name": "Siaran CCTV", "desc": "Live view kamera"},
    {"unit": "cctv-record@cam1", "name": "Rekam CCTV (HD)", "desc": "Rekaman kamera 1"},
    {"unit": "cctv-record@cam1_sd", "name": "Rekam CCTV (SD)", "desc": "Rekaman kecil untuk deteksi"},
    {"unit": "cloudflared", "name": "Tunnel Cloudflare", "desc": "Akses dari internet"},
    {"unit": "nginx", "name": "Nginx", "desc": "Server situs web"},
    {"unit": "AdGuardHome", "name": "AdGuard Home", "desc": "DNS & pemblokir iklan"},
    {"unit": "tailscaled", "name": "Tailscale", "desc": "Jaringan pribadi (akses jarak jauh)"},
]

DEFAULT_SITES = [
    {"name": "Liliya", "url": "https://smarthome.laravelia.my.id", "local": "http://127.0.0.1:8080/login"},
    {"name": "OmTep", "url": "https://laravelia.my.id", "local": "http://127.0.0.1:8090",
     "hosts": ["laravelia.my.id", "www.laravelia.my.id"]},
    {"name": "Portofolio", "url": "https://fazri.online", "local": "http://127.0.0.1:8091",
     "hosts": ["fazri.online", "www.fazri.online"]},
    {"name": "Saprizal", "url": "https://saprizal.laravelia.my.id", "local": "http://127.0.0.1:8092",
     "hosts": ["saprizal.laravelia.my.id"]},
]

SITE_TIMEOUT = 8
CACHE_SECONDS = 10   # banyak HP membuka tab bersamaan -> cukup satu kali cek


def _read(path, default=None):
    try:
        with open(path) as f:
            return f.read().strip()
    except OSError:
        return default


def cpu_temp():
    """Suhu CPU dalam °C: thermal_zone (STB ARM) atau hwmon k10temp/coretemp (laptop x86)."""
    t = _read("/sys/class/thermal/thermal_zone0/temp")
    if t is None:
        for h in sorted(glob.glob("/sys/class/hwmon/hwmon*")):
            if _read(os.path.join(h, "name")) in ("k10temp", "coretemp", "cpu_thermal", "soc_thermal"):
                t = _read(os.path.join(h, "temp1_input"))
                if t is not None:
                    break
    try:
        return round(int(t) / 1000, 1)
    except (TypeError, ValueError):
        return None


def _battery():
    for ps in sorted(glob.glob("/sys/class/power_supply/*")):
        if _read(os.path.join(ps, "type")) != "Battery":
            continue
        cap = _read(os.path.join(ps, "capacity"))
        if cap is None:
            continue
        ac = None
        for a in glob.glob("/sys/class/power_supply/*"):
            if _read(os.path.join(a, "type")) == "Mains":
                ac = _read(os.path.join(a, "online")) == "1"
        return {"percent": int(cap), "status": _read(os.path.join(ps, "status"), ""), "ac": ac}
    return None


def _system():
    info = {"hostname": os.uname().nodename, "cpu_temp": cpu_temp(), "cores": os.cpu_count() or 1}
    try:
        info["uptime"] = int(float(_read("/proc/uptime").split()[0]))
    except (AttributeError, ValueError):
        info["uptime"] = None
    try:
        info["load"] = [float(x) for x in _read("/proc/loadavg").split()[:3]]
    except (AttributeError, ValueError):
        info["load"] = None
    mem = {}
    for line in (_read("/proc/meminfo", "") or "").splitlines():
        k, _, v = line.partition(":")
        if v.strip().endswith("kB"):
            mem[k] = int(v.split()[0]) * 1024
    if "MemTotal" in mem:
        avail = mem.get("MemAvailable", mem.get("MemFree", 0))
        info["mem"] = {"total": mem["MemTotal"], "used": mem["MemTotal"] - avail}
    try:
        du = shutil.disk_usage("/")
        info["disk"] = {"total": du.total, "used": du.used}
    except OSError:
        info["disk"] = None
    info["battery"] = _battery()
    return info


async def _systemctl_show(units):
    props = "Id,Description,ActiveState,SubState,ActiveEnterTimestampMonotonic,MemoryCurrent,NRestarts,LoadState"
    proc = await asyncio.create_subprocess_exec(
        "systemctl", "show", "--no-pager", "-p", props, *[u if "." in u else u + ".service" for u in units],
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
    out, _ = await asyncio.wait_for(proc.communicate(), 10)
    blocks, cur = [], {}
    for line in out.decode(errors="replace").splitlines():
        if not line.strip():
            if cur:
                blocks.append(cur)
            cur = {}
            continue
        k, _, v = line.partition("=")
        cur[k] = v
    if cur:
        blocks.append(cur)
    return {b.get("Id", "").removesuffix(".service"): b for b in blocks}


async def _failed_units():
    proc = await asyncio.create_subprocess_exec(
        "systemctl", "--failed", "--no-legend", "--plain", "--no-pager",
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
    out, _ = await asyncio.wait_for(proc.communicate(), 10)
    return [line.split()[0] for line in out.decode(errors="replace").splitlines() if line.strip()]


def _mono_now():
    return time.clock_gettime(time.CLOCK_MONOTONIC)


async def _probe(session, url):
    if not url:
        return None
    t0 = time.monotonic()
    try:
        async with session.get(url, allow_redirects=False, ssl=True,
                               timeout=aiohttp.ClientTimeout(total=SITE_TIMEOUT)) as r:
            ms = int((time.monotonic() - t0) * 1000)
            return {"ok": r.status < 500, "code": r.status, "ms": ms}
    except asyncio.TimeoutError:
        return {"ok": False, "code": None, "ms": None, "error": "Tidak menjawab dalam %d detik" % SITE_TIMEOUT}
    except aiohttp.ClientError as e:
        return {"ok": False, "code": None, "ms": None, "error": str(e)[:160] or e.__class__.__name__}


class ServerStatusManager:
    def __init__(self, config):
        cfg = (config or {}).get("server_status") or {}
        self.services = cfg.get("services") or DEFAULT_SERVICES
        self.sites = cfg.get("sites") or DEFAULT_SITES
        self._cache = None
        self._cached_at = 0
        self._lock = asyncio.Lock()
        self.report = SiteReport(self.sites)

    def register_routes(self, app: web.Application):
        app.router.add_get("/api/server/status", self.handle_status)
        app.router.add_get("/api/server/sites", self.handle_sites)

    async def _services(self):
        try:
            shown = await _systemctl_show([s["unit"] for s in self.services])
            failed = await _failed_units()
        except (OSError, asyncio.TimeoutError) as e:
            return [{"unit": s["unit"], "name": s.get("name") or s["unit"], "state": "unknown",
                     "error": str(e)} for s in self.services], []
        now = _mono_now()
        rows = []
        for s in self.services:
            b = shown.get(s["unit"], {})
            active, sub = b.get("ActiveState", "unknown"), b.get("SubState", "")
            if b.get("LoadState") == "not-found":
                active = "not-found"
            since = None
            try:
                mono = int(b.get("ActiveEnterTimestampMonotonic", "0")) / 1e6
                if mono and active == "active":
                    since = int(now - mono)
            except ValueError:
                pass
            try:
                mem = int(b.get("MemoryCurrent", ""))
                mem = mem if mem < (1 << 60) else None   # [not set] = 2^64-1
            except ValueError:
                mem = None
            try:
                restarts = int(b.get("NRestarts", "0"))
            except ValueError:
                restarts = 0
            rows.append({"unit": s["unit"], "name": s.get("name") or s["unit"], "desc": s.get("desc", ""),
                         "state": active, "sub": sub, "since": since, "mem": mem, "restarts": restarts})
        known = {s["unit"] + ".service" for s in self.services}
        return rows, [u for u in failed if u not in known]

    async def _sites(self):
        async with aiohttp.ClientSession(headers={"User-Agent": "LiliyaStatus/1.0"}) as session:
            async def one(s):
                pub, loc = await asyncio.gather(_probe(session, s.get("url")), _probe(session, s.get("local")))
                return {"name": s.get("name") or s.get("url"), "url": s.get("url"), "public": pub, "local": loc}
            return await asyncio.gather(*[one(s) for s in self.sites])

    async def status(self, force=False):
        async with self._lock:
            if self._cache and not force and time.time() - self._cached_at < CACHE_SECONDS:
                return self._cache
            system = await asyncio.to_thread(_system)
            (services, other_failed), sites = await asyncio.gather(self._services(), self._sites())
            self._cache = {"system": system, "services": services, "other_failed": other_failed,
                           "sites": sites, "checked_at": int(time.time())}
            self._cached_at = time.time()
            return self._cache

    async def handle_status(self, request):
        force = request.query.get("refresh") == "1"
        return web.json_response(await self.status(force))

    async def handle_sites(self, request):
        """Kunjungan 7 hari (log nginx) + skor SEO tiap situs. SEO di-cache 6 jam, ?refresh=1 memeriksa ulang."""
        return web.json_response(await self.report.report(request.query.get("refresh") == "1"))
