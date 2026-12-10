#!/usr/bin/env python3
"""Narasi video promosi Liliya: satu baris naskah.txt = satu adegan. edge-tts (id-ID-GadisNeural).
Keluaran: out/narasi.wav + out/timing.json {durasi, baris:[{t0,t1,teks,kata:[[t0,t1,kata],...]}]}.
  python3 promo/tts.py            (env TTS_RATE / TTS_VOICE bila perlu)"""
import json, os, subprocess
D = os.path.dirname(os.path.abspath(__file__))
out = os.path.join(D, 'out')
os.makedirs(out, exist_ok=True)
lines = [l.strip() for l in open(os.path.join(D, 'naskah.txt')) if l.strip()]
JEDA, segs, T, t = 0.45, [], [], 0.6
sil0 = os.path.join(out, 'sil0.wav')
subprocess.run(['ffmpeg', '-y', '-v', 'error', '-f', 'lavfi', '-i', 'anullsrc=r=48000:cl=mono', '-t', str(t), sil0], check=True)
segs.append(sil0)
for i, l in enumerate(lines):
    mp3 = os.path.join(out, f'l{i:02d}.mp3')
    if not os.path.exists(mp3):
        subprocess.run(['uvx', 'edge-tts', '-v', os.environ.get('TTS_VOICE', 'id-ID-GadisNeural'),
                        '--rate=' + os.environ.get('TTS_RATE', '+6%'), '-t', l, '--write-media', mp3], check=True, capture_output=True)
    wav = mp3[:-4] + '.wav'
    subprocess.run(['ffmpeg', '-y', '-v', 'error', '-i', mp3, '-af',
                    'silenceremove=start_periods=1:start_threshold=-45dB,areverse,silenceremove=start_periods=1:start_threshold=-45dB,areverse',
                    '-ar', '48000', '-ac', '1', wav], check=True)
    d = float(subprocess.check_output(['ffprobe', '-v', 'error', '-show_entries', 'format=duration', '-of', 'csv=p=0', wav]))
    kata = l.split(); tot = sum(len(k) + 2 for k in kata); a = t; kw = []
    for k in kata:
        b = a + d * (len(k) + 2) / tot; kw.append([round(a, 3), round(b, 3), k]); a = b
    T.append({'t0': round(t, 3), 't1': round(t + d, 3), 'teks': l, 'kata': kw})
    sil = os.path.join(out, f's{i:02d}.wav')
    subprocess.run(['ffmpeg', '-y', '-v', 'error', '-f', 'lavfi', '-i', 'anullsrc=r=48000:cl=mono', '-t', str(JEDA), sil], check=True)
    segs += [wav, sil]
    t += d + JEDA
lst = os.path.join(out, 'list.txt')
open(lst, 'w').writelines(f"file '{s}'\n" for s in segs)
subprocess.run(['ffmpeg', '-y', '-v', 'error', '-f', 'concat', '-safe', '0', '-i', lst, os.path.join(out, 'narasi.wav')], check=True)
json.dump({'durasi': round(t + 1.6, 2), 'baris': T}, open(os.path.join(out, 'timing.json'), 'w'), ensure_ascii=False, indent=1)
print(f'{len(lines)} baris, {t:.1f} dtk')
