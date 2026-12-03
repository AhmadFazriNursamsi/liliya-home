"""Jenis dokumen tambahan untuk penampil dokumen (core/docs.py): gambar, EPUB, dan Office bersandi.

- Gambar: jpg/png/gif/webp/bmp ditampilkan apa adanya; HEIC/HEIF (foto iPhone) dan TIFF diubah ke JPEG
  (browser tidak bisa menampilkannya), orientasi EXIF dibetulkan.
- EPUB: bab-bab disusun menurut urutan baca (spine) menjadi HTML; penampil membersihkannya dengan DOMPurify.
  Gambar di dalam buku disajikan lewat endpoint terpisah, hanya berkas bergambar yang tercatat di manifest.
  EPUB ber-DRM ditolak dengan pesan yang jelas (isinya terenkripsi, tidak bisa dibaca tanpa aplikasi penerbit).
- Office bersandi (docx/xlsx/pptx & doc/xls/ppt lama): dibuka dengan msoffcrypto-tool memakai sandi dari
  pengguna, salinan terbuka hanya ada selama konversi, lalu PDF hasilnya dikunci lagi dengan sandi yang sama.
"""

import io
import os
import posixpath
import re
import zipfile
from urllib.parse import quote, unquote

IMAGE_NATIVE = {"jpg", "jpeg", "png", "gif", "webp", "bmp"}      # ditampilkan langsung oleh browser
IMAGE_CONVERT = {"heic", "heif", "tif", "tiff"}                  # diubah ke JPEG di server
IMAGE_MIME = {"jpg": "image/jpeg", "jpeg": "image/jpeg", "png": "image/png", "gif": "image/gif",
              "webp": "image/webp", "bmp": "image/bmp"}
MAX_IMAGE_PIXELS = 120_000_000          # cegah "bom dekompresi"
MAX_EPUB_HTML = 25 * 1024 * 1024
MAX_EPUB_MEMBER = 40 * 1024 * 1024
OOXML_OR_OLE = {"docx", "docm", "dotx", "dotm", "xlsx", "xlsm", "xlsb", "xltx", "pptx", "pptm", "ppsx", "potx",
                "doc", "dot", "xls", "xlt", "ppt", "pps", "pot"}


# ---------------------------------------------------------------- Gambar
def _pil():
    from PIL import Image
    Image.MAX_IMAGE_PIXELS = MAX_IMAGE_PIXELS
    try:
        import pillow_heif
        pillow_heif.register_heif_opener()
    except ImportError:
        pass
    return Image


def image_ok(path: str) -> bool:
    """Berkas benar-benar gambar yang bisa dibaca (bukan HTML/skrip yang diberi nama .jpg)."""
    try:
        Image = _pil()
        with Image.open(path) as im:
            im.verify()
        return True
    except Exception:
        return False


def convert_image(src: str, dst: str):
    """HEIC/HEIF/TIFF -> JPEG (halaman pertama TIFF), orientasi EXIF dibetulkan, transparansi di atas putih."""
    Image = _pil()
    from PIL import ImageOps
    with Image.open(src) as im:
        im.seek(0)
        im = ImageOps.exif_transpose(im)
        if im.mode in ("RGBA", "LA", "P"):
            im = im.convert("RGBA")
            bg = Image.new("RGB", im.size, "white")
            bg.paste(im, mask=im.getchannel("A"))
            im = bg
        elif im.mode != "RGB":
            im = im.convert("RGB")
        tmp = dst + ".tmp"
        im.save(tmp, "JPEG", quality=92, optimize=True)
        os.replace(tmp, dst)


# ---------------------------------------------------------------- EPUB
class EpubError(Exception):
    pass


# Algoritme "pengaburan font" EPUB bukan DRM: hanya font yang disamarkan, isi buku tetap terbuka
FONT_OBFUSCATION = {"http://www.idpf.org/2008/embedding", "http://ns.adobe.com/pdf/enc#RC"}
BODY_RE = re.compile(r"<body\b[^>]*>(.*)</body\s*>", re.S | re.I)
DROP_RE = re.compile(r"<(script|style|head)\b.*?</\1\s*>", re.S | re.I)
REF_RE = re.compile(r'(\s(?:src|href|xlink:href)\s*=\s*)(["\'])(.*?)\2', re.I)
TAG_RE = re.compile(r"<[^>]+>")


def _read(z: zipfile.ZipFile, name: str) -> bytes:
    info = z.getinfo(name)
    if info.file_size > MAX_EPUB_MEMBER:
        raise EpubError("Berkas di dalam buku terlalu besar")
    return z.read(info)


def _text(raw: bytes) -> str:
    for enc in ("utf-8-sig", "utf-16"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("cp1252", errors="replace")


def _opf(z: zipfile.ZipFile):
    """(path OPF, manifest {path: (id, media-type, properties)}, spine [path], metadata)."""
    import xml.etree.ElementTree as ET
    try:
        container = _text(_read(z, "META-INF/container.xml"))
    except KeyError:
        raise EpubError("Bukan EPUB yang sah (META-INF/container.xml tidak ada)")
    m = re.search(r'full-path\s*=\s*"([^"]+)"', container)
    if not m:
        raise EpubError("Bukan EPUB yang sah")
    opf_path = unquote(m.group(1))
    try:
        root = ET.fromstring(_read(z, opf_path))
    except (KeyError, ET.ParseError):
        raise EpubError("Daftar isi buku (OPF) rusak")
    base = posixpath.dirname(opf_path)
    local = lambda el: el.tag.rsplit("}", 1)[-1]
    manifest, by_id = {}, {}
    title = author = ""
    for el in root.iter():
        tag = local(el)
        if tag == "item" and el.get("href"):
            path = posixpath.normpath(posixpath.join(base, unquote(el.get("href"))))
            manifest[path] = (el.get("id"), (el.get("media-type") or "").lower(), el.get("properties") or "")
            by_id[el.get("id")] = path
        elif tag == "title" and not title and el.text:
            title = el.text.strip()
        elif tag == "creator" and not author and el.text:
            author = el.text.strip()
    spine, toc_id = [], None
    for el in root.iter():
        if local(el) == "spine":
            toc_id = el.get("toc")
        if local(el) == "itemref" and el.get("idref") in by_id:
            spine.append(by_id[el.get("idref")])
    return opf_path, manifest, spine, {"title": title, "author": author, "toc_id": toc_id, "by_id": by_id}


def _check_drm(z: zipfile.ZipFile):
    names = set(z.namelist())
    if "META-INF/rights.xml" in names:
        raise EpubError("Buku ini dilindungi DRM (hak cipta penerbit), jadi isinya tidak bisa ditampilkan. "
                        "Buka dengan aplikasi tempat buku ini dibeli.")
    if "META-INF/encryption.xml" in names:
        enc = _text(_read(z, "META-INF/encryption.xml"))
        algos = set(re.findall(r'EncryptionMethod[^>]*Algorithm\s*=\s*"([^"]+)"', enc))
        if algos - FONT_OBFUSCATION:
            raise EpubError("Buku ini dilindungi DRM (hak cipta penerbit), jadi isinya tidak bisa ditampilkan. "
                            "Buka dengan aplikasi tempat buku ini dibeli.")


def _toc_labels(z, manifest, meta) -> dict:
    """{path chapter: judul} dari nav.xhtml (EPUB 3) atau toc.ncx (EPUB 2)."""
    labels = {}
    nav = next((p for p, (_i, mt, props) in manifest.items() if "nav" in props.split()), None)
    if nav:
        html = _text(_read(z, nav))
        for href, label in re.findall(r'<a\b[^>]*href\s*=\s*"([^"]+)"[^>]*>(.*?)</a>', html, re.S | re.I):
            path = posixpath.normpath(posixpath.join(posixpath.dirname(nav), unquote(href.split("#")[0])))
            text = re.sub(r"\s+", " ", TAG_RE.sub("", label)).strip()
            if text and path not in labels:
                labels[path] = text
    ncx = meta["by_id"].get(meta["toc_id"]) or next((p for p, (_i, mt, _p) in manifest.items()
                                                      if mt == "application/x-dtbncx+xml"), None)
    if ncx and not labels:
        xml = _text(_read(z, ncx))
        for label, src in re.findall(r"<navLabel>\s*<text>(.*?)</text>\s*</navLabel>\s*<content\s+src\s*=\s*\"([^\"]+)\"",
                                     xml, re.S | re.I):
            path = posixpath.normpath(posixpath.join(posixpath.dirname(ncx), unquote(src.split("#")[0])))
            text = re.sub(r"\s+", " ", TAG_RE.sub("", label)).strip()
            if text and path not in labels:
                labels[path] = text
    return labels


def epub_book(path: str, asset_url: str) -> dict:
    """Isi buku untuk penampil. asset_url = awalan URL endpoint gambar (ditambah ?p=<path di dalam EPUB>)."""
    try:
        z = zipfile.ZipFile(path)
    except zipfile.BadZipFile:
        raise EpubError("Berkas EPUB rusak")
    with z:
        _check_drm(z)
        _opf_path, manifest, spine, meta = _opf(z)
        labels = _toc_labels(z, manifest, meta)
        chapter_of = {p: i for i, p in enumerate(spine)}
        chapters, total = [], 0
        for i, item in enumerate(spine):
            mt = manifest.get(item, ("", "", ""))[1]
            if mt not in ("application/xhtml+xml", "text/html", "application/x-dtbook+xml") and \
                    not item.lower().endswith((".xhtml", ".html", ".htm")):
                continue
            try:
                raw = _text(_read(z, item))
            except KeyError:
                continue
            m = BODY_RE.search(raw)
            html = DROP_RE.sub("", m.group(1) if m else raw)
            folder = posixpath.dirname(item)

            def ref(mo, folder=folder):
                attr, q, url = mo.group(1), mo.group(2), mo.group(3).strip()
                if re.match(r"^(https?:|mailto:)", url, re.I):
                    return mo.group(0)
                if url.startswith("#"):
                    return f"{attr}{q}#bab-{i}{q}"
                target = posixpath.normpath(posixpath.join(folder, unquote(url.split("#")[0])))
                if target in chapter_of:
                    return f"{attr}{q}#bab-{chapter_of[target]}{q}"
                if manifest.get(target, ("", "", ""))[1].startswith("image/"):
                    return f"{attr}{q}{asset_url}?p={quote(target)}{q}"
                return f"{attr}{q}#{q}"
            html = REF_RE.sub(ref, html)
            total += len(html)
            if total > MAX_EPUB_HTML:
                raise EpubError("Buku terlalu besar untuk ditampilkan")
            title = labels.get(item) or ""
            if not title:
                h = re.search(r"<h[1-3]\b[^>]*>(.*?)</h[1-3]>", html, re.S | re.I)
                title = re.sub(r"\s+", " ", TAG_RE.sub("", h.group(1))).strip() if h else ""
            chapters.append({"i": i, "title": title[:200], "html": html})
        if not chapters:
            raise EpubError("Buku ini tidak berisi halaman yang bisa dibaca")
        return {"title": meta["title"], "author": meta["author"], "chapters": chapters}


def epub_asset(path: str, member: str):
    """(bytes, mime) gambar di dalam EPUB, hanya bila tercatat di manifest sebagai image/*."""
    with zipfile.ZipFile(path) as z:
        _check_drm(z)
        _opf_path, manifest, _spine, _meta = _opf(z)
        member = posixpath.normpath(member)
        mt = manifest.get(member, ("", "", ""))[1]
        if not mt.startswith("image/") or mt == "image/svg+xml":
            return None
        return _read(z, member), mt


# ---------------------------------------------------------------- Office bersandi
def office_encrypted(path: str) -> bool:
    try:
        import msoffcrypto
    except ImportError:
        return False
    try:
        with open(path, "rb") as f:
            return bool(msoffcrypto.OfficeFile(f).is_encrypted())
    except Exception:
        return False


def office_decrypt(src: str, password: str, dst: str) -> bool:
    """True bila sandi benar (dst = salinan terbuka, izin 600). False bila sandi salah."""
    import msoffcrypto
    from msoffcrypto import exceptions as mx
    try:
        with open(src, "rb") as f:
            office = msoffcrypto.OfficeFile(f)
            office.load_key(password=password, verify_password=True)
            buf = io.BytesIO()
            office.decrypt(buf)
    except (mx.InvalidKeyError, mx.DecryptionError):
        return False
    except Exception as e:
        # Sebagian berkas lama tidak mendukung verifikasi sandi lebih dulu: coba langsung dekripsi
        if "verify" not in str(e).lower():
            raise
        with open(src, "rb") as f:
            office = msoffcrypto.OfficeFile(f)
            office.load_key(password=password)
            buf = io.BytesIO()
            try:
                office.decrypt(buf)
            except (mx.InvalidKeyError, mx.DecryptionError):
                return False
    fd = os.open(dst, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as out:
        out.write(buf.getvalue())
    return True


def lock_pdf(path: str, password: str):
    """Kunci PDF hasil konversi dengan sandi yang sama (AES-256): isi dokumen tidak tersimpan terbuka."""
    import pikepdf
    tmp = path + ".kunci"
    with pikepdf.open(path) as pdf:
        pdf.save(tmp, encryption=pikepdf.Encryption(owner=password, user=password, R=6))
    os.replace(tmp, path)


# ---------------------------------------------------------------- Gambar mini (beranda APK Hafizh)
THUMB_WIDTH = 320


def _thumb_from_image(src, out: str):
    Image = _pil()
    from PIL import ImageOps
    with Image.open(src) as im:
        im.seek(0)
        im = ImageOps.exif_transpose(im)
        im.thumbnail((THUMB_WIDTH, THUMB_WIDTH * 2))
        if im.mode != "RGB":
            im = im.convert("RGBA")
            bg = Image.new("RGB", im.size, "white")
            bg.paste(im, mask=im.getchannel("A"))
            im = bg
        tmp = out + ".tmp"
        im.save(tmp, "JPEG", quality=80, optimize=True)
        os.replace(tmp, out)


def _epub_cover(path: str):
    """Bytes gambar sampul EPUB (properties=cover-image, <meta name="cover">, atau gambar bernama cover)."""
    with zipfile.ZipFile(path) as z:
        _check_drm(z)
        opf_path, manifest, _spine, meta = _opf(z)
        opf = _text(_read(z, opf_path))
        cover = next((p for p, (_i, mt, props) in manifest.items() if "cover-image" in props.split()), None)
        if not cover:
            m = re.search(r'<meta\b[^>]*name\s*=\s*"cover"[^>]*content\s*=\s*"([^"]+)"', opf) or \
                re.search(r'<meta\b[^>]*content\s*=\s*"([^"]+)"[^>]*name\s*=\s*"cover"', opf)
            if m:
                cover = meta["by_id"].get(m.group(1))
        if not cover:
            cover = next((p for p, (_i, mt, _p) in manifest.items()
                          if mt.startswith("image/") and "cover" in p.lower()), None)
        if not cover or not manifest.get(cover, ("", "", ""))[1].startswith("image/") \
                or manifest[cover][1] == "image/svg+xml":
            return None
        return _read(z, cover)


def make_thumb(kind: str, folder: str, ext: str, out: str) -> bool:
    """Gambar mini halaman pertama / foto / sampul buku. False bila tidak ada yang bisa digambar."""
    import shutil
    import subprocess
    if kind == "image":
        src = os.path.join(folder, f"source.{ext}") if ext in IMAGE_NATIVE else os.path.join(folder, "view.jpg")
        _thumb_from_image(src, out)
        return True
    if kind == "epub":
        data = _epub_cover(os.path.join(folder, "source.epub"))
        if not data:
            return False
        _thumb_from_image(io.BytesIO(data), out)
        return True
    if kind in ("pdf", "word", "sheet", "slides"):
        pdf = os.path.join(folder, "source.pdf" if ext == "pdf" else "view.pdf")
        tool = shutil.which("pdftoppm")
        if not tool or not os.path.exists(pdf):
            return False
        prefix = out + ".p"
        proc = subprocess.run(["nice", "-n", "10", tool, "-f", "1", "-l", "1", "-singlefile", "-scale-to", str(THUMB_WIDTH),
                               "-jpeg", "-jpegopt", "quality=80", pdf, prefix],
                              capture_output=True, timeout=40)
        if proc.returncode != 0 or not os.path.exists(prefix + ".jpg"):
            return False                    # mis. PDF bersandi: tampilkan ikon gembok di APK
        os.replace(prefix + ".jpg", out)
        return True
    return False

