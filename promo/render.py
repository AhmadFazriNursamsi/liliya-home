#!/usr/bin/env python3
"""Render video promosi Liliya (promo.html) jadi MP4 1080x1920 30 fps.
  uv run --with playwright==1.55.0 --with numpy promo/render.py            # video penuh
  uv run --with playwright==1.55.0 --with numpy promo/render.py 3 12 40    # cuplikan PNG di detik tertentu
Frame JPEG dialirkan ke ffmpeg. Audio: narasi (tts.py) + musik latar sintetis + efek suara sintetis, -14 LUFS.
Keluaran: promo/out/Liliya-promo.mp4"""
import json, os, subprocess, sys, wave
import numpy as np
from playwright.sync_api import sync_playwright

D = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(D, 'out')
FPS = 30
SR = 48000
timing = json.load(open(os.path.join(OUT, 'timing.json')))
cek = [a for a in sys.argv[1:] if not a.startswith('--')]

SFX = {
    'tick': "aevalsrc='0.7*sin(2*PI*1800*t)*exp(-80*t)':d=0.06",
    'pop': "aevalsrc='0.8*sin(2*PI*(500+1800*t)*t)*exp(-22*t)':d=0.15",
    'boing': "aevalsrc='0.6*sin(2*PI*(220+80*sin(2*PI*12*t))*t)*exp(-3*t)':d=0.6",
    'whoosh': "anoisesrc=d=0.32:c=pink:a=0.7,bandpass=f=1500:w=1200,afade=t=in:d=0.16,afade=t=out:st=0.16:d=0.16",
    'wus': "anoisesrc=d=0.25:c=pink:a=0.6,bandpass=f=2500:w=1500,afade=t=in:d=0.1,afade=t=out:st=0.1:d=0.15",
    'ding': "aevalsrc='0.4*sin(2*PI*1320*t)*exp(-4*t)+0.25*sin(2*PI*1980*t)*exp(-5*t)':d=1.2",
    'klak': "aevalsrc='0.9*sin(2*PI*160*t)*exp(-40*t)+0.5*sin(2*PI*900*t)*exp(-70*t)':d=0.2",
    'lonceng': "aevalsrc='0.4*sin(2*PI*880*t)*exp(-2.5*t)+0.3*sin(2*PI*1320*t)*exp(-3*t)+0.15*sin(2*PI*2200*t)*exp(-4*t)':d=1.8",
    'kaching': "aevalsrc='0.5*sin(2*PI*2600*t)*exp(-6*t)+0.4*sin(2*PI*3900*t)*exp(-7*t)+0.6*sin(2*PI*150*t)*exp(-40*t)':d=1.0",
    'ringhp': "aevalsrc='0.35*sin(2*PI*if(lt(mod(t,0.5),0.25),1046,1318)*t)*exp(-8*mod(t,0.25))':d=1.0",
}


def sfx_lib():
    d = os.path.join(OUT, 'sfx')
    os.makedirs(d, exist_ok=True)
    for k, spec in SFX.items():
        f = os.path.join(d, k + '.wav')
        if not os.path.exists(f):
            subprocess.run(['ffmpeg', '-y', '-v', 'error', '-f', 'lavfi', '-i', spec, '-ar', str(SR), '-ac', '1', f], check=True)
    return d


def bgm(dur, path):
    """Musik latar ceria sintetis: petikan ala ukulele (Karplus-Strong) + bas, 104 BPM, C-G-Am-F."""
    bpm = 104
    beat = 60 / bpm
    n = int((dur + 1) * SR)
    y = np.zeros(n)
    rng = np.random.default_rng(7)

    def pluck(f, t0, amp, dec=0.996, ln=1.2):
        L = int(SR / f)
        buf = rng.uniform(-1, 1, L)
        m = int(ln * SR)
        out = np.zeros(m)
        for i in range(m):
            out[i] = buf[i % L]
            buf[i % L] = dec * 0.5 * (buf[i % L] + buf[(i + 1) % L])
        s = int(t0 * SR)
        e = min(n, s + m)
        y[s:e] += amp * out[:e - s]

    chords = [(261.6, 329.6, 392.0), (196.0, 246.9, 392.0), (220.0, 261.6, 329.6), (174.6, 220.0, 349.2)]
    bass = [130.8, 98.0, 110.0, 87.3]
    pat = [0, 1, 2, 1, 0, 2, 1, 2]           # urutan petikan nada akor tiap setengah ketukan
    t, bar = 0.0, 0
    while t < dur:
        ch = chords[bar % 4]
        for k in range(8):
            pluck(ch[pat[k]] * (2 if k in (3, 7) else 1), t + k * beat / 2, 0.16 if k % 2 == 0 else 0.11, ln=0.9)
        for k in (0, 2):
            tt = t + k * beat * 2
            s = int(tt * SR)
            m = int(beat * 1.8 * SR)
            e = min(n, s + m)
            tv = np.arange(e - s) / SR
            y[s:e] += 0.22 * np.sin(2 * np.pi * bass[bar % 4] * tv) * np.exp(-2.2 * tv)
        t += beat * 4
        bar += 1
    # fade masuk/keluar
    fi, fo = int(1.0 * SR), int(2.5 * SR)
    y[:fi] *= np.linspace(0, 1, fi)
    end = int(dur * SR)
    y[end - fo:end] *= np.linspace(1, 0, fo)
    y[end:] = 0
    y = y[:end]
    y = y / (np.abs(y).max() + 1e-9) * 0.8
    with wave.open(path, 'wb') as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        w.writeframes((y * 32767).astype('<i2').tobytes())


def sfx_track(cues, dur, dst, d):
    ins, fc = [], []
    for j, (t, nm, v) in enumerate(cues):
        ins += ['-i', os.path.join(d, nm + '.wav')]
        fc.append(f'[{j}:a]volume={v},adelay={int(max(0, t) * 1000)}:all=1[c{j}]')
    fc.append(''.join(f'[c{j}]' for j in range(len(cues))) + f'amix=inputs={len(cues)}:duration=longest:normalize=0,apad=whole_dur={dur:.2f}[o]')
    subprocess.run(['ffmpeg', '-y', '-v', 'error', *ins, '-filter_complex', ';'.join(fc), '-map', '[o]', '-t', f'{dur:.2f}', '-ar', str(SR), dst], check=True)


with sync_playwright() as p:
    b = p.chromium.launch(args=['--autoplay-policy=no-user-gesture-required', '--font-render-hinting=none'])
    pg = b.new_page(viewport={'width': 540, 'height': 960}, device_scale_factor=2)
    pg.goto('file://' + os.path.join(D, 'promo.html'))
    pg.evaluate('ready()')
    dur = pg.evaluate(f'init({json.dumps(timing)})')
    if cek:
        for s in cek:
            pg.evaluate(f'seek({float(s)})')
            f = os.path.join(OUT, f'cek_{float(s):05.1f}.png')
            pg.screenshot(path=f)
            print(f)
        b.close()
        sys.exit()
    cues = pg.evaluate('sfxCues()')
    n = int(dur * FPS)
    raw = os.path.join(OUT, 'anim.mp4')
    ff = subprocess.Popen(['ffmpeg', '-y', '-v', 'error', '-f', 'image2pipe', '-framerate', str(FPS), '-c:v', 'mjpeg', '-i', '-',
                           '-c:v', 'libx264', '-preset', 'veryfast', '-crf', '18', '-pix_fmt', 'yuv420p', raw], stdin=subprocess.PIPE)
    for i in range(n):
        pg.evaluate(f'seek({i / FPS})')
        ff.stdin.write(pg.screenshot(type='jpeg', quality=92))
        if i % 300 == 0:
            print(f'frame {i}/{n}', flush=True)
    ff.stdin.close()
    ff.wait()
    b.close()

d = sfx_lib()
sfxw = os.path.join(OUT, 'sfx.wav')
sfx_track(cues, dur, sfxw, d)
bg = os.path.join(OUT, 'bgm.wav')
bgm(dur, bg)
final = os.path.join(OUT, 'Liliya-promo.mp4')
subprocess.run(['ffmpeg', '-y', '-v', 'error', '-i', raw, '-i', os.path.join(OUT, 'narasi.wav'), '-i', bg, '-i', sfxw,
                '-filter_complex',
                '[1:a]volume=1.0,apad[n];[2:a]volume=0.22[m];[3:a]volume=0.8[s];[n][m][s]amix=inputs=3:duration=first:normalize=0,loudnorm=I=-14:TP=-1.5:LRA=11[a]',
                '-map', '0:v', '-map', '[a]', '-c:v', 'copy', '-c:a', 'aac', '-b:a', '192k', '-ar', str(SR), '-shortest', final], check=True)
print('SELESAI', final)
