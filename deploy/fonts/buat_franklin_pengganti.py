"""Buat font "Franklin Pengganti" dari Barlow (OFL) untuk konversi PowerPoint di STB.

Franklin Gothic Book (font Microsoft, tidak boleh disalin ke server) sering dipakai tema PowerPoint.
Barlow punya lebar huruf hampir sama (99,5% pada teks uji), tetapi tinggi barisnya ~6% lebih besar,
sehingga teks bisa meluap ke bawah. Skrip ini menyalin Barlow, menyamakan metrik vertikal dengan
Franklin Gothic Book, dan mengganti nama keluarganya (syarat OFL untuk versi yang diubah).

Pakai:  pip install fonttools
        python buat_franklin_pengganti.py <folder-keluaran>
Lalu salin hasilnya ke /usr/local/share/fonts/office-pengganti/ di STB dan jalankan `fc-cache -f`.
Pemetaan nama ada di deploy/fontconfig/29-office-pengganti.conf.
"""
import os
import sys
import urllib.request

from fontTools.ttLib import TTFont

BARLOW = "https://raw.githubusercontent.com/google/fonts/main/ofl/barlow/Barlow-{}.ttf"
FAMILY = "Franklin Pengganti"
# Metrik vertikal Franklin Gothic Book (per 1 em): tinggi baris total 1,134
ASCENT, DESCENT = 0.9165, 0.2173
STYLES = {  # gaya Barlow -> (subfamily, berat OS/2)
    "Regular": ("Regular", 400), "Italic": ("Italic", 400),
    "Bold": ("Bold", 700), "BoldItalic": ("Bold Italic", 700),
    "Medium": ("Medium", 500), "MediumItalic": ("Medium Italic", 500),
    "SemiBold": ("SemiBold", 600), "SemiBoldItalic": ("SemiBold Italic", 600),
}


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
