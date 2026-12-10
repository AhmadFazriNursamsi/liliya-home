# Liliya — maskot berbulu 3D (Blender 4.5, dijalankan tanpa tampilan)
#
#   blender -b -P maskot.py -- <mode> [--preview]
#
# mode:
#   full    : wajah lengkap (untuk cek tampilan)
#   fur     : bulu wajah, bola mata transparan (lubang)  -> lapisan atas
#   eyes    : bola mata saja (bulu/kepala holdout)        -> lapisan bawah
#   closed  : wajah dengan kelopak tertutup                -> bahan kelopak
#   all     : fur + eyes + closed + koordinat mata (json)
#
# Hasil di ./out/. Maskot ini desain sendiri (bukan salinan karakter mana pun).
import bpy, bmesh, math, json, os, sys
from mathutils import Vector
from bpy_extras.object_utils import world_to_camera_view

argv = sys.argv[sys.argv.index('--') + 1:] if '--' in sys.argv else []
MODE = argv[0] if argv else 'full'
PREVIEW = '--preview' in argv
OUT = os.path.abspath(os.path.join(os.path.dirname(__file__), 'out'))
os.makedirs(OUT, exist_ok=True)

W, H = (500, 525) if PREVIEW else (1000, 1050)
SAMPLES = 24 if PREVIEW else 48
CHILDREN = 10 if PREVIEW else 20

PINK = (0.93, 0.36, 0.42)
HAIR_LEN = 0.34   # panjang bulu wajah (satuan dunia; kepala lebar ±4,5)


def hex_rgb(h):
    h = h.lstrip('#')
    c = [int(h[i:i + 2], 16) / 255 for i in (0, 2, 4)]
    return tuple(((x + 0.055) / 1.055) ** 2.4 if x > 0.04045 else x / 12.92 for x in c) + (1,)


def reset():
    bpy.ops.wm.read_factory_settings(use_empty=True)
    sc = bpy.context.scene
    sc.render.engine = 'CYCLES'
    sc.cycles.device = 'CPU'
    sc.cycles.samples = SAMPLES
    sc.cycles.use_denoising = True
    sc.cycles.denoiser = 'OPENIMAGEDENOISE'
    sc.render.resolution_x, sc.render.resolution_y = W, H
    sc.render.resolution_percentage = 100
    sc.render.film_transparent = True
    sc.render.image_settings.file_format = 'PNG'
    sc.render.image_settings.color_mode = 'RGBA'
    sc.view_settings.view_transform = 'AgX'
    sc.view_settings.look = 'AgX - Punchy'
    sc.view_settings.exposure = -0.15
    sc.cycles.max_bounces = 6
    sc.cycles.transparent_max_bounces = 16
    return sc


def mat_principled(name, color, rough=0.5, coat=0.0, sss=0.0, spec=0.5):
    m = bpy.data.materials.new(name)
    m.use_nodes = True
    b = m.node_tree.nodes['Principled BSDF']
    b.inputs['Base Color'].default_value = color
    b.inputs['Roughness'].default_value = rough
    b.inputs['Coat Weight'].default_value = coat
    b.inputs['Coat Roughness'].default_value = 0.05
    b.inputs['Subsurface Weight'].default_value = sss
    b.inputs['Specular IOR Level'].default_value = spec
    return m


def mat_hair():
    m = bpy.data.materials.new('Bulu')
    m.use_nodes = True
    nt = m.node_tree
    for n in list(nt.nodes):
        nt.nodes.remove(n)
    out = nt.nodes.new('ShaderNodeOutputMaterial')
    hair = nt.nodes.new('ShaderNodeBsdfHairPrincipled')
    hair.parametrization = 'COLOR'
    hair.inputs['Roughness'].default_value = 0.45
    hair.inputs['Radial Roughness'].default_value = 0.55
    hair.inputs['Coat'].default_value = 0.0
    hair.inputs['Random Roughness'].default_value = 0.25
    info = nt.nodes.new('ShaderNodeHairInfo')
    ramp = nt.nodes.new('ShaderNodeValToRGB')
    # pangkal lebih gelap, ujung pucat kekuningan (seperti bulu boneka)
    ramp.color_ramp.elements[0].color = hex_rgb('#B3243E')
    ramp.color_ramp.elements[1].color = hex_rgb('#FF9A8C')
    mid = ramp.color_ramp.elements.new(0.5)
    mid.color = hex_rgb('#EE4F62')
    rnd = nt.nodes.new('ShaderNodeMath')
    rnd.operation = 'MULTIPLY_ADD'
    rnd.inputs[1].default_value = 0.18
    nt.links.new(info.outputs['Random'], rnd.inputs[0])
    nt.links.new(info.outputs['Intercept'], rnd.inputs[2])
    nt.links.new(rnd.outputs[0], ramp.inputs['Fac'])
    nt.links.new(ramp.outputs['Color'], hair.inputs['Color'])
    nt.links.new(hair.outputs['BSDF'], out.inputs['Surface'])
    return m


# Posisi dalam ruang dunia (kamera melihat ke +Y dari -Y)
HEAD_R = 1.6
EYES = [(-0.56, 0.32, 0.47), (0.58, 0.28, 0.45)]  # (x, z, radius)
EYE_Y = -HEAD_R * 0.82
MOUTH_Z = -0.66          # pangkal atas mulut (di bawah hidung)
MOUTH_W = 0.34
MOUTH_LEVELS = [0.0, 0.2, 0.4, 0.6, 0.8, 1.0]


def fit_length(obj, idx, target):
    """Blender 4.5: panjang helai nyata tidak sama dengan hair_length (dikali arah/kecepatan).
    Ukur median panjang lalu koreksi hair_length sampai mendekati target (satuan dunia)."""
    import statistics
    st = obj.particle_systems[idx].settings
    for _ in range(5):
        dg = bpy.context.evaluated_depsgraph_get()
        dg.update()
        ps = obj.evaluated_get(dg).particle_systems[idx]
        L = [(p.hair_keys[-1].co - p.hair_keys[0].co).length for p in ps.particles[:400] if len(p.hair_keys) > 1]
        med = statistics.median(L) if L else target
        if abs(med - target) / target < 0.08:
            break
        k = target / med   # panjang nyata sebanding dengan "kecepatan" arah tumbuh
        st.normal_factor *= k
        st.object_align_factor = tuple(x * k for x in st.object_align_factor)
        st.factor_random *= k
    print('PANJANG', obj.name, round(med, 3), '->', target, 'normal', round(st.normal_factor, 4), flush=True)


def _blob(name, loc, size, mat, flat_top=0.0, smile=0.0):
    """Elipsoid; flat_top meratakan bagian atas (bentuk D), smile melengkungkan ujung ke atas."""
    bpy.ops.mesh.primitive_uv_sphere_add(segments=64, ring_count=40, radius=1, location=loc)
    o = bpy.context.object
    o.name = name
    o.scale = size
    bpy.ops.object.transform_apply(scale=True)
    for v in o.data.vertices:
        if flat_top and v.co.z > 0:
            v.co.z *= flat_top
        v.co.z += smile * v.co.x ** 2
    bpy.ops.object.shade_smooth()
    o.data.materials.append(mat)
    return o


def add_mouth(k):
    """Mulut 3D bentuk D (atas datar, bawah bulat) dengan ujung melengkung senyum.
    k 0 = tertutup (garis senyum), 1 = terbuka lebar: rongga gelap, lidah, dua taring."""
    y = -HEAD_R * 1.0 - 0.03
    h = 0.016 + 0.22 * k
    w = MOUTH_W * (0.8 + 0.25 * k)
    z = MOUTH_Z - h * 0.8
    smile = 0.9 - 0.4 * k
    _blob('Bibir', (0, y + 0.015, z), (w + 0.018, 0.09, h + 0.018),
          mat_principled('Bibir', hex_rgb('#9E2440'), rough=0.55, sss=0.2), flat_top=0.25, smile=smile)
    _blob('Mulut', (0, y, z), (w, 0.09, h),
          mat_principled('Rongga', hex_rgb('#2E0610'), rough=0.35, coat=0.5), flat_top=0.25, smile=smile)
    if k > 0.15:
        _blob('Lidah', (0, y - 0.03, z - h * 0.42), (w * 0.62, 0.07, h * 0.5),
              mat_principled('Lidah', hex_rgb('#F0607A'), rough=0.4, coat=0.2, sss=0.35), smile=smile * 0.5)
        ts = 0.035 + 0.035 * min(1.0, k * 1.6)
        for sx in (-1, 1):
            tx = sx * w * 0.5
            bpy.ops.mesh.primitive_cone_add(vertices=24, radius1=ts * 0.5, depth=ts * 1.4,
                                            location=(tx, y - 0.075, z + h * 0.25 + smile * tx * tx - ts * 0.55))
            tooth = bpy.context.object
            tooth.name = 'Taring'
            tooth.rotation_euler = (math.radians(180), 0, 0)
            bpy.ops.object.shade_smooth()
            tooth.data.materials.append(mat_principled('Gigi', hex_rgb('#FFF8F2'), rough=0.2, coat=0.6))


def mouth_box(sc, cam):
    """Kotak piksel yang memuat mulut terbuka penuh (+ tepi), untuk render terpotong."""
    bpy.context.view_layer.update()   # matriks kamera baru terisi setelah update
    y = -HEAD_R * 1.0 - 0.07
    pts = [Vector((x, y, z)) for x in (-0.62, 0.62) for z in (MOUTH_Z + 0.16, MOUTH_Z - 0.56)]
    vs = [world_to_camera_view(sc, cam, p) for p in pts]
    return (max(0.0, min(v.x for v in vs)), min(1.0, max(v.x for v in vs)),
            max(0.0, min(v.y for v in vs)), min(1.0, max(v.y for v in vs)))


def build(closed=False, mouth=0.0):
    sc = reset()
    world = bpy.data.worlds.new('Dunia')
    sc.world = world
    world.use_nodes = True
    world.node_tree.nodes['Background'].inputs['Color'].default_value = hex_rgb('#F49AA3')
    world.node_tree.nodes['Background'].inputs['Strength'].default_value = 0.6

    # Kepala
    bpy.ops.mesh.primitive_uv_sphere_add(segments=96, ring_count=64, radius=HEAD_R, location=(0, 0, 0))
    head = bpy.context.object
    head.name = 'Kepala'
    head.scale = (1.42, 1.0, 1.28)
    bpy.ops.object.transform_apply(scale=True)
    bpy.ops.object.shade_smooth()
    head.data.materials.append(mat_principled('Kulit', hex_rgb('#E8687A'), rough=0.8))

    # Kerapatan bulu: kosong di lubang mata & hidung, tipis di tepinya
    vg = head.vertex_groups.new(name='kerapatan')
    vgl = head.vertex_groups.new(name='panjang')
    for v in head.data.vertices:
        p = v.co
        w, ln = 1.0, 1.0
        for ex, ez, er in EYES:
            d = math.hypot(p.x - ex, p.z - ez) if p.y < 0 else 99
            if d < er * 0.9:
                w = 0.0
            elif d < er * 1.5:
                ln = min(ln, 0.35 + 0.65 * (d - er * 0.9) / (er * 0.6))
        dn = math.hypot(p.x, p.z + 0.32) if p.y < 0 else 99
        if dn < 0.16:
            w = 0.0
        # bulu di sekitar mulut pendek supaya mulut tidak tertutup
        dm = ((p.x / 0.62) ** 2 + ((p.z - MOUTH_Z + 0.18) / 0.36) ** 2) if p.y < 0 else 99
        if dm < 1.0:
            ln = min(ln, 0.25 + 0.75 * dm)
        vg.add([v.index], w, 'REPLACE')
        vgl.add([v.index], ln, 'REPLACE')

    ps_mod = head.modifiers.new('Bulu', 'PARTICLE_SYSTEM')
    ps = ps_mod.particle_system
    ps.vertex_group_density = 'kerapatan'
    ps.vertex_group_length = 'panjang'
    st = ps.settings
    st.type = 'HAIR'
    st.count = 24000 if not PREVIEW else 16000
    st.emit_from = 'FACE'
    st.use_emit_random = True
    st.normal_factor = 0.55
    st.object_align_factor = (0.0, -0.25, -0.75)   # rebah ke bawah & sedikit ke depan
    st.factor_random = 0.35
    st.hair_length = 0.16   # HARUS setelah pengaturan arah (arah ikut mengubah panjang)
    if hasattr(st, 'length_random'):
        st.length_random = 0.35
    st.child_type = 'INTERPOLATED'
    st.child_percent = CHILDREN
    st.rendered_child_count = CHILDREN
    st.child_length = 1.0
    st.child_length_threshold = 0.3
    st.clump_factor = 0.65
    st.clump_shape = -0.45
    st.roughness_1 = 0.09
    st.roughness_1_size = 1.4
    st.roughness_endpoint = 0.06
    st.roughness_2 = 0.05
    st.roughness_2_size = 0.6
    st.kink = 'NO'
    st.root_radius = 1.0
    st.tip_radius = 0.0
    st.radius_scale = 0.011
    st.use_close_tip = True
    st.display_step = 3
    st.render_step = 4
    head.data.materials.append(mat_hair())
    st.material = 2
    fit_length(head, 0, HAIR_LEN)

    # Bola mata
    eyes = []
    for i, (ex, ez, er) in enumerate(EYES):
        bpy.ops.mesh.primitive_uv_sphere_add(segments=64, ring_count=48, radius=er, location=(ex, EYE_Y, ez))
        e = bpy.context.object
        e.name = f'Mata{i + 1}'
        bpy.ops.object.shade_smooth()
        e.data.materials.append(mat_principled('PutihMata', hex_rgb('#F6F0EE'), rough=0.12, coat=1.0, sss=0.08))
        eyes.append(e)
        if closed:
            # kelopak: cangkang sedikit lebih besar, berbulu pendek, menutup bola mata
            bpy.ops.mesh.primitive_uv_sphere_add(segments=64, ring_count=48, radius=er * 1.06, location=(ex, EYE_Y, ez))
            lid = bpy.context.object
            lid.name = f'Kelopak{i + 1}'
            bpy.ops.object.shade_smooth()
            lid.data.materials.append(mat_principled('KulitKelopak', hex_rgb('#E05E6C'), rough=0.75))
            m = lid.modifiers.new('BuluKelopak', 'PARTICLE_SYSTEM')
            s2 = m.particle_system.settings
            s2.type = 'HAIR'
            s2.count = 2500 if not PREVIEW else 1200
            s2.normal_factor = 1.0
            s2.object_align_factor = (0, 0, -0.5)
            s2.factor_random = 0.2
            s2.hair_length = 0.07
            s2.child_type = 'INTERPOLATED'
            s2.child_percent = CHILDREN
            s2.rendered_child_count = CHILDREN
            s2.clump_factor = 0.2
            s2.roughness_1 = 0.03
            s2.root_radius, s2.tip_radius, s2.radius_scale = 1.0, 0.0, 0.0045
            lid.data.materials.append(head.data.materials[1])
            s2.material = 2
            fit_length(lid, 0, 0.06)

    # Hidung
    bpy.ops.mesh.primitive_uv_sphere_add(segments=48, ring_count=32, radius=0.15, location=(0, -HEAD_R * 1.08, -0.3))
    nose = bpy.context.object
    nose.name = 'Hidung'
    nose.scale = (1.5, 1.0, 0.95)
    bpy.ops.object.shade_smooth()
    nose.data.materials.append(mat_principled('Hidung', hex_rgb('#F79A90'), rough=0.25, coat=0.6, sss=0.2))

    add_mouth(mouth)

    # Cahaya studio lembut
    def area(name, loc, energy, size, color):
        bpy.ops.object.light_add(type='AREA', location=loc)
        l = bpy.context.object
        l.name = name
        l.data.energy = energy
        l.data.size = size
        l.data.color = color[:3]
        d = Vector((0, 0, 0)) - Vector(loc)
        l.rotation_euler = d.to_track_quat('-Z', 'Y').to_euler()
        return l
    area('Kunci', (-3.5, -6.0, 4.0), 900, 5.0, (1.0, 0.86, 0.78))
    area('Isi', (4.5, -5.0, 0.5), 300, 6.0, (1.0, 0.72, 0.76))
    area('Tepi', (0.0, 4.0, 5.0), 600, 4.0, (1.0, 0.75, 0.6))
    area('Bawah', (0.0, -4.0, -4.0), 120, 6.0, (1.0, 0.85, 0.85))
    area('Kilau', (-1.6, -7.0, 2.4), 60, 0.35, (1.0, 1.0, 1.0))   # titik kilau di bola mata

    # Kamera
    bpy.ops.object.camera_add(location=(0, -7.6, 0.05))
    cam = bpy.context.object
    cam.rotation_euler = (math.radians(90), 0, 0)
    cam.data.lens = 85
    cam.data.sensor_width = 36
    sc.camera = cam
    return sc, head, eyes, cam


def render(path):
    bpy.context.scene.render.filepath = path
    bpy.ops.render.render(write_still=True)
    print('RENDER', path, flush=True)


def eye_coords(sc, cam, eyes):
    res = []
    for e, (ex, ez, er) in zip(eyes, EYES):
        c = world_to_camera_view(sc, cam, e.location)
        side = world_to_camera_view(sc, cam, e.location + Vector((er, 0, 0)))
        top = world_to_camera_view(sc, cam, e.location + Vector((0, 0, er)))
        res.append({
            'cx': round(c.x * W, 1), 'cy': round((1 - c.y) * H, 1),
            'rx': round(abs(side.x - c.x) * W, 1), 'ry': round(abs(top.y - c.y) * H, 1),
        })
    nose = bpy.data.objects['Hidung']
    n = world_to_camera_view(sc, cam, nose.location)
    return {'w': W, 'h': H, 'eyes': res, 'nose': {'x': round(n.x * W, 1), 'y': round((1 - n.y) * H, 1)}}


def main():
    tag = '-prev' if PREVIEW else ''
    if MODE == 'fullmouth':      # cek tampilan mulut terbuka
        sc, head, eyes, cam = build(mouth=0.8)
        sc.render.film_transparent = False
        render(f'{OUT}/fullmouth{tag}.png')
    if MODE in ('full',):
        sc, head, eyes, cam = build()
        sc.render.film_transparent = False
        render(f'{OUT}/full{tag}.png')
    if MODE in ('fur', 'all'):
        sc, head, eyes, cam = build()
        for e in eyes:
            e.is_holdout = True
        render(f'{OUT}/fur{tag}.png')
        with open(f'{OUT}/coords{tag}.json', 'w') as f:
            json.dump(eye_coords(sc, cam, eyes), f, indent=1)
    if MODE in ('eyes', 'all'):
        sc, head, eyes, cam = build()
        head.is_holdout = True
        bpy.data.objects['Hidung'].is_holdout = True
        render(f'{OUT}/eyes{tag}.png')
    if MODE in ('closed', 'all'):
        sc, head, eyes, cam = build(closed=True)
        render(f'{OUT}/closed{tag}.png')
    if MODE in ('mouth', 'all'):
        info = None
        for i, k in enumerate(MOUTH_LEVELS):
            sc, head, eyes, cam = build(mouth=k)
            x0, x1, y0, y1 = mouth_box(sc, cam)
            sc.render.use_border = True
            sc.render.use_crop_to_border = True
            sc.render.border_min_x, sc.render.border_max_x = x0, x1
            sc.render.border_min_y, sc.render.border_max_y = y0, y1
            render(f'{OUT}/mouth{i}{tag}.png')
            info = {'x': round(x0 * W), 'y': round((1 - y1) * H), 'w': round((x1 - x0) * W), 'h': round((y1 - y0) * H),
                    'levels': MOUTH_LEVELS}
        with open(f'{OUT}/mouth{tag}.json', 'w') as f:
            json.dump(info, f, indent=1)


main()
