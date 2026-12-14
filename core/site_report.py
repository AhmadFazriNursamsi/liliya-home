"""Tab Server: kunjungan per situs (dari log nginx) dan pemeriksaan SEO dasar tiap situs.

Kunjungan dibaca dari /var/log/nginx/situs.log (+ hasil rotasi .1 dan .N.gz) yang ditulis nginx dengan format
`liliya_situs` (deploy/nginx/liliya-situs-log.conf): waktu, host, IP asli pengunjung (CF-Connecting-IP),
status, metode, path, ukuran, referer, user agent, dipisah tab. User fazri anggota grup adm, jadi bisa membaca log.

Yang dihitung sebagai kunjungan: GET halaman (bukan file aset) berstatus 200/304 dari browser sungguhan.
Bot (Googlebot dkk., pemindai, curl) dihitung terpisah; jumlah kunjungan Googlebot ikut ditampilkan karena penting untuk SEO.
"""
import asyncio
import glob
import gzip
import html.parser
import os
import re
import time
from collections import Counter, defaultdict
from datetime import datetime, timedelta
from urllib.parse import urljoin, urlsplit

import aiohttp

LOG_PATH = "/var/log/nginx/situs.log"
DAYS = 7
SEO_CACHE_SECONDS = 6 * 3600
VISIT_CACHE_SECONDS = 60

BOT_RE = re.compile(r"bot|crawl|spider|slurp|curl|wget|python|go-http|java/|okhttp|httpclient|scan|headless|"
                    r"preview|facebookexternalhit|whatsapp|telegram|discord|liliyastatus|monitor|uptime|"
                    r"lighthouse|axios|node-fetch|libwww|zgrab|masscan|nmap|kaupr", re.I)
SEARCH_BOT_RE = re.compile(r"googlebot|bingbot|yandex|duckduckbot|baiduspider|applebot", re.I)
BROWSER_RE = re.compile(r"Mozilla/5\.0 .*(Chrome/|Firefox/|Version/[\d.]+ .*Safari/|CriOS/|FxiOS/)")
ASSET_RE = re.compile(r"\.(js|css|png|jpe?g|gif|webp|avif|svg|ico|woff2?|ttf|map|json|xml|txt|mp4|webm|mp3|pdf)$", re.I)
SEARCH_REF = {"google": "Google", "bing": "Bing", "yahoo": "Yahoo", "duckduckgo": "DuckDuckGo",
              "facebook": "Facebook", "instagram": "Instagram", "tiktok": "TikTok", "t.co": "X/Twitter",
              "linkedin": "LinkedIn", "whatsapp": "WhatsApp", "youtube": "YouTube"}


# ---------------------------------------------------------------- kunjungan

def _log_files():
    files = [LOG_PATH, LOG_PATH + ".1"] + sorted(glob.glob(LOG_PATH + ".*.gz"),
                                                 key=lambda p: int(re.search(r"\.(\d+)\.gz$", p).group(1)))
    return [f for f in files if os.path.exists(f)][: DAYS + 2]


def _open(path):
    return gzip.open(path, "rt", errors="replace") if path.endswith(".gz") else open(path, errors="replace")


def _ref_source(ref, own_hosts):
    if not ref or ref == "-":
        return "Langsung"
    host = (urlsplit(ref).hostname or "").lower()
    if host in own_hosts:
        return None   # pindah halaman di situs sendiri
    for key, name in SEARCH_REF.items():
        if key in host:
            return name
    return host.removeprefix("www.") or "Lainnya"


def read_visits(sites):
    """sites: [{name, hosts: [...]}] -> {name: ringkasan 7 hari}, plus tanggal log tertua."""
    host_to_site = {}
    for s in sites:
        for h in s.get("hosts") or []:
            host_to_site[h.lower()] = s["name"]
    own_hosts = set(host_to_site)
    today = datetime.now().date()
    days = [(today - timedelta(days=i)).isoformat() for i in range(DAYS - 1, -1, -1)]
    since = days[0]
    acc = defaultdict(lambda: {"views": 0, "visitors": set(), "daily": defaultdict(set), "pages": Counter(),
                               "sources": Counter(), "bots": 0, "search_bots": Counter()})
    oldest = None
    for path in _log_files():
        try:
            with _open(path) as f:
                for line in f:
                    parts = line.rstrip("\n").split("\t")
                    if len(parts) < 9:
                        continue
                    ts, host, ip, status, method, uri, _size, ref, ua = parts[:9]
                    day = ts[:10]
                    if oldest is None or day < oldest:
                        oldest = day
                    if day < since:
                        continue
                    site = host_to_site.get(host.lower().split(":")[0])
                    if not site:
                        continue
                    a = acc[site]
                    m = SEARCH_BOT_RE.search(ua)
                    if m:
                        a["search_bots"][m.group(0).lower()] += 1
                    if BOT_RE.search(ua) or not BROWSER_RE.search(ua):
                        a["bots"] += 1
                        continue
                    pth = uri.split("?")[0]
                    if method != "GET" or status not in ("200", "304") or ASSET_RE.search(pth):
                        continue
                    a["views"] += 1
                    a["visitors"].add(ip)
                    a["daily"][day].add(ip)
                    a["pages"][pth] += 1
                    src = _ref_source(ref, own_hosts)
                    if src:
                        a["sources"][src] += 1
        except OSError:
            continue
    out = {}
    for s in sites:
        a = acc.get(s["name"])
        if not a:
            out[s["name"]] = {"views": 0, "visitors": 0, "daily": [0] * DAYS, "pages": [], "sources": [],
                              "bots": 0, "googlebot": 0}
            continue
        out[s["name"]] = {
            "views": a["views"], "visitors": len(a["visitors"]),
            "daily": [len(a["daily"].get(d, ())) for d in days],
            "pages": a["pages"].most_common(3), "sources": a["sources"].most_common(3),
            "bots": a["bots"], "googlebot": a["search_bots"].get("googlebot", 0),
        }
    return {"sites": out, "days": days, "log_since": oldest, "log_ready": os.path.exists(LOG_PATH)}


# ---------------------------------------------------------------- SEO

class _PageParser(html.parser.HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.lang = None
        self.title = ""
        self._in_title = False
        self.meta = {}
        self.links = defaultdict(list)
        self.h1 = 0
        self.imgs = 0
        self.imgs_no_alt = 0
        self.jsonld = 0

    def handle_starttag(self, tag, attrs):
        a = {k.lower(): (v or "") for k, v in attrs}
        if tag == "html":
            self.lang = a.get("lang") or None
        elif tag == "title":
            self._in_title = True
        elif tag == "meta":
            key = (a.get("name") or a.get("property") or "").lower()
            if key and key not in self.meta:
                self.meta[key] = a.get("content", "")
        elif tag == "link":
            for rel in a.get("rel", "").lower().split():
                self.links[rel].append(a.get("href", ""))
        elif tag == "h1":
            self.h1 += 1
        elif tag == "img":
            self.imgs += 1
            if not a.get("alt", "").strip() and a.get("role") != "presentation" and "alt" not in a:
                self.imgs_no_alt += 1
        elif tag == "script" and a.get("type", "").lower() == "application/ld+json":
            self.jsonld += 1

    def handle_endtag(self, tag):
        if tag == "title":
            self._in_title = False

    def handle_data(self, data):
        if self._in_title:
            self.title += data


def _robots_blocks_all(txt):
    """True bila grup `User-agent: *` berisi `Disallow: /` (seluruh situs ditutup untuk mesin pencari)."""
    agents, in_rules, star = [], False, False
    for raw in txt.splitlines():
        line = raw.split("#", 1)[0].strip()
        if not line or ":" not in line:
            continue
        k, v = (x.strip() for x in line.split(":", 1))
        k = k.lower()
        if k == "user-agent":
            if in_rules:
                agents, in_rules = [], False
            agents.append(v)
            star = "*" in agents
        elif k in ("allow", "disallow"):
            in_rules = True
            if star and k == "disallow" and v == "/":
                return True
    return False


def _check(key, label, ok, detail, weight=1, level=None):
    return {"key": key, "label": label, "status": level or ("ok" if ok else "bad"), "detail": detail, "weight": weight}


async def _get(session, url, **kw):
    t0 = time.monotonic()
    async with session.get(url, timeout=aiohttp.ClientTimeout(total=15), **kw) as r:
        body = await r.read()
        return r, body, int((time.monotonic() - t0) * 1000)


async def seo_check(session, url):
    checks = []
    try:
        r, body, ms = await _get(session, url)
    except (aiohttp.ClientError, asyncio.TimeoutError) as e:
        return {"score": 0, "error": f"Situs tidak bisa dibuka: {e.__class__.__name__}", "checks": []}
    final = str(r.url)
    text = body.decode(r.charset or "utf-8", errors="replace")
    p = _PageParser()
    try:
        p.feed(text)
    except Exception:   # HTML rusak: tetap nilai yang sudah terbaca
        pass

    title = re.sub(r"\s+", " ", p.title).strip()
    n = len(title)
    checks.append(_check("title", "Judul halaman", 10 <= n <= 65,
                         f'"{title[:70]}" ({n} huruf)' if title else "Tidak ada <title>", 3,
                         None if not title or 10 <= n <= 65 else "warn"))
    desc = (p.meta.get("description") or "").strip()
    n = len(desc)
    checks.append(_check("description", "Deskripsi (meta description)", 50 <= n <= 165,
                         f"{n} huruf" + ("" if 50 <= n <= 165 else " (ideal 50–160)") if desc else "Tidak ada", 3,
                         None if not desc or 50 <= n <= 165 else "warn"))
    checks.append(_check("h1", "Judul utama (H1)", p.h1 == 1,
                         "1 buah" if p.h1 == 1 else ("Tidak ada" if p.h1 == 0 else f"{p.h1} buah (sebaiknya 1)"), 2,
                         "warn" if p.h1 > 1 else None))
    robots_meta = (p.meta.get("robots") or "") + " " + r.headers.get("X-Robots-Tag", "")
    noindex = "noindex" in robots_meta.lower()
    checks.append(_check("index", "Boleh masuk Google", not noindex,
                         "Halaman diberi noindex: tidak akan muncul di Google" if noindex else "Tidak diblokir", 4))
    checks.append(_check("lang", "Bahasa halaman", bool(p.lang), f'lang="{p.lang}"' if p.lang else "Atribut lang belum diisi"))
    checks.append(_check("viewport", "Ramah HP (viewport)", "viewport" in p.meta,
                         "Ada" if "viewport" in p.meta else "Tidak ada meta viewport", 2))
    canon = (p.links.get("canonical") or [""])[0]
    checks.append(_check("canonical", "Alamat utama (canonical)", bool(canon), canon or "Tidak ada", 1,
                         None if canon else "warn"))
    og = [k for k in ("og:title", "og:description", "og:image") if p.meta.get(k)]
    checks.append(_check("og", "Pratinjau saat dibagikan (Open Graph)", len(og) == 3,
                         "Lengkap" if len(og) == 3 else f"Ada {len(og)} dari 3 (judul, deskripsi, gambar)", 1,
                         "warn" if 0 < len(og) < 3 else None))
    if p.imgs:
        checks.append(_check("alt", "Teks gambar (alt)", p.imgs_no_alt == 0,
                             f"Semua {p.imgs} gambar punya alt" if not p.imgs_no_alt
                             else f"{p.imgs_no_alt} dari {p.imgs} gambar tanpa alt", 1, None if not p.imgs_no_alt else "warn"))
    checks.append(_check("jsonld", "Data terstruktur (schema.org)", p.jsonld > 0,
                         f"{p.jsonld} blok JSON-LD" if p.jsonld else "Tidak ada (opsional, membantu tampilan di Google)",
                         1, None if p.jsonld else "warn"))
    kb = len(body) / 1024
    checks.append(_check("speed", "Kecepatan buka", ms < 1000, f"{ms} ms · HTML {kb:.0f} KB", 2,
                         None if ms < 1000 else ("warn" if ms < 2500 else "bad")))

    base = f"{urlsplit(final).scheme}://{urlsplit(final).netloc}"
    sitemap_urls = []
    try:
        rr, rb, _ = await _get(session, base + "/robots.txt")
        robots_ok = rr.status == 200 and b"<html" not in rb[:500].lower()
        blocked_all = False
        if robots_ok:
            sitemap_urls = re.findall(r"(?im)^\s*sitemap:\s*(\S+)", rb.decode(errors="replace"))
            blocked_all = _robots_blocks_all(rb.decode(errors="replace"))
        checks.append(_check("robots", "robots.txt", robots_ok and not (robots_ok and blocked_all),
                             ("Memblokir semua mesin pencari (Disallow: /)" if robots_ok and blocked_all
                              else "Ada" if robots_ok else "Tidak ada"), 2,
                             "bad" if robots_ok and blocked_all else (None if robots_ok else "warn")))
    except (aiohttp.ClientError, asyncio.TimeoutError):
        checks.append(_check("robots", "robots.txt", False, "Gagal dibuka", 2, "warn"))
    try:
        sm = urljoin(base + "/", sitemap_urls[0]) if sitemap_urls else base + "/sitemap.xml"
        sr, sb, _ = await _get(session, sm)
        sm_ok = sr.status == 200 and (b"<urlset" in sb[:2000] or b"<sitemapindex" in sb[:2000])
        count = sb.count(b"<loc>")
        checks.append(_check("sitemap", "Sitemap", sm_ok, f"{count} alamat" if sm_ok else "Tidak ada sitemap.xml", 2,
                             None if sm_ok else "warn"))
    except (aiohttp.ClientError, asyncio.TimeoutError):
        checks.append(_check("sitemap", "Sitemap", False, "Gagal dibuka", 2, "warn"))
    if url.startswith("https://"):
        try:
            hr, _, _ = await _get(session, "http://" + url[len("https://"):], allow_redirects=False)
            loc = hr.headers.get("Location", "")
            ok = hr.status in (301, 302, 307, 308) and loc.startswith("https://")
            checks.append(_check("https", "HTTPS", ok, "http:// dialihkan ke https://" if ok
                                 else "http:// tidak dialihkan ke https://", 2, None if ok else "warn"))
        except (aiohttp.ClientError, asyncio.TimeoutError):
            pass

    got = sum(c["weight"] * (1 if c["status"] == "ok" else 0.5 if c["status"] == "warn" else 0) for c in checks)
    total = sum(c["weight"] for c in checks)
    return {"score": round(got / total * 100) if total else 0, "checks": checks, "url": final}


# ---------------------------------------------------------------- gabungan

class SiteReport:
    def __init__(self, sites):
        self.sites = [s for s in sites if s.get("hosts")]   # Liliya sendiri bukan situs publik nginx
        self._seo = {}
        self._seo_at = 0
        self._visits = None
        self._visits_at = 0
        self._lock = asyncio.Lock()

    async def report(self, force=False):
        async with self._lock:
            now = time.time()
            if force or not self._seo or now - self._seo_at > SEO_CACHE_SECONDS:
                async with aiohttp.ClientSession(headers={"User-Agent": "LiliyaSEO/1.0"}) as session:
                    res = await asyncio.gather(*[seo_check(session, s["url"]) for s in self.sites])
                self._seo = {s["name"]: r for s, r in zip(self.sites, res)}
                self._seo_at = now
            if force or self._visits is None or now - self._visits_at > VISIT_CACHE_SECONDS:
                self._visits = await asyncio.to_thread(read_visits, self.sites)
                self._visits_at = now
            v = self._visits
            rows = [{"name": s["name"], "url": s["url"], "seo": self._seo.get(s["name"]),
                     "visits": v["sites"].get(s["name"])} for s in self.sites]
            rows.sort(key=lambda r: (-(r["visits"] or {}).get("visitors", 0), -(r["visits"] or {}).get("views", 0)))
            return {"sites": rows, "days": v["days"], "log_since": v["log_since"], "log_ready": v["log_ready"],
                    "seo_checked_at": int(self._seo_at)}
