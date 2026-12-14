"""Siapkan render video fitur Liliya di mesin GPU Kaggle (pengganti sel setup Colab).
Blender 4.5 LTS -> /root/blender, tekstur Poly Haven 1K -> /content/tex, model glTF 1K -> /content/mdl,
timing.json -> /content/drive/MyDrive/liliya-render/ (jalur yang dipakai rumah_blender.py)."""
import json, os, re, subprocess, urllib.request
UA = {"User-Agent": "liliya-render/1.0"}
def get(url):
    return urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60).read()
def simpan(url, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    if not os.path.exists(path):
        open(path, "wb").write(get(url))

if not os.path.exists("/root/blender/blender"):
    idx = get("https://download.blender.org/release/Blender4.5/").decode()
    tar = sorted(set(re.findall(r"blender-4\.5\.(\d+)-linux-x64\.tar\.xz", idx)), key=int)[-1]
    name = f"blender-4.5.{tar}-linux-x64"
    subprocess.run(f"cd /root && wget -q https://download.blender.org/release/Blender4.5/{name}.tar.xz && tar -xf {name}.tar.xz && mv {name} blender && rm {name}.tar.xz", shell=True, check=True)
    print("blender", name, flush=True)

for aset in ("clay_plaster", "clay_roof_tiles_02", "granite_tile", "floor_klinkers_01", "leafy_grass"):
    f = json.loads(get(f"https://api.polyhaven.com/files/{aset}"))
    simpan(f["Diffuse"]["1k"]["jpg"]["url"], f"/content/tex/{aset}_col.jpg")
    simpan(f["nor_gl"]["1k"]["jpg"]["url"], f"/content/tex/{aset}_nor.jpg")
print("tekstur ok", flush=True)

for m in ("sofa_02", "modern_coffee_table_01", "potted_plant_02", "modern_ceiling_lamp_01", "steel_frame_shelves_01",
          "modern_wooden_cabinet", "plastic_monobloc_chair_01", "industrial_wall_lamp", "desk_lamp_arm_01", "hanging_picture_frame_01"):
    g = json.loads(get(f"https://api.polyhaven.com/files/{m}"))["gltf"]["1k"]["gltf"]
    simpan(g["url"], f"/content/mdl/{m}/{m}_1k.gltf")
    for rel, inc in g.get("include", {}).items():
        simpan(inc["url"], f"/content/mdl/{m}/{rel}")
print("model ok", flush=True)
