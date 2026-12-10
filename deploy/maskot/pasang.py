# Memasang hasil render Blender (deploy/maskot/out) ke tab Asisten Liliya.
#   python3 pasang.py <folder-out>
# Butuh: Pillow, cwebp. Menulis web/static/img/lili3d-*.webp dan mengganti <svg class="hero-face"> di web/index.html.
import json, os, subprocess, sys
from PIL import Image

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
SRC = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), 'out'))
IMG = os.path.join(ROOT, 'web', 'static', 'img')
c = json.load(open(os.path.join(SRC, 'coords.json')))
W, H = c['w'], c['h']
EXT = int(H * 0.24)          # bulu diperpanjang ke bawah (cermin) supaya seluruh lebar wajah muat di layar HP
HV = H + EXT
E = c['eyes']


def webp(src_png, name, crop=None, q=80):
    im = Image.open(src_png).convert('RGBA')
    if crop:
        im = im.crop(crop)
    tmp = os.path.join(SRC, f'_{name}.png')
    im.save(tmp)
    out = os.path.join(IMG, f'lili3d-{name}.webp')
    subprocess.run(['cwebp', '-quiet', '-q', str(q), '-alpha_q', '90', '-m', '6', tmp, '-o', out], check=True)
    print(name, os.path.getsize(out) // 1024, 'KB')
    return im.size


# Kelopak: cukup area sekitar mata (hemat ukuran)
x0 = int(max(0, min(e['cx'] - e['rx'] * 1.5 for e in E)))
x1 = int(min(W, max(e['cx'] + e['rx'] * 1.5 for e in E)))
y0 = int(max(0, min(e['cy'] - e['ry'] * 1.5 for e in E)))
y1 = int(min(H, max(e['cy'] + e['ry'] * 1.5 for e in E)))
fur = Image.open(os.path.join(SRC, 'fur.png')).convert('RGBA')
ext = Image.new('RGBA', (W, HV))
ext.paste(fur, (0, 0))
ext.paste(fur.crop((0, H - EXT, W, H)).transpose(Image.FLIP_TOP_BOTTOM), (0, H))
ext.save(os.path.join(SRC, 'fur-ext.png'))
webp(os.path.join(SRC, 'fur-ext.png'), 'fur', q=82)
webp(os.path.join(SRC, 'eyes.png'), 'eyes', q=88)
webp(os.path.join(SRC, 'closed.png'), 'lid', crop=(x0, y0, x1, y1), q=82)

V = '20261210_3d2'
K = W / 400


def eye(i, e):
    cx, cy, rx, ry = e['cx'], e['cy'], e['rx'], e['ry']
    pr = rx * 0.4
    gap = 7 * K
    ul = ry * 1.6                  # jari-jari kelopak (lebih lebar & datar dari mata)
    up_cy = cy - ry - gap - ul
    lo_cy = cy + ry + gap + ul
    return f'''<g class="eye" id="eye{i}" data-cx="{cx}" data-cy="{cy}" data-ry="{ry}">
<clipPath id="eyeClip{i}"><ellipse cx="{cx}" cy="{cy}" rx="{rx * 1.02:.1f}" ry="{ry * 1.02:.1f}"/></clipPath>
<clipPath id="upClip{i}"><ellipse class="lid up" cx="{cx}" cy="{up_cy:.1f}" rx="{rx * 2.2:.1f}" ry="{ul:.1f}"/></clipPath>
<clipPath id="loClip{i}"><ellipse class="lid lo" cx="{cx}" cy="{lo_cy:.1f}" rx="{rx * 2.2:.1f}" ry="{ul:.1f}"/></clipPath>
<g clip-path="url(#eyeClip{i})">
<image href="/static/img/lili3d-eyes.webp?v={V}" width="{W}" height="{H}"/>
<g class="pupil"><ellipse cx="{cx}" cy="{cy}" rx="{pr:.1f}" ry="{pr * 1.12:.1f}" fill="url(#pupilG)"/>
<ellipse cx="{cx - pr * 0.3:.1f}" cy="{cy - pr * 0.45:.1f}" rx="{pr * 0.3:.1f}" ry="{pr * 0.36:.1f}" fill="#fff"/>
<circle cx="{cx + pr * 0.35:.1f}" cy="{cy + pr * 0.4:.1f}" r="{pr * 0.1:.1f}" fill="#fff" opacity="0.75"/></g>
<image href="/static/img/lili3d-eyes.webp?v={V}" width="{W}" height="{H}" opacity="0.45" style="mix-blend-mode:screen"/>
<ellipse cx="{cx}" cy="{cy}" rx="{rx}" ry="{ry}" fill="url(#socket)"/>
<image href="/static/img/lili3d-lid.webp?v={V}" x="{x0}" y="{y0}" width="{x1 - x0}" height="{y1 - y0}" clip-path="url(#upClip{i})"/>
<image href="/static/img/lili3d-lid.webp?v={V}" x="{x0}" y="{y0}" width="{x1 - x0}" height="{y1 - y0}" clip-path="url(#loClip{i})"/>
<ellipse class="lid up" cx="{cx}" cy="{up_cy:.1f}" rx="{rx * 2.2:.1f}" ry="{ul:.1f}" fill="none" stroke="#7E1F33" stroke-opacity="0.55" stroke-width="{3 * K:.1f}"/>
<ellipse class="lid lo" cx="{cx}" cy="{lo_cy:.1f}" rx="{rx * 2.2:.1f}" ry="{ul:.1f}" fill="none" stroke="#7E1F33" stroke-opacity="0.35" stroke-width="{2.5 * K:.1f}"/>
</g></g>'''


nx, ny = c['nose']['x'], c['nose']['y']
my = ny + 34 * K                    # pangkal mulut di bawah hidung
mw = 36 * K
svg = f'''<svg class="hero-face" viewBox="0 0 {W} {HV}" preserveAspectRatio="xMidYMin slice" data-nose="{nx} {ny}">
            <defs>
                <radialGradient id="pupilG" cx="40%" cy="35%" r="70%"><stop offset="0" stop-color="#3A3134"/><stop offset="1" stop-color="#070405"/></radialGradient>
                <radialGradient id="socket" cx="50%" cy="45%" r="55%"><stop offset="0.82" stop-color="#5A1020" stop-opacity="0"/><stop offset="1" stop-color="#5A1020" stop-opacity="0.35"/></radialGradient>
            </defs>
            <g class="face" data-o="{W / 2} {H * 0.55:.0f}">
            {eye(1, E[0])}
            {eye(2, E[1])}
            <image href="/static/img/lili3d-fur.webp?v={V}" width="{W}" height="{HV}"/>
            <g class="mouth" data-o="{nx} {my:.0f}"><path d="M{nx - mw} {my:.0f} Q{nx} {my - 8 * K:.0f} {nx + mw} {my:.0f} Q{nx + mw * 0.92:.0f} {my + 48 * K:.0f} {nx} {my + 52 * K:.0f} Q{nx - mw * 0.92:.0f} {my + 48 * K:.0f} {nx - mw} {my:.0f}Z" fill="#4A0F1C"/>
                <ellipse cx="{nx}" cy="{my + 38 * K:.0f}" rx="{19 * K:.0f}" ry="{9 * K:.0f}" fill="#E86B78"/>
                <path d="M{nx - 24 * K:.0f} {my:.0f} l{5 * K:.0f} {11 * K:.0f} l{5 * K:.0f} {-11 * K:.0f}z M{nx + 14 * K:.0f} {my:.0f} l{5 * K:.0f} {11 * K:.0f} l{5 * K:.0f} {-11 * K:.0f}z" fill="#fff"/></g>
            <path class="smile" d="M{nx} {my - 6 * K:.0f} q{-6 * K:.0f} {9 * K:.0f} {-17 * K:.0f} {7 * K:.0f} M{nx} {my - 6 * K:.0f} q{6 * K:.0f} {9 * K:.0f} {17 * K:.0f} {7 * K:.0f}" stroke="#8E2236" stroke-width="{3 * K:.1f}" fill="none" stroke-linecap="round" opacity="0.8"/>
            </g>
        </svg>'''

P = os.path.join(ROOT, 'web', 'index.html')
s = open(P).read()
a = s.index('<svg class="hero-face"')
b = s.index('</svg>', a) + len('</svg>')
s = s[:a] + svg + s[b:]
open(P, 'w').write(s)
print('index.html diperbarui', len(svg), 'byte SVG')
