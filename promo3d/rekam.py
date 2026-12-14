#!/usr/bin/env python3
"""Rekam layar tiap tab dashboard Liliya (HANYA melihat: buka tab + gulir, tanpa menekan tombol aksi).
  uv run --with playwright==1.55.0 promo3d/rekam.py [tab ...]
Tangkapan layar 2x berurutan (±10 fps) -> promo3d/klip/<tab>.mp4 (824x1784, 10 fps).
Data pribadi (nama dokumen, nama/IP perangkat router, foto deteksi CCTV) diburamkan lewat CSS sebelum ditangkap."""
import os, sys, time, shutil, subprocess
from playwright.sync_api import sync_playwright

D = os.path.dirname(os.path.abspath(__file__)); K = os.path.join(D, "klip"); os.makedirs(K, exist_ok=True)
URL = os.environ.get("LILIYA_URL", "http://100.102.194.55:8080/")
TAB = sys.argv[1:] or ["assistant", "home", "cctv", "router", "docs", "unduh", "radio", "server", "ai"]
W, H, FPS = 412, 892, 10
BURAM = """
#docs-list .rt-info strong, #router-devices .rt-info strong, #router-devices .mono,
.det-photo, .det-card img, .det-overlay { filter: blur(6px) !important; }
"""

def gulir(pg, dy):
    pg.evaluate("dy => { const p = document.querySelector('.tab-panel.active, .panel.active') || document.scrollingElement;"
                " (p.scrollHeight > p.clientHeight ? p : document.scrollingElement).scrollBy({top: dy}); window.scrollBy(0, dy); }", dy)

with sync_playwright() as p:
    br = p.chromium.launch()
    for tab in TAB:
        tmp = os.path.join(K, "_" + tab); shutil.rmtree(tmp, ignore_errors=True); os.makedirs(tmp)
        ctx = br.new_context(viewport={"width": W, "height": H}, device_scale_factor=2, is_mobile=True, has_touch=True, locale="id-ID")
        pg = ctx.new_page(); pg.goto(URL, wait_until="networkidle"); pg.add_style_tag(content=BURAM)
        pg.click(f'.tab-btn[data-tab="{tab}"]'); time.sleep(6.0)
        # urutan: diam 2,5 dtk, turun pelan 3 dtk, diam 1 dtk, naik 1,5 dtk, diam 1 dtk
        rencana = [0] * 25 + [28] * 30 + [0] * 10 + [-56] * 15 + [0] * 10
        for i, dy in enumerate(rencana):
            t = time.time()
            if dy: gulir(pg, dy)
            pg.screenshot(path=os.path.join(tmp, f"{i:04d}.png"))
            time.sleep(max(0, 1 / FPS - (time.time() - t)))
        ctx.close()
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-framerate", str(FPS), "-i", os.path.join(tmp, "%04d.png"),
                        "-c:v", "libx264", "-crf", "16", "-pix_fmt", "yuv420p", os.path.join(K, f"{tab}.mp4")], check=True)
        shutil.rmtree(tmp); print("rekam", tab)
    br.close()
