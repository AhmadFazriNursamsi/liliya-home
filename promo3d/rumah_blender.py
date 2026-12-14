"""Video fitur Liliya — rumah 3D dipotong melintang (Blender 4.5, Cycles GPU di Colab).
  blender -b -P rumah_blender.py -- cek 100 400 900   # frame uji kecil -> Drive liliya-render/cek/
  blender -b -P rumah_blender.py -- semua [awal akhir] # render penuh -> /content/lil/f_####.png
Satuan meter. Dinding depan dibuang (bidang potong y=0), kamera di sisi -y.
Layar HP berisi rekaman asli ditempel saat perakitan (bukan di Blender) supaya tulisan tajam,
jadi pada baris 1-10 subjek 3D diletakkan di sepertiga atas layar."""
import bpy, bmesh, math, random, json, sys, os
from mathutils import Vector

random.seed(5)
ARG = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else ["cek"]
MODE = ARG[0]
bpy.ops.wm.read_factory_settings(use_empty=True)
sc = bpy.context.scene
DRV = "/content/drive/MyDrive/liliya-render/"
TM = json.load(open(DRV + "timing.json"))
B = TM["baris"]; FPS = 24
F = lambda t: int(round(t * FPS)) + 1
T0 = [F(b["t0"]) for b in B]; T1 = [F(b["t1"]) for b in B]
END = F(TM["durasi"])
sc.frame_start, sc.frame_end = 1, END
sc.render.fps = FPS
sc.render.resolution_x, sc.render.resolution_y = 720, 1280
sc.render.engine = "CYCLES"
pr = bpy.context.preferences.addons["cycles"].preferences
pr.compute_device_type = "OPTIX"; pr.get_devices()
for d in pr.devices: d.use = True
sc.cycles.device = "GPU"; sc.cycles.samples = 32; sc.cycles.use_denoising = True
sc.cycles.denoiser = "OPENIMAGEDENOISE"; sc.cycles.denoising_use_gpu = True; sc.cycles.adaptive_threshold = 0.04
sc.cycles.max_bounces = 6; sc.cycles.volume_bounces = 0
sc.render.use_persistent_data = True
sc.view_settings.view_transform = "AgX"; sc.view_settings.look = "AgX - Punchy"; sc.view_settings.exposure = 0.0
TEX, MDL = "/content/tex/", "/content/mdl/"
KECIL = 0.0001
PINK = (0.95, 0.25, 0.42)

# ---------------- material ----------------
def pbr(nama, aset, skala=1.0, warna=None, rough=None):
    m = bpy.data.materials.new(nama); m.use_nodes = True
    N = m.node_tree.nodes; L = m.node_tree.links; b = N["Principled BSDF"]
    g = N.new("ShaderNodeNewGeometry"); vm = N.new("ShaderNodeVectorMath"); vm.operation = "SCALE"; vm.inputs["Scale"].default_value = skala
    L.new(g.outputs["Position"], vm.inputs[0])
    def img(suf, non):
        n = N.new("ShaderNodeTexImage"); n.image = bpy.data.images.load(TEX + f"{aset}_{suf}.jpg")
        if non: n.image.colorspace_settings.name = "Non-Color"
        n.projection = "BOX"; n.projection_blend = 0.2; L.new(vm.outputs[0], n.inputs["Vector"]); return n
    c = img("col", False)
    if warna:
        mx = N.new("ShaderNodeMixRGB"); mx.blend_type = "MULTIPLY"; mx.inputs["Fac"].default_value = 1
        L.new(c.outputs["Color"], mx.inputs["Color1"]); mx.inputs["Color2"].default_value = (*warna, 1)
        L.new(mx.outputs["Color"], b.inputs["Base Color"])
    else:
        L.new(c.outputs["Color"], b.inputs["Base Color"])
    nm = N.new("ShaderNodeNormalMap"); n = img("nor", True); L.new(n.outputs["Color"], nm.inputs["Color"]); L.new(nm.outputs["Normal"], b.inputs["Normal"])
    b.inputs["Roughness"].default_value = rough if rough is not None else 0.7
    return m

def polos(nama, warna, rough=0.5, emisi=0.0, alpha=1.0, **kw):
    m = bpy.data.materials.new(nama); m.use_nodes = True; b = m.node_tree.nodes["Principled BSDF"]
    b.inputs["Base Color"].default_value = (*warna, 1); b.inputs["Roughness"].default_value = rough; b.inputs["Alpha"].default_value = alpha
    if emisi: b.inputs["Emission Color"].default_value = (*warna, 1); b.inputs["Emission Strength"].default_value = emisi
    for k, v in kw.items(): b.inputs[k].default_value = v
    return m

def kf(o, attr, f, val):
    setattr(o, attr, val); o.keyframe_insert(attr, frame=f)
def kfv(sock, f, val):
    sock.default_value = val; sock.keyframe_insert("default_value", frame=f)
def muncul(o, f0, f1=None, d=8):
    s = tuple(o.scale)
    kf(o, "scale", 1, (KECIL,) * 3); kf(o, "scale", f0, (KECIL,) * 3); kf(o, "scale", f0 + d, s)
    if f1: kf(o, "scale", f1, s); kf(o, "scale", f1 + d, (KECIL,) * 3)

rumput = pbr("rumput", "leafy_grass", 0.35, warna=(0.55, 0.8, 0.35), rough=0.95)
lantai = pbr("lantai", "granite_tile", 0.5, warna=(1.0, 0.97, 0.92), rough=0.25)
dinding = pbr("dinding", "clay_plaster", 0.5, warna=(1.0, 0.93, 0.86), rough=0.85)
genteng = pbr("genteng", "clay_roof_tiles_02", 0.7, rough=0.7)
paving = pbr("paving", "floor_klinkers_01", 0.6, rough=0.8)
potongan = polos("potongan", (0.32, 0.28, 0.26), 0.9)          # muka potong dinding/lantai (gaya maket)
putih = polos("putih", (0.92, 0.92, 0.9), 0.35); hitam = polos("hitam", (0.02, 0.02, 0.025), 0.3)
abu = polos("abu", (0.25, 0.26, 0.28), 0.4); kayu = polos("kayu", (0.35, 0.2, 0.1), 0.6)
kaca = polos("kaca", (0.7, 0.85, 0.95), 0.02, **{"Transmission Weight": 1.0})
pink_m = polos("pink", PINK, 0.35)

# ---------------- pembantu geometri ----------------
def balok(nama, x0, x1, y0, y1, z0, z1, m=None, m_potong=None):
    bm = bmesh.new(); bmesh.ops.create_cube(bm, size=1)
    for v in bm.verts:
        v.co.x = x0 if v.co.x < 0 else x1; v.co.y = y0 if v.co.y < 0 else y1; v.co.z = z0 if v.co.z < 0 else z1
    me = bpy.data.meshes.new(nama); bm.to_mesh(me); bm.free()
    o = bpy.data.objects.new(nama, me); sc.collection.objects.link(o)
    if m: o.data.materials.append(m)
    if m_potong is not None:           # muka yang menghadap -y (muka potong) diberi bahan potongan
        o.data.materials.append(m_potong)
        for p in o.data.polygons:
            if p.normal.y < -0.9 and abs(min(v.co.y for v in [o.data.vertices[i] for i in p.vertices])) < 0.01: p.material_index = 1
    return o

def silinder(nama, r, h, loc, m, v=32, rot=(0, 0, 0)):
    bpy.ops.mesh.primitive_cylinder_add(vertices=v, radius=r, depth=h, location=loc, rotation=rot)
    o = bpy.context.object; o.name = nama; o.data.materials.append(m); bpy.ops.object.shade_smooth(); return o

def bola(nama, r, loc, m, skala=(1, 1, 1)):
    bpy.ops.mesh.primitive_uv_sphere_add(segments=32, ring_count=16, radius=r, location=loc)
    o = bpy.context.object; o.name = nama; o.scale = skala; o.data.materials.append(m); bpy.ops.object.shade_smooth(); return o

def muat(nama):
    sebelum = set(bpy.data.objects)
    bpy.ops.import_scene.gltf(filepath=f"{MDL}{nama}/{nama}_1k.gltf")
    baru = [o for o in bpy.data.objects if o not in sebelum]
    bpy.context.view_layer.update()
    P = [o.matrix_world @ Vector(c) for o in baru if o.type == "MESH" for c in o.bound_box]
    kol = bpy.data.collections.new("M_" + nama)
    for o in baru:
        for c in list(o.users_collection): c.objects.unlink(o)
        kol.objects.link(o)
    kol.instance_offset = ((min(p.x for p in P) + max(p.x for p in P)) / 2, (min(p.y for p in P) + max(p.y for p in P)) / 2, min(p.z for p in P))
    kol["tinggi"] = max(p.z for p in P) - min(p.z for p in P)
    return kol

def taruh(kol, x, y, z, rotz=0.0, tinggi=1.0):
    """tinggi = tinggi nyata (m); model diskalakan agar setinggi itu"""
    e = bpy.data.objects.new("i_" + kol.name, None); e.instance_type = "COLLECTION"; e.instance_collection = kol
    s = tinggi / kol["tinggi"]
    sc.collection.objects.link(e); e.location = (x, y, z); e.rotation_euler.z = math.radians(rotz); e.scale = (s, s, s); return e

# ---------------- tanah & rumah ----------------
balok("tanah", -60, 60, -30, 80, -0.6, 0.0, rumput)
balok("jalan_setapak", -9.5, -7.5, -30, 0.5, 0.0, 0.02, paving)
TZ = 0.3                                   # lantai rumah ditinggikan
HZ = 3.0                                   # tinggi dinding
X0, X1, YB = -10.0, 8.0, 7.0               # rumah dari x -10 (teras) s/d 8, kedalaman 7 m
balok("pondasi", X0, X1, 0, YB, -0.3, TZ, lantai, potongan)
WT = 0.15
def dinding_dalam(x, pintu=True):
    if pintu:
        balok("dd", x - WT / 2, x + WT / 2, 0, 2.6, TZ, TZ + HZ, dinding, potongan)
        balok("dd", x - WT / 2, x + WT / 2, 3.6, YB, TZ, TZ + HZ, dinding)
        balok("dd", x - WT / 2, x + WT / 2, 2.6, 3.6, TZ + 2.2, TZ + HZ, dinding)
    else:
        balok("dd", x - WT / 2, x + WT / 2, 0, YB, TZ, TZ + HZ, dinding, potongan)
# dinding belakang dengan dua jendela
for xa, xb in [(X0 + 3.5, -3.6), (-2.0, 2.0), (3.6, X1)]:
    balok("db", xa, xb, YB - WT, YB, TZ, TZ + HZ, dinding)
for xa, xb in [(-3.6, -2.0), (2.0, 3.6)]:
    balok("db", xa, xb, YB - WT, YB, TZ, TZ + 0.9, dinding); balok("db", xa, xb, YB - WT, YB, TZ + 2.3, TZ + HZ, dinding)
    balok("kaca", xa, xb, YB - 0.08, YB - 0.06, TZ + 0.9, TZ + 2.3, kaca)
dinding_dalam(X0 + 3.5 - WT / 2, pintu=True)       # dinding teras/rumah (pintu depan)
dinding_dalam(3.6, pintu=True)
balok("dsamping", X1 - WT, X1, 0, YB, TZ, TZ + HZ, dinding, potongan)
balok("plafon", X0 + 3.5, X1, 0, YB, TZ + HZ, TZ + HZ + 0.12, putih, potongan)
# atap pelana (potongan di y=0), menaungi teras juga
def atap():
    bm = bmesh.new(); xs = (X0 - 0.6, X1 + 0.6); z0, z1 = TZ + HZ + 0.1, TZ + HZ + 2.4
    V = [Vector((x, y, z0 + (z1 - z0) * (1 - abs(y - YB / 2) / (YB / 2 + 0.6)))) for x in xs for y in (0.0, YB / 2, YB + 0.6)]
    vs = [bm.verts.new(v) for v in V]
    bm.faces.new((vs[0], vs[1], vs[4], vs[3])); bm.faces.new((vs[1], vs[2], vs[5], vs[4]))
    me = bpy.data.meshes.new("atap"); bm.to_mesh(me); bm.free()
    o = bpy.data.objects.new("atap", me); sc.collection.objects.link(o); o.data.materials.append(genteng)
    s = o.modifiers.new("tebal", "SOLIDIFY"); s.thickness = 0.12
    return o
atap()
# tiang teras
for x in (X0 + 0.2, X0 + 0.2):
    for y in (0.3, YB - 0.4):
        balok("tiang", x - 0.1, x + 0.1, y - 0.1, y + 0.1, TZ, TZ + HZ + 0.15, putih)

# ---------------- perabot ----------------
M = {n: muat(n) for n in ("sofa_02", "modern_coffee_table_01", "potted_plant_02", "modern_ceiling_lamp_01",
                          "steel_frame_shelves_01", "modern_wooden_cabinet", "plastic_monobloc_chair_01",
                          "industrial_wall_lamp", "desk_lamp_arm_01", "hanging_picture_frame_01")}
taruh(M["sofa_02"], -0.2, 3.0, TZ, 0, 0.85); taruh(M["modern_coffee_table_01"], -0.2, 4.6, TZ, 0, 0.42)
taruh(M["potted_plant_02"], -5.6, 6.2, TZ, 0, 1.2); taruh(M["potted_plant_02"], X0 + 0.8, 1.2, TZ, 0, 0.9)
taruh(M["modern_wooden_cabinet"], 2.7, 6.6, TZ, 180, 0.8)
taruh(M["plastic_monobloc_chair_01"], X0 + 1.5, 3.0, TZ, 70, 0.8); taruh(M["plastic_monobloc_chair_01"], X0 + 1.6, 4.6, TZ, 110, 0.8)
taruh(M["steel_frame_shelves_01"], 7.3, 4.0, TZ, 90, 1.8)
for x in (0.0, 5.8):
    taruh(M["modern_ceiling_lamp_01"], x, 3.5, TZ + HZ - 0.45, 0, 0.45)
lampu_teras = taruh(M["industrial_wall_lamp"], X0 + 3.5 - 0.3, 1.5, TZ + 2.2, 90, 0.35)
# meja kerja
balok("meja", 4.2, 6.0, 5.6, 6.6, TZ + 0.72, TZ + 0.76, kayu)
for x in (4.25, 5.95):
    for y in (5.65, 6.55): balok("kaki", x - 0.03, x + 0.03, y - 0.03, y + 0.03, TZ, TZ + 0.72, abu)
taruh(M["desk_lamp_arm_01"], 5.75, 6.3, TZ + 0.76, 200, 0.5)
# TV di dinding ruang tamu (bagian belakang)
tv = balok("tv", -1.3, 0.9, YB - 0.25, YB - 0.18, TZ + 1.2, TZ + 2.45, hitam)
layar_tv = polos("layar_tv", (0.05, 0.05, 0.06), 0.2)
balok("tv_layar", -1.25, 0.85, YB - 0.26, YB - 0.25, TZ + 1.25, TZ + 2.4, layar_tv)

# ---------------- perangkat Liliya ----------------
# server kecil: kotak mini PC hitam di rak tengah, LED biru berkedip
SV = Vector((4.65, 6.15, TZ + 0.76))
server = balok("server", SV.x - 0.22, SV.x + 0.22, SV.y - 0.2, SV.y + 0.2, SV.z, SV.z + 0.42, polos("sv", (0.06, 0.06, 0.07), 0.35))
balok("server_garis", SV.x - 0.18, SV.x + 0.18, SV.y - 0.205, SV.y - 0.2, SV.z + 0.33, SV.z + 0.35, pink_m)
led_m = polos("led", (0.2, 0.6, 1.0), 0.3, emisi=8.0)
LED = []
for i in range(3):
    o = balok("led", SV.x - 0.16 + i * 0.06, SV.x - 0.13 + i * 0.06, SV.y - 0.21, SV.y - 0.2, SV.z + 0.06, SV.z + 0.08, led_m); LED.append(o)
kedip = led_m.node_tree.nodes["Principled BSDF"].inputs["Emission Strength"]
for f in range(1, END + 1, 6): kfv(kedip, f, random.choice([2.0, 8.0, 12.0]))
# router: kotak putih pipih + 4 antena, di rak bawah
RT = Vector((5.25, 6.15, TZ + 0.76))
balok("router", RT.x - 0.22, RT.x + 0.22, RT.y - 0.13, RT.y + 0.13, RT.z, RT.z + 0.05, putih)
for i in range(4):
    a = silinder("antena", 0.012, 0.22, (RT.x - 0.18 + i * 0.12, RT.y + 0.1, RT.z + 0.15), hitam, v=8)
    a.rotation_euler.x = math.radians(-12)
led_rt = polos("led_rt", (0.2, 1.0, 0.4), 0.3, emisi=6.0)
for i in range(4): balok("ledrt", RT.x - 0.15 + i * 0.05, RT.x - 0.13 + i * 0.05, RT.y - 0.135, RT.y - 0.13, RT.z + 0.02, RT.z + 0.03, led_rt)
# speaker pintar di atas lemari ruang tamu
SP = Vector((2.7, 6.55, TZ + 0.82))
speaker = silinder("speaker", 0.11, 0.24, (SP.x, SP.y, SP.z + 0.12), polos("kain", (0.85, 0.82, 0.8), 0.9), v=48)
cincin_m = polos("cincin_sp", PINK, 0.3, emisi=4.0)
silinder("speaker_led", 0.105, 0.012, (SP.x, SP.y, SP.z + 0.245), cincin_m, v=48)
# CCTV (bola putih di atas dudukan) di sudut teras
CC = Vector((X0 + 3.2, 0.5, TZ + 2.6))
silinder("cctv_dasar", 0.07, 0.04, (CC.x, CC.y, CC.z + 0.12), putih)
kepala = bola("cctv", 0.075, (CC.x, CC.y, CC.z), putih)
lensa = bola("lensa", 0.035, (0, -0.06, 0), hitam); lensa.parent = kepala
kepala.rotation_euler = (0, 0, 0)
# perangkat Liliya baru tampak menyala: semuanya selalu ada

# ---------------- cahaya ----------------
w = bpy.data.worlds.new("w"); sc.world = w; w.use_nodes = True
sky = w.node_tree.nodes.new("ShaderNodeTexSky"); sky.sky_type = "NISHITA"; sky.air_density = 1.0; sky.dust_density = 1.2
w.node_tree.links.new(sky.outputs[0], w.node_tree.nodes["Background"].inputs[0])
bg = w.node_tree.nodes["Background"].inputs["Strength"]
bpy.ops.object.light_add(type="SUN"); sun = bpy.context.object; sun.data.angle = math.radians(2); sun.data.color = (1, 0.9, 0.78)
def langit(f, elev, energi, kuat):
    sky.sun_elevation = math.radians(elev); sky.keyframe_insert("sun_elevation", frame=f)
    sky.sun_rotation = math.radians(200); sky.keyframe_insert("sun_rotation", frame=f)
    kf(sun, "rotation_euler", f, (math.radians(90 - elev), 0, math.radians(-30)))
    kf(sun.data, "energy", f, energi); kfv(bg, f, kuat)
langit(1, 32, 3.5, 0.35); langit(T0[2], 32, 3.5, 0.35); langit(T0[2] + 40, 4, 0.6, 0.12); langit(T0[12], 4, 0.6, 0.12); langit(END, 1, 0.2, 0.06)
# lampu-lampu rumah: menyala di baris 2 (jadwal sore), tetap menyala sesudahnya
def lampu(nama, loc, energi, warna=(1, 0.82, 0.6), r=0.25):
    bpy.ops.object.light_add(type="POINT", location=loc); o = bpy.context.object; o.name = nama
    o.data.shadow_soft_size = r; o.data.color = warna
    kf(o.data, "energy", 1, energi * 0.25); kf(o.data, "energy", T0[2] + 8, energi * 0.25); kf(o.data, "energy", T0[2] + 14, energi)
    return o
L_TAMU = lampu("l_tamu", (0, 3.5, TZ + HZ - 0.75), 600)
L_KERJA = lampu("l_kerja", (5.8, 3.5, TZ + HZ - 0.75), 450)
L_TERAS = lampu("l_teras", (X0 + 3.1, 1.5, TZ + 2.1), 250)
L_TAMAN = lampu("l_taman", (-8.5, -2.5, 1.2), 0.1)
# cahaya isi lembut dari arah kamera agar potongan terbaca
bpy.ops.object.light_add(type="AREA", location=(0, -14, 4), rotation=(math.radians(80), 0, 0))
isi = bpy.context.object; isi.data.size = 18; isi.data.energy = 900; isi.data.color = (1, 0.95, 0.92)
kf(isi.data, "energy", 1, 900); kf(isi.data, "energy", T0[2] + 40, 500)

# ---------------- efek per fitur ----------------
def gelombang(nama, pusat, f0, f1, warna=PINK, r1=1.2, n=3, rot=(0, 0, 0), periode=36):
    """cincin mengembang berulang (suara / WiFi)"""
    m = polos(nama, warna, 0.3, emisi=5.0)
    for k in range(n):
        bpy.ops.mesh.primitive_torus_add(major_radius=1.0, minor_radius=0.012, location=pusat, rotation=rot)
        o = bpy.context.object; o.data.materials.append(m)
        f = f0 + k * periode // n
        kf(o, "scale", 1, (KECIL,) * 3)
        while f < f1:
            kf(o, "scale", f, (0.05,) * 3); kf(o, "scale", f + periode - 1, (r1,) * 3); kf(o, "scale", f + periode, (KECIL,) * 3); f += periode
        for fc in o.animation_data.action.fcurves:
            for kp in fc.keyframe_points: kp.interpolation = "LINEAR"
# 1 AI: gelombang suara dari speaker
gelombang("suara", (SP.x, SP.y, SP.z + 0.3), T0[1] + 10, T1[1] + 10, r1=0.9, rot=(math.radians(90), 0, 0))
# 4 router: cincin WiFi
gelombang("wifi", (RT.x, RT.y, RT.z + 0.1), T0[4] + 10, T1[4] + 10, warna=(0.3, 0.8, 1.0), r1=2.2, n=4)
# 7 radio: speaker berdenyut + gelombang
gelombang("radio", (SP.x, SP.y, SP.z + 0.3), T0[7] + 10, T1[7] + 10, warna=(1.0, 0.7, 0.2), r1=1.1, rot=(math.radians(90), 0, 0))
for f in range(T0[7], T1[7], 6): kf(speaker, "scale", f, (1, 1, 1.0 + 0.06 * (f // 6 % 2)))
# 3 CCTV: kepala menoleh, orang berjalan di halaman, kotak deteksi
for f, rz in [(1, 0), (T0[3], 0), (T0[3] + 30, 35), (T0[3] + 70, -10), (T1[3], 20)]:
    kf(kepala, "rotation_euler", f, (math.radians(-25), 0, math.radians(rz)))
orang = bpy.data.objects.new("orang", None); sc.collection.objects.link(orang)
kulit = polos("kulit2", (0.6, 0.4, 0.28), 0.6); baju = polos("baju2", (0.15, 0.35, 0.7), 0.7)
for prim, m, kw in [("primitive_cylinder_add", baju, dict(radius=0.2, depth=1.0, location=(0, 0, 0.95))),
                    ("primitive_uv_sphere_add", kulit, dict(radius=0.13, location=(0, 0, 1.6))),
                    ("primitive_cylinder_add", polos("celana", (0.1, 0.1, 0.12), 0.7), dict(radius=0.16, depth=0.5, location=(0, 0, 0.25)))]:
    getattr(bpy.ops.mesh, prim)(**kw); o = bpy.context.object; o.data.materials.append(m); o.parent = orang; bpy.ops.object.shade_smooth()
kotak_m = polos("kotak_det", (0.2, 1.0, 0.3), 0.5, emisi=6.0)
kotak = bpy.data.objects.new("kotak", None); sc.collection.objects.link(kotak); kotak.parent = orang
for (x0, x1, z0, z1) in [(-0.35, 0.35, 1.85, 1.88), (-0.35, 0.35, -0.02, 0.01), (-0.36, -0.33, 0, 1.88), (0.33, 0.36, 0, 1.88)]:
    o = balok("k", x0, x1, -0.45, -0.43, z0, z1, kotak_m); o.parent = kotak
kf(orang, "location", 1, (-8.6, -9.0, 0.02)); kf(orang, "location", T0[3] + 6, (-8.6, -9.0, 0.02)); kf(orang, "location", T1[3], (-8.6, -2.2, 0.02))
muncul(orang, T0[3] + 4, T1[3] + 8, d=6); muncul(kotak, T0[3] + 40, T1[3] + 8, d=4)
# 5 dokumen: lembar-lembar berwarna melayang dari rak ke atas
for i, wr in enumerate([(0.17, 0.35, 0.75), (0.13, 0.55, 0.3), (0.85, 0.35, 0.15), (0.85, 0.15, 0.15)]):
    k = balok("kertas", -0.21, 0.21, -0.002, 0.002, -0.3, 0.3, putih)
    h = balok("kepala", -0.21, 0.21, -0.004, -0.002, 0.2, 0.3, polos(f"jenis{i}", wr, 0.5, emisi=0.5)); h.parent = k
    for j in range(4):
        g = balok("baris", -0.16, 0.16 - 0.05 * (j % 2), -0.004, -0.002, 0.08 - j * 0.09, 0.1 - j * 0.09, abu); g.parent = k
    a = Vector((5.0, 5.9, TZ + 0.9)); b = Vector((4.0 + i * 0.75, 4.2 - (i % 2) * 0.4, TZ + 1.7 + (i % 2) * 0.3))
    f0 = T0[5] + 6 + i * 8
    kf(k, "location", f0, a); kf(k, "location", f0 + 26, b); kf(k, "location", T1[5] + 10, b + Vector((0, 0, 0.15)))
    kf(k, "rotation_euler", f0, (0, 0, 0)); kf(k, "rotation_euler", f0 + 26, (math.radians(-8), 0, math.radians(-15 + 10 * i)))
    muncul(k, f0, T1[5] + 10, d=8)
# 6 unduh: TV memutar video (layar berwarna berganti) + panah unduh melayang
kfv(layar_tv.node_tree.nodes["Principled BSDF"].inputs["Emission Strength"], 1, 0.0)
bs = layar_tv.node_tree.nodes["Principled BSDF"]
bs.inputs["Emission Color"].default_value = (0.3, 0.5, 0.9, 1)
for f, e, c in [(T0[6], 0, (0.3, 0.5, 0.9)), (T0[6] + 8, 3, (0.3, 0.5, 0.9)), (T0[6] + 40, 3, (0.9, 0.4, 0.5)), (T0[6] + 70, 3, (0.95, 0.75, 0.3)),
                (T1[6], 3, (0.4, 0.8, 0.6)), (T1[6] + 12, 0.0, (0.4, 0.8, 0.6))]:
    kfv(bs.inputs["Emission Strength"], f, e); kfv(bs.inputs["Emission Color"], f, (*c, 1))
bpy.ops.object.text_add(location=(-0.2, YB - 0.35, TZ + 1.82), rotation=(math.radians(90), 0, 0))
panah = bpy.context.object; panah.data.body = "↓"; panah.data.align_x = "CENTER"; panah.data.align_y = "CENTER"; panah.data.size = 0.7
panah.data.extrude = 0.03; panah.data.materials.append(polos("panah", (1, 1, 1), 0.3, emisi=4.0))
kf(panah, "location", T0[6] + 10, (-0.2, YB - 0.35, TZ + 2.1)); kf(panah, "location", T1[6], (-0.2, YB - 0.35, TZ + 1.6))
muncul(panah, T0[6] + 10, T1[6], d=6)
# 8 server: bola dunia berpendar di atas server + garis-garis situs
bola_m = polos("dunia", (0.3, 0.75, 1.0), 0.3, emisi=2.5, alpha=0.55)
dunia = bola("dunia", 0.32, (SV.x - 0.6, SV.y - 1.0, SV.z + 1.0), bola_m)
dunia.modifiers.new("w", "WIREFRAME").thickness = 0.012
kf(dunia, "rotation_euler", T0[8], (0, 0, 0)); kf(dunia, "rotation_euler", T1[8] + 10, (0, 0, math.radians(240)))
muncul(dunia, T0[8] + 6, T1[8] + 6, d=8)
# 9 HP: HP melayang di atas sofa dengan awan kecil (Drive)
# 10 AI Studio: bintang-bintang berkilau di sekitar server
bintang_m = polos("bintang", (1.0, 0.85, 0.4), 0.3, emisi=12.0)
for i in range(26):
    o = bola("bintang", 0.025, (SV.x - 1.2 + random.uniform(-1, 1.2), SV.y - 1.4 + random.uniform(-0.8, 0.8), SV.z + random.uniform(-0.3, 1.4)), bintang_m)
    f0 = T0[10] + random.randint(0, 40); muncul(o, f0, T1[10] + random.randint(0, 10), d=5)
# 11 pembaruan & cadangan: awan di atas atap, butir data naik dari server
awan_m = polos("awan", (0.95, 0.96, 1.0), 0.9, emisi=0.6)
awan = bpy.data.objects.new("awan", None); sc.collection.objects.link(awan); awan.location = (5.0, 3.5, 8.2)
for dx, dz, r in [(0, 0, 0.9), (0.9, -0.2, 0.7), (-0.9, -0.25, 0.65), (0.4, 0.4, 0.6)]:
    o = bola("awan", r, (dx, 0, dz), awan_m, (1, 0.8, 1)); o.parent = awan
muncul(awan, T0[11] + 4, T0[12] + 10, d=10)
data_m = polos("data", PINK, 0.3, emisi=10.0)
for i in range(18):
    o = balok("data", -0.04, 0.04, -0.04, 0.04, -0.04, 0.04, data_m)
    f0 = T0[11] + 12 + i * 5
    kf(o, "location", f0, (SV.x, SV.y - 0.3, SV.z + 0.5)); kf(o, "location", f0 + 30, (5.0 + random.uniform(-0.4, 0.4), 3.5, 7.8))
    muncul(o, f0, f0 + 28, d=3)
# 12 penutup: tulisan Liliya di atas atap
bpy.ops.object.text_add(location=(-1.0, 3.5, 7.4), rotation=(math.radians(90), 0, 0))
judul = bpy.context.object; judul.data.body = "Liliya"; judul.data.align_x = "CENTER"; judul.data.size = 3.2; judul.data.extrude = 0.12
judul.data.bevel_depth = 0.02; judul.data.materials.append(polos("judul", PINK, 0.3, emisi=3.0))
muncul(judul, T0[12] + 10, d=14)

# ---------------- kamera ----------------
bpy.ops.object.empty_add(location=(0, 3, 1)); tgt = bpy.context.object
bpy.ops.object.camera_add(); cam = bpy.context.object; sc.camera = cam; cam.data.lens = 28; cam.data.clip_end = 2000
cam.data.dof.use_dof = False
con = cam.constraints.new("TRACK_TO"); con.target = tgt; con.track_axis = "TRACK_NEGATIVE_Z"; con.up_axis = "UP_Y"
# (kamera awal, sasaran awal, kamera akhir, sasaran akhir). Baris 1-10: sasaran di BAWAH subjek -> subjek di sepertiga atas layar.
SV3 = (SV.x, SV.y, SV.z + 0.2)
SHOT = [
    ((-14, -22, 12), (-1, 3, 1.5), (4.0, 2.2, 1.9), (4.8, 6.2, 0.9)),                  # 0 rumah -> server kecil
    ((2.0, 3.0, 1.7), (2.7, 6.5, 0.2), (3.4, 3.4, 1.7), (2.9, 6.5, 0.3)),             # 1 AI: speaker + server
    ((-12, -12, 6.5), (-2, 3.5, -1.0), (-6, -9, 5.0), (-1, 3.5, -0.8)),                  # 2 lampu menyala (senja)
    ((-11.5, -8.5, 4.8), (-7.6, -1.5, -1.8), (-10.5, -6.5, 4.2), (-7.4, -1.0, -1.6)),    # 3 CCTV + orang
    ((4.6, 3.2, 1.9), (5.2, 6.2, -0.2), (5.6, 3.6, 2.0), (5.2, 6.2, 0.0)),              # 4 router
    ((4.4, 1.6, 2.5), (4.7, 5.2, 0.4), (5.0, 2.2, 2.4), (4.8, 5.2, 0.5)),            # 5 dokumen
    ((-0.2, -1.6, 2.6), (-0.2, YB, 0.2), (-0.2, 0.4, 2.5), (-0.2, YB, 0.4)),             # 6 unduh (TV)
    ((3.6, 3.6, 1.6), (2.7, 6.5, 0.3), (2.0, 3.9, 1.6), (2.7, 6.5, 0.35)),              # 7 radio (speaker)
    ((3.6, 2.4, 2.0), (4.4, 6.0, 0.1), (4.4, 2.8, 2.0), (4.5, 6.0, 0.2)),               # 8 server + dunia
    ((-2.0, -1.0, 3.2), (-0.2, 5.5, -0.2), (1.2, -0.6, 3.0), (-0.2, 5.5, -0.1)),         # 9 tab HP (ruang tamu)
    ((4.8, 2.0, 2.2), (4.3, 5.4, 0.4), (5.4, 2.6, 2.2), (4.4, 5.4, 0.5)),                # 10 AI Studio (bintang)
    ((-4, -18, 7), (2.5, 3.5, 3.5), (0, -20, 9), (3.0, 3.5, 4.5)),                       # 11 awan cadangan
    ((-2, -24, 5), (-1, 3.5, 3.2), (-1, -30, 7), (-1, 3.5, 3.8)),                        # 12 penutup
]
for i in range(len(B)):
    a = T0[i] if i else 1; b = T0[i + 1] - 1 if i + 1 < len(T0) else END
    mulai = a + (16 if i else 0)
    c0, t0, c1, t1 = SHOT[i]
    kf(cam, "location", mulai, c0); kf(tgt, "location", mulai, t0)
    kf(cam, "location", b, c1); kf(tgt, "location", b, t1)

# ---------------- render ----------------
sc.render.image_settings.file_format = "PNG"
print("SIAP", END, "frame; baris", T0)
if MODE in ("cek", "ukur"):
    import time
    if MODE == "cek": sc.render.resolution_percentage = 50; sc.cycles.samples = 16
    os.makedirs(DRV + "cek", exist_ok=True)
    for f in [int(x) for x in ARG[1:]]:
        sc.frame_set(f); sc.render.filepath = DRV + f"cek/c_{f:04d}.png"; t_ = time.time()
        bpy.ops.render.render(write_still=True); print("cek", f, round(time.time() - t_, 1), "dtk")
elif MODE == "semua":
    a, z = (int(ARG[1]), int(ARG[2])) if len(ARG) > 2 else (1, END)
    sc.frame_start, sc.frame_end = a, z
    sc.render.resolution_x, sc.render.resolution_y = 540, 960; sc.cycles.samples = 24
    sc.render.filepath = "/content/lil/f_"
    sc.render.use_overwrite = False; sc.render.use_placeholder = True
    bpy.ops.render.render(animation=True)
