# Memasang hasil render Blender (deploy/maskot/out) ke tab Asisten Liliya.
#   python3 pasang.py <folder-out>
# Butuh: Pillow, cwebp. Menulis web/static/img/lili3d-*.webp dan mengganti <svg class="hero-face"> di web/index.html.
import json, os, subprocess, sys
import numpy as np
from PIL import Image, ImageFilter

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
SRC = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), 'out'))
IMG = os.path.join(ROOT, 'web', 'static', 'img')
c = json.load(open(os.path.join(SRC, 'coords.json')))
W, H = c['w'], c['h']
EXT = int(H * 0.24)          # bulu diperpanjang ke bawah (cermin) supaya seluruh lebar wajah muat di layar HP
HV = H + EXT
E = c['eyes']


def grade(im, sat=1.65, warm=1.3, bright=1.16):
    """Warna bulu lebih pekat & hangat (render Blender cenderung pucat keabuan)."""
    al = im.getchannel('A')
    x = np.asarray(im.convert('RGB')).astype(float) / 255
    x = np.clip(x * bright, 0, 1)
    lum = (x @ [0.299, 0.587, 0.114])[..., None]
    x = np.clip(lum + (x - lum) * sat, 0, 1)
    hi = np.clip((lum[..., 0] - 0.45) / 0.5, 0, 1)
    x[..., 0] = np.clip(x[..., 0] + 0.06 * warm * hi, 0, 1)
    x[..., 1] = np.clip(x[..., 1] + 0.02 * warm * hi, 0, 1)
    x[..., 2] = np.clip(x[..., 2] - 0.04 * warm * hi, 0, 1)
    out = Image.fromarray((x * 255).astype('uint8'), 'RGB')
    out.putalpha(al)
    return out


def webp(src_png, name, crop=None, q=80, graded=False, feather=0, eye=False):
    im = Image.open(src_png).convert('RGBA')
    if eye:   # bola mata lebih putih bersih (render cenderung abu-abu)
        im = grade(im, sat=0.85, warm=0, bright=1.22)
    if graded:
        im = grade(im)
    if feather:
        # tepi potongan memudar supaya menyatu dengan lapisan bulu di bawahnya
        m = Image.new('L', im.size, 0)
        m.paste(255, (feather, feather, im.size[0] - feather, im.size[1] - feather))
        m = m.filter(ImageFilter.GaussianBlur(feather / 2))
        im.putalpha(Image.fromarray(np.minimum(np.asarray(im.getchannel('A')), np.asarray(m)).astype('uint8')))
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
webp(os.path.join(SRC, 'fur-ext.png'), 'fur', q=82, graded=True)
webp(os.path.join(SRC, 'eyes.png'), 'eyes', q=88, eye=True)
webp(os.path.join(SRC, 'closed.png'), 'lid', crop=(x0, y0, x1, y1), q=82, graded=True)
MJ = json.load(open(os.path.join(SRC, 'mouth.json')))
NM = len(MJ['levels'])
for i in range(1, NM):          # tingkat 0 (garis senyum) sudah ada di lapisan bulu
    webp(os.path.join(SRC, f'mouth{i}.png'), f'mouth{i}', q=84, graded=True, feather=14)

V = "20261210_3d5"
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
<image href="/static/img/lili3d-eyes.webp?v={V}" width="{W}" height="{H}" opacity="0.16" style="mix-blend-mode:screen"/>
<ellipse cx="{cx}" cy="{cy}" rx="{rx}" ry="{ry}" fill="url(#socket)"/>
<image href="/static/img/lili3d-lid.webp?v={V}" x="{x0}" y="{y0}" width="{x1 - x0}" height="{y1 - y0}" clip-path="url(#upClip{i})"/>
<image href="/static/img/lili3d-lid.webp?v={V}" x="{x0}" y="{y0}" width="{x1 - x0}" height="{y1 - y0}" clip-path="url(#loClip{i})"/>
<ellipse class="lid up" cx="{cx}" cy="{up_cy:.1f}" rx="{rx * 2.2:.1f}" ry="{ul:.1f}" fill="none" stroke="#7E1F33" stroke-opacity="0.55" stroke-width="{3 * K:.1f}"/>
<ellipse class="lid lo" cx="{cx}" cy="{lo_cy:.1f}" rx="{rx * 2.2:.1f}" ry="{ul:.1f}" fill="none" stroke="#7E1F33" stroke-opacity="0.35" stroke-width="{2.5 * K:.1f}"/>
</g></g>'''


nx, ny = c['nose']['x'], c['nose']['y']
svg = f'''<svg class="hero-face" viewBox="0 0 {W} {HV}" preserveAspectRatio="xMidYMin slice" data-nose="{nx} {ny}">
            <defs>
                <radialGradient id="pupilG" cx="40%" cy="35%" r="70%"><stop offset="0" stop-color="#3A3134"/><stop offset="1" stop-color="#070405"/></radialGradient>
                <radialGradient id="socket" cx="50%" cy="45%" r="55%"><stop offset="0.82" stop-color="#5A1020" stop-opacity="0"/><stop offset="1" stop-color="#5A1020" stop-opacity="0.35"/></radialGradient>
            </defs>
            <g class="face" data-o="{W / 2} {H * 0.55:.0f}">
            {eye(1, E[0])}
            {eye(2, E[1])}
            <image href="/static/img/lili3d-fur.webp?v={V}" width="{W}" height="{HV}"/>
            <g class="mouth3d">{''.join(f'<image data-i="{i}" href="/static/img/lili3d-mouth{i}.webp?v={V}" x="{MJ["x"]}" y="{MJ["y"]}" width="{MJ["w"]}" height="{MJ["h"]}" opacity="0"/>' for i in range(1, NM))}</g>
            </g>
        </svg>'''

P = os.path.join(ROOT, 'web', 'index.html')
s = open(P).read()
a = s.index('<svg class="hero-face"')
b = s.index('</svg>', a) + len('</svg>')
s = s[:a] + svg + s[b:]
open(P, 'w').write(s)
print('index.html diperbarui', len(svg), 'byte SVG')
