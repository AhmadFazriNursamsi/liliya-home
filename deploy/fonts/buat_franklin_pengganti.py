"""Buat font "Franklin Pengganti" dari Barlow (OFL) untuk konversi PowerPoint di STB.

Franklin Gothic Book (font Microsoft, tidak boleh disalin ke server) sering dipakai tema PowerPoint.
Barlow punya lebar huruf hampir sama (99,5% pada teks uji), tetapi tinggi barisnya ~6% lebih besar,
sehingga teks bisa meluap ke bawah. Skrip ini menyalin Barlow, menyamakan metrik vertikal dengan
Franklin Gothic Book, merampingkan huruf 3% (kotak teks PowerPoint sering pas-pasan: "perdagangan"
di kotak sempit hanya bersisa 0,4 pt dengan font asli, jadi pengganti harus sedikit lebih sempit,
bukan lebih lebar), dan mengganti nama keluarganya (syarat OFL untuk versi yang diubah).

Pakai:  pip install fonttools
        python buat_franklin_pengganti.py <folder-keluaran>
Lalu salin hasilnya ke /usr/local/share/fonts/office-pengganti/ di STB dan jalankan `fc-cache -f`.
Pemetaan nama ada di deploy/fontconfig/29-office-pengganti.conf.
"""
import os
import sys
import urllib.request

from fontTools.ttLib import TTFont
from fontTools.ttLib.tables import ttProgram

BARLOW = "https://raw.githubusercontent.com/google/fonts/main/ofl/barlow/Barlow-{}.ttf"
FAMILY = "Franklin Pengganti"
# Metrik vertikal Franklin Gothic Book (per 1 em): tinggi baris total 1,134
ASCENT, DESCENT = 0.9165, 0.2173
SCALE_X = 0.97          # lebih ramping 3% (rata-rata ~96,5% dari Franklin Gothic Book)
STYLES = {  # gaya Barlow -> (subfamily, berat OS/2)
    "Regular": ("Regular", 400), "Italic": ("Italic", 400),
    "Bold": ("Bold", 700), "BoldItalic": ("Bold Italic", 700),
    "Medium": ("Medium", 500), "MediumItalic": ("Medium Italic", 500),
    "SemiBold": ("SemiBold", 600), "SemiBoldItalic": ("SemiBold Italic", 600),
}


def condense(f: TTFont, sx: float):
    """Rampingkan semua huruf secara horizontal. Hinting dibuang (tidak dipakai untuk PDF)."""
    glyf, hmtx = f["glyf"], f["hmtx"]
    for name in f.getGlyphOrder():
        g = glyf[name]
        if g.isComposite():
            for comp in g.components:
                comp.x = round(comp.x * sx)
        elif g.numberOfContours > 0:
            g.coordinates.scale((sx, 1))
            g.coordinates.toInt()
        if hasattr(g, "program"):
            g.program = ttProgram.Program()
            g.program.fromBytecode(b"")
        adv, _lsb = hmtx[name]
        hmtx[name] = (round(adv * sx), 0)
    for name in f.getGlyphOrder():   # batas huruf & lsb baru (komponen sudah dirampingkan di atas)
        g = glyf[name]
        g.recalcBounds(glyf)
        hmtx[name] = (hmtx[name][0], getattr(g, "xMin", 0))
    for tag in ("fpgm", "prep", "cvt ", "hdmx", "LTSH", "VDMX"):
        if tag in f:
            del f[tag]
    f["OS/2"].xAvgCharWidth = round(f["OS/2"].xAvgCharWidth * sx)
    # Jarak antar huruf (kerning) ikut dirampingkan
    if "GPOS" in f:
        def walk(obj):
            if obj is None:
                return
            if isinstance(obj, list):
                for x in obj:
                    walk(x)
                return
            if type(obj).__name__ == "ValueRecord":
                for attr in ("XAdvance", "XPlacement"):
                    if hasattr(obj, attr):
                        setattr(obj, attr, round(getattr(obj, attr) * sx))
                return
            if hasattr(obj, "__dict__") and type(obj).__module__.startswith("fontTools.ttLib.tables.otTables"):
                for v in vars(obj).values():
                    if isinstance(v, (list,)) or hasattr(v, "__dict__"):
                        walk(v)
        walk(f["GPOS"].table)


def build(style: str, out_dir: str):
    src = os.path.join(out_dir, f".Barlow-{style}.ttf")
    urllib.request.urlretrieve(BARLOW.format(style), src)
    f = TTFont(src)
    upm = f["head"].unitsPerEm
    asc, desc = round(ASCENT * upm), round(DESCENT * upm)
    hhea, os2 = f["hhea"], f["OS/2"]
    hhea.ascent, hhea.descent, hhea.lineGap = asc, -desc, 0
    os2.sTypoAscender, os2.sTypoDescender, os2.sTypoLineGap = asc, -desc, 0
    os2.usWinAscent, os2.usWinDescent = asc, desc
    condense(f, SCALE_X)
    sub, weight = STYLES[style]
    os2.usWeightClass = weight
    name = f["name"]
    ps = f"FranklinPengganti-{style}"
    basic = sub in ("Regular", "Italic", "Bold", "Bold Italic")
    for rec in list(name.names):
        if rec.nameID in (1, 2, 3, 4, 6, 16, 17):
            name.removeNames(nameID=rec.nameID)
    fam1 = FAMILY if basic else f"{FAMILY} {sub.replace(' Italic', '')}"
    sub1 = sub if basic else ("Italic" if "Italic" in sub else "Regular")
    for nid, val in ((1, fam1), (2, sub1), (3, f"{ps};pengganti"), (4, f"{FAMILY} {sub}"), (6, ps), (16, FAMILY), (17, sub)):
        name.setName(val, nid, 3, 1, 0x409)
        name.setName(val, nid, 1, 0, 0)
    out = os.path.join(out_dir, f"{ps}.ttf")
    f.save(out)
    os.unlink(src)
    return out


if __name__ == "__main__":
    out_dir = sys.argv[1] if len(sys.argv) > 1 else "."
    os.makedirs(out_dir, exist_ok=True)
    for style in STYLES:
        print(build(style, out_dir))
    urllib.request.urlretrieve("https://raw.githubusercontent.com/google/fonts/main/ofl/barlow/OFL.txt",
                               os.path.join(out_dir, "OFL-Barlow.txt"))
