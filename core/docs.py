"""Penampil dokumen Office tanpa iklan.

Dokumen (Word, Excel, PowerPoint, OpenDocument, RTF, CSV, PDF) dikirim dari APK Liliya
("Buka dengan" / "Bagikan" dari WhatsApp) atau dari tab Dokumen di dashboard, diubah ke PDF oleh
LibreOffice tanpa GUI di STB, lalu ditampilkan dengan pdf.js (web/docs.html).
Markdown, teks, dan kode tidak dikonversi: isinya dikirim apa adanya (/api/docs/{id}/text) dan
ditampilkan langsung di penampil, supaya emoji dan huruf apa pun tampil seperti di HP.
Arsip ZIP/RAR/7z (lewat lsar/unar dari paket "unar") ditampilkan sebagai daftar isi; file di dalamnya
dikeluarkan satu per satu ke stdout (tidak pernah dibongkar ke disk) lalu dibuka sebagai dokumen baru.

Penyimpanan: data/docs/<id>/{meta.json, source.<ext>, view.pdf}. File yang isinya sama (sha256)
tidak dikonversi ulang. Dokumen yang tidak dibuka selama `retention_days` dihapus otomatis.
"""

import asyncio
import hashlib
import hmac
import json
import mimetypes
import subprocess
import os
import re
import secrets
import shutil
import signal
import subprocess
import time
import unicodedata
from urllib.parse import quote, unquote

from aiohttp import web

from core import docs_extra as extra

# pdf.js dimuat sebagai ES module: browser menolak .mjs yang dikirim sebagai application/octet-stream
mimetypes.add_type("text/javascript", ".mjs")

WRITER = {"doc", "docx", "docm", "dot", "dotx", "dotm", "odt", "ott", "fodt", "rtf", "wpd", "wps", "pages"}
CALC = {"xls", "xlsx", "xlsm", "xlsb", "xlt", "xltx", "ods", "ots", "fods", "csv", "tsv", "numbers"}
IMPRESS = {"ppt", "pptx", "pptm", "pps", "ppsx", "pot", "potx", "odp", "otp", "fodp", "key"}
MARKDOWN = {"md", "markdown", "mdown", "mkd"}
TEXT = {"txt", "log", "json", "xml", "yaml", "yml", "ini", "conf", "cfg", "env", "srt", "vtt", "html", "htm",
        "py", "js", "ts", "java", "kt", "c", "cpp", "h", "cs", "php", "go", "rs", "sh", "bat", "sql", "css"}
ARCHIVE = {"zip", "rar", "7z"}
IMAGE = extra.IMAGE_NATIVE | extra.IMAGE_CONVERT            # tanpa SVG: bisa berisi skrip
EPUB = {"epub"}
SUPPORTED = WRITER | CALC | IMPRESS | MARKDOWN | TEXT | ARCHIVE | IMAGE | EPUB | {"pdf"}
NO_CONVERT = MARKDOWN | TEXT | ARCHIVE | extra.IMAGE_NATIVE | EPUB | {"pdf"}
IMAGE_EXT = extra.IMAGE_NATIVE                               # gambar di dalam arsip: ditampilkan langsung
OFFICE_PASSWORD_TTL = 1800
MAX_ARCHIVE_ENTRIES = 3000
ARCHIVE_PASSWORD_TTL = 1800
MAX_TEXT_BYTES = 5 * 1024 * 1024

# Dipakai bila nama file tidak berekstensi (sebagian aplikasi mengirim nama tanpa ekstensi)
MIME_EXT = {
    "application/pdf": "pdf",
    "application/msword": "doc",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document": "docx",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.template": "dotx",
    "application/vnd.ms-word.document.macroenabled.12": "docm",
    "application/vnd.ms-excel": "xls",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": "xlsx",
    "application/vnd.ms-excel.sheet.macroenabled.12": "xlsm",
    "application/vnd.ms-excel.sheet.binary.macroenabled.12": "xlsb",
    "application/vnd.ms-powerpoint": "ppt",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation": "pptx",
    "application/vnd.openxmlformats-officedocument.presentationml.slideshow": "ppsx",
    "application/vnd.ms-powerpoint.presentation.macroenabled.12": "pptm",
    "application/vnd.oasis.opendocument.text": "odt",
    "application/vnd.oasis.opendocument.spreadsheet": "ods",
    "application/vnd.oasis.opendocument.presentation": "odp",
    "application/rtf": "rtf",
    "text/rtf": "rtf",
    "text/csv": "csv",
    "text/comma-separated-values": "csv",
    "text/tab-separated-values": "tsv",
    "text/plain": "txt",
    "text/markdown": "md",
    "text/x-markdown": "md",
    "application/json": "json",
    "application/xml": "xml",
    "text/xml": "xml",
    "text/html": "html",
    "application/epub+zip": "epub",
    "image/jpeg": "jpg",
    "image/png": "png",
    "image/gif": "gif",
    "image/webp": "webp",
    "image/bmp": "bmp",
    "image/heic": "heic",
    "image/heif": "heif",
    "image/tiff": "tif",
    "application/zip": "zip",
    "application/x-zip-compressed": "zip",
    "application/vnd.rar": "rar",
    "application/x-rar-compressed": "rar",
    "application/x-rar": "rar",
    "application/x-7z-compressed": "7z",
}

ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,40}$")
DEVICE_RE = re.compile(r"^[A-Za-z0-9_-]{32,128}$")
SHA_RE = re.compile(r"^[0-9a-f]{64}$")
HAFIZH_UPLOADS_PER_HOUR = 60     # per HP dan per alamat IP
# Naikkan bila font/konversi di STB berubah: dokumen Office lama otomatis dikonversi ulang saat layanan mulai.
# 2 = font pengganti Office (deploy/fontconfig, 3 Des 2026): teks PowerPoint tidak lagi melebar & bertumpuk.
# 3 = Franklin Pengganti dirampingkan 3%: kata di kotak teks sempit tidak lagi terpotong ke baris baru.
# 4 = 21 font Office dibuatkan pengganti (deploy/fonts/pengganti.py) + 59 font Google asli + Selawik.
# 5 = + Book Antiqua, Palatino, Bookman, Century Gothic/Schoolbook, Verdana (TeX Gyre/DejaVu disesuaikan).
# 6 = lebar huruf 100% + kerning & tinggi baris font asli, Arial/Times/Courier/Calibri/Cambria ikut,
#     tabel penggantian font LibreOffice, tata letak Impress seperti PowerPoint, wilayah Indonesia (id-ID),
#     gaya font XLSX dilengkapi. Dibandingkan langsung dengan PDF buatan Word/PowerPoint/Excel (3 Des 2026).
RENDER_VERSION = 6
OFFICE_KINDS = ("word", "sheet", "slides")

# ---------- Pemeriksa font dokumen ----------
# Font yang dipakai dokumen tetapi tidak punya pengganti di STB jatuh ke font cadangan ("Pengganti Umum"),
# sehingga tampilan bisa bergeser. Namanya (hanya nama font, bukan isi/nama dokumen) dicatat di
# data/docs-font-hilang.json agar bisa dibuatkan pengganti (deploy/fonts/pengganti.py).
FONT_FALLBACKS = {"pengganti umum", "liberation sans", "liberation serif", "dejavu sans", "dejavu serif"}
FONT_OK = {"arial", "times new roman", "liberation sans", "liberation serif", "helvetica", "times",
           "dejavu sans", "dejavu serif", "sans-serif", "serif", "monospace"}
FONT_SKIP = {"wingdings", "wingdings 2", "wingdings 3", "symbol", "webdings", "marlett", "opensymbol",
             "ms mincho", "ms gothic", "ms pgothic", "ms pmincho", "simsun", "mingliu", "pmingliu", "batang",
             "gulim", "malgun gothic", "yu gothic", "meiryo", "microsoft yahei", "microsoft jhenghei"}
# Hanya font huruf Latin yang benar-benar dipakai teks: <a:latin> (PowerPoint/Excel), w:ascii/w:hAnsi (Word),
# <name val> (gaya Excel), svg:font-family (OpenDocument). Font per-aksara di tema (Thai, Arab, ...) diabaikan.
FONT_ATTR_RE = re.compile(r'(?:<a:latin typeface|w:ascii|w:hAnsi|svg:font-family)="([^"]{1,64})"'
                          r'|<(?:x:)?name val="([^"]{1,64})"')
FONT_MEMBER_RE = re.compile(r"^(ppt/(slides|slideLayouts|slideMasters|theme|notesSlides)/|word/(document|styles|"
                            r"theme/|fontTable|header|footer)|xl/(styles|theme/|sharedStrings|drawings/)|content\.xml|"
                            r"styles\.xml)")
FONT_MEMBER_MAX = 30 * 1024 * 1024


# Tabel penggantian font LibreOffice (Alat > Opsi > Font). Wajib: untuk Arial, Times New Roman, Courier New,
# Calibri, dan Cambria, LibreOffice memakai daftar bawaannya (Liberation/Carlito/Caladea) dan MELEWATI
# fontconfig, padahal pengganti di deploy/fonts sama dengan Office sampai kerning & tinggi baris.
FONT_RULE_FILES = ("/etc/fonts/conf.d/29-office-pengganti.conf", "/etc/fonts/conf.d/31-office-pengganti-otomatis.conf")
FONT_RULE_RE = re.compile(r"<family>([^<]+)</family><accept><family>([^<]+)</family>")
LO_NS = ('xmlns:oor="http://openoffice.org/2001/registry" xmlns:xs="http://www.w3.org/2001/XMLSchema" '
         'xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"')


def _lo_font_items() -> str:
    from xml.sax.saxutils import escape
    pairs = []
    for path in FONT_RULE_FILES:
        try:
            with open(path, encoding="utf-8") as f:
                pairs += FONT_RULE_RE.findall(f.read())
        except OSError:
            pass
    items = ['<item oor:path="/org.openoffice.Office.Common/Font/Substitution"><prop oor:name="Replacement" '
             'oor:op="fuse"><value>true</value></prop></item>',
             # Impress: tata letak teks seperti PowerPoint (diuji: lebar baris 99,5% -> 100,2% dari PowerPoint)
             '<item oor:path="/org.openoffice.Office.Impress/Misc/Compatibility"><prop oor:name='
             '"PrinterIndependentLayout" oor:op="fuse"><value>1</value></prop></item>',
             # Wilayah Indonesia: angka 125.000.000 / 25,12% / "3 Desember 2026", seperti Excel di komputer Indonesia
             '<item oor:path="/org.openoffice.Setup/L10N"><prop oor:name="ooSetupSystemLocale" oor:op="fuse">'
             '<value>id-ID</value></prop></item>',
             '<item oor:path="/org.openoffice.Office.Linguistic/General"><prop oor:name="DefaultLocale" oor:op="fuse">'
             '<value>id-ID</value></prop></item>']
    for i, (orig, sub) in enumerate(pairs):
        items.append(
            '<item oor:path="/org.openoffice.Office.Common/Font/Substitution/FontPairs">'
            f'<node oor:name="_{i}" oor:op="replace">'
            '<prop oor:name="Always" oor:op="fuse"><value>true</value></prop>'
            '<prop oor:name="OnScreenOnly" oor:op="fuse"><value>false</value></prop>'
            f'<prop oor:name="ReplaceFont" oor:op="fuse"><value>{escape(orig)}</value></prop>'
            f'<prop oor:name="SubstituteFont" oor:op="fuse"><value>{escape(sub)}</value></prop></node></item>')
    return "\n".join(items)


XLSX_FONTS_RE = re.compile(r"(<(?:\w+:)?fonts\b[^>]*>)(.*?)(</(?:\w+:)?fonts>)", re.S)
XLSX_FONT_RE = re.compile(r"<((?:\w+:)?)font\s*/>|<((?:\w+:)?)font\b[^>]*>(.*?)</(?:\w+:)?font>", re.S)


def _fix_xlsx(src: str, dst: str) -> bool:
    """Salinan XLSX dengan gaya font yang lengkap. Banyak aplikasi (openpyxl, PhpSpreadsheet, ekspor web)
    menulis <font> tanpa nama/ukuran: Excel memakai font bawaan workbook (font pertama), LibreOffice jatuh ke
    font berkait (serif). True bila ada yang diperbaiki (dst ditulis)."""
    import zipfile
    try:
        with zipfile.ZipFile(src) as z:
            name = next((n for n in z.namelist() if n.lower() == "xl/styles.xml"), None)
            if not name or z.getinfo(name).file_size > FONT_MEMBER_MAX:
                return False
            xml = z.read(name).decode("utf-8")
            block = XLSX_FONTS_RE.search(xml)
            if not block:
                return False
            fonts = list(XLSX_FONT_RE.finditer(block.group(2)))
            if not fonts:
                return False
            first = fonts[0].group(3) or ""
            base_name = (re.search(r'<(?:\w+:)?name val="([^"]+)"', first) or [None, "Calibri"])[1]
            base_sz = (re.search(r'<(?:\w+:)?sz val="([^"]+)"', first) or [None, "11"])[1]
            changed = False

            def fix(m):
                nonlocal changed
                pre = m.group(1) if m.group(1) is not None else m.group(2)
                inner = m.group(3) or ""
                add = ""
                if not re.search(r"<(?:\w+:)?sz\b", inner):
                    add += f'<{pre}sz val="{base_sz}"/>'
                if not re.search(r"<(?:\w+:)?name\b", inner):
                    add += f'<{pre}name val="{base_name}"/>'
                if not add:
                    return m.group(0)
                changed = True
                return f"<{pre}font>{inner}{add}</{pre}font>"
            new_block = XLSX_FONT_RE.sub(fix, block.group(2))
            if not changed:
                return False
            xml = xml[:block.start(2)] + new_block + xml[block.end(2):]
            with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as out:
                for info in z.infolist():
                    out.writestr(info, xml.encode("utf-8") if info.filename == name else z.read(info.filename))
            return True
    except (zipfile.BadZipFile, OSError, UnicodeDecodeError, KeyError, RuntimeError):
        return False


def _fc_escape(name: str) -> str:
    return "".join("\\" + c if c in "\\-:," else c for c in name)


def _document_fonts(path: str) -> tuple:
    """(nama font yang dipakai, ada font tertanam?) dari dokumen Office/OpenDocument berformat ZIP."""
    import zipfile
    fonts, embedded = set(), False
    try:
        with zipfile.ZipFile(path) as z:
            for info in z.infolist():
                n = info.filename
                if n.startswith(("ppt/fonts/", "word/fonts/")) or n.startswith("Fonts/"):
                    embedded = True
                if not FONT_MEMBER_RE.match(n) or not n.endswith(".xml") or info.file_size > FONT_MEMBER_MAX:
                    continue
                text = z.read(n).decode("utf-8", errors="replace")
                for a, b in FONT_ATTR_RE.findall(text):
                    name = (a or b).strip().strip("'")
                    if name and not name.startswith("+") and name.isascii():
                        fonts.add(name)
    except (zipfile.BadZipFile, OSError, RuntimeError):
        pass
    return fonts, embedded


def _kind(ext: str) -> str:
    if ext in WRITER:
        return "word"
    if ext in CALC:
        return "sheet"
    if ext in IMPRESS:
        return "slides"
    if ext in MARKDOWN:
        return "markdown"
    if ext in TEXT:
        return "text"
    if ext in ARCHIVE:
        return "archive"
    if ext in IMAGE:
        return "image"
    if ext in EPUB:
        return "epub"
    return "pdf"


def _clean_name(name: str) -> str:
    name = unicodedata.normalize("NFC", os.path.basename(name or "").strip())
    name = "".join(c for c in name if unicodedata.category(c)[0] != "C" and c not in '/\\:*?"<>|')
    return name[:150] or "dokumen"


def _sniff_ext(head: bytes) -> str:
    """Tebakan terakhir dari isi file bila nama & tipe MIME tidak membantu."""
    if head.startswith(b"%PDF"):
        return "pdf"
    if head.startswith(b"\xd0\xcf\x11\xe0"):      # OLE2: .doc/.xls/.ppt lama, LibreOffice mengenali sendiri
        return "doc"
    if head.startswith(b"{\\rtf"):
        return "rtf"
    if head.startswith(b"\xff\xd8\xff"):
        return "jpg"
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return "png"
    if head.startswith((b"GIF87a", b"GIF89a")):
        return "gif"
    if head[:4] == b"RIFF" and head[8:12] == b"WEBP":
        return "webp"
    if head[4:12] in (b"ftypheic", b"ftypheix", b"ftypmif1", b"ftypmsf1", b"ftyphevc"):
        return "heic"
    if head.startswith((b"II*\x00", b"MM\x00*")):
        return "tif"
    if head.startswith(b"BM") and len(head) > 26 and head[14] in (12, 40, 56, 108, 124):
        return "bmp"
    if head.startswith(b"PK\x03\x04"):
        if head[30:58] == b"mimetypeapplication/epub+zip":
            return "epub"
        if b"word/" in head:
            return "docx"
        if b"xl/" in head:
            return "xlsx"
        if b"ppt/" in head:
            return "pptx"
        return "zip"
    if head.startswith(b"Rar!\x1a\x07"):
        return "rar"
    if head.startswith(b"7z\xbc\xaf\x27\x1c"):
        return "7z"
    # Teks biasa: tanpa karakter kontrol selain tab/baris baru (file biner hampir selalu punya)
    if head and not any(b < 32 and b not in (9, 10, 12, 13) for b in head):
        try:
            head.decode("utf-8")
            return "txt"
        except UnicodeDecodeError as e:
            if e.start >= len(head) - 4:    # karakter multibyte terpotong di ujung potongan 4 KB
                return "txt"
    return ""


class DocsManager:
    """Penampil dokumen. Dipakai dua kali:
    - Liliya (hafizh=False): /api/docs + /docs/{id}, dilindungi login Liliya (WebAuth).
    - APK Hafizh (hafizh=True): /hafizh/api/docs + /hafizh/docs/{id}, TANPA login. Tiap permintaan wajib
      membawa kunci aplikasi (`hafizh.app_key` di config, ditanam ke APK lewat secret CI) dan kunci acak
      per HP (dibuat APK saat pertama dipasang). Dokumen hanya terlihat oleh HP pemiliknya, disimpan
      terpisah di data/hafizh/ dengan kuota sendiri, dan tidak muncul di tab Dokumen Liliya.
    """

    def __init__(self, config: dict, base_dir: str, hafizh: bool = False, lock_source=None):
        cfg = dict(config.get("docs", {}) or {})
        self.hafizh = hafizh
        self.lock_source = lock_source      # konversi LibreOffice tetap satu per satu untuk seluruh STB
        self.prefix = "/hafizh" if hafizh else ""
        self.brand = "Hafizh" if hafizh else "Liliya"
        if hafizh:
            cfg.pop("enabled", None)
            cfg.pop("max_storage_mb", None)
            cfg.update(config.get("hafizh", {}) or {})
            cfg.setdefault("max_storage_mb", 1024)
        self.app_key = str(cfg.get("app_key", "") or "")
        self.max_device_bytes = int(cfg.get("max_device_mb", 300)) * 1024 * 1024
        self._uploads = {}          # kunci rate limit -> [waktu unggah]
        self.enabled = cfg.get("enabled", True)
        if hafizh and self.enabled and not self.app_key:
            print("[Hafizh Warning] hafizh.app_key belum diisi di config.yaml: API Hafizh dimatikan.")
            self.enabled = False
        self.root = os.path.join(base_dir, "data", "hafizh" if hafizh else "docs")
        self.profile = os.path.join(self.root, ".lo-profile")
        self.viewer_page = os.path.join(base_dir, "web", "docs.html")
        self.max_bytes = int(cfg.get("max_upload_mb", 50)) * 1024 * 1024
        self.retention_days = int(cfg.get("retention_days", 30))
        self.max_total_bytes = int(cfg.get("max_storage_mb", 3072)) * 1024 * 1024
        self.timeout = int(cfg.get("convert_timeout_sec", 300))
        self.soffice = cfg.get("soffice") or shutil.which("soffice") or shutil.which("libreoffice")
        self.lsar, self.unar = shutil.which("lsar"), shutil.which("unar")
        self._archive_pw = {}       # doc_id -> (kata sandi, kedaluwarsa); hanya di memori
        self._office_pw = {}        # doc_id -> (sandi Office, kedaluwarsa); hanya di memori, untuk mengunci PDF
        self._thumb_lock = None     # pembuatan gambar mini satu per satu
        self._lock = None          # dibuat di event loop server (lihat _on_startup)
        self._tasks = {}
        os.makedirs(self.root, exist_ok=True)
        if self.enabled and not self.soffice:
            print("[Docs Warning] LibreOffice (soffice) tidak ditemukan: hanya PDF yang bisa dibuka. "
                  "Pasang: sudo apt install libreoffice-writer-nogui libreoffice-calc-nogui libreoffice-impress-nogui")

    # ---------- Rute ----------
    def register_routes(self, app: web.Application):
        if not self.enabled:
            return
        p, g = self.prefix, self._guard
        app.router.add_get(f"{p}/api/docs", g(self.handle_list))
        app.router.add_post(f"{p}/api/docs", g(self.handle_upload))
        app.router.add_get(f"{p}/api/docs/lookup", g(self.handle_lookup))   # sebelum {id}
        app.router.add_get(f"{p}/api/docs/{{id}}", g(self.handle_meta))
        app.router.add_delete(f"{p}/api/docs/{{id}}", g(self.handle_delete))
        app.router.add_post(f"{p}/api/docs/{{id}}/retry", g(self.handle_retry))
        app.router.add_get(f"{p}/api/docs/{{id}}/pdf", g(self.handle_pdf))
        app.router.add_get(f"{p}/api/docs/{{id}}/original", g(self.handle_original))
        app.router.add_get(f"{p}/api/docs/{{id}}/text", g(self.handle_text))
        app.router.add_get(f"{p}/api/docs/{{id}}/image", g(self.handle_image))
        app.router.add_get(f"{p}/api/docs/{{id}}/thumb", g(self.handle_thumb))
        app.router.add_get(f"{p}/api/docs/{{id}}/epub", g(self.handle_epub))
        app.router.add_get(f"{p}/api/docs/{{id}}/epub-asset", g(self.handle_epub_asset))
        app.router.add_get(f"{p}/api/docs/{{id}}/entries", g(self.handle_entries))
        app.router.add_post(f"{p}/api/docs/{{id}}/password", g(self.handle_password))
        app.router.add_post(f"{p}/api/docs/{{id}}/entries/{{index}}/open", g(self.handle_entry_open))
        app.router.add_get(f"{p}/api/docs/{{id}}/entries/{{index}}/raw", g(self.handle_entry_raw))
        if not self.hafizh:
            app.router.add_get("/docs/login-ok", self.handle_login_ok)
        app.router.add_get(f"{p}/docs/{{id}}", self.handle_viewer)
        app.on_startup.append(self._on_startup)

    # ---------- Akses Hafizh (tanpa login) ----------
    def _guard(self, handler):
        if not self.hafizh:
            return handler

        async def guarded(request):
            app_key = request.headers.get("X-Hafizh-App") or request.cookies.get("hafizh_app", "")
            device = request.headers.get("X-Hafizh-Device") or request.cookies.get("hafizh_device", "")
            if not hmac.compare_digest(app_key.encode(), self.app_key.encode()) or not DEVICE_RE.match(device):
                return web.json_response({"error": "Akses ditolak. Perbarui aplikasi Hafizh."}, status=403)
            request["hafizh_owner"] = hashlib.sha256(("hafizh:" + device).encode()).hexdigest()[:32]
            return await handler(request)
        return guarded

    def _rate_limited(self, request) -> bool:
        """Hafizh terbuka tanpa login: batasi jumlah unggahan per HP dan per alamat IP."""
        if not self.hafizh:
            return False
        now = time.time()
        ip = request.headers.get("Cf-Connecting-Ip") or request.remote or "?"
        keys = ("dev:" + request["hafizh_owner"], "ip:" + ip)
        for k in list(self._uploads):
            self._uploads[k] = [t for t in self._uploads[k] if now - t < 3600]
            if not self._uploads[k]:
                del self._uploads[k]
        if any(len(self._uploads.get(k, [])) >= HAFIZH_UPLOADS_PER_HOUR for k in keys):
            return True
        for k in keys:
            self._uploads.setdefault(k, []).append(now)
        return False

    def _too_many(self):
        return web.json_response({"error": "Terlalu banyak dokumen dalam satu jam. Coba lagi nanti."}, status=429)

    async def _on_startup(self, app):
        if self._lock is None:
            self._lock = asyncio.Lock()
        # Konversi yang terputus karena layanan dimulai ulang: lanjutkan.
        # Hasil konversi versi lama (mis. sebelum font pengganti dipasang): konversi ulang.
        redo = 0
        for meta in self._all_meta():
            if meta.get("encrypted") and meta.get("status") == "converting":
                meta.update(status="locked")    # sandi hilang saat layanan dimulai ulang: minta lagi
                self._save(meta)
                for leftover in ("terbuka." + meta["ext"],):
                    try:
                        os.unlink(os.path.join(self._dir(meta["id"]), leftover))
                    except OSError:
                        pass
                continue
            if (meta.get("status") == "ready" and meta.get("kind") in OFFICE_KINDS
                    and not meta.get("encrypted") and meta.get("render", 1) < RENDER_VERSION):
                meta.update(status="converting", error=None)
                self._save(meta)
                redo += 1
            if meta.get("status") == "converting":
                self._schedule(meta["id"])
        if redo:
            print(f"[Docs] 🔁 {redo} dokumen {self.brand} dikonversi ulang (font baru)")
        asyncio.get_running_loop().create_task(self._cleanup_loop())

    # ---------- Penyimpanan ----------
    def _dir(self, doc_id: str) -> str:
        return os.path.join(self.root, doc_id)

    def _meta_path(self, doc_id: str) -> str:
        return os.path.join(self._dir(doc_id), "meta.json")

    def _load(self, doc_id: str):
        if not ID_RE.match(doc_id or ""):
            return None
        try:
            with open(self._meta_path(doc_id), encoding="utf-8") as f:
                return json.load(f)
        except (OSError, ValueError):
            return None

    def _save(self, meta: dict):
        path = self._meta_path(meta["id"])
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(meta, f, ensure_ascii=False)
        os.replace(tmp, path)

    def _all_meta(self):
        out = []
        for name in os.listdir(self.root):
            if name.startswith("."):
                continue
            meta = self._load(name)
            if meta:
                out.append(meta)
        return out

    def _get_or_404(self, request) -> dict:
        meta = self._load(request.match_info["id"])
        if meta and self.hafizh and meta.get("owner") != request.get("hafizh_owner"):
            meta = None             # dokumen HP lain: perlakukan seperti tidak ada
        if not meta:
            raise web.HTTPNotFound(text=json.dumps({"error": "Dokumen tidak ditemukan (mungkin sudah terhapus)"}),
                                   content_type="application/json")
        return meta

    @staticmethod
    def _public(meta: dict) -> dict:
        return {k: meta.get(k) for k in ("id", "name", "ext", "kind", "size", "status", "error",
                                          "created", "opened", "convert_seconds", "render", "compacted")}

    def _pdf_path(self, meta: dict) -> str:
        return os.path.join(self._dir(meta["id"]), "source.pdf" if meta["ext"] == "pdf" else "view.pdf")

    def _delete_dir(self, doc_id: str):
        shutil.rmtree(self._dir(doc_id), ignore_errors=True)

    # ---------- API ----------
    async def handle_list(self, request):
        docs = self._all_meta()
        if self.hafizh:
            docs = [m for m in docs if m.get("owner") == request["hafizh_owner"]]
        docs.sort(key=lambda m: m.get("opened", 0), reverse=True)
        return web.json_response({"docs": [self._public(m) for m in docs],
                                  "office": bool(self.soffice), "max_mb": self.max_bytes // (1024 * 1024)})

    async def handle_meta(self, request):
        meta = self._get_or_404(request)
        now = int(time.time())
        if now - meta.get("opened", 0) > 60:     # penampil memanggil ini berulang saat menunggu konversi
            meta["opened"] = now
            self._save(meta)
        return web.json_response(self._public(meta), headers={"Cache-Control": "no-store"})

    async def handle_upload(self, request):
        name = _clean_name(unquote(request.headers.get("X-Filename", "")) or request.query.get("name", ""))
        ext = os.path.splitext(name)[1].lstrip(".").lower()
        if ext not in SUPPORTED:
            mime = (request.headers.get("Content-Type") or "").split(";")[0].strip().lower()
            ext = MIME_EXT.get(mime, "") if ext == "" or mime in MIME_EXT else ext

        length = request.content_length
        if length is not None and length > self.max_bytes:
            return self._too_big()
        if self._rate_limited(request):
            return self._too_many()

        tmp = os.path.join(self.root, f".upload-{secrets.token_hex(8)}")
        sha = hashlib.sha256()
        size = 0
        head = b""
        try:
            with open(tmp, "wb") as f:
                async for chunk in request.content.iter_chunked(256 * 1024):
                    size += len(chunk)
                    if size > self.max_bytes:
                        raise ValueError("too_big")
                    if len(head) < 4096:
                        head += chunk[:4096 - len(head)]
                    sha.update(chunk)
                    f.write(chunk)
        except ValueError:
            os.unlink(tmp)
            return self._too_big()
        except Exception as e:
            if os.path.exists(tmp):
                os.unlink(tmp)
            return web.json_response({"error": f"Unggahan terputus: {e}"}, status=400)
        # Hafizh memperkecil gambar Office di HP sebelum dikirim (data seluler): sidik file ASLI dicatat
        # supaya file yang sama dikenali lagi lewat /lookup tanpa diunggah ulang
        orig = (request.headers.get("X-Original-Sha256") or "").strip().lower()
        orig = orig if SHA_RE.match(orig) else None
        return self._ingest(tmp, name, ext, size, head, sha.hexdigest(), request.get("hafizh_owner"), orig)

    def _find_same(self, digest: str, owner):
        for meta in self._all_meta():
            if meta.get("status") != "error" and meta.get("owner") == owner \
                    and digest in (meta.get("sha256"), meta.get("orig_sha256")):
                return meta
        return None

    async def handle_lookup(self, request):
        """Isi file sudah pernah dibuka HP ini? Bila ya, langsung pakai tanpa unggah ulang."""
        digest = request.query.get("sha256", "").strip().lower()
        if not SHA_RE.match(digest):
            return web.json_response({"error": "sha256 tidak valid"}, status=400)
        meta = self._find_same(digest, request.get("hafizh_owner"))
        if not meta:
            return web.json_response({"found": False}, status=404, headers={"Cache-Control": "no-store"})
        name = _clean_name(request.query.get("name", ""))
        if name and os.path.splitext(name)[1].lstrip(".").lower() == meta.get("ext"):
            meta["name"] = name
        meta["opened"] = int(time.time())
        self._save(meta)
        return web.json_response(self._public(meta), headers={"Cache-Control": "no-store"})

    def _ingest(self, tmp: str, name: str, ext: str, size: int, head: bytes, digest: str, owner=None,
                orig_sha: str = None):
        """File sementara `tmp` menjadi dokumen (atau dipakai ulang bila isinya sudah pernah dibuka)."""
        if size == 0:
            os.unlink(tmp)
            return web.json_response({"error": "File kosong"}, status=400)
        if ext not in SUPPORTED:
            sniffed = _sniff_ext(head)
            # Tebakan "txt"/arsip hanya untuk file tanpa ekstensi: .apk/.jar (isinya ZIP) dsb. tetap ditolak
            if sniffed and (sniffed not in {"txt"} | ARCHIVE or not ext):
                ext = sniffed
        if ext not in SUPPORTED:
            os.unlink(tmp)
            label = f".{ext}" if ext else "ini"
            return web.json_response({"error": f"Jenis file {label} belum didukung. Yang bisa dibuka: "
                                               "Word, Excel, PowerPoint, OpenDocument, RTF, CSV, PDF, gambar, "
                                               "EPUB, Markdown, teks, kode, ZIP, RAR, dan 7z."},
                                     status=415)
        if ext in IMAGE and not extra.image_ok(tmp):
            os.unlink(tmp)
            return web.json_response({"error": "Gambar rusak atau formatnya tidak dikenali."}, status=415)
        if ext in TEXT | MARKDOWN and size > MAX_TEXT_BYTES:
            os.unlink(tmp)
            return web.json_response({"error": "File teks terlalu besar untuk ditampilkan (maksimal 5 MB)"}, status=413)
        if ext not in NO_CONVERT | IMAGE and not self.soffice:
            os.unlink(tmp)
            return web.json_response({"error": "LibreOffice belum terpasang di STB, jadi baru PDF yang bisa dibuka."},
                                     status=503)
        if not os.path.splitext(name)[1]:
            name = f"{name}.{ext}"

        now = int(time.time())
        # Isi sama sudah pernah dibuka: pakai hasil lama (langsung tampil), cukup perbarui nama & waktu
        meta = self._find_same(digest, owner) or (orig_sha and self._find_same(orig_sha, owner))
        if meta:
            os.unlink(tmp)
            meta.update(name=name, opened=now)
            self._save(meta)
            return web.json_response(self._public(meta))

        doc_id = secrets.token_urlsafe(12)
        os.makedirs(self._dir(doc_id))
        os.replace(tmp, os.path.join(self._dir(doc_id), f"source.{ext}"))
        meta = {"id": doc_id, "name": name, "ext": ext, "kind": _kind(ext), "size": size, "sha256": digest,
                "created": now, "opened": now, "status": "converting", "error": None}
        if owner:
            meta["owner"] = owner
        if orig_sha and orig_sha != digest:
            meta.update(orig_sha256=orig_sha, compacted=True)
        if ext in NO_CONVERT:
            meta["status"] = "ready"        # PDF, gambar, EPUB, Markdown, teks & arsip ditampilkan apa adanya
        elif ext in extra.OOXML_OR_OLE and extra.office_encrypted(os.path.join(self._dir(doc_id), f"source.{ext}")):
            meta.update(status="locked", encrypted=True)    # penampil meminta sandi dulu
        self._save(meta)
        if meta["status"] == "converting":
            self._schedule(doc_id)
        self._enforce_quota(keep=doc_id, owner=owner)
        print(f"[Docs] 📄 Diterima: {name} ({size // 1024} KB)")
        return web.json_response(self._public(meta), status=201)

    def _too_big(self):
        mb = self.max_bytes // (1024 * 1024)
        return web.json_response({"error": f"File terlalu besar (maksimal {mb} MB)"}, status=413)

    async def handle_delete(self, request):
        meta = self._get_or_404(request)
        task = self._tasks.pop(meta["id"], None)
        if task:
            task.cancel()
        self._delete_dir(meta["id"])
        return web.json_response({"status": "success"})

    async def handle_retry(self, request):
        meta = self._get_or_404(request)
        if meta.get("status") == "error" and meta.get("encrypted"):
            meta.update(status="locked", error=None)        # salinan terbuka sudah dihapus: minta sandi lagi
            self._save(meta)
        elif meta.get("status") == "error":
            meta.update(status="converting", error=None)
            self._save(meta)
            self._schedule(meta["id"])
        return web.json_response(self._public(meta))

    async def handle_pdf(self, request):
        meta = self._get_or_404(request)
        path = self._pdf_path(meta)
        if meta.get("status") != "ready" or not os.path.exists(path):
            return web.json_response({"error": "Dokumen belum siap"}, status=409)
        # pdf.js mengambil per bagian (Range); id unik per isi, jadi aman di-cache browser
        return web.FileResponse(path, headers={"Content-Type": "application/pdf",
                                               "Cache-Control": "private, max-age=604800"})

    async def handle_text(self, request):
        meta = self._get_or_404(request)
        if meta.get("kind") not in ("markdown", "text"):
            return web.json_response({"error": "Bukan dokumen teks"}, status=409)
        path = os.path.join(self._dir(meta["id"]), f"source.{meta['ext']}")
        if not os.path.exists(path):
            raise web.HTTPNotFound()
        with open(path, "rb") as f:
            raw = f.read(MAX_TEXT_BYTES)
        try:
            text = raw.decode("utf-8-sig")
        except UnicodeDecodeError:
            text = raw.decode("cp1252", errors="replace")   # file lama dari Windows
        # Selalu text/plain: HTML/JS di dalam file tidak pernah dijalankan browser
        return web.Response(text=text, content_type="text/plain", charset="utf-8",
                            headers={"Cache-Control": "private, max-age=604800", "X-Content-Type-Options": "nosniff"})

    # ---------- Arsip ZIP / RAR / 7z ----------
    def _archive_path(self, request) -> tuple:
        meta = self._get_or_404(request)
        if meta.get("kind") != "archive":
            raise web.HTTPConflict(text=json.dumps({"error": "Bukan arsip"}), content_type="application/json")
        if not (self.lsar and self.unar):
            raise web.HTTPServiceUnavailable(text=json.dumps({"error": "Pembuka arsip (unar) belum terpasang di STB"}),
                                             content_type="application/json")
        return meta, os.path.join(self._dir(meta["id"]), f"source.{meta['ext']}")

    def _password(self, doc_id: str) -> str:
        pw, until = self._archive_pw.get(doc_id, ("", 0))
        return pw if until > time.time() else ""

    def _list_archive(self, path: str, password: str) -> dict:
        cmd = [self.lsar, "-j", "-nr"] + (["-p", password] if password else []) + ["--", path]
        proc = subprocess.run(cmd, capture_output=True, timeout=60)
        try:
            data = json.loads(proc.stdout.decode("utf-8", errors="replace"))
        except ValueError:
            err = proc.stderr.decode("utf-8", errors="replace") + proc.stdout.decode("utf-8", errors="replace")
            if "password" in err.lower():
                return {"need_password": True, "wrong": bool(password)}
            raise RuntimeError("Arsip rusak atau formatnya tidak dikenali")
        props = data.get("lsarProperties") or {}
        entries = []
        for e in data.get("lsarContents") or []:
            if e.get("XADIsDirectory") or e.get("XADIsLink"):
                continue
            entries.append({"i": e.get("XADIndex"), "name": e.get("XADFileName") or "?",
                            "size": e.get("XADFileSize") or 0, "enc": bool(e.get("XADIsEncrypted"))})
            if len(entries) >= MAX_ARCHIVE_ENTRIES:
                break
        return {"format": data.get("lsarFormatName", ""), "entries": entries,
                "encrypted": bool(props.get("XADIsEncrypted")) or any(x["enc"] for x in entries)}

    def _extract_entry(self, path: str, entry: dict, password: str, dest: str) -> tuple:
        """Keluarkan satu file ke `dest` lewat stdout unar (nama di dalam arsip tidak pernah dipakai sebagai path).
        unar mode stdout keluar dengan kode 0 walau kata sandi salah (isinya kosong), jadi ukuran hasil
        dibandingkan dengan ukuran yang tercatat di arsip."""
        index = entry["i"]
        cmd = [self.unar, "-q", "-nr", "-o", "-", "-i"] + (["-p", password] if password else []) + ["--", path, str(index)]
        sha, size, head = hashlib.sha256(), 0, b""
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            with open(dest, "wb") as f:
                while True:
                    chunk = proc.stdout.read(256 * 1024)
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > self.max_bytes:
                        proc.kill()
                        raise ValueError("too_big")
                    if len(head) < 4096:
                        head += chunk[:4096 - len(head)]
                    sha.update(chunk)
                    f.write(chunk)
            err = proc.stderr.read().decode("utf-8", errors="replace")
            code = proc.wait(timeout=120)
        except Exception:
            proc.kill()
            raise
        if code != 0:
            raise PermissionError("password") if "password" in err.lower() else RuntimeError("Gagal mengeluarkan file dari arsip")
        if size != entry.get("size", size):
            if entry.get("enc"):
                raise PermissionError("password")
            raise RuntimeError("Isi arsip rusak atau tidak lengkap")
        return size, head, sha.hexdigest()

    async def _entry(self, request) -> tuple:
        meta, path = self._archive_path(request)
        try:
            index = int(request.match_info["index"])
        except ValueError:
            raise web.HTTPNotFound()
        listing = await asyncio.get_running_loop().run_in_executor(None, self._list_archive, path, self._password(meta["id"]))
        entry = next((e for e in listing.get("entries", []) if e["i"] == index), None)
        if not entry:
            raise web.HTTPNotFound(text=json.dumps({"error": "File tidak ada di arsip"}), content_type="application/json")
        return meta, path, entry

    async def handle_entries(self, request):
        meta, path = self._archive_path(request)
        try:
            listing = await asyncio.get_running_loop().run_in_executor(None, self._list_archive, path, self._password(meta["id"]))
        except (RuntimeError, subprocess.TimeoutExpired) as e:
            return web.json_response({"error": str(e) or "Arsip tidak bisa dibaca"}, status=422)
        listing["unlocked"] = bool(self._password(meta["id"]))
        return web.json_response(listing, headers={"Cache-Control": "no-store"})

    async def handle_password(self, request):
        meta = self._get_or_404(request)
        if meta.get("status") == "locked":
            return await self._unlock_office(request, meta)
        meta, path = self._archive_path(request)
        body = await request.json()
        password = str((body or {}).get("password", ""))[:256]
        if not password:
            return web.json_response({"error": "Kata sandi kosong"}, status=400)
        loop = asyncio.get_running_loop()
        listing = await loop.run_in_executor(None, self._list_archive, path, password)
        if listing.get("need_password"):
            return web.json_response({"error": "Kata sandi salah"}, status=403)
        # Uji dengan mengeluarkan file terkecil yang terkunci
        locked = sorted((e for e in listing["entries"] if e["enc"]), key=lambda e: e["size"])
        if locked:
            tmp = os.path.join(self.root, f".pwtest-{secrets.token_hex(6)}")
            try:
                await loop.run_in_executor(None, self._extract_entry, path, locked[0], password, tmp)
            except PermissionError:
                return web.json_response({"error": "Kata sandi salah"}, status=403)
            except Exception:
                pass    # file rusak/terlalu besar: kata sandi tetap dianggap benar
            finally:
                if os.path.exists(tmp):
                    os.unlink(tmp)
        self._archive_pw[meta["id"]] = (password, time.time() + ARCHIVE_PASSWORD_TTL)
        return web.json_response({"status": "ok"})

    async def _unlock_office(self, request, meta):
        body = await request.json()
        password = str((body or {}).get("password", ""))[:256]
        if not password:
            return web.json_response({"error": "Kata sandi kosong"}, status=400)
        folder = self._dir(meta["id"])
        src = os.path.join(folder, f"source.{meta['ext']}")
        dst = os.path.join(folder, f"terbuka.{meta['ext']}")
        try:
            ok = await asyncio.get_running_loop().run_in_executor(None, extra.office_decrypt, src, password, dst)
        except Exception as e:
            print(f"[Docs] Gagal membuka kunci {meta['name']}: {e}")
            return web.json_response({"error": "Jenis enkripsi dokumen ini belum didukung."}, status=422)
        if not ok:
            await asyncio.sleep(0.8)        # perlambat tebak-tebakan sandi
            return web.json_response({"error": "Kata sandi salah"}, status=403)
        self._office_pw[meta["id"]] = (password, time.time() + OFFICE_PASSWORD_TTL)
        meta.update(status="converting", error=None)
        self._save(meta)
        self._schedule(meta["id"])
        return web.json_response({"status": "ok"})

    async def handle_image(self, request):
        meta = self._get_or_404(request)
        if meta.get("kind") != "image":
            return web.json_response({"error": "Bukan gambar"}, status=409)
        folder = self._dir(meta["id"])
        if meta["ext"] in extra.IMAGE_NATIVE:
            path, ctype = os.path.join(folder, f"source.{meta['ext']}"), extra.IMAGE_MIME[meta["ext"]]
        else:
            path, ctype = os.path.join(folder, "view.jpg"), "image/jpeg"
        if meta.get("status") != "ready" or not os.path.exists(path):
            return web.json_response({"error": "Gambar belum siap"}, status=409)
        return web.FileResponse(path, headers={"Content-Type": ctype, "X-Content-Type-Options": "nosniff",
                                               "Content-Security-Policy": "sandbox",
                                               "Cache-Control": "private, max-age=604800"})

    async def handle_thumb(self, request):
        """Gambar mini untuk beranda APK: dibuat sekali (antrean sendiri, 1 per waktu), lalu disimpan."""
        meta = self._get_or_404(request)
        folder = self._dir(meta["id"])
        out, none = os.path.join(folder, "thumb.jpg"), os.path.join(folder, "thumb.none")
        if meta.get("status") != "ready" or meta.get("encrypted") or os.path.exists(none):
            raise web.HTTPNotFound()
        if not os.path.exists(out):
            if self._thumb_lock is None:
                self._thumb_lock = asyncio.Semaphore(1)
            async with self._thumb_lock:
                if not os.path.exists(out):
                    try:
                        ok = await asyncio.get_running_loop().run_in_executor(
                            None, extra.make_thumb, meta["kind"], folder, meta["ext"], out)
                    except Exception as e:
                        print(f"[Docs] Gambar mini {meta['name']} gagal: {e}")
                        ok = False
                    if not ok:
                        open(none, "w").close()
                        raise web.HTTPNotFound()
        return web.FileResponse(out, headers={"Content-Type": "image/jpeg", "X-Content-Type-Options": "nosniff",
                                              "Cache-Control": "private, max-age=86400"})

    async def handle_epub(self, request):
        meta = self._get_or_404(request)
        if meta.get("kind") != "epub":
            return web.json_response({"error": "Bukan EPUB"}, status=409)
        path = os.path.join(self._dir(meta["id"]), "source.epub")
        asset = f"{self.prefix}/api/docs/{meta['id']}/epub-asset"
        try:
            book = await asyncio.get_running_loop().run_in_executor(None, extra.epub_book, path, asset)
        except extra.EpubError as e:
            return web.json_response({"error": str(e)}, status=422)
        except Exception as e:
            print(f"[Docs] EPUB {meta['name']} gagal dibaca: {e}")
            return web.json_response({"error": "Berkas EPUB rusak atau formatnya tidak dikenali."}, status=422)
        return web.json_response(book, headers={"Cache-Control": "private, no-store"})

    async def handle_epub_asset(self, request):
        meta = self._get_or_404(request)
        if meta.get("kind") != "epub":
            raise web.HTTPNotFound()
        path = os.path.join(self._dir(meta["id"]), "source.epub")
        member = request.query.get("p", "")
        try:
            res = await asyncio.get_running_loop().run_in_executor(None, extra.epub_asset, path, member)
        except Exception:
            res = None
        if not res:
            raise web.HTTPNotFound()
        data, ctype = res
        return web.Response(body=data, headers={"Content-Type": ctype, "X-Content-Type-Options": "nosniff",
                                                "Content-Security-Policy": "sandbox",
                                                "Cache-Control": "private, max-age=604800"})

    async def handle_entry_open(self, request):
        meta, path, entry = await self._entry(request)
        name = _clean_name(entry["name"].replace("\\", "/").rsplit("/", 1)[-1])
        ext = os.path.splitext(name)[1].lstrip(".").lower()
        raw_url = f"{self.prefix}/api/docs/{meta['id']}/entries/{entry['i']}/raw"
        if ext in IMAGE_EXT:
            return web.json_response({"image": True, "raw": raw_url, "name": name})
        if ext not in SUPPORTED and ext:
            return web.json_response({"error": f"File .{ext} belum bisa dibuka di {self.brand}, tapi bisa diunduh.",
                                      "download": raw_url, "name": name}, status=415)
        if self._rate_limited(request):
            return self._too_many()
        tmp = os.path.join(self.root, f".upload-{secrets.token_hex(8)}")
        try:
            size, head, digest = await asyncio.get_running_loop().run_in_executor(
                None, self._extract_entry, path, entry, self._password(meta["id"]), tmp)
        except PermissionError:
            if os.path.exists(tmp):
                os.unlink(tmp)
            return web.json_response({"error": "Arsip ini dikunci kata sandi", "need_password": True}, status=403)
        except ValueError:
            os.unlink(tmp)
            return self._too_big()
        except Exception as e:
            if os.path.exists(tmp):
                os.unlink(tmp)
            return web.json_response({"error": str(e) or "Gagal membuka file"}, status=422)
        resp = self._ingest(tmp, name, ext, size, head, digest, request.get("hafizh_owner"))
        if resp.status == 415:
            return web.json_response({"error": f"File ini belum bisa dibuka di {self.brand}, tapi bisa diunduh.",
                                      "download": raw_url, "name": name}, status=415)
        return resp

    async def handle_entry_raw(self, request):
        meta, path, entry = await self._entry(request)
        name = _clean_name(entry["name"].replace("\\", "/").rsplit("/", 1)[-1])
        ext = os.path.splitext(name)[1].lstrip(".").lower()
        tmp = os.path.join(self.root, f".raw-{secrets.token_hex(8)}")
        try:
            await asyncio.get_running_loop().run_in_executor(
                None, self._extract_entry, path, entry, self._password(meta["id"]), tmp)
            with open(tmp, "rb") as f:
                data = f.read()
        except PermissionError:
            return web.json_response({"error": "Arsip ini dikunci kata sandi"}, status=403)
        except ValueError:
            return self._too_big()
        except Exception as e:
            return web.json_response({"error": str(e) or "Gagal mengeluarkan file"}, status=422)
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)
        inline = ext in IMAGE_EXT and request.query.get("download") != "1"
        ctype = mimetypes.types_map.get("." + ext, "application/octet-stream") if inline else "application/octet-stream"
        disposition = ("inline" if inline else "attachment") + f"; filename*=UTF-8''{quote(name)}"
        return web.Response(body=data, headers={"Content-Type": ctype, "Content-Disposition": disposition,
                                                "X-Content-Type-Options": "nosniff", "Cache-Control": "private, no-store",
                                                "Content-Security-Policy": "sandbox"})

    async def handle_original(self, request):
        meta = self._get_or_404(request)
        path = os.path.join(self._dir(meta["id"]), f"source.{meta['ext']}")
        if not os.path.exists(path):
            raise web.HTTPNotFound()
        ctype = next((m for m, e in MIME_EXT.items() if e == meta["ext"]), "application/octet-stream")
        disposition = f"attachment; filename*=UTF-8''{quote(meta['name'])}"
        return web.FileResponse(path, headers={"Content-Type": ctype, "Content-Disposition": disposition,
                                               "Cache-Control": "private, no-store"})

    async def handle_viewer(self, request):
        if not ID_RE.match(request.match_info["id"]):
            raise web.HTTPNotFound()
        return web.FileResponse(self.viewer_page, headers={"Cache-Control": "no-store"})

    async def handle_login_ok(self, request):
        # APK menunggu halaman ini setelah login untuk melanjutkan unggahan yang tertunda
        return web.Response(text="<!doctype html><meta charset=utf-8><title>Liliya</title>Login berhasil",
                            content_type="text/html", headers={"Cache-Control": "no-store"})

    # ---------- Konversi ----------
    def _schedule(self, doc_id: str):
        if doc_id in self._tasks:
            return
        task = asyncio.get_running_loop().create_task(self._convert(doc_id))
        self._tasks[doc_id] = task
        task.add_done_callback(lambda _t: self._tasks.pop(doc_id, None))

    async def _convert(self, doc_id: str):
        # Satu konversi sekaligus: LibreOffice berat untuk STB dan asisten suara/CCTV harus tetap lancar
        source = self.lock_source or self
        if source._lock is None:
            source._lock = asyncio.Lock()
        async with source._lock:
            meta = self._load(doc_id)
            if not meta or meta.get("status") != "converting":
                return
            started = time.time()
            if meta.get("kind") == "image":
                ok, err = await asyncio.get_running_loop().run_in_executor(None, self._run_image, meta)
            else:
                ok, err = await asyncio.get_running_loop().run_in_executor(None, self._run_soffice, meta)
            meta = self._load(doc_id)
            if not meta:            # dihapus saat sedang dikonversi
                return
            meta["convert_seconds"] = round(time.time() - started, 1)
            if ok:
                meta.update(status="ready", error=None, render=RENDER_VERSION)
                print(f"[Docs] ✅ {meta['name']} siap ({meta['convert_seconds']} dtk)")
                for stale in ("thumb.jpg", "thumb.none"):        # gambar mini lama tidak berlaku lagi
                    try:
                        os.unlink(os.path.join(self._dir(doc_id), stale))
                    except OSError:
                        pass
                if meta.get("kind") in OFFICE_KINDS:
                    try:
                        await asyncio.get_running_loop().run_in_executor(None, self._check_fonts, meta)
                    except Exception as e:
                        print(f"[Docs Warning] Pemeriksaan font gagal: {e}")
            else:
                meta.update(status="error", error=err)
                print(f"[Docs] ❌ {meta['name']} gagal: {err}")
            if meta.get("encrypted"):
                self._office_pw.pop(doc_id, None)
                try:
                    os.unlink(os.path.join(self._dir(doc_id), f"terbuka.{meta['ext']}"))
                except OSError:
                    pass
            self._save(meta)

    def _run_image(self, meta: dict):
        folder = self._dir(meta["id"])
        try:
            extra.convert_image(os.path.join(folder, f"source.{meta['ext']}"), os.path.join(folder, "view.jpg"))
            return True, None
        except Exception as e:
            print(f"[Docs] Gambar {meta['name']} gagal diubah: {e}")
            return False, "Gambar ini tidak bisa dibuka. Coba unduh file aslinya."

    def _check_fonts(self, meta: dict):
        """Catat font dokumen yang belum punya pengganti di STB (nama font saja)."""
        name = f"terbuka.{meta['ext']}" if meta.get("encrypted") else f"source.{meta['ext']}"
        src = os.path.join(self._dir(meta["id"]), name)
        fonts, embedded = _document_fonts(src)
        cache = getattr(self, "_fc_cache", None)
        if cache is None:
            cache = self._fc_cache = {}
        missing = []
        for font in sorted(fonts):
            low = font.lower()
            if low in FONT_OK or low in FONT_SKIP:
                continue
            if low not in cache:
                try:
                    out = subprocess.run(["fc-match", "-f", "%{family[0]}", _fc_escape(font)],
                                         capture_output=True, text=True, timeout=10).stdout.strip()
                except (OSError, subprocess.TimeoutExpired):
                    out = ""
                cache[low] = out.lower() in FONT_FALLBACKS if out else False
            if cache[low]:
                missing.append(font)
        if not missing and not embedded:
            return
        if missing:
            print(f"[Docs] 🔤 Font belum ada penggantinya (pakai cadangan): {', '.join(missing)}")
        if embedded:
            print("[Docs] 🔤 Dokumen membawa font tertanam (belum dipakai LibreOffice)")
        path = os.path.join(os.path.dirname(self.root), "docs-font-hilang.json")
        try:
            with open(path, encoding="utf-8") as f:
                data = json.load(f)
        except (OSError, ValueError):
            data = {}
        now = int(time.time())
        for font in missing + (["(font tertanam)"] if embedded else []):
            row = data.setdefault(font, {"jumlah": 0})
            row["jumlah"] += 1
            row["terakhir"] = now
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1, sort_keys=True)
        os.replace(tmp, path)

    def _prepare_profile(self):
        """Pastikan profil LibreOffice konversi berisi tabel penggantian font terbaru."""
        path = os.path.join(self.profile, "user", "registrymodifications.xcu")
        items = _lo_font_items()
        try:
            with open(path, encoding="utf-8") as f:
                text = f.read()
        except OSError:
            text = f'<?xml version="1.0" encoding="UTF-8"?>\n<oor:items {LO_NS}>\n</oor:items>\n'
        managed = ("/org.openoffice.Office.Common/Font/Substitution", "/org.openoffice.Office.Impress/Misc/Compatibility",
                   "/org.openoffice.Setup/L10N\"><prop oor:name=\"ooSetupSystemLocale\"",
                   "/org.openoffice.Office.Linguistic/General\"><prop oor:name=\"DefaultLocale\"")
        kept = [ln for ln in text.splitlines() if not any(m in ln for m in managed)]
        new = "\n".join(ln for ln in kept if ln.strip() != "</oor:items>") + "\n" + items + "\n</oor:items>\n"
        if new != text:
            os.makedirs(os.path.dirname(path), exist_ok=True)
            tmp = path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                f.write(new)
            os.replace(tmp, path)

    def _run_soffice(self, meta: dict):
        folder = self._dir(meta["id"])
        src = os.path.join(folder, f"source.{meta['ext']}")
        password = None
        if meta.get("encrypted"):
            pw, until = self._office_pw.get(meta["id"], ("", 0))
            src = os.path.join(folder, f"terbuka.{meta['ext']}")
            if not pw or until < time.time() or not os.path.exists(src):
                return False, "Masukkan kata sandi dokumen lagi."
            password = pw
        out = os.path.join(folder, "out")
        shutil.rmtree(out, ignore_errors=True)
        os.makedirs(out)

        target = "pdf"
        if meta["kind"] == "sheet":
            # Satu sheet = satu halaman utuh, supaya tabel lebar tidak terpotong ke banyak halaman
            target = 'pdf:calc_pdf_Export:{"SinglePageSheets":{"type":"boolean","value":"true"}}'
        cmd = ["nice", "-n", "10", self.soffice, "--headless", "--norestore", "--nolockcheck", "--nodefault",
               "--nofirststartwizard", f"-env:UserInstallation=file://{self.profile}",
               "--convert-to", target, "--outdir", out]
        if meta["ext"] in ("xlsx", "xlsm"):
            fixed = os.path.join(out, "lengkap." + meta["ext"])
            if _fix_xlsx(src, fixed):
                src = fixed
        if meta["ext"] == "csv":
            cmd.append("--infilter=CSV:44,34,76,1")        # pemisah koma, kutip ganda, UTF-8
        elif meta["ext"] == "tsv":
            cmd.append("--infilter=CSV:9,34,76,1")
        cmd.append(src)

        for attempt in range(2):
            self._prepare_profile()
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    start_new_session=True, env={**os.environ, "HOME": self.root})
            try:
                log, _ = proc.communicate(timeout=self.timeout)
            except subprocess.TimeoutExpired:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.communicate()
                return False, f"Konversi terlalu lama (lebih dari {self.timeout // 60} menit). Coba unduh file aslinya."
            pdfs = [f for f in os.listdir(out) if f.lower().endswith(".pdf")]
            if pdfs:
                view = os.path.join(folder, "view.pdf")
                os.replace(os.path.join(out, pdfs[0]), view)
                shutil.rmtree(out, ignore_errors=True)
                if password:
                    try:
                        extra.lock_pdf(view, password)     # hasil tetap terkunci dengan sandi yang sama
                    except Exception as e:
                        os.unlink(view)
                        print(f"[Docs] Gagal mengunci PDF {meta['name']}: {e}")
                        return False, "Dokumen terbuka, tetapi hasilnya gagal dikunci kembali. Coba lagi."
                return True, None
            text = (log or b"").decode("utf-8", "replace").strip()
            # Profil LibreOffice rusak (mis. listrik padam saat konversi): buat ulang lalu coba sekali lagi
            if attempt == 0 and ("user installation" in text.lower() or proc.returncode in (77, 81)):
                shutil.rmtree(self.profile, ignore_errors=True)
                continue
            break
        shutil.rmtree(out, ignore_errors=True)
        print(f"[Docs] soffice keluar {proc.returncode}: {text[-400:]}")
        return False, "Dokumen tidak bisa dibuka. File mungkin rusak atau dilindungi kata sandi."

    # ---------- Pembersihan ----------
    async def _cleanup_loop(self):
        while True:
            try:
                self._cleanup()
            except Exception as e:
                print(f"[Docs Warning] Pembersihan gagal: {e}")
            await asyncio.sleep(6 * 3600)

    def _cleanup(self):
        cutoff = time.time() - self.retention_days * 86400
        for meta in self._all_meta():
            if meta.get("opened", 0) < cutoff and meta["id"] not in self._tasks:
                self._delete_dir(meta["id"])
                print(f"[Docs] 🧹 Dihapus (tidak dibuka {self.retention_days} hari): {meta['name']}")
        for name in os.listdir(self.root):       # sisa unggahan yang terputus
            path = os.path.join(self.root, name)
            if name.startswith(".upload-") and os.path.getmtime(path) < time.time() - 3600:
                os.unlink(path)

    def _enforce_quota(self, keep: str, owner=None):
        """Batas total penyimpanan (dan per HP untuk Hafizh): hapus dokumen yang paling lama tidak dibuka."""
        docs = []
        total = 0
        mine = 0
        for meta in self._all_meta():
            folder = self._dir(meta["id"])
            used = sum(os.path.getsize(os.path.join(folder, f)) for f in os.listdir(folder)
                       if os.path.isfile(os.path.join(folder, f)))
            total += used
            is_mine = owner is not None and meta.get("owner") == owner
            mine += used if is_mine else 0
            docs.append((meta.get("opened", 0), meta["id"], used, is_mine))
        for _opened, doc_id, used, is_mine in sorted(docs):
            over_total = total > self.max_total_bytes
            over_mine = owner is not None and mine > self.max_device_bytes
            if not over_total and not over_mine:
                break
            if doc_id == keep or doc_id in self._tasks or (not over_total and not is_mine):
                continue
            self._delete_dir(doc_id)
            total -= used
            mine -= used if is_mine else 0
