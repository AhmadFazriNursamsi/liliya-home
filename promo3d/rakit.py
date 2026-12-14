#!/usr/bin/env python3
"""Rakit video fitur Liliya 1080x1920: render 3D (frame/f_####.png) + HP berisi rekaman layar asli (baris 1-10)
+ judul fitur di atas HP + teks kata di tengah (baris 0, 11, 12) + narasi + musik latar, -14 LUFS.
  uv run --with pillow python promo3d/rakit.py
Keluaran: promo3d/out/Liliya-fitur-3d.mp4"""
import json, os, re, subprocess
from PIL import Image, ImageDraw, ImageFilter, ImageFont

D = os.path.dirname(os.path.abspath(__file__)); OUT = os.path.join(D, "out"); TMP = os.path.join(OUT, "rakit"); os.makedirs(TMP, exist_ok=True)
TM = json.load(open(os.path.join(OUT, "timing.json"))); B = TM["baris"]
W, H, FPS = 1080, 1920, 24
DUR = TM["durasi"]
PINK = (242, 64, 108)
AB = "/System/Library/Fonts/Supplemental/Arial Black.ttf"
KLIP = {1: "klip/assistant.mp4", 2: "klip/home.mp4", 3: "klip/cctv.mp4", 4: "klip/router.mp4", 5: "klip/docs.mp4",
        6: "klip/unduh.mp4", 7: "klip/radio.mp4", 8: "klip/server.mp4", 9: "klip/hp.mp4", 10: "klip/ai.mp4"}
JUDUL = {1: "Asisten AI", 2: "Lampu Rumah", 3: "CCTV Pintar", 4: "Router & WiFi", 5: "Dokumen", 6: "Unduh Video",
         7: "Radio", 8: "Server & Situs", 9: "Alat HP", 10: "AI Studio"}
SW, SH = 500, 1082                       # layar HP (rasio rekaman 824x1784)
BZ = 18                                  # tebal bingkai HP
PX, PY = (W - SW) // 2, 770              # posisi layar saat tampil
SLIDE = 0.45
TA, TZ = B[1]["t0"] - 0.1, B[11]["t0"] - 0.2   # HP tampil dari awal baris 1 s/d awal baris 11

def run(*a): subprocess.run(["ffmpeg", "-v", "error", "-y", *a], check=True)

# 1) layar HP: potongan rekaman per baris, diulang bila kurang panjang, dirangkai jadi satu video
segs = []
for i in range(1, 11):
    t0 = TA if i == 1 else B[i]["t0"]; t1 = B[i + 1]["t0"] if i < 10 else TZ + SLIDE + 0.1
    seg = os.path.join(TMP, f"s{i:02d}.mp4"); segs.append(seg)
    run("-stream_loop", "-1", "-i", os.path.join(D, KLIP[i]), "-t", f"{t1 - t0:.3f}",
        "-vf", f"scale={SW}:{SH}:force_original_aspect_ratio=increase,crop={SW}:{SH}:0:0,fps={FPS},format=yuv420p",
        "-an", "-c:v", "libx264", "-crf", "16", seg)
lst = os.path.join(TMP, "layar.txt"); open(lst, "w").writelines(f"file '{s}'\n" for s in segs)
LAYAR = os.path.join(TMP, "layar.mp4"); run("-f", "concat", "-safe", "0", "-i", lst, "-c", "copy", LAYAR)

# 2) bingkai HP (transparan di layar) + bayangan
bz = Image.new("RGBA", (SW + 2 * BZ + 80, SH + 2 * BZ + 80), (0, 0, 0, 0))
sh = Image.new("RGBA", bz.size, (0, 0, 0, 0)); ImageDraw.Draw(sh).rounded_rectangle((40, 52, 40 + SW + 2 * BZ, 52 + SH + 2 * BZ), 70, fill=(0, 0, 0, 150))
bz = Image.alpha_composite(bz, sh.filter(ImageFilter.GaussianBlur(22)))
d = ImageDraw.Draw(bz); d.rounded_rectangle((40, 40, 40 + SW + 2 * BZ, 40 + SH + 2 * BZ), 70, fill=(22, 22, 26, 255))
lubang = Image.new("L", bz.size, 0); ImageDraw.Draw(lubang).rounded_rectangle((40 + BZ, 40 + BZ, 40 + BZ + SW, 40 + BZ + SH), 52, fill=255)
bz.putalpha(Image.composite(Image.new("L", bz.size, 0), bz.getchannel("A"), lubang))
d = ImageDraw.Draw(bz); d.rounded_rectangle((40 + SW // 2 + BZ - 60, 40 + BZ + 12, 40 + SW // 2 + BZ + 60, 40 + BZ + 34), 11, fill=(10, 10, 12, 255))
BINGKAI = os.path.join(TMP, "bingkai.png"); bz.save(BINGKAI)
# sudut layar membulat: topeng untuk layar
tp = Image.new("L", (SW, SH), 0); ImageDraw.Draw(tp).rounded_rectangle((0, 0, SW, SH), 52, fill=255)
TOPENG = os.path.join(TMP, "topeng.png"); tp.save(TOPENG)

# 3) lapisan teks: judul fitur (baris 1-10) dan kata besar (baris 0, 11, 12)
f_judul, f_kata = ImageFont.truetype(AB, 64), ImageFont.truetype(AB, 100)
def gambar(judul=None, kata=None):
    im = Image.new("RGBA", (W, H), (0, 0, 0, 0)); d = ImageDraw.Draw(im)
    if judul:
        w = d.textlength(judul, font=f_judul); x0 = (W - w) / 2 - 46; y0 = PY - 150
        bay = Image.new("RGBA", (W, H), (0, 0, 0, 0)); ImageDraw.Draw(bay).rounded_rectangle((x0, y0 + 8, x0 + w + 92, y0 + 104), 50, fill=(0, 0, 0, 110))
        im = Image.alpha_composite(im, bay.filter(ImageFilter.GaussianBlur(10))); d = ImageDraw.Draw(im)
        d.rounded_rectangle((x0, y0, x0 + w + 92, y0 + 96), 48, fill=(*PINK, 255))
        d.text((x0 + 46, y0 + 6), judul, font=f_judul, fill=(255, 255, 255))
    if kata:
        w = d.textlength(kata, font=f_kata); x, y = (W - w) / 2, H * 0.47
        bay = Image.new("RGBA", (W, H), (0, 0, 0, 0)); ImageDraw.Draw(bay).text((x + 6, y + 10), kata, font=f_kata, fill=(0, 0, 0, 170))
        im = Image.alpha_composite(im, bay.filter(ImageFilter.GaussianBlur(9)))
        ImageDraw.Draw(im).text((x, y), kata, font=f_kata, fill=(255, 255, 255), stroke_width=7, stroke_fill=(60, 20, 35))
    return im
kosong = os.path.join(TMP, "kosong.png"); gambar().save(kosong)
urut, t, n = [], 0.0, 0
def tambah(img, dur):
    global n
    f = os.path.join(TMP, f"t{n:04d}.png"); img.save(f); urut.append((f, dur)); n += 1
for i, b in enumerate(B):
    if i in JUDUL:
        a = B[i]["t0"]; z = B[i + 1]["t0"]
        if a > t: urut.append((kosong, a - t))
        tambah(gambar(judul=JUDUL[i]), z - a); t = z
        continue
    for j, (a, z, k) in enumerate(b["kata"]):
        bersih = re.sub(r"[^\w-]", "", k)
        if not bersih: continue
        if a > t: urut.append((kosong, a - t))
        akhir = b["kata"][j + 1][0] if j + 1 < len(b["kata"]) else z + 0.15
        tambah(gambar(kata=bersih[0].upper() + bersih[1:]), akhir - a); t = akhir
urut.append((kosong, DUR - t + 1))
TEKS = os.path.join(TMP, "teks.txt")
with open(TEKS, "w") as fh:
    for f, dd in urut: fh.write(f"file '{f}'\nduration {dd:.3f}\n")
    fh.write(f"file '{kosong}'\n")

# 4) rakit
yexp = (f"if(lt(t,{TA}),{H},if(lt(t,{TA + SLIDE}),{H}-({H}-{PY})*sin((t-{TA})/{SLIDE}*PI/2),"
        f"if(lt(t,{TZ}),{PY},{PY}+({H}-{PY})*(1-cos((t-{TZ})/{SLIDE}*PI/2)))))")
fc = (f"[0:v]scale={W}:{H}:flags=lanczos,fps={FPS},tpad=stop_mode=clone:stop_duration=3[b];"
      f"[1:v]setpts=PTS+{TA}/TB,format=rgba[ly0];[2:v]format=gray,scale={SW}:{SH}[tp];[ly0][tp]alphamerge[ly];"
      f"[b][ly]overlay=x={PX}:y='{yexp}':eof_action=pass[b2];"
      f"[3:v]format=rgba[bz];[b2][bz]overlay=x={PX - BZ - 40}:y='{yexp}-{BZ + 40}':enable='between(t,{TA},{TZ + SLIDE})'[b3];"
      f"[4:v]format=rgba[tx];[b3][tx]overlay=0:0:eof_action=pass[v];"
      f"[6:a]volume=0.10,afade=out:st={DUR - 2:.2f}:d=2[m];[5:a][m]amix=inputs=2:duration=first:normalize=0,"
      f"apad,atrim=0:{DUR:.2f},loudnorm=I=-14:TP=-1.5:LRA=11[au]")
HASIL = os.path.join(OUT, "Liliya-fitur-3d.mp4")
run("-framerate", str(FPS), "-i", os.path.join(D, "frame", "f_%04d.png"), "-i", LAYAR, "-loop", "1", "-i", TOPENG,
    "-loop", "1", "-i", BINGKAI, "-f", "concat", "-safe", "0", "-i", TEKS,
    "-i", os.path.join(OUT, "narasi.wav"), "-stream_loop", "-1", "-i", os.path.join(D, "..", "promo", "out", "bgm.wav"),
    "-filter_complex", fc, "-map", "[v]", "-map", "[au]", "-t", f"{DUR:.2f}",
    "-c:v", "libx264", "-preset", "medium", "-crf", "18", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", HASIL)
print("SELESAI", HASIL)
