#!/usr/bin/env python3
"""Narasi ElevenLabs (suara Callum, eleven_multilingual_v2) untuk video fitur 3D.
Tiap baris naskah ditaruh pada waktu mulai yang SAMA dengan timing.json lama (render 3D mengikuti waktu itu);
baris yang lebih panjang dari jatahnya dipercepat sedikit (maks 1,12x).
Kunci: ~/.config/liliya/elevenlabs-key. Keluaran: out/narasi.wav + out/timing.json (cadangan versi edge: *_edge.*)
  python3 promo3d/tts_eleven.py"""
import json, os, shutil, subprocess, urllib.request
D = os.path.dirname(os.path.abspath(__file__)); OUT = os.path.join(D, "out"); EL = os.path.join(OUT, "eleven"); os.makedirs(EL, exist_ok=True)
VOICE = os.environ.get("EL_VOICE", "N2lVS1w4EtoT3dr4eOWO")  # Callum
KEY = open(os.path.expanduser("~/.config/liliya/elevenlabs-key")).read().strip()
if not os.path.exists(os.path.join(OUT, "timing_edge.json")):
    shutil.copy(os.path.join(OUT, "timing.json"), os.path.join(OUT, "timing_edge.json"))
    shutil.copy(os.path.join(OUT, "narasi.wav"), os.path.join(OUT, "narasi_edge.wav"))
LAMA = json.load(open(os.path.join(OUT, "timing_edge.json")))
lines = [l.strip() for l in open(os.path.join(D, "naskah.txt")) if l.strip()]
assert len(lines) == len(LAMA["baris"])

def dur(f): return float(subprocess.check_output(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", f]))
T, filt, ins = [], [], []
for i, l in enumerate(lines):
    mp3 = os.path.join(EL, f"l{i:02d}.mp3")
    if not os.path.exists(mp3):
        req = urllib.request.Request(f"https://api.elevenlabs.io/v1/text-to-speech/{VOICE}", method="POST",
                                     headers={"xi-api-key": KEY, "Content-Type": "application/json"},
                                     data=json.dumps({"text": l, "model_id": "eleven_multilingual_v2",
                                                      "voice_settings": {"stability": 0.45, "similarity_boost": 0.8, "style": 0.2}}).encode())
        open(mp3, "wb").write(urllib.request.urlopen(req).read())
    wav = mp3[:-4] + ".wav"
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-i", mp3, "-af",
                    "silenceremove=start_periods=1:start_threshold=-45dB,areverse,silenceremove=start_periods=1:start_threshold=-45dB,areverse",
                    "-ar", "48000", "-ac", "1", wav], check=True)
    d = dur(wav); t0 = LAMA["baris"][i]["t0"]
    jatah = (LAMA["baris"][i + 1]["t0"] if i + 1 < len(lines) else LAMA["durasi"] - 0.3) - t0 - 0.15
    tempo = min(1.12, max(1.0, d / jatah))
    if tempo > 1.0:
        subprocess.run(["ffmpeg", "-y", "-v", "error", "-i", wav, "-af", f"atempo={tempo:.4f}", wav + ".t.wav"], check=True)
        os.replace(wav + ".t.wav", wav); d = dur(wav)
    kata = l.split(); tot = sum(len(k) + 2 for k in kata); a = t0; kw = []
    for k in kata:
        b = a + d * (len(k) + 2) / tot; kw.append([round(a, 3), round(b, 3), k]); a = b
    T.append({"t0": t0, "t1": round(t0 + d, 3), "teks": l, "kata": kw})
    print(f"{i:2d} {d:5.2f}s jatah {jatah:5.2f}s tempo {tempo:.2f}{'  LEBIH' if d > jatah + 0.01 else ''}")
    ins += ["-i", wav]; filt.append(f"[{i}:a]adelay={int(t0 * 1000)}:all=1[a{i}]")
fc = ";".join(filt) + ";" + "".join(f"[a{i}]" for i in range(len(lines))) + f"amix=inputs={len(lines)}:normalize=0,apad,atrim=0:{LAMA['durasi']}[o]"
subprocess.run(["ffmpeg", "-y", "-v", "error", *ins, "-filter_complex", fc, "-map", "[o]", "-ar", "48000", "-ac", "1", os.path.join(OUT, "narasi.wav")], check=True)
json.dump({"durasi": LAMA["durasi"], "baris": T}, open(os.path.join(OUT, "timing.json"), "w"), ensure_ascii=False, indent=1)
print("narasi Callum siap")
