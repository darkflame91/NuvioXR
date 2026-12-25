"""Home theater (P7.6): what the eye can see, the light map layout, the bakes and the glTF. Called by home_build.py."""
import math
import time

import bpy
import numpy as np
from mathutils import Vector
from mathutils.bvhtree import BVHTree

HEAD = (0.38, 0.38, 0.30)  # how far the eye may move from the seat, metres each way; behind that the scene has holes


def log(*a):
    print("bake:", *a, flush=True)


def select_only(ob):
    bpy.ops.object.select_all(action="DESELECT")
    ob.select_set(True)
    bpy.context.view_layer.objects.active = ob


def run_textures(B):
    """Grain only: colour divided by its mean, times TEXTURE_MEAN; the colour itself is in the light maps."""
    from pathlib import Path
    def load(path, size, data=False):
        im = B.image(path, data)
        im = im.copy()
        im.scale(size, size)
        a = np.empty(size * size * 4, np.float32)
        im.pixels.foreach_get(a)
        a = a.reshape(size, size, 4)[..., :3].copy()  # as stored: sRGB for colour files
        bpy.data.images.remove(im)
        return a if data else np.where(a <= 0.04045, a / 12.92, ((a + 0.055) / 1.055) ** 2.4)
    out = {}
    for name, path, normal, size, hue, contrast, emboss in (
            ("walnut", "polyhaven/black_walnut_veneer_02/black_walnut_veneer_02_diff_2k.jpg", None, 2048, 1.0, 1.25, 0),
            ("leather", "polyhaven/brown_leather/brown_leather_albedo_2k.jpg", "polyhaven/brown_leather/brown_leather_nor_gl_2k.jpg", 1024, 0.5, 0.9, 0.7),
            ("wool", "polyhaven/poly_wool_herringbone/poly_wool_herringbone_diff_2k.jpg", "polyhaven/poly_wool_herringbone/poly_wool_herringbone_nor_gl_2k.jpg", 1024, 0.5, 1.2, 0.5),
            ("carpet", "ambientcg/Carpet012/x/Carpet012_1K-JPG_Color.jpg", None, 1024, 0.12, 0.5, 0)):
        a = load(B.ASSETS / path, size)
        r = a / a.mean(axis=(0, 1))
        grey = r.mean(axis=2, keepdims=True)
        r = np.maximum(grey + (r - grey) * hue, 0.02) ** contrast
        if normal:
            n = load(B.ASSETS / normal, size, True)
            r = r * np.clip(1 + emboss * (n[..., 1:2] - n[..., 1:2].mean()) * 2, 0.2, 2)
        r = np.clip(r / r.mean(axis=(0, 1)) * B.TEXTURE_MEAN, 0, 1)
        s = np.where(r <= 0.0031308, r * 12.92, 1.055 * r ** (1 / 2.4) - 0.055)
        im = bpy.data.images.new("T_" + name, size, size, alpha=False)
        im.pixels.foreach_set(np.dstack([s, np.ones((size, size, 1))]).astype(np.float32).ravel())
        im.filepath_raw, im.file_format = str(B.WORK / f"T_{name}.png"), "PNG"
        im.save()
        out[name] = im
    # The rug: a drawing without fine lines: soft broken bands across it, a calm border
    h, w = 1024, 1536
    rng = np.random.default_rng(11)
    y, x = np.mgrid[0:h, 0:w] / np.array([h, w]).reshape(2, 1, 1)
    def soft(nx, ny):
        g = rng.normal(0, 1, (ny + 3, nx + 3))
        fx, fy = x * nx, y * ny
        i, j = fx.astype(int), fy.astype(int)
        s = lambda t: t * t * (3 - 2 * t)
        a, b = s(fx - i), s(fy - j)
        return (g[j, i] * (1 - a) + g[j, i + 1] * a) * (1 - b) + (g[j + 1, i] * (1 - a) + g[j + 1, i + 1] * a) * b
    bands = soft(3, 26) * 0.5 + soft(9, 60) * 0.35 + soft(5, 4) * 0.5 + soft(90, 220) * 0.25
    edge = np.minimum(np.minimum(x, 1 - x) * w / h * 1.075, np.minimum(y, 1 - y))
    ramp = lambda a, b: np.clip((edge - a) / (b - a), 0, 1)
    border = ramp(0.055, 0.065) - ramp(0.085, 0.095)
    r = np.clip(1 + 0.10 * bands * ramp(0.09, 0.12) + 0.05 * bands - 0.38 * border, 0.3, 1.6)
    r = r / r.mean() * B.TEXTURE_MEAN
    s = np.repeat((1.055 * r ** (1 / 2.4) - 0.055)[..., None], 3, 2)
    im = bpy.data.images.new("T_rug", w, h, alpha=False)
    im.pixels.foreach_set(np.dstack([s, np.ones((h, w, 1))]).astype(np.float32).ravel())
    im.filepath_raw, im.file_format = str(B.WORK / "T_rug.png"), "PNG"
    im.save()
    out["rug"] = im
    return out


def seen_faces(me):
    """Per polygon: whether some place of the head box sees it."""
    n = len(me.polygons)
    co = np.empty(len(me.vertices) * 3)
    me.vertices.foreach_get("co", co)
    co = co.reshape(-1, 3)
    centre, normal = np.empty(n * 3), np.empty(n * 3)
    me.polygons.foreach_get("center", centre)
    me.polygons.foreach_get("normal", normal)
    centre, normal = centre.reshape(-1, 3), normal.reshape(-1, 3)
    front = np.abs(normal) @ np.array(HEAD) - np.einsum("ij,ij->i", normal, centre) > 0
    tree = BVHTree.FromPolygons([Vector(c) for c in co], [tuple(p.vertices) for p in me.polygons])
    heads = [Vector((x * HEAD[0], y * HEAD[1], z * HEAD[2])) for x, y, z in
             ((0, 0, 0), (-1, 0, 0), (1, 0, 0), (0, 0, 1), (0, 0, -1), (0, 1, 0), (0, -1, 0), (-1, 1, 1), (1, 1, 1), (-1, 1, -1), (1, 1, -1),
              (-1, -1, 1), (1, -1, 1), (-1, -1, -1), (1, -1, -1))]
    seen = np.zeros(n, bool)
    for i in np.flatnonzero(front):
        c, nn = Vector(centre[i]), Vector(normal[i])
        points = [c] + [c.lerp(Vector(co[v]), 0.92) for v in me.polygons[i].vertices]
        for h in heads:
            hit = False
            for p in points:
                d = h - p
                if d.dot(nn) <= 0:
                    continue
                length = d.length
                if tree.ray_cast(p + nn * 5e-5, d / length, length)[0] is None:
                    hit = True
                    break
            if hit:
                seen[i] = True
                break
    # One more ring, so no gaps open at the border of what was sampled.
    vert = np.zeros(len(co), bool)
    for i in np.flatnonzero(seen):
        vert[list(me.polygons[i].vertices)] = True
    for i in np.flatnonzero(front & ~seen):
        if vert[list(me.polygons[i].vertices)].any():
            seen[i] = True
    return seen


def split(ob, mask, name):
    """Moves the masked polygons to a new object; keeps the shading normals."""
    me = ob.data
    normals = np.empty(len(me.loops) * 3, np.float32)
    me.corner_normals.foreach_get("vector", normals)
    a = me.attributes.new("n0", "FLOAT_VECTOR", "CORNER")
    a.data.foreach_set("vector", normals)
    other = ob.copy()
    other.data = me.copy()
    other.name = name
    bpy.context.scene.collection.objects.link(other)
    import bmesh
    for o, drop in ((ob, mask), (other, ~mask)):
        bm = bmesh.new()
        bm.from_mesh(o.data)
        bm.faces.ensure_lookup_table()
        bmesh.ops.delete(bm, geom=[bm.faces[i] for i in np.flatnonzero(drop)], context="FACES")
        bm.to_mesh(o.data)
        bm.free()
        at = o.data.attributes["n0"]
        n = np.empty(len(o.data.loops) * 3, np.float32)
        at.data.foreach_get("vector", n)
        o.data.attributes.remove(at)
        o.data.normals_split_custom_set(n.reshape(-1, 3))
    return other


def layout(ob, B, size, gap=3):
    """Light map UVs: every island as large as the eye sees it, times DETAIL of its material."""
    from bpy_extras.mesh_utils import mesh_linked_uv_islands
    me = ob.data
    me.uv_layers.active = me.uv_layers.new(name="Light")
    select_only(ob)
    bpy.ops.object.mode_set(mode="EDIT")
    bpy.ops.mesh.select_all(action="SELECT")
    bpy.ops.uv.smart_project(angle_limit=math.radians(60), island_margin=0, area_weight=0.6, correct_aspect=False, scale_to_bounds=False)
    bpy.ops.object.mode_set(mode="OBJECT")
    uv = np.empty(len(me.loops) * 2, np.float32)
    layer = me.uv_layers["Light"].data
    layer.foreach_get("uv", uv)
    uv = uv.reshape(-1, 2)
    co = np.array([v.co for v in me.vertices])
    names = [m.name for m in me.materials]
    islands = mesh_linked_uv_islands(me)
    log(len(islands), "islands")
    want_area = 0
    for island in islands:
        loops, world, flat, near, weight = [], 0.0, 0.0, 1e9, 0.0
        for i in island:
            p = me.polygons[i]
            li = list(p.loop_indices)
            loops += li
            q = uv[li]
            flat += abs(np.sum(q[:, 0] * np.roll(q[:, 1], -1) - np.roll(q[:, 0], -1) * q[:, 1])) / 2
            world += p.area
            v = co[list(p.vertices)]
            # texels follow the solid angle, not only the distance: a floor seen flat needs fewer
            c = Vector(p.center)
            dist = max(0.35, c.length)
            facing = max(0.25, abs(p.normal.dot(c)) / dist)
            weight += p.area * (1 / dist ** 2) * math.sqrt(facing)
            near = min(near, dist)
        yc = np.mean([me.polygons[i].center[1] for i in island])
        d = B.DETAIL.get(names[me.polygons[island[0]].material_index], 1.0)
        if yc < -0.6:  # behind the viewer
            d *= 0.45
        elif near < 1.0:  # the own armchair fills half the view when looking down, mostly with even leather
            d *= 0.62
        if world < 1e-9 or flat < 1e-12:
            continue
        per_metre = math.sqrt(weight / world) * d
        s = per_metre * math.sqrt(world / flat)
        loops = np.array(loops)
        uv[loops] *= s
        # A strip narrower than two texels catches no light of its own and shows its neighbour's: widen it.
        low = uv[loops].min(axis=0)
        extent = uv[loops].max(axis=0) - low
        stretch = np.maximum(1, 2.2 / (9.5 * 180 / math.pi) / np.maximum(extent, 1e-9))
        uv[loops] = low + (uv[loops] - low) * np.minimum(stretch, 200)
        want_area += flat * s * s
    uv /= np.abs(uv).max()
    layer.foreach_set("uv", uv.ravel())
    bpy.ops.object.mode_set(mode="EDIT")
    bpy.ops.mesh.select_all(action="SELECT")
    bpy.ops.uv.select_all(action="SELECT")
    bpy.ops.uv.pack_islands(udim_source="CLOSEST_UDIM", rotate=True, rotate_method="CARDINAL", scale=True, margin_method="FRACTION", margin=gap / size / 2, shape_method="CONCAVE")
    bpy.ops.object.mode_set(mode="OBJECT")
    packed = np.empty(len(me.loops) * 2, np.float32)
    layer = me.uv_layers["Light"].data
    layer.foreach_get("uv", packed)
    packed = packed.reshape(-1, 2)
    used = 0.0
    for p in me.polygons:
        q = packed[list(p.loop_indices)]
        used += abs(np.sum(q[:, 0] * np.roll(q[:, 1], -1) - np.roll(q[:, 0], -1) * q[:, 1])) / 2
    ppd = math.sqrt(used * size * size / want_area) * math.pi / 180
    share = {}
    for p in me.polygons:
        q = packed[list(p.loop_indices)]
        k = names[p.material_index]
        share[k] = share.get(k, 0) + abs(np.sum(q[:, 0] * np.roll(q[:, 1], -1) - np.roll(q[:, 0], -1) * q[:, 1])) / 2 / used
    log("share of the light map:", {k: round(float(v), 3) for k, v in sorted(share.items(), key=lambda kv: -kv[1])[:12]})
    log(f"light map {size}: {used * 100:.0f} % used, {ppd:.1f} texels per degree at detail 1; range {packed.min():.4f}..{packed.max():.4f}")


def denoise(raw, normal, size):
    """Intel's denoiser through the compositor, guided by the baked normals."""
    scene = bpy.data.scenes.new("denoise")
    scene.render.resolution_x = scene.render.resolution_y = size
    scene.render.resolution_percentage = 100
    tree = bpy.data.node_groups.new("denoise", "CompositorNodeTree")
    scene.compositing_node_group = tree
    tree.interface.new_socket("Image", in_out="OUTPUT", socket_type="NodeSocketColor")
    a, n = tree.nodes.new("CompositorNodeImage"), tree.nodes.new("CompositorNodeImage")
    a.image, n.image = raw, normal
    d, out = tree.nodes.new("CompositorNodeDenoise"), tree.nodes.new("NodeGroupOutput")
    if "HDR" in d.inputs:
        d.inputs["HDR"].default_value = True
    tree.links.new(a.outputs[0], d.inputs["Image"])
    tree.links.new(n.outputs[0], d.inputs["Normal"])
    tree.links.new(d.outputs[0], out.inputs[0])
    scene.render.image_settings.file_format = "OPEN_EXR"
    scene.render.image_settings.color_depth = "32"
    path = bpy.path.abspath(raw.filepath_raw).replace("raw_", "den_")
    scene.render.filepath = path
    bpy.ops.render.render(write_still=True, scene=scene.name)
    bpy.data.scenes.remove(scene)
    im = bpy.data.images.load(path)
    im.colorspace_settings.name = "Non-Color"
    px = np.empty(size * size * 4, np.float32)
    im.pixels.foreach_get(px)
    bpy.data.images.remove(im)
    return px.reshape(size, size, 4)[..., :3]


def export(B, objects, textures):
    keep = {}
    for ob in objects:
        for slot in ob.material_slots:
            old = slot.material
            texture = B.MATERIALS.get(old.name, (0, 0, 0, 0, None))[4]
            kind = old.name if old.name in B.EMISSIVE else texture or "plain"  # few materials, few draw calls
            if kind not in keep:
                m = bpy.data.materials.new("x")
                p = next(n for n in m.node_tree.nodes if n.type == "BSDF_PRINCIPLED")
                c = 0 if old.name in B.EMISSIVE else B.TEXTURE_MEAN
                p.inputs["Base Color"].default_value = (c, c, c, 1)
                if texture:
                    t = m.node_tree.nodes.new("ShaderNodeTexImage")
                    t.image = textures[texture]
                    m.node_tree.links.new(t.outputs[0], p.inputs["Base Color"])
                m.use_backface_culling = True
                keep[kind] = m
            slot.material = keep[kind]
    for name, m in keep.items():
        if name in bpy.data.materials:
            bpy.data.materials[name].name = name + "_bake"
        m.name = name
    bpy.ops.object.select_all(action="DESELECT")
    for ob in objects:
        ob.select_set(True)
    bpy.ops.export_scene.gltf(filepath=str(B.WORK / "home.glb"), use_selection=True, export_yup=True, export_normals=True,
                              export_texcoords=True, export_materials="EXPORT", export_animations=False, export_tangents=False)


def run(B, samples, size):
    s = bpy.context.scene
    t0 = time.time()
    meshes = [o for o in bpy.data.objects if o.type == "MESH"]
    for o in meshes:
        for u in [u for u in o.data.uv_layers if u.name != "UVMap"]:
            o.data.uv_layers.remove(u)
    select_only(meshes[0])
    for o in meshes:
        o.select_set(True)
    bpy.ops.object.join()
    room = bpy.context.view_layer.objects.active
    room.name = "Room"
    me = room.data
    seen = seen_faces(me)
    tri = lambda m: sum(len(p.vertices) - 2 for p in m.polygons)
    before = tri(me)
    split(room, ~seen, "Hidden")
    names = [m.name for m in room.data.materials]
    emits = np.array([names[p.material_index] in B.EMISSIVE for p in room.data.polygons])
    shine = split(room, emits, "Shine")
    log(f"{tri(room.data)} + {tri(shine.data)} of {before} triangles can be seen; {time.time() - t0:.0f} s")
    layout(room, B, size)
    u = shine.data.uv_layers.new(name="Light")
    u.data.foreach_set("uv", np.full(len(shine.data.loops) * 2, 0.5 / size, np.float32))
    log(f"layout done; {time.time() - t0:.0f} s")
    textures = run_textures(B)

    raw = bpy.data.images.new("raw", size, size, alpha=False, float_buffer=True)
    raw.colorspace_settings.name = "Non-Color"
    normal = bpy.data.images.new("normal", size, size, alpha=False, float_buffer=True)
    normal.colorspace_settings.name = "Non-Color"
    nodes = []
    for m in room.data.materials:
        n = m.node_tree.nodes.new("ShaderNodeTexImage")
        m.node_tree.nodes.active = n
        nodes.append(n)
    select_only(room)
    bake = s.render.bake
    bake.margin, bake.margin_type, bake.use_clear = 6, "EXTEND", True
    bake.use_selected_to_active = False
    s.cycles.use_denoising = False
    s.cycles.use_adaptive_sampling = False
    room.data.uv_layers.active = room.data.uv_layers["Light"]
    room.data.uv_layers["Light"].active_render = False
    s.camera.location = (0, 0, 0)

    for n in nodes:
        n.image = normal
    s.cycles.samples = 16
    B.use_lights({})
    bpy.ops.object.bake(type="NORMAL", normal_space="OBJECT", margin=6, margin_type="EXTEND", use_clear=True)
    px = np.empty(size * size * 4, np.float32)
    normal.pixels.foreach_get(px)
    px = px.reshape(-1, 4)
    px[:, :3] = px[:, :3] * 2 - 1
    normal.pixels.foreach_set(px.ravel())
    normal.filepath_raw, normal.file_format = str(B.WORK / "normal.exr"), "OPEN_EXR"
    normal.save()
    bake.view_from = "ACTIVE_CAMERA"
    for n in nodes:
        n.image = raw
    s.cycles.samples = samples
    for group in B.GROUPS:
        t = time.time()
        B.use_lights({group: 1.0})
        bpy.ops.object.bake(type="COMBINED", margin=6, margin_type="EXTEND", use_clear=True)
        raw.filepath_raw, raw.file_format = str(B.WORK / f"raw_{group}.exr"), "OPEN_EXR"
        raw.save()
        np.save(B.WORK / f"L_{group}.npy", (denoise(raw, normal, size) / B.TEXTURE_MEAN).astype(np.float32)[::-1])
        log(f"{group}: {time.time() - t:.0f} s")
    for m, n in zip(room.data.materials, nodes):
        m.node_tree.nodes.remove(n)
    export(B, [room, shine], textures)
    log(f"all done; {time.time() - t0:.0f} s")
