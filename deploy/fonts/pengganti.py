"""Font pengganti Office untuk konversi dokumen (LibreOffice) di STB.

Masalah: font Microsoft (Calibri Light, Tahoma, Franklin Gothic, ...) tidak boleh dipasang di server.
Bila diganti font lain yang lebih lebar, teks PowerPoint melebar, pecah baris, dan bertumpuk.

Cara kerja, untuk tiap font di pengganti.json:
  * pilih font gratis (OFL/Apache, dari github.com/google/fonts) yang bentuknya mirip;
  * skala bentuk huruf secara rata-rata, lalu samakan jarak maju (advance) TIAP huruf dengan font asli
    (`advance_factor` 1.0 = tepat sama) dan salin pasangan KERNING font asli, sehingga lebar teks apa pun
    sama dengan di Word/PowerPoint dan baris dipenggal di kata yang sama (font "metric-compatible");
  * metrik vertikal (hhea/typo/win) disalin dari font asli: Word & LibreOffice sama-sama memakai hhea,
    jadi tinggi baris sama (diuji terhadap PDF buatan Word);
  * ligatur/alternatif kontekstual (GSUB) dibuang: Office tidak memakainya secara bawaan;
  * beri nama keluarga baru "<...> Pengganti" (syarat OFL untuk versi yang diubah).
Font Microsoft hanya dipakai untuk MENGUKUR di Mac (tidak pernah disalin): hasil ukurnya (angka saja)
disimpan di pengganti.json (lebar per huruf) dan pengganti-kern.json.gz (pasangan kerning), seperti
berkas AFM, jadi `buat` bisa dijalankan di mana saja.

Pakai (fonttools wajib: pip install fonttools):
  python pengganti.py ukur              # di Mac dengan Microsoft Office: isi angka di pengganti.json
  python pengganti.py buat <folder>     # buat semua .ttf + 31-office-pengganti-otomatis.conf
  python pengganti.py asli <folder>     # font Google populer (nama asli) + Selawik (= ukuran Segoe UI)
Lalu di STB: salin .ttf ke /usr/local/share/fonts/office-pengganti/, .conf ke /etc/fonts/conf.d/,
`fc-cache -f`, dan naikkan RENDER_VERSION di core/docs.py agar dokumen lama dikonversi ulang.
"""
import json
import os
import sys
import urllib.request
from xml.sax.saxutils import escape

from fontTools.ttLib import TTFont
from fontTools.ttLib.tables import ttProgram
from fontTools.varLib import instancer

HERE = os.path.dirname(os.path.abspath(__file__))
SPEC = os.path.join(HERE, "pengganti.json")
GOOGLE = "https://raw.githubusercontent.com/google/fonts/main/"
REF_DIRS = {
    "PP": "/Applications/Microsoft PowerPoint.app/Contents/Resources/Fonts/",
    "SUP": "/System/Library/Fonts/Supplemental/",
}
CACHE = os.path.join(os.path.expanduser("~"), ".cache", "office-pengganti")
# Teks uji: kalimat dokumen kantor berbahasa Indonesia + angka & tanda baca
CORPUS = ("Koperasi SAJADAH mengelola perdagangan, kemitraan, jaringan usaha dan keuangan secara modern, "
          "efisien, dan transparan demi pertumbuhan usaha dan kesejahteraan anggota. LAPORAN KEUANGAN TAHUN 2026: "
          "Rp12.500.000 (naik 15%) - Rencana Kerja & Anggaran, BAB I PENDAHULUAN, Latar Belakang, Visi dan Misi; "
          "Tujuan: meningkatkan kualitas pelayanan kepada masyarakat. The quick brown fox jumps over the lazy dog.")
# Huruf yang lebarnya disamakan: Latin (termasuk beraksen), tanda baca umum, simbol mata uang
ADVANCE_RANGES = ((0x20, 0x24F), (0x2000, 0x206F), (0x20A0, 0x20BF), (0x2100, 0x2122))


# Huruf yang kerning-nya disalin: ASCII, Latin-1, dan tanda kutip/pisah/elipsis/euro
KERN_CPS = list(range(0x20, 0x7F)) + list(range(0xA0, 0x100)) + [0x2013, 0x2014, 0x2018, 0x2019, 0x201A,
                                                                 0x201C, 0x201D, 0x201E, 0x2022, 0x2026, 0x20AC]
KERN_FILE = os.path.join(HERE, "pengganti-kern.json.gz")


def ref_kerning(ref: TTFont) -> dict:
    """Pasangan kerning font asli untuk KERN_CPS: {'41,56': -74.2} (per seribu em).
    GPOS fitur 'kern' (semua lookup dijumlah, seperti HarfBuzz/DirectWrite); bila tidak ada, tabel 'kern' lama."""
    cmap, upm = ref.getBestCmap(), ref["head"].unitsPerEm
    glyph_cps = {}
    for cp in KERN_CPS:
        if cp in cmap:
            glyph_cps.setdefault(cmap[cp], []).append(cp)
    glyphs = set(glyph_cps)
    pairs = {}
    gpos_lookups = []
    if "GPOS" in ref and ref["GPOS"].table.FeatureList:
        t = ref["GPOS"].table
        for fr in t.FeatureList.FeatureRecord:
            if fr.FeatureTag == "kern":
                gpos_lookups += fr.Feature.LookupListIndex
    if gpos_lookups:
        t = ref["GPOS"].table
        for li in sorted(set(gpos_lookups)):
            lk = t.LookupList.Lookup[li]
            done = set()
            for st in lk.SubTable:
                if lk.LookupType == 9:
                    st = st.ExtSubTable
                if getattr(st, "LookupType", 2) != 2 or not hasattr(st, "Coverage"):
                    continue
                cov = [g for g in st.Coverage.glyphs if g in glyphs]
                if st.Format == 1:
                    for idx, first in enumerate(st.Coverage.glyphs):
                        if first not in glyphs:
                            continue
                        for rec in st.PairSet[idx].PairValueRecord:
                            v = getattr(rec.Value1, "XAdvance", 0) if rec.Value1 else 0
                            key = (first, rec.SecondGlyph)
                            if rec.SecondGlyph in glyphs and key not in done:
                                done.add(key)
                                if v:
                                    pairs[key] = pairs.get(key, 0) + v
                elif st.Format == 2:
                    cd1, cd2 = st.ClassDef1.classDefs, st.ClassDef2.classDefs
                    for first in cov:
                        c1 = cd1.get(first, 0)
                        for second in glyphs:
                            key = (first, second)
                            if key in done:
                                continue
                            done.add(key)
                            rec = st.Class1Record[c1].Class2Record[cd2.get(second, 0)]
                            v = getattr(rec.Value1, "XAdvance", 0) if rec.Value1 else 0
                            if v:
                                pairs[key] = pairs.get(key, 0) + v
    elif "kern" in ref:
        for table in ref["kern"].kernTables:
            if getattr(table, "format", 0) == 0:
                for (l, r), v in table.kernTable.items():
                    if l in glyphs and r in glyphs and v:
                        pairs[(l, r)] = v
    out = {}
    for (l, r), v in pairs.items():
        for cl in glyph_cps[l]:
            for cr in glyph_cps[r]:
                out[f"{cl:x},{cr:x}"] = round(v * 1000 / upm, 1)
    return out


def ref_advances(ref: TTFont) -> dict:
    """Lebar maju tiap huruf font asli, dalam satuan per seribu em (seperti AFM)."""
    cmap, hmtx, upm = ref.getBestCmap(), ref["hmtx"], ref["head"].unitsPerEm
    out = {}
    for lo, hi in ADVANCE_RANGES:
        for cp in range(lo, hi + 1):
            if cp in cmap:
                out[f"{cp:x}"] = round(hmtx[cmap[cp]][0] * 1000 / upm, 1)
    return out


STYLE_INFO = {  # gaya -> (subfamily, berat, miring)
    "Regular": ("Regular", 400, False), "Italic": ("Italic", 400, True),
    "Bold": ("Bold", 700, False), "BoldItalic": ("Bold Italic", 700, True),
}


# ---------- Unduh & siapkan font dasar ----------
def fetch(path: str) -> str:
    """'ofl/x/X.ttf' (google/fonts), 'https://...' (berkas langsung) atau 'zip:https://...!anggota/di/zip'."""
    os.makedirs(CACHE, exist_ok=True)
    if path.startswith("zip:"):
        url, _, member = path[4:].partition("!")
        archive = fetch(url)
        local = os.path.join(CACHE, "zip_" + member.replace("/", "_"))
        if not os.path.exists(local):
            import zipfile
            with zipfile.ZipFile(archive) as z, open(local, "wb") as fp:
                fp.write(z.read(member))
        return local
    safe = path.split("://", 1)[-1].replace("/", "_")
    local = os.path.join(CACHE, safe)
    if not os.path.exists(local):
        url = path if path.startswith("http") else GOOGLE + path.replace("[", "%5B").replace("]", "%5D")
        tmp = local + ".part"
        urllib.request.urlretrieve(url, tmp)
        os.replace(tmp, local)
    return local


def otf_to_ttf(f: TTFont) -> TTFont:
    """Font OpenType-CFF (mis. TeX Gyre) -> TrueType (glyf), supaya bisa diskala seperti font lain."""
    import io
    from fontTools.pens.cu2quPen import Cu2QuPen
    from fontTools.pens.ttGlyphPen import TTGlyphPen
    from fontTools.ttLib import newTable
    order = f.getGlyphOrder()
    gs = f.getGlyphSet()
    glyphs = {}
    for name in order:
        pen = TTGlyphPen(gs)
        gs[name].draw(Cu2QuPen(pen, 1.0, reverse_direction=True))
        glyphs[name] = pen.glyph()
    f["loca"] = newTable("loca")
    f["glyf"] = glyf = newTable("glyf")
    glyf.glyphOrder = order
    glyf.glyphs = glyphs
    del f["CFF "]
    for tag in ("VORG",):
        if tag in f:
            del f[tag]
    maxp = f["maxp"] = newTable("maxp")
    maxp.tableVersion = 0x00010000
    for attr in ("maxZones", "maxTwilightPoints", "maxStorage", "maxFunctionDefs", "maxInstructionDefs",
                 "maxStackElements", "maxSizeOfInstructions", "maxComponentElements"):
        setattr(maxp, attr, 1 if attr == "maxZones" else 0)
    post = f["post"]
    post.formatType, post.extraNames, post.mapping, post.glyphOrder = 2.0, [], {}, order
    f["head"].glyphDataFormat = 0
    f.sfntVersion = "\000\001\000\000"
    buf = io.BytesIO()
    f.save(buf)
    buf.seek(0)
    return TTFont(buf)


def load_base(spec: str) -> TTFont:
    """'ofl/x/X[wght].ttf@700' -> TTFont statis (font variabel dijadikan satu ketebalan)."""
    path, _, weight = spec.rpartition("@") if spec.rsplit("@", 1)[-1].isdigit() else (spec, "", "")
    f = TTFont(fetch(path))
    if "CFF " in f:
        f = otf_to_ttf(f)
    if "fvar" in f:
        axes = {a.axisTag: a.defaultValue for a in f["fvar"].axes}
        if weight:
            axes["wght"] = float(weight)
        if "wdth" in axes:
            axes["wdth"] = 100.0
        f = instancer.instantiateVariableFont(f, axes)
    return f


def ref_path(ref: str, style: str = "Regular"):
    """File font asli untuk gaya tertentu (mis. 'Tw Cen MT Bold Italic.ttf', 'Consolab.ttf'), atau None."""
    kind, _, name = ref.partition(":")
    folder = REF_DIRS[kind]
    stem, ext = os.path.splitext(name)
    files = {f.lower(): f for f in os.listdir(folder)}
    suffixes = {"Regular": [""], "Bold": [" Bold", "b", "bd"], "Italic": [" Italic", "i", "IT"],
                "BoldItalic": [" Bold Italic", "z", "bi", "BI"]}[style]
    for suf in suffixes:
        for cand in (stem + suf + ext, stem + suf + ".ttf"):
            if cand.lower() in files:
                return os.path.join(folder, files[cand.lower()])
    if style == "Regular":
        raise FileNotFoundError(ref)
    return None


def text_width(f: TTFont, text: str = CORPUS) -> float:
    cmap, hmtx, upm = f.getBestCmap(), f["hmtx"], f["head"].unitsPerEm
    return sum(hmtx[cmap.get(ord(c), cmap[32])][0] for c in text) / upm


# ---------- Ukur (Mac dengan font asli) ----------
def ukur():
    spec = json.load(open(SPEC))
    target = spec["target_ratio"]
    all_kern = {}
    for item in spec["fonts"]:
        ref = TTFont(ref_path(item["ref"]), fontNumber=0)
        text = "0" if item.get("mono") else CORPUS
        want = 1.0 if item.get("mono") else item.get("target_ratio", target)
        scales, advances, kerns, notes = {}, {}, {}, []
        for style, base_spec in item["styles"].items():
            # Gaya tanpa file asli dibuat Office secara sintetis dari gaya terdekat (tanpa mengubah lebar):
            # tebal-miring dari Bold (bila ada) atau Italic; miring/tebal dari Regular.
            rp = (item.get("ref_styles") or {}).get(style)
            rp = ref_path(rp) if rp else ref_path(item["ref"], style)
            if not rp and style == "BoldItalic":
                rp = ref_path(item["ref"], "Bold") or ref_path(item["ref"], "Italic")
            ref_style = TTFont(rp, fontNumber=0) if rp else ref
            ratio = text_width(load_base(base_spec), text) / text_width(ref_style, text)
            scales[style] = round(want / ratio, 4)
            advances[style] = ref_advances(ref_style)
            kerns[style] = ref_kerning(ref_style)
            notes.append(f"{style} {ratio*100:5.1f}%{'' if rp else '*'}")
        upm = ref["head"].unitsPerEm
        h, o = ref["hhea"], ref["OS/2"]
        item["ukuran"] = {
            "scale_x": scales,
            "advance": advances,
            "hhea": [round(h.ascent / upm, 4), round(-h.descent / upm, 4), round(h.lineGap / upm, 4)],
            "typo": [round(o.sTypoAscender / upm, 4), round(-o.sTypoDescender / upm, 4), round(o.sTypoLineGap / upm, 4)],
            "win": [round(o.usWinAscent / upm, 4), round(o.usWinDescent / upm, 4)],
            "use_typo": bool(o.fsSelection & (1 << 7)),
        }
        all_kern[item["family"]] = kerns
        print(f"{(item['alias'] or [item['family']])[0]:24s} lebar font dasar: " + " | ".join(notes)
              + f" | kerning {sum(len(k) for k in kerns.values())} pasang")
    with open(SPEC, "w") as fp:
        json.dump(spec, fp, indent=1, ensure_ascii=False)
        fp.write("\n")
    import gzip
    with gzip.open(KERN_FILE, "wt", encoding="utf-8") as fp:
        json.dump(all_kern, fp, separators=(",", ":"), sort_keys=True)


# ---------- Buat ----------
def condense(f: TTFont, sx: float):
    """Skala horizontal semua huruf. Hinting dibuang (tidak berguna untuk PDF, rusak bila diskala)."""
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
        hmtx[name] = (round(hmtx[name][0] * sx), 0)
    for name in f.getGlyphOrder():
        g = glyf[name]
        g.recalcBounds(glyf)
        hmtx[name] = (hmtx[name][0], getattr(g, "xMin", 0))
    for tag in ("fpgm", "prep", "cvt ", "hdmx", "LTSH", "VDMX", "gasp"):
        if tag in f:
            del f[tag]
    f["OS/2"].xAvgCharWidth = round(f["OS/2"].xAvgCharWidth * sx)
    if "kern" in f:
        for table in f["kern"].kernTables:
            for pair in table.kernTable:
                table.kernTable[pair] = round(table.kernTable[pair] * sx)
    if "GPOS" in f:
        seen = set()

        def walk(obj):
            if obj is None or id(obj) in seen:
                return
            seen.add(id(obj))
            if isinstance(obj, list):
                for x in obj:
                    walk(x)
            elif type(obj).__name__ == "ValueRecord":
                for attr in ("XAdvance", "XPlacement"):
                    if hasattr(obj, attr):
                        setattr(obj, attr, round(getattr(obj, attr) * sx))
            elif type(obj).__name__ == "Anchor":
                obj.XCoordinate = round(obj.XCoordinate * sx)
            elif hasattr(obj, "__dict__") and type(obj).__module__.endswith("otTables"):
                for v in vars(obj).values():
                    if isinstance(v, list) or hasattr(v, "__dict__"):
                        walk(v)
        walk(f["GPOS"].table)


def match_advances(f: TTFont, table: dict, factor: float):
    """Jarak maju tiap huruf = lebar huruf asli x factor.
    Bentuk huruf diletakkan di tengah ruang barunya; huruf yang jauh lebih lebar dari aslinya
    (mis. '&' miring yang berhias) dirampingkan sendiri agar tidak menabrak huruf sebelahnya."""
    cmap, hmtx, upm, glyf = f.getBestCmap(), f["hmtx"], f["head"].unitsPerEm, f["glyf"]
    want = {}
    for cp_hex, adv in table.items():
        glyph = cmap.get(int(cp_hex, 16))
        if glyph:
            w = round(adv * upm / 1000 * factor)
            want[glyph] = min(w, want.get(glyph, w))
    shift = {}
    order = f.getGlyphOrder()
    for name in order:                        # 1. huruf sederhana
        g = glyf[name]
        if g.isComposite() or name not in want:
            continue
        old, new = hmtx[name][0], want[name]
        eff = old
        if g.numberOfContours > 0 and old > 0:
            r = new / old
            if r < 0.97:
                g.coordinates.scale((r, 1))
                g.coordinates.toInt()
                eff = old * r
            dx = round((new - eff) / 2)
            g.coordinates.translate((dx, 0))
            shift[name] = dx
        hmtx[name] = (new, hmtx[name][1])
    for name in order:                        # 2. huruf gabungan (mis. huruf beraksen)
        g = glyf[name]
        if not g.isComposite():
            continue
        old = hmtx[name][0]
        new = want.get(name, old)
        dx = round((new - old) / 2)
        for comp in g.components:
            comp.x += dx - shift.get(comp.glyphName, 0)
        hmtx[name] = (new, hmtx[name][1])
    for name in order:
        g = glyf[name]
        g.recalcBounds(glyf)
        hmtx[name] = (hmtx[name][0], getattr(g, "xMin", 0))


def set_vertical(f: TTFont, m: dict):
    """Salin metrik vertikal font asli apa adanya. Word menghitung spasi tunggal dari hhea
    (ascender + descender + lineGap), sama seperti LibreOffice, sehingga tinggi baris ikut sama."""
    upm = f["head"].unitsPerEm
    h, o = f["hhea"], f["OS/2"]
    h.ascent, h.descent, h.lineGap = round(m["hhea"][0] * upm), -round(m["hhea"][1] * upm), round(m["hhea"][2] * upm)
    o.sTypoAscender, o.sTypoDescender, o.sTypoLineGap = (round(m["typo"][0] * upm), -round(m["typo"][1] * upm),
                                                         round(m["typo"][2] * upm))
    o.usWinAscent, o.usWinDescent = round(m["win"][0] * upm), round(m["win"][1] * upm)
    if m["use_typo"]:
        o.fsSelection |= 1 << 7
    else:
        o.fsSelection &= ~(1 << 7)


def apply_kerning(f: TTFont, pairs: dict):
    """Ganti kerning & fitur tipografi font dasar dengan kerning font asli saja.
    GSUB (ligatur fi/fl, alternatif kontekstual) dibuang: Word/PowerPoint tidak memakainya secara bawaan."""
    from fontTools.feaLib.builder import addOpenTypeFeaturesFromString
    for tag in ("GSUB", "GPOS", "kern", "GDEF", "morx", "kerx"):
        if tag in f:
            del f[tag]
    if not pairs:
        return
    cmap, upm = f.getBestCmap(), f["head"].unitsPerEm
    rules = {}
    for key, v in pairs.items():
        l, r = (int(x, 16) for x in key.split(","))
        gl, gr = cmap.get(l), cmap.get(r)
        val = round(v * upm / 1000)
        if gl and gr and val:
            rules[(gl, gr)] = val
    fea = ["languagesystem DFLT dflt;", "languagesystem latn dflt;", "feature kern {"]
    fea += [f"  pos \\{a} \\{b} {v};" for (a, b), v in sorted(rules.items())]
    fea.append("} kern;")
    addOpenTypeFeaturesFromString(f, "\n".join(fea))


def rename(f: TTFont, family: str, style: str):
    sub, weight, italic = STYLE_INFO[style]
    ps = family.replace(" ", "") + "-" + style
    name = f["name"]
    name.names = [r for r in name.names if r.nameID not in (1, 2, 3, 4, 6, 16, 17, 21, 22, 25)]
    for nid, val in ((1, family), (2, sub), (3, ps + ";pengganti"), (4, f"{family} {sub}"), (6, ps)):
        name.setName(val, nid, 3, 1, 0x409)
        name.setName(val, nid, 1, 0, 0)
    o = f["OS/2"]
    o.usWeightClass = weight
    o.fsSelection &= ~0b1100001            # ITALIC, BOLD, REGULAR
    o.fsSelection |= (1 if italic else 0) | (0b100000 if weight >= 700 else 0)
    if not italic and weight < 700:
        o.fsSelection |= 0b1000000
    f["head"].macStyle = (1 if weight >= 700 else 0) | (2 if italic else 0)
    for tag in ("STAT", "meta", "DSIG"):
        if tag in f:
            del f[tag]
    return ps


def buat(out_dir: str):
    import gzip
    spec = json.load(open(SPEC))
    with gzip.open(KERN_FILE, "rt", encoding="utf-8") as fp:
        all_kern = json.load(fp)
    os.makedirs(out_dir, exist_ok=True)
    aliases = []
    for item in spec["fonts"]:
        m = item.get("ukuran")
        if not m:
            raise SystemExit(f"{item['family']}: belum diukur, jalankan 'ukur' dulu di Mac")
        for style, base in item["styles"].items():
            f = load_base(base)
            condense(f, m["scale_x"][style])
            match_advances(f, m["advance"][style], 1.0 if item.get("mono") else item.get("advance_factor", spec["advance_factor"]))
            set_vertical(f, m)
            apply_kerning(f, all_kern.get(item["family"], {}).get(style, {}))
            ps = rename(f, item["family"], style)
            f.save(os.path.join(out_dir, ps + ".ttf"))
        aliases += [(a, item["family"]) for a in item["alias"]]
        print(f"{item['family']:28s} {len(item['styles'])} gaya")
    lines = ['<?xml version="1.0"?>', '<!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">',
             "<!-- DIBUAT OTOMATIS oleh deploy/fonts/pengganti.py dari pengganti.json. Jangan diedit manual. -->",
             "<fontconfig>"]
    for alias, family in aliases:
        lines.append(f'  <alias binding="same"><family>{escape(alias)}</family>'
                     f'<accept><family>{escape(family)}</family></accept></alias>')
    lines.append("</fontconfig>")
    with open(os.path.join(out_dir, "31-office-pengganti-otomatis.conf"), "w") as fp:
        fp.write("\n".join(lines) + "\n")
    # Lisensi tiap font dasar ikut disertakan (syarat OFL/GUST/Bitstream Vera)
    for it in spec["fonts"]:
        if it.get("license"):
            with open(fetch(it["license"]), "rb") as src, \
                    open(os.path.join(out_dir, "LISENSI-" + it["family"].replace(" ", "") + ".txt"), "wb") as dst:
                dst.write(src.read())
    for folder in sorted({os.path.dirname(b.partition("@")[0]) for it in spec["fonts"] for b in it["styles"].values()
                          if not b.startswith(("http", "zip:")) and not b.startswith("ofl/tinos/")}):
        try:
            lic = fetch(folder + "/OFL.txt")
            with open(lic, "rb") as src, open(os.path.join(out_dir, "LISENSI-" + folder.split("/")[-1] + ".txt"), "wb") as dst:
                dst.write(src.read())
        except OSError as e:
            print(f"Peringatan: lisensi {folder} tidak terunduh ({e})")
    print(f"Selesai: {out_dir}")


# ---------- Font asli (tanpa diubah ukurannya) ----------
ASLI_WEIGHTS = (300, 400, 500, 600, 700, 800)
SELAWIK = "https://github.com/microsoft/Selawik/releases/download/1.01/Selawik_Release.zip"


WEIGHT_NAMES = {100: "Thin", 200: "ExtraLight", 300: "Light", 400: "Regular", 500: "Medium",
                600: "SemiBold", 700: "Bold", 800: "ExtraBold", 900: "Black"}


def name_static(f: TTFont, weight: int, italic: bool):
    """Nama untuk satu ketebalan dari font variabel (pola nama Google Fonts statis)."""
    name = f["name"]
    family = name.getDebugName(16) or name.getDebugName(1)
    wname = WEIGHT_NAMES.get(int(weight), str(int(weight)))
    sub = ("" if wname == "Regular" and italic else wname) + (" Italic" if italic else "")
    sub = sub.strip() or "Regular"
    ribbi = wname in ("Regular", "Bold")
    fam1 = family if ribbi else f"{family} {wname}"
    sub1 = ("Bold " if wname == "Bold" else "") + ("Italic" if italic else ("" if wname == "Bold" else "Regular"))
    ps = family.replace(" ", "") + "-" + sub.replace(" ", "")
    name.names = [r for r in name.names if r.nameID not in (1, 2, 3, 4, 6, 16, 17, 21, 22, 25)]
    for nid, val in ((1, fam1), (2, sub1.strip()), (3, ps), (4, f"{family} {sub}"), (6, ps), (16, family), (17, sub)):
        name.setName(val, nid, 3, 1, 0x409)
    f["OS/2"].usWeightClass = int(weight)


def asli(out_dir: str):
    """Font Google populer dengan nama aslinya. Font variabel dijadikan statis per ketebalan, karena
    LibreOffice lebih andal dengan font statis saat ekspor PDF."""
    spec = json.load(open(SPEC))
    os.makedirs(out_dir, exist_ok=True)
    count = 0
    for fam in spec["asli"]:
        for fn in fam["files"]:
            src = fetch(f"{fam['dir']}/{fn}")
            f = TTFont(src)
            if "fvar" not in f:
                if not os.path.exists(os.path.join(out_dir, fn)):
                    f.save(os.path.join(out_dir, fn))
                count += 1
                continue
            axes = {a.axisTag: (a.minValue, a.defaultValue, a.maxValue) for a in f["fvar"].axes}
            lo, _d, hi = axes["wght"]
            for w in [w for w in ASLI_WEIGHTS if lo <= w <= hi] or [axes["wght"][1]]:
                loc = {tag: (100.0 if tag == "wdth" and mn <= 100 <= mx else d) for tag, (mn, d, mx) in axes.items()}
                loc["wght"] = float(w)
                try:
                    inst = instancer.instantiateVariableFont(TTFont(src), loc, updateFontNames=True)
                except ValueError:      # tabel STAT tidak lengkap: beri nama sendiri
                    inst = instancer.instantiateVariableFont(TTFont(src), loc)
                    name_static(inst, w, "Italic" in fn)
                ps = inst["name"].getDebugName(6) or f"{fn.split('[')[0]}-{w}"
                inst.save(os.path.join(out_dir, ps + ".ttf"))
                count += 1
        try:
            lic = fetch(f"{fam['dir']}/OFL.txt" if fam["dir"].startswith("ofl/") else f"{fam['dir']}/LICENSE.txt")
            with open(lic, "rb") as a, open(os.path.join(out_dir, "LISENSI-" + fam["dir"].split("/")[-1] + ".txt"), "wb") as b:
                b.write(a.read())
        except OSError:
            pass
    # Selawik: font terbuka buatan Microsoft yang ukurannya sama dengan Segoe UI
    import io
    import zipfile
    zpath = os.path.join(CACHE, "Selawik_Release.zip")
    if not os.path.exists(zpath):
        urllib.request.urlretrieve(SELAWIK, zpath)
    with zipfile.ZipFile(zpath) as z:
        for n in z.namelist():
            base = os.path.basename(n)
            if base.lower().endswith(".ttf") or base.upper().startswith("LICENSE"):
                with open(os.path.join(out_dir, ("LISENSI-selawik.txt" if not base.lower().endswith(".ttf") else base)), "wb") as fp:
                    fp.write(z.read(n))
                count += base.lower().endswith(".ttf")
    print(f"{count} file font asli di {out_dir}")


if __name__ == "__main__":
    if len(sys.argv) >= 2 and sys.argv[1] == "ukur":
        ukur()
    elif len(sys.argv) >= 3 and sys.argv[1] == "buat":
        buat(sys.argv[2])
    elif len(sys.argv) >= 3 and sys.argv[1] == "asli":
        asli(sys.argv[2])
    else:
        print(__doc__)
