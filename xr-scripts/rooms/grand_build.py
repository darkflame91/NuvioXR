"""Grand theater (P7.5), run inside Blender: builds the hall by code and saves it as a .blend.

    Blender -b --factory-startup --python xr-scripts/rooms/grand_build.py -- <work folder> <downloads folder>

Order: grand_ornament.py -> this -> grand_render.py -> grand_pack.py (see that file for the whole idea).
Blender axes, metres at scale 1: the seated eye is the origin, +Y towards the screen, +Z up, +X right.
Collections: hall (seen in the hall pictures), near_* (seats with real triangles in the headset, own pictures),
lights_house / lights_film / lights_screen (one is on per light state), depth (stand-ins for the depth picture).
Mesh colour attribute "paint": r = gold leaf, g = dark hollows, b = free use.
"""

import math
import sys
from pathlib import Path

import bpy
import numpy as np
from mathutils import Matrix

sys.path.insert(0, str(Path(__file__).resolve().parent))
from grand_layout import *  # noqa: E402,F403  every shared size

WORK, DOWNLOADS = (Path(p) for p in sys.argv[sys.argv.index("--") + 1:][:2])
rng = np.random.default_rng(11)
bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
collections = {}
for c in ("hall", "near_a", "near_b", "near_c", "near_d", "lights_house", "lights_film", "lights_screen", "depth"):
    collections[c] = bpy.data.collections.new(c)
    scene.collection.children.link(collections[c])
TAU = 2 * math.pi


# --- ornaments ------------------------------------------------------------------------------------------------------

def blur(z, n):
    for axis in (0, 1):
        z = sum(np.roll(z, k, axis) for k in range(-n, n + 1)) / (2 * n + 1)
    return z


ORNAMENT = {p.stem: np.load(p) for p in (WORK / "ornament").glob("*.npy")}
HOLLOW = {k: np.clip((blur(z, max(2, z.shape[0] // 40)) - z) * 2.6 + 0.35 * (z < 0.05), 0, 1) for k, z in ORNAMENT.items()}


def sample(z, u, v, wrap_u=True, wrap_v=False):
    """Bilinear; u, v in tiles; outside 0 unless wrapped."""
    H, W = z.shape
    x, y = np.asarray(u) * W - 0.5, np.asarray(v) * H - 0.5
    inside = np.ones(np.broadcast(x, y).shape, bool)
    if not wrap_u:
        inside &= (x >= 0) & (x < W - 1)
    if not wrap_v:
        inside &= (y >= 0) & (y < H - 1)
    ix, iy = np.floor(x).astype(int), np.floor(y).astype(int)
    fx, fy = x - ix, y - iy
    g = lambda a, b: z[b % H, a % W]
    out = (g(ix, iy) * (1 - fx) + g(ix + 1, iy) * fx) * (1 - fy) + (g(ix, iy + 1) * (1 - fx) + g(ix + 1, iy + 1) * fx) * fy
    return np.where(inside, out, 0)


# --- meshes ---------------------------------------------------------------------------------------------------------

def link(obj, where="hall", matrix=None):
    collections[where].objects.link(obj)
    if matrix is not None:
        obj.matrix_world = matrix
    return obj


def mesh_of(name, verts, quads, materials, paint=None, uv=None, slots=None, smooth=True):
    verts, quads = np.asarray(verts, np.float32).reshape(-1, 3), np.asarray(quads, np.int32)
    me = bpy.data.meshes.new(name)
    n = quads.shape[1]
    me.vertices.add(len(verts))
    me.vertices.foreach_set("co", verts.ravel())
    keep = np.ones(quads.shape, bool)
    if n == 4:
        keep[:, 3] = quads[:, 2] != quads[:, 3]  # (a, b, c, c) is a triangle
    loops = quads[keep]
    me.loops.add(len(loops))
    me.loops.foreach_set("vertex_index", loops)
    me.polygons.add(len(quads))
    me.polygons.foreach_set("loop_start", np.concatenate([[0], np.cumsum(keep.sum(1))[:-1]]).astype(np.int32))
    for m in materials if isinstance(materials, (list, tuple)) else [materials]:
        me.materials.append(m)
    if slots is not None:
        me.polygons.foreach_set("material_index", np.asarray(slots, np.int32))
    me.polygons.foreach_set("use_smooth", np.full(len(quads), smooth))
    if paint is not None:
        a = me.color_attributes.new("paint", "FLOAT_COLOR", "POINT")
        rgba = np.ones((len(verts), 4), np.float32)
        rgba[:, :3] = np.asarray(paint, np.float32).reshape(-1, 3)
        a.data.foreach_set("color", rgba.ravel())
    if uv is not None:
        layer = me.uv_layers.new(name="uv")
        layer.data.foreach_set("uv", np.asarray(uv, np.float32).reshape(-1, 2)[loops].ravel())
    me.update(calc_edges=True)
    return me


def grid_quads(m, n, close_m=False, close_n=False):
    i, j = np.meshgrid(np.arange(m if close_m else m - 1), np.arange(n if close_n else n - 1), indexing="ij")
    a, b = i, (i + 1) % m
    c, d = j, (j + 1) % n
    return np.stack([a * n + c, b * n + c, b * n + d, a * n + d], -1).reshape(-1, 4)


def grid(name, P, material, paint=None, uv=None, close=(False, False), flip=False, where="hall", matrix=None, smooth=True):
    m, n = P.shape[:2]
    q = grid_quads(m, n, *close)
    if flip:
        q = q[:, ::-1]
    me = mesh_of(name, P, q, material, paint, uv, smooth=smooth)
    return link(bpy.data.objects.new(name, me), where, matrix) if where else me


def box(name, low, high, material, where="hall", matrix=None, bevel=0.0):
    x, y, z = zip(low, high)
    v = [(x[i], y[j], z[k]) for i in (0, 1) for j in (0, 1) for k in (0, 1)]
    q = [(0, 1, 3, 2), (4, 6, 7, 5), (0, 4, 5, 1), (2, 3, 7, 6), (0, 2, 6, 4), (1, 5, 7, 3)]
    o = link(bpy.data.objects.new(name, mesh_of(name, v, q, material, smooth=False)), where, matrix)
    if bevel:
        b = o.modifiers.new("bevel", "BEVEL")
        b.width, b.segments = bevel, 3
    return o


def quad(name, corners, material, where="hall", matrix=None):
    return link(bpy.data.objects.new(name, mesh_of(name, corners, [(0, 1, 2, 3)], material, uv=[(0, 0), (1, 0), (1, 1), (0, 1)],
                                                   smooth=False)), where, matrix)


def smoothstep(a, b, x):
    t = np.clip((np.asarray(x, float) - a) / (b - a), 0, 1)
    return t * t * (3 - 2 * t)


# --- mouldings ------------------------------------------------------------------------------------------------------

def arc(cx, cy, r, a0, a1, n=10):
    a = np.radians(np.linspace(a0, a1, n))
    return [(cx + r * math.cos(t), cy + r * math.sin(t)) for t in a]


def resample(points, step):
    """Points at most `step` apart, corners kept -> (points, arc length)."""
    p = np.asarray(points, float)
    p = p[np.concatenate([[True], np.linalg.norm(np.diff(p, axis=0), axis=1) > 1e-6])]
    out = [p[:1]]
    for a, b in zip(p[:-1], p[1:]):
        n = max(1, int(math.ceil(np.linalg.norm(b - a) / step)))
        out.append(a + (b - a) * (np.arange(1, n + 1) / n)[:, None])
    p = np.concatenate(out)
    return p, np.concatenate([[0], np.cumsum(np.linalg.norm(np.diff(p, axis=0), axis=1))])


def moulding(name, path, up, profile, bands, material, step=0.02, closed=False, where="hall", matrix=None, side=1, gold=0.0):
    """Sweeps `profile` [(out, up)] along the corners `path`; `out` = to the left of the path seen against `up` * side.
    bands: (from, to, ornament, tile length, height, gold ground, gold ornament) in arc length of the profile."""
    path, up = np.asarray(path, float), np.asarray(up, float)
    if closed:
        path = np.vstack([path, path[:1]])
    seg = np.diff(path, axis=0)
    length = np.linalg.norm(seg, axis=1)
    normal = np.cross(up, seg / length[:, None]) * side
    before = np.vstack([normal[-1:] if closed else normal[:1], normal[:-1]])
    mitre = (before + normal) / (1 + (before * normal).sum(1))[:, None]
    mitre = np.vstack([mitre, mitre[:1] if closed else normal[-1:]])
    prof, s = resample(profile, step)
    tangent = np.gradient(prof, s, axis=0)
    pn = np.stack([tangent[:, 1], -tangent[:, 0]], 1)
    pn /= np.linalg.norm(pn, axis=1)[:, None]
    P, along, N = [], [], []
    start = 0.0
    for i in range(len(seg)):
        n = max(1, int(math.ceil(length[i] / step)))
        t = np.arange(n + (i == len(seg) - 1)) / n
        a = path[i] + mitre[i] * prof[:, :1] + up * prof[:, 1:]
        b = path[i + 1] + mitre[i + 1] * prof[:, :1] + up * prof[:, 1:]
        P.append(a[None] * (1 - t[:, None, None]) + b[None] * t[:, None, None])
        along.append(start + t * length[i])
        N.append(np.broadcast_to((normal[i] * pn[:, :1] + up * pn[:, 1:])[None], P[-1].shape))
        start += length[i]
    P, N, along = np.concatenate(P), np.concatenate(N), np.concatenate(along)
    paint = np.zeros(P.shape, np.float32)
    paint[..., 0] = gold
    lift = np.zeros(P.shape[:2])
    for a, b, what, tile, height, ground, leaf in bands:
        j = np.where((s >= a) & (s <= b))[0]
        if what is None:
            paint[:, j, 0] = ground
            continue
        tiles = max(1, round(start / tile))
        u = along[:, None] / start * tiles + 0.5 * tiles % 1
        v = ((s[j] - a) / (b - a))[None]
        h = sample(ORNAMENT[what], u, v)
        lift[:, j] = h * height
        paint[:, j, 0] = ground + (leaf - ground) * smoothstep(0.04, 0.22, h)
        paint[:, j, 1] = sample(HOLLOW[what], u, v)
    return grid(name, P + N * lift[..., None], material, paint, flip=side > 0, where=where, matrix=matrix)


def plaque(name, what, w, h, height, material, matrix, step=0.012, gold=(1.0, 1.0), cut=True, bulge=None, where="hall", tiles=(1, 1)):
    """A piece of ornament on a surface: local x right, y out of the wall, z up; cut = only the raised parts."""
    x, z = np.arange(-w / 2, w / 2 + step, step), np.arange(-h / 2, h / 2 + step, step)
    X, Z = np.meshgrid(x, z, indexing="ij")
    u, v = (X / w + 0.5) * tiles[0], (Z / h + 0.5) * tiles[1]
    H = sample(ORNAMENT[what], u, v, tiles[0] > 1, tiles[1] > 1)
    paint = np.stack([gold[0] + (gold[1] - gold[0]) * smoothstep(0.03, 0.2, H), sample(HOLLOW[what], u, v, tiles[0] > 1, tiles[1] > 1),
                      np.zeros_like(H)], -1)
    Y = H * height + (bulge(X, Z) if bulge else 0)
    P = np.stack([X, Y, Z], -1)
    q = grid_quads(*H.shape)[:, ::-1]
    if cut:
        q = q[H.ravel()[q].max(axis=1) > 0.02]
        P[..., 1] -= 0.012 * (H < 0.02)
    me = mesh_of(name, P, q, material, paint)
    return link(bpy.data.objects.new(name, me), where, matrix)


def frame(origin, along, out):
    """Local x = along, y = out of the wall, z = up."""
    a, n = np.asarray(along, float), np.asarray(out, float)
    return Matrix(((a[0], n[0], 0, origin[0]), (a[1], n[1], 0, origin[1]), (a[2], n[2], 1, origin[2]), (0, 0, 0, 1)))


def tube(points, r, sides=10):
    """-> vertices, quads of a round bar along points; r per point or constant."""
    p = np.asarray(points, float)
    r = np.broadcast_to(r, len(p))
    t = np.gradient(p, axis=0)
    t /= np.linalg.norm(t, axis=1)[:, None]
    ref = np.where(np.abs(t[:, 2:]) > 0.9, [[1.0, 0, 0]], [[0, 0, 1.0]])
    a = np.cross(t, ref)
    a /= np.linalg.norm(a, axis=1)[:, None]
    b = np.cross(t, a)
    k = np.arange(sides) * TAU / sides
    v = p[:, None] + r[:, None, None] * (a[:, None] * np.cos(k)[None, :, None] + b[:, None] * np.sin(k)[None, :, None])
    return v.reshape(-1, 3), grid_quads(len(p), sides, close_n=True)


def lathe(name, profile, material, segments=48, where="hall", matrix=None, step=None, gold=1.0, flute=None):
    p = np.asarray(profile, float) if step is None else resample(profile, step)[0]
    a = np.arange(segments) * TAU / segments
    r = np.repeat(p[:, :1], segments, 1)
    if flute:
        r = r * flute(a[None], p[:, 1:])
    P = np.stack([r * np.cos(a), r * np.sin(a), np.repeat(p[:, 1:], segments, 1)], -1)
    paint = np.zeros(P.shape)
    paint[..., 0] = gold if np.isscalar(gold) else gold(p[:, 1])[:, None]
    return grid(name, P, material, paint, close=(False, True), flip=True, where=where, matrix=matrix)


class Parts:
    """Collects vertices and faces of many small pieces into one mesh."""

    def __init__(self):
        self.v, self.q, self.m, self.p, self.n = [], [], [], [], 0

    def add(self, v, q, material=0, paint=(1, 0, 0)):
        v = np.asarray(v, float).reshape(-1, 3)
        q = np.asarray(q)
        if q.shape[1] == 3:
            q = np.concatenate([q, q[:, 2:]], 1)
        # Every piece is a closed body or a cap: turn its faces outwards (the headset draws front sides only).
        c = v[q]
        n = np.cross(c[:, 1] - c[:, 0], c[:, 2] - c[:, 0]) + np.cross(c[:, 2] - c[:, 0], c[:, 3] - c[:, 0])
        if (n * (c.mean(1) - v.mean(0))).sum() < 0:
            q = np.where((q[:, 2] == q[:, 3])[:, None], q[:, [1, 0, 2, 2]], q[:, ::-1])
        self.v.append(v)
        self.q.append(q + self.n)
        self.m.append(np.broadcast_to(material, len(q)))
        self.p.append(np.broadcast_to(paint, v.shape))
        self.n += len(v)
        return self

    def mesh(self, name, materials):
        q = np.concatenate(self.q)
        return mesh_of(name, np.concatenate(self.v), q, materials, np.concatenate(self.p), slots=np.concatenate(self.m))


# --- materials ------------------------------------------------------------------------------------------------------

def material(name, color, rough=0.5, metal=0.0, **more):
    m = bpy.data.materials.new(name)
    m.use_nodes = True
    b = m.node_tree.nodes["Principled BSDF"]
    b.inputs["Base Color"].default_value = (*color, 1)
    b.inputs["Roughness"].default_value = rough
    b.inputs["Metallic"].default_value = metal
    for k, v in more.items():
        b.inputs[k.replace("_", " ")].default_value = v
    return m


def nodes_of(m):
    return m.node_tree.nodes, m.node_tree.links, m.node_tree.nodes["Principled BSDF"]


def add(ns, kind, inputs=None, **attributes):
    n = ns.new(kind)
    for k, v in attributes.items():
        setattr(n, k, v)
    for k, v in (inputs or {}).items():
        n.inputs[k].default_value = v
    return n


def picture(ns, path, colour, box_blend=0.25):
    image = bpy.data.images.load(str(path), check_existing=True)
    image.colorspace_settings.name = "sRGB" if colour else "Non-Color"
    return add(ns, "ShaderNodeTexImage", image=image, projection="BOX", projection_blend=box_blend)


def plaster(name, cream, gold_rough=0.27):
    """Painted plaster with gold leaf where paint.r says so; hollows are darker and duller."""
    m = material(name, cream, 0.55)
    ns, ln, b = nodes_of(m)
    paint = add(ns, "ShaderNodeVertexColor", layer_name="paint")
    split = add(ns, "ShaderNodeSeparateColor")
    ln.new(paint.outputs["Color"], split.inputs[0])
    where = add(ns, "ShaderNodeTexCoord")
    noise = add(ns, "ShaderNodeTexNoise", {"Scale": 3.0, "Detail": 6.0, "Roughness": 0.65})
    ln.new(where.outputs["Object"], noise.inputs["Vector"])
    fine = add(ns, "ShaderNodeTexNoise", {"Scale": 45.0, "Detail": 4.0})
    ln.new(where.outputs["Object"], fine.inputs["Vector"])

    def mix(a, b_, factor, kind="RGBA", blend="MIX"):
        x = add(ns, "ShaderNodeMix", data_type=kind, blend_type=blend) if kind == "RGBA" else add(ns, "ShaderNodeMix", data_type=kind)
        A, B = (x.inputs[6], x.inputs[7]) if kind == "RGBA" else (x.inputs[2], x.inputs[3])
        for socket, value in ((A, a), (B, b_), (x.inputs[0], factor)):
            if hasattr(value, "is_output"):
                ln.new(value, socket)
            else:
                socket.default_value = value
        return x.outputs[2] if kind == "RGBA" else x.outputs[0]

    cream_v = mix((*cream, 1), (*[c * 0.80 for c in cream], 1), noise.outputs["Fac"])
    cream_h = mix(cream_v, (*[c * f for c, f in zip(cream, (0.34, 0.26, 0.18))], 1), split.outputs["Green"])
    leaf = mix((0.95, 0.62, 0.23, 1), (0.80, 0.47, 0.15, 1), noise.outputs["Fac"])
    leaf_h = mix(leaf, (0.20, 0.095, 0.03, 1), split.outputs["Green"])
    ln.new(mix(cream_h, leaf_h, split.outputs["Red"]), b.inputs["Base Color"])
    metal = add(ns, "ShaderNodeMath", {1: 0.92}, operation="MULTIPLY")
    ln.new(split.outputs["Red"], metal.inputs[0])
    ln.new(metal.outputs[0], b.inputs["Metallic"])
    leaf_r = mix(gold_rough - 0.04, gold_rough + 0.16, noise.outputs["Fac"], "FLOAT")
    leaf_r = mix(leaf_r, 0.6, split.outputs["Green"], "FLOAT")
    ln.new(mix(0.5, leaf_r, split.outputs["Red"], "FLOAT"), b.inputs["Roughness"])
    bump = add(ns, "ShaderNodeBump", {"Strength": 0.12, "Distance": 0.004})
    ln.new(fine.outputs["Fac"], bump.inputs["Height"])
    ln.new(bump.outputs[0], b.inputs["Normal"])
    return m


def velvet(name, color, tint, sheen=0.8, scale=3.5, vary=True):
    """Pile that lights up at grazing angles; the photographed velvet gives the brushed patches."""
    m = material(name, color, 0.9, 0.0, Sheen_Weight=sheen, Sheen_Roughness=0.32, Sheen_Tint=(*tint, 1))
    b = nodes_of(m)[2]
    b.inputs["Specular IOR Level"].default_value = 0.03
    ns, ln, _ = nodes_of(m)
    folder = DOWNLOADS / "polyhaven/velour_velvet"
    at = add(ns, "ShaderNodeTexCoord")
    place = add(ns, "ShaderNodeMapping")
    place.inputs["Scale"].default_value = (scale, scale, scale)
    if vary:
        info = add(ns, "ShaderNodeObjectInfo")
        shift = add(ns, "ShaderNodeVectorMath", {1: (7.0, 5.0, 3.0)}, operation="SCALE")
        shift.inputs["Scale"].default_value = 9.0
        ln.new(info.outputs["Random"], shift.inputs[0])
        ln.new(shift.outputs[0], place.inputs["Location"])
    ln.new(at.outputs["Object"], place.inputs["Vector"])
    diff = picture(ns, folder / "velour_velvet_diff_2k.jpg", True)
    ln.new(place.outputs[0], diff.inputs[0])
    grey = add(ns, "ShaderNodeSeparateColor")
    ln.new(diff.outputs[0], grey.inputs[0])
    level = add(ns, "ShaderNodeMapRange", {1: 0.30, 2: 0.52, 3: 0.45, 4: 1.5})
    ln.new(grey.outputs["Red"], level.inputs[0])
    big = add(ns, "ShaderNodeTexNoise", {"Scale": 2.2 * scale, "Detail": 3.0, "Distortion": 0.3})
    ln.new(at.outputs["Object"], big.inputs["Vector"])
    patch = add(ns, "ShaderNodeMapRange", {1: 0.3, 2: 0.7, 3: 0.86, 4: 1.14})
    ln.new(big.outputs["Fac"], patch.inputs[0])
    both = add(ns, "ShaderNodeMath", operation="MULTIPLY")
    ln.new(level.outputs[0], both.inputs[0])
    ln.new(patch.outputs[0], both.inputs[1])
    for value, socket in ((color, "Base Color"), (tint, "Sheen Tint")):
        x = add(ns, "ShaderNodeVectorMath", {0: value}, operation="SCALE")
        ln.new(both.outputs[0], x.inputs["Scale"])
        ln.new(x.outputs[0], b.inputs[socket])
    nor = picture(ns, folder / "velour_velvet_nor_gl_2k.jpg", False)
    ln.new(place.outputs[0], nor.inputs[0])
    height = add(ns, "ShaderNodeBump", {"Strength": 0.25, "Distance": 0.002})
    ln.new(grey.outputs["Red"], height.inputs["Height"])
    ln.new(height.outputs[0], b.inputs["Normal"])
    return m


def wood(name, tint, rough=0.32, turn=(0, 0, 0), scale=1.0, coat=0.4):
    m = material(name, tint, rough, Coat_Weight=coat, Coat_Roughness=0.12)
    ns, ln, b = nodes_of(m)
    folder = DOWNLOADS / "polyhaven/black_walnut_veneer_02"
    at, place = add(ns, "ShaderNodeTexCoord"), add(ns, "ShaderNodeMapping")
    place.inputs["Rotation"].default_value = turn
    place.inputs["Scale"].default_value = (scale,) * 3
    ln.new(at.outputs["Object"], place.inputs["Vector"])
    diff = picture(ns, folder / "black_walnut_veneer_02_diff_2k.jpg", True)
    ln.new(place.outputs[0], diff.inputs[0])
    gamma = add(ns, "ShaderNodeGamma", {1: 1.7})
    ln.new(diff.outputs[0], gamma.inputs[0])
    x = add(ns, "ShaderNodeMix", data_type="RGBA", blend_type="MULTIPLY")
    x.inputs[0].default_value = 1
    x.inputs[7].default_value = (*tint, 1)
    ln.new(gamma.outputs[0], x.inputs[6])
    ln.new(x.outputs[2], b.inputs["Base Color"])
    return m


def patterned(name, dark, light, rough, uv, scale, picture_path, sheen=0.0, contrast=(0.25, 0.75), spec=0.5):
    """Two tones by the damask drawing: silk (the pattern shines) or carpet."""
    m = material(name, dark, rough[0], Sheen_Weight=sheen)
    ns, ln, b = nodes_of(m)
    b.inputs["Specular IOR Level"].default_value = spec
    at, place = add(ns, "ShaderNodeTexCoord"), add(ns, "ShaderNodeMapping")
    place.inputs["Scale"].default_value = scale
    ln.new(at.outputs["UV" if uv else "Object"], place.inputs["Vector"])
    image = bpy.data.images.load(str(picture_path), check_existing=True)
    image.colorspace_settings.name = "Non-Color"
    tex = add(ns, "ShaderNodeTexImage", image=image)
    ln.new(place.outputs[0], tex.inputs[0])
    step = add(ns, "ShaderNodeMapRange", {1: contrast[0], 2: contrast[1]})
    ln.new(tex.outputs[0], step.inputs[0])
    noise = add(ns, "ShaderNodeTexNoise", {"Scale": 160.0 if not uv else 90.0, "Detail": 2.0})
    ln.new(at.outputs["Object"], noise.inputs["Vector"])
    x = add(ns, "ShaderNodeMix", data_type="RGBA")
    x.inputs[6].default_value, x.inputs[7].default_value = (*dark, 1), (*light, 1)
    ln.new(step.outputs[0], x.inputs[0])
    n = add(ns, "ShaderNodeMapRange", {1: 0.3, 2: 0.7, 3: 0.75, 4: 1.25})
    ln.new(noise.outputs["Fac"], n.inputs[0])
    y = add(ns, "ShaderNodeVectorMath", operation="SCALE")
    ln.new(x.outputs[2], y.inputs[0])
    ln.new(n.outputs[0], y.inputs["Scale"])
    ln.new(y.outputs[0], b.inputs["Base Color"])
    r = add(ns, "ShaderNodeMapRange", {3: rough[0], 4: rough[1]})
    ln.new(step.outputs[0], r.inputs[0])
    ln.new(r.outputs[0], b.inputs["Roughness"])
    return m


def glow(name, color, strength):
    """Lamps that are only looked at: the light itself comes from Blender lamps (less noise)."""
    m = bpy.data.materials.new(name)
    m.use_nodes = True
    ns = m.node_tree.nodes
    ns.clear()
    e = add(ns, "ShaderNodeEmission", {0: (*color, 1), 1: strength}, name="emission")
    o = add(ns, "ShaderNodeOutputMaterial")
    m.node_tree.links.new(e.outputs[0], o.inputs[0])
    return m


def drawing(name):
    """A height map as a picture for the pattern materials."""
    z = ORNAMENT[name]
    image = bpy.data.images.new(name, z.shape[1], z.shape[0], float_buffer=False, is_data=True)
    rgba = np.ones((*z.shape, 4), np.float32)
    rgba[..., :3] = z[..., None]
    image.pixels.foreach_set(rgba.ravel())
    path = WORK / "ornament" / f"{name}.png"
    image.filepath_raw, image.file_format = str(path), "PNG"
    image.save()
    return path


CREAM = (0.66, 0.53, 0.36)
PLASTER = plaster("plaster", CREAM)
PLASTER_DEEP = plaster("plaster_deep", (0.34, 0.055, 0.045))  # the red ground behind gold ornament
VELVET = velvet("velvet", (0.135, 0.0052, 0.013), (0.58, 0.06, 0.07), 0.95)
CURTAIN = velvet("curtain", (0.18, 0.0062, 0.013), (0.68, 0.06, 0.065), 0.9, 1.2, False)
BLACK = velvet("masking", (0.0035, 0.0035, 0.004), (0.02, 0.02, 0.022), 0.25, 1.0, False)
WALNUT = wood("walnut", (0.50, 0.30, 0.20))
WALNUT_UP = wood("walnut_up", (0.50, 0.30, 0.20), 0.5, (0, math.radians(90), 0), coat=0.06)
STAGE = wood("stage", (0.22, 0.13, 0.085), 0.46, (0, 0, math.radians(90)), 0.4, 0.0)
BRASS = material("brass", (0.80, 0.50, 0.19), 0.24, 1.0)
OLD_BRASS = material("old_brass", (0.30, 0.17, 0.065), 0.5, 1.0)  # dull: thin bright lines would flicker in the headset
IRON = material("iron", (0.045, 0.030, 0.022), 0.45, 0.6)
FRINGE = material("fringe", (0.62, 0.36, 0.10), 0.45, 0.35, Sheen_Weight=0.4)
SILK = patterned("silk", (0.105, 0.006, 0.010), (0.21, 0.018, 0.020), (0.62, 0.36), True, (1, 1, 1), drawing("damask"))
CARPET = patterned("carpet", (0.060, 0.0050, 0.0075), (0.098, 0.022, 0.012), (0.95, 0.95), False, (1 / 0.9, 1 / 1.35, 1), drawing("damask"), 0.25, spec=0.1)
CRYSTAL = material("crystal", (1.0, 0.97, 0.92), 0.04, 0.0, Transmission_Weight=0.85, IOR=1.55)
BULB = glow("bulb", (1.0, 0.72, 0.38), 1.0)
SHADE = glow("shade", (1.0, 0.60, 0.27), 1.0)
STEP_LAMP = glow("step_lamp", (1.0, 0.62, 0.28), 1.0)


# --- lights ---------------------------------------------------------------------------------------------------------

def lamp(kind, state, at, watt, color=(1.0, 0.74, 0.46), size=0.2, to=None, size_y=None, angle=None, spread=None):
    data = bpy.data.lights.new("lamp", kind)
    data.energy, data.color = watt, color
    if kind == "AREA":
        data.size = size
        if size_y:
            data.shape, data.size_y = "RECTANGLE", size_y
        if spread:
            data.spread = math.radians(spread)
    else:
        data.shadow_soft_size = size
    if kind == "SPOT":
        data.spot_size, data.spot_blend = math.radians(angle), 0.8
    o = bpy.data.objects.new("lamp", data)
    if to is not None:
        from mathutils import Vector
        d = Vector(to) - Vector(at)
        o.matrix_world = Matrix.Translation(at) @ d.to_track_quat("-Z", "Y").to_matrix().to_4x4()
    else:
        o.location = at
    o.visible_camera = False
    collections["lights_" + state].objects.link(o)
    return o


def look_only(o):
    """A glowing thing that the eye and mirrors see, but that sends no light."""
    o.visible_diffuse = False
    o.visible_shadow = False
    return o


def ball(r, segments=14, stretch=1.0):
    a = np.linspace(0, math.pi, segments // 2 + 1)
    b = np.arange(segments) * TAU / segments
    P = np.stack([r * np.sin(a)[:, None] * np.cos(b), r * np.sin(a)[:, None] * np.sin(b), np.repeat((r * stretch * np.cos(a))[:, None], segments, 1)], -1)
    return P.reshape(-1, 3), grid_quads(len(a), segments, close_n=True)


# --- drapery --------------------------------------------------------------------------------------------------------

def soft_noise(x, seed, octaves=3):
    r = np.random.default_rng(seed)
    out = 0
    for k in range(octaves):
        table = r.random(64)
        t = np.asarray(x) * 2 ** k
        i = np.floor(t).astype(int)
        f = t - i
        f = f * f * (3 - 2 * f)
        out = out + (table[i % 64] * (1 - f) + table[(i + 1) % 64] * f - 0.5) / 1.6 ** k
    return out


def curtain(name, x0, x1, z0, z1, pitch, depth, seed, material=None, step=0.02, where="hall", matrix=None, fringe=0.0, bend=None, thin=None):
    """Hanging cloth in the local xz plane, folds towards +-y. thin(v) -> width factor (gathered by a cord)."""
    nx, nz = int(abs(x1 - x0) / step * 2.0), int((z1 - z0) / (step * 3))
    u, v = np.linspace(0, 1, nx), np.linspace(0, 1, nz)
    U, V = np.meshgrid(u, v, indexing="ij")
    folds = abs(x1 - x0) / pitch
    phase = folds * U + 0.9 * soft_noise(U * folds * 0.55 + 3, seed) + 0.35 * soft_noise(U * folds * 0.8 + V * 2.0, seed + 1) * (1 - V)
    w = np.sin(TAU * phase)
    shape = np.sign(w) * np.abs(w) ** 0.75 + 0.22 * np.sin(2 * TAU * phase + 1.0) * (1 - 0.5 * V)
    size = depth * (0.75 + 0.8 * (soft_noise(U * folds * 0.4 + 9, seed + 2) + 0.5) * 0.6) * (0.72 + 0.28 * (1 - V))
    Y = shape * size
    X = x0 + (x1 - x0) * U + 0.16 * pitch * np.cos(TAU * phase)
    if thin is not None:
        X = x0 + (X - x0) * thin(V)
    Z = z0 + (z1 - z0) * V
    P = np.stack([X, Y + (bend(X) if bend else 0), Z], -1)
    o = grid(name, P, material or CURTAIN, where=where, matrix=matrix, flip=x1 > x0)
    if fringe:
        k = np.where(V[0] * (z1 - z0) < fringe)[0]
        Q = P[:, :max(2, len(k))].copy()
        Q[..., 1] -= 0.012 + 0.006 * np.sin(np.arange(nx) * 2.4)[:, None]
        threads(name + "_fringe", Q, where, matrix, flip=x1 > x0)
    return o


def threads(name, P, where="hall", matrix=None, flip=True):
    paint = np.zeros(P.shape)
    paint[..., 0] = 1
    grid(name, P, FRINGE, paint, where=where, matrix=matrix, flip=flip)


def swag(name, w, top, drop, folds, depth, matrix, where="hall", seed=0):
    """A festoon between two points (0 and w): folds are hanging curves; gold fringe along the lower edge."""
    nu, nv = 90, 150
    U, V = np.meshgrid(np.linspace(0, 1, nu), np.linspace(0, 1, nv), indexing="ij")
    hang = 1 - np.abs(2 * U - 1) ** 2.2
    ease = V ** 0.9
    wave = np.sin(TAU * folds * ease + 0.7 * soft_noise(U * 2 + 5, seed))
    Z = top - drop * ease * (0.16 + 0.84 * hang)
    Y = depth * (0.30 * hang * np.sin(np.pi * V * 0.9) * 2.2 + 0.42 * (np.sign(wave) * np.abs(wave) ** 0.8) * (0.25 + 0.75 * hang ** 0.5))
    X = U * w
    P = np.stack([X, Y, Z], -1)
    grid(name, P, CURTAIN, where=where, matrix=matrix, flip=False)
    edge = P[:, -1:]
    k = np.linspace(-0.03, 1, 8)[None, :]
    F = np.repeat(edge, 8, 1)
    F[..., 2] = F[..., 2] - 0.17 * k
    F[..., 1] += 0.02 + 0.010 * np.sin(np.arange(nu) * 2.2)[:, None]
    threads(name + "_fringe", F, where, matrix, flip=False)


# --- the shell ------------------------------------------------------------------------------------------------------

def floor():
    """Stepped floor; the steps follow the bend of the rows."""
    xs = np.linspace(-WALL_X - 0.3, WALL_X + 0.3, 90)
    line = []
    for n in range(BACK_ROWS, FRONT_ROWS + 2):
        y0 = row_y(n) - ROW_PITCH + 0.10
        line += [(y0, row_floor(n - 1)), (y0 + 0.015, row_floor(n))] if n > BACK_ROWS else [(REAR_Y - 0.3, row_floor(n))]
    line.append((14.0, line[-1][1]))
    line = np.array(line)
    P = np.stack([np.broadcast_to(xs[:, None], (90, len(line))), np.broadcast_to(line[:, 0], (90, len(line))) + row_bend(xs)[:, None],
                  np.broadcast_to(line[:, 1], (90, len(line)))], -1)
    P[:, 0, 1], P[:, -1, 1] = REAR_Y - 0.3, 14.0
    grid("floor", P, CARPET, smooth=False)
    # Lamps in the risers beside the aisles.
    data = Parts()
    for n in range(BACK_ROWS + 1, FRONT_ROWS + 1):
        for x in (-AISLE_X[1] + 0.10, -AISLE_X[0] - 0.10, AISLE_X[0] + 0.10, AISLE_X[1] - 0.10):
            y = row_y(n) - ROW_PITCH + 0.10 + float(row_bend(x))
            z = (row_floor(n) + row_floor(n - 1)) / 2
            s = 0.045
            data.add([(x - s, y + 0.022, z - 0.012), (x + s, y + 0.022, z - 0.012), (x + s, y + 0.022, z + 0.012), (x - s, y + 0.022, z + 0.012)], [(0, 1, 2, 3)])
            for state, watt in (("film", 0.30), ("house", 0.5)):
                lamp("SPOT", state, (x, y + 0.03, z), watt, (1.0, 0.60, 0.27), 0.03, (x, y + 0.5, z - 0.30), angle=150)
    look_only(link(bpy.data.objects.new("step_lamps", data.mesh("step_lamps", [STEP_LAMP]))))


def screen_and_stage():
    r = SCREEN_D / SCREEN_CURVE

    def curved(name, w, z0, z1, back, mat, where, folds=0.0):
        a = np.linspace(-w / 2, w / 2, 400) / r
        zs = np.linspace(z0, z1, 40)
        depth = r + back + folds * np.sin(a * r * TAU / 0.22) * 0.5
        P = np.stack([np.repeat((np.sin(a) * depth)[:, None], 40, 1), np.repeat((SCREEN_D - r + np.cos(a) * depth)[:, None], 40, 1), np.repeat(zs[None], 400, 0)], -1)
        return grid(name, P, mat, where=where)

    curved("masking", SCREEN_W + 2.6, STAGE_Z, SCREEN_Z + SCREEN_H / 2 + 1.3, 0.10, BLACK, "hall", 0.05)
    white = glow("white_screen", (1, 1, 1), 1.0)  # shines to the hall only, not on the black cloth behind it
    ns, ln = white.node_tree.nodes, white.node_tree.links
    front = add(ns, "ShaderNodeMath", {0: 1.0}, operation="SUBTRACT")
    ln.new(add(ns, "ShaderNodeNewGeometry").outputs["Backfacing"], front.inputs[1])
    ln.new(front.outputs[0], ns["emission"].inputs[1])
    s = curved("white_screen", SCREEN_W, SCREEN_Z - SCREEN_H / 2, SCREEN_Z + SCREEN_H / 2, 0.0, white, "lights_screen")
    s.visible_camera = False
    # Behind everything: black.
    box("stage_house", (-15, 17.2, STAGE_Z - 1), (15, 17.4, 14), BLACK)
    # Stage floor with a bowed front, front wall with gilded panels.
    x = np.linspace(-ARCH_X - 0.2, ARCH_X + 0.2, 120)
    edge = STAGE_Y + 0.75 * (x / ARCH_X) ** 2
    t = np.linspace(0, 1, 30)
    P = np.stack([np.repeat(x[:, None], 30, 1), edge[:, None] + (17.3 - edge[:, None]) * t, np.full((120, 30), STAGE_Z)], -1)
    grid("stage_floor", P, STAGE)
    path = np.stack([x, edge, np.full(120, STAGE_Z)], 1)
    drop = STAGE_Z - row_floor(FRONT_ROWS + 1)
    prof = [(-0.05, 0.0)] + arc(0.04, -0.045, 0.045, 90, -90, 8) + [(0.0, -0.10), (0.0, -0.16), (0.0, -drop + 0.22), (0.05, -drop + 0.20), (0.06, -drop)]
    s = resample(prof, 0.012)[1]
    moulding("stage_front", path, (0, 0, 1), prof, [(0.24, s[-1] - 0.32, "rinceau", 0.9, 0.05, 0, 1),
             (s[-1] - 0.28, s[-1], None, 0, 0, 0.8, 1)], PLASTER_DEEP, 0.012, side=-1)
    lamp("AREA", "house", (0, STAGE_Y + 0.9, STAGE_Z + 0.12), 260, (1.0, 0.66, 0.36), 21, (0, 15.5, 5.5), 0.12)
    for sx in (-1, 1):  # soft light down the curtains
        lamp("SPOT", "house", (-sx * 1.5, 9.8, 7.8 + UP), 1500, (1.0, 0.75, 0.5), 0.3, (sx * 11.1, 13.6, 0.8), angle=60)
        lamp("SPOT", "house", (sx * 10.6, 11.6, 9.0 + UP), 260, (1.0, 0.75, 0.5), 0.3, (sx * 11.1, 13.6, 0.0), angle=60)


def screen_bounce():
    """The hall sends a little of the film's light back at the curtains: more than in truth, it holds the picture together."""
    lamp("AREA", "screen", (0, 5.5, 2.5), 170, (1, 1, 1), 16, (0, 13, 1.5), 8)


def film_trace():
    """While the film runs: lamps turned down to almost nothing leave a trace of gold, a little cold light from the dome."""
    lamp("AREA", "film", (0, -2.5, 9.4 + UP), 6.0, (0.55, 0.68, 1.0), 6, (0, -1.0, 0))
    for sx in (-1, 1):
        lamp("SPOT", "film", (sx * 11.5, 5.0, 5.2), 5.0, (1.0, 0.62, 0.32), 0.25, (sx * 5.5, ARCH_Y, 9.2 + UP), angle=80)
        lamp("SPOT", "film", (sx * 11.5, 5.0, 5.2), 4.0, (1.0, 0.62, 0.32), 0.25, (sx * (ARCH_X + 0.8), ARCH_Y, 1.5), angle=70)
    for x in (-9, 0, 9):
        lamp("AREA", "film", (x, BALCONY_Y + 0.5, BALCONY_Z + 0.9), 1.6, (1.0, 0.62, 0.32), 2.5, (x * 0.9, 6.0, -3.5), 0.5)
        lamp("AREA", "screen", (x, BALCONY_Y + 0.5, BALCONY_Z + 0.9), 26, (1, 1, 1), 2.5, (x * 0.9, 6.0, -3.5), 0.5)


def stage_curtains():
    y = CURTAIN_Y
    for sx in (-1, 1):
        curtain(f"curtain{sx}", sx * CURTAIN_X, sx * (ARCH_X + 0.35), STAGE_Z + 0.02, 8.6 + UP, 0.44, 0.33, 21 + sx, fringe=0.24,
                matrix=Matrix.Translation((0, y, 0)), step=0.014)
        # A second layer behind, a little further in: depth and a soft edge.
        curtain(f"curtain_back{sx}", sx * (CURTAIN_X + 0.02), sx * (CURTAIN_X + 0.9), STAGE_Z + 0.02, 8.6 + UP, 0.38, 0.12, 31 + sx,
                matrix=Matrix.Translation((0, y + 0.34, 0)), step=0.02, fringe=0.24)
    # Grand drape: seven festoons over a straight valance.
    n, w = 7, 2 * (ARCH_X + 0.3) / 7
    curtain("valance", -ARCH_X - 0.3, ARCH_X + 0.3, 6.85 + UP, 8.7 + UP, 0.30, 0.07, 5, matrix=Matrix.Translation((0, y - 0.12, 0)), step=0.02, fringe=0.17)
    for i in range(n):
        flip = Matrix(((1, 0, 0, -ARCH_X - 0.3 + i * w - 0.10), (0, -1, 0, y - 0.30 - 0.05 * (i % 2)), (0, 0, 1, 0), (0, 0, 0, 1)))
        swag(f"swag{i}", w + 0.20, 8.75 + UP, 1.70, 6, 0.30, flip, seed=i)
    for i in range(n + 1):  # tails between the festoons
        x = -ARCH_X - 0.3 + i * w
        curtain(f"tail{i}", x - 0.20, x + 0.20, 6.42 + UP, 8.7 + UP, 0.16, 0.07, 60 + i, matrix=Matrix.Translation((0, y - 0.62, 0)), step=0.012, fringe=0.16)


def arch():
    """The stage arch: frame of five mouldings around the opening, crest in the middle."""
    x, z, r = ARCH_X, ARCH_Z, 1.7
    path = [(x, STAGE_Z - 0.9)] + [(x - r + r * math.cos(a), z - r + r * math.sin(a)) for a in np.radians(np.linspace(0, 90, 28))]
    path += [(-a, b) for a, b in path[::-1]]
    path = [(a, ARCH_Y, b) for a, b in path]
    # out = away from the opening, up = towards the hall (-y)
    p = [(-0.02, -1.0), (-0.02, 0.0)] + arc(0.05, 0.02, 0.07, 180, 90, 8) + [(0.06, 0.09), (0.09, 0.05)]
    p += [(0.10, 0.05), (0.24, 0.10)] + arc(0.30, 0.10, 0.06, 180, 0, 10)[1:] + [(0.38, 0.06), (0.40, 0.04)]
    p += [(0.92, 0.04), (0.94, 0.06)] + arc(1.00, 0.10, 0.06, 180, 0, 10)[1:] + [(1.07, 0.12), (1.22, 0.24), (1.25, 0.27), (1.25, 0.31), (1.42, 0.31), (1.42, 0.24), (1.46, 0.20), (1.50, 0.0)]
    prof, s = resample(p, 0.012)
    at = lambda q: s[np.argmin(np.hypot(prof[:, 0] - q[0], prof[:, 1] - q[1]))]
    bands = [(0, at((0.09, 0.05)), None, 0, 0, 1, 1), (at((0.10, 0.05)), at((0.24, 0.10)), "beads", 0.26, 0.035, 1, 1),
             (at((0.24, 0.10)), at((0.38, 0.06)), "guilloche", 0.34, 0.02, 1, 1),
             (at((0.40, 0.04)), at((0.92, 0.04)), "rinceau", 1.04, 0.085, 0, 1), (at((0.94, 0.06)), at((1.06, 0.10)), None, 0, 0, 1, 1),
             (at((1.07, 0.12)), at((1.22, 0.24)), "egg_dart", 0.17, 0.05, 1, 1), (at((1.25, 0.31)), at((1.42, 0.31)), "guilloche", 0.17, 0.02, 1, 1),
             (at((1.42, 0.24)), s[-1], None, 0, 0, 0.6, 1)]
    moulding("arch", path, (0, -1, 0), p, bands, PLASTER_DEEP, 0.012, side=-1)
    # The wall around the frame.
    moulding("arch_ground", path, (0, -1, 0), [(1.46, 0.0), (3.2, 0.0)], [], PLASTER, 0.1, side=-1)
    o = x + 1.40
    for sx in (-1, 1):
        quad("arch_wall", [(sx * o, ARCH_Y, -6), (sx * 14.6, ARCH_Y, -6), (sx * 14.6, ARCH_Y, 15), (sx * o, ARCH_Y, 15)][::sx], PLASTER)
    quad("arch_wall_top", [(-14, ARCH_Y, z + 1.0), (14, ARCH_Y, z + 1.0), (14, ARCH_Y, 15), (-14, ARCH_Y, 15)], PLASTER)
    face = Matrix(((1, 0, 0, 0), (0, -1, 0, ARCH_Y - 0.14), (0, 0, 1, ARCH_Z + 0.98), (0, 0, 0, 1)))
    plaque("crest", "crest", 4.6, 2.76, 0.42, PLASTER, face, 0.011)
    for sx in (-1, 1):  # corner pieces
        turn = Matrix(((sx, 0, 0, sx * (x - 0.10)), (0, -1, 0, ARCH_Y - 0.16), (0, 0, 1, z + 0.12), (0, 0, 0, 1)))
        plaque("corner", "rosette", 1.5, 1.5, 0.20, PLASTER, turn, 0.011)
    for sx in (-1, 1):  # light on the frame from the box fronts
        lamp("SPOT", "house", (sx * 11.5, 5.0, 5.2), 330, (1.0, 0.72, 0.42), 0.25, (sx * 5.5, ARCH_Y, 9.2 + UP), angle=80)
        lamp("SPOT", "house", (sx * 11.5, 5.0, 5.2), 180, (1.0, 0.72, 0.42), 0.25, (sx * (ARCH_X + 0.8), ARCH_Y, 1.5), angle=70)


def cornice():
    prof = [(0.0, 0.0), (0.06, 0.02), (0.06, 0.40), (0.10, 0.42)] + arc(0.10, 0.48, 0.05, -90, 0, 6) + [(0.17, 0.50), (0.32, 0.66), (0.34, 0.68), (0.62, 0.68), (0.62, 0.86), (0.66, 0.88)]
    prof += [(0.66 + 0.10 * math.sin(t), 0.88 + 0.16 * t / 1.57) for t in np.linspace(0, 1.57, 8)] + [(0.78, 1.06), (0.40, 1.06), (0.30, 1.00)]
    p, s = resample(prof, 0.018)
    at = lambda q: s[np.argmin(np.hypot(p[:, 0] - q[0], p[:, 1] - q[1]))]
    bands = [(at((0.06, 0.04)), at((0.06, 0.38)), "rinceau", 0.68, 0.05, 0, 1), (at((0.10, 0.42)), at((0.15, 0.48)), None, 0, 0, 1, 1),
             (at((0.17, 0.50)), at((0.32, 0.66)), "egg_dart", 0.22, 0.06, 1, 1), (at((0.62, 0.70)), at((0.62, 0.85)), "guilloche", 0.16, 0.018, 0, 1),
             (at((0.66, 0.88)), at((0.78, 1.06)), "leaves_row", 0.17, 0.03, 1, 1)]
    path = [(ARCH_X + 1.55, ARCH_Y, CORNICE_Z), (WALL_X, SPLAY_Y, CORNICE_Z), (WALL_X, REAR_Y, CORNICE_Z), (-WALL_X, REAR_Y, CORNICE_Z), (-WALL_X, SPLAY_Y, CORNICE_Z), (-ARCH_X - 1.55, ARCH_Y, CORNICE_Z)]
    moulding("cornice", path[::-1], (0, 0, 1), prof, bands, PLASTER, 0.018, closed=True, side=1)
    # Blocks under the shelf.
    data = Parts()
    ring = path + path[:1]
    for a, b in zip(ring[:-1], ring[1:]):
        a, b = np.array(a), np.array(b)
        d = (b - a) / np.linalg.norm(b - a)
        inward = np.array([d[1], -d[0], 0]) * (1 if np.dot(np.array([d[1], -d[0], 0]), -(a + b) / 2 + np.array([0, 2, 0])) > 0 else -1)
        for k in np.arange(0.35, np.linalg.norm(b - a) - 0.3, 0.42):
            c = a + d * k
            t = np.linspace(0, 1, 10)
            for w in (-0.075, 0.075):
                pass
            sec = np.stack([0.30 + 0.30 * t, 0.68 - 0.15 * (1 - t) ** 0.6 - 0.02], 1)
            v = np.concatenate([c + d * w + inward * sec[:, :1] + np.array([0, 0, 1]) * sec[:, 1:] for w in (-0.075, 0.075)] +
                               [c + d * w + inward * sec[:, :1] + np.array([0, 0, 0.68]) for w in (-0.075, 0.075)])
            q = [(i, i + 1, 11 + i, 10 + i) for i in range(9)] + [(20 + i, 21 + i, i + 1, i) for i in range(9)] + [(10 + i, 11 + i, 31 + i, 30 + i) for i in range(9)] + [(9, 29, 39, 19)]
            data.add(v, q, 0, (0.85, 0.1, 0))
    link(bpy.data.objects.new("brackets", data.mesh("brackets", [PLASTER])))
    # Hidden strips on top of the cornice light the ceiling.
    for a, b in zip(ring[:-1], ring[1:]):
        a, b = np.array(a), np.array(b)
        mid = (a + b) / 2
        d = (b - a) / np.linalg.norm(b - a)
        inward = np.array([-mid[0], 2 - mid[1], 0]) * np.abs([d[1], d[0], 0])
        inward /= np.linalg.norm(inward)
        at_ = mid + inward * 0.45 + np.array([0, 0, 1.12])
        length = float(np.linalg.norm(b - a)) - 1
        o = lamp("AREA", "house", at_, 17 * length, (1.0, 0.70, 0.40), length, None, 0.15)
        z = -(inward * 0.35 + np.array([0, 0, 1.0]))
        z /= np.linalg.norm(z)
        y = np.cross(z, d)
        o.matrix_world = Matrix(((d[0], y[0], z[0], at_[0]), (d[1], y[1], z[1], at_[1]), (d[2], y[2], z[2], at_[2]), (0, 0, 0, 1)))


def ceiling():
    step, half = 0.10, COFFER / 2
    xs, ys = np.arange(-WALL_X - 0.2, WALL_X + 0.2, step), np.arange(REAR_Y - 0.2, ARCH_Y + 0.1, step)
    inside = lambda x, y, grow: ((x - DOME[0]) / (DOME[2] + grow)) ** 2 + ((y - DOME[1]) / (DOME[3] + grow)) ** 2 < 1
    width_at = lambda y: WALL_X if y < SPLAY_Y else WALL_X + (ARCH_X + 1.55 - WALL_X) * (y - SPLAY_Y) / (ARCH_Y - SPLAY_Y)
    cells = []
    for i in range(-8, 9):
        for j in range(-7, 9):
            cx, cy = i * COFFER, 0.4 + j * COFFER
            corners = [(cx + a * half, cy + b * half) for a in (-1, 0, 1) for b in (-1, 0, 1)]
            if all(abs(x) < width_at(y) - 0.75 and REAR_Y + 0.75 < y < ARCH_Y - 0.75 and not inside(x, y, 0.62) for x, y in corners):
                cells.append((cx, cy))
    X, Y = np.meshgrid(xs, ys, indexing="ij")
    P = np.stack([X, Y, np.full_like(X, CEILING_Z)], -1)
    q = grid_quads(*X.shape)
    mid = P.reshape(-1, 3)[q].mean(1)
    keep = ~inside(mid[:, 0], mid[:, 1], 0.05)
    for cx, cy in cells:
        keep &= ~((np.abs(mid[:, 0] - cx) < half - 0.06) & (np.abs(mid[:, 1] - cy) < half - 0.06))
    paint = np.zeros(P.shape)
    link(bpy.data.objects.new("ceiling", mesh_of("ceiling", P, q[keep], PLASTER, paint)))
    # One coffer: beams, two steps with ornament, a rosette on a red ground.
    n = 190
    t = np.linspace(-half - 0.006, half + 0.006, n)
    X, Y = np.meshgrid(t, t, indexing="ij")
    d = half - np.maximum(np.abs(X), np.abs(Y))  # from the edge
    along = np.where(np.abs(X) > np.abs(Y), Y, X)
    Z = 0.13 * smoothstep(0.13, 0.17, d) + 0.17 * smoothstep(0.30, 0.34, d) - 0.03 * np.exp(-((d - 0.115) / 0.018) ** 2) - 0.02 * np.exp(-((d - 0.05) / 0.012) ** 2)
    e = sample(ORNAMENT["egg_dart"], along / 0.13, (d - 0.175) / 0.115)
    ros = sample(ORNAMENT["rosette"], X / 0.98 + 0.5, Y / 0.98 + 0.5, False)
    Z -= 0.045 * e + 0.14 * ros
    paint = np.zeros((n, n, 3))
    paint[..., 0] = np.maximum.reduce([smoothstep(0.02, 0.2, ros), (d > 0.17) * (d < 0.31) * 1.0, np.exp(-((d - 0.115) / 0.02) ** 4), np.exp(-((d - 0.05) / 0.014) ** 4)])
    paint[..., 1] = np.maximum(sample(HOLLOW["rosette"], X / 0.98 + 0.5, Y / 0.98 + 0.5, False) * (ros > 0.01), sample(HOLLOW["egg_dart"], along / 0.13, (d - 0.175) / 0.115) * (e > 0))
    me = mesh_of("coffer", np.stack([X, Y, Z], -1), grid_quads(n, n), [PLASTER, PLASTER_DEEP], paint,
                 slots=(d.ravel()[grid_quads(n, n)].min(1) > 0.335).astype(int))
    for cx, cy in cells:
        link(bpy.data.objects.new("coffer", me), matrix=Matrix.Translation((cx, cy, CEILING_Z - 0.006)))
    # Dome: ring, ribs, fields with ornament, middle rosette.
    nt, nr = 2880, 330
    a, k = np.arange(nt) * TAU / nt, np.linspace(0.0008, 1, nr)
    A, K = np.meshgrid(a, k, indexing="ij")
    ribs = 20
    f = (A / TAU * ribs) % 1
    side = np.abs(f - 0.5) * 2  # 1 on the rib
    arclen = TAU / ribs * K * 7.0  # width of a field in metres
    rib = smoothstep(0.17, 0.12, (1 - side) * arclen / 2)
    H = 0.10 * rib
    gold = np.exp(-(((1 - side) * arclen / 2 - 0.13) / 0.02) ** 4) + 0
    hollow = np.zeros_like(H)

    def lay(z, amount, gold_on=1.0):
        nonlocal H, gold, hollow
        H = H + z * amount
        gold = np.maximum(gold, smoothstep(0.03, 0.2, z) * gold_on)
    cand = sample(ORNAMENT["candelabrum"], (f - 0.5) * arclen / 1.5 + 0.5, (K - 0.32) / 0.52 * 1.0 * 0.333 * 3, False) * (K > 0.33) * (K < 0.84)
    lay(cand, 0.09)
    hollow = np.maximum(hollow, sample(HOLLOW["candelabrum"], (f - 0.5) * arclen / 1.5 + 0.5, (K - 0.32) / 0.52, False) * (cand > 0.02))
    for r0, r1, what, tiles, high in ((0.86, 0.93, "rinceau", 24, 0.07), (0.94, 0.99, "egg_dart", 200, 0.06), (0.265, 0.31, "leaves_row", 60, 0.06)):
        band = (K > r0) & (K < r1)
        z = sample(ORNAMENT[what], A / TAU * tiles, (K - r0) / (r1 - r0)) * band
        H, gold = np.where(band, 0.02, H), np.where(band, 0, gold)
        lay(z, high)
        hollow = np.maximum(np.where(band, 0, hollow), sample(HOLLOW[what], A / TAU * tiles, (K - r0) / (r1 - r0)) * band)
    for r0 in (0.255, 0.318, 0.852, 0.935, 0.995):
        line = np.exp(-((K - r0) / 0.006) ** 2)
        H, gold = H + 0.05 * line, np.maximum(gold, line)
    mid = K < 0.25
    X, Y = K * np.cos(A), K * np.sin(A)
    ros = sample(ORNAMENT["rosette"], X / 0.5 + 0.5, Y / 0.5 + 0.5, False) * mid
    H, gold = np.where(mid, 0, H), np.where(mid, 0, gold)
    lay(ros, 0.22)
    hollow = np.where(mid, sample(HOLLOW["rosette"], X / 0.5 + 0.5, Y / 0.5 + 0.5, False) * (ros > 0.01), hollow)
    P = np.stack([DOME[0] + DOME[2] * X, DOME[1] + DOME[3] * Y, CEILING_Z + 0.25 + DOME[4] * np.sqrt(1 - 0.96 * K ** 2) - H], -1)
    grid("dome", P, PLASTER, np.stack([np.clip(gold, 0, 1), np.clip(hollow, 0, 1), 0 * H], -1), close=(True, False), flip=False)
    t = np.arange(180) * TAU / 180
    ring = np.stack([DOME[0] + DOME[2] * np.cos(t), DOME[1] + DOME[3] * np.sin(t), np.full(180, CEILING_Z)], 1)
    prof = [(-0.02, 0.62), (-0.04, 0.10)] + arc(0.02, 0.0, 0.10, 180, 270, 8) + [(0.05, -0.10), (0.10, -0.16), (0.36, -0.16), (0.40, -0.12), (0.52, -0.04), (0.56, 0.02)]
    p, s = resample(prof, 0.016)
    at = lambda q: s[np.argmin(np.hypot(p[:, 0] - q[0], p[:, 1] - q[1]))]
    moulding("dome_ring", ring, (0, 0, 1), prof, [(at((-0.04, 0.55)), at((-0.04, 0.12)), "leaves_row", 0.36, 0.05, 0, 1), (at((-0.04, 0.10)), at((0.10, -0.16)), None, 0, 0, 1, 1),
             (at((0.10, -0.16)), at((0.36, -0.16)), "guilloche", 0.27, 0.035, 0, 1), (at((0.40, -0.12)), at((0.52, -0.04)), "egg_dart", 0.14, 0.04, 1, 1)], PLASTER, 0.016, closed=True, side=-1)
    for i in range(16):  # strips hidden behind the dome's ring
        b = (i + 0.5) * TAU / 16
        c = np.array([DOME[0] + (DOME[2] - 0.12) * math.cos(b), DOME[1] + (DOME[3] - 0.12) * math.sin(b), CEILING_Z + 0.32])
        lamp("AREA", "house", c, 34, (1.0, 0.70, 0.40), 1.6, (DOME[0] + 2 * math.cos(b), DOME[1] + 1.5 * math.sin(b), CEILING_Z + 2.6), 0.1)


def column(z0, z1, r, where="hall"):
    """Fluted column with a leaf capital, as one mesh to instance."""
    H = z1 - z0
    base = [(r * 1.38, 0), (r * 1.38, 0.10), (r * 1.30, 0.12), (r * 1.34, 0.17), (r * 1.26, 0.22), (r * 1.08, 0.25), (r * 1.18, 0.30), (r * 1.06, 0.35), (r, 0.42)]
    top = H - 1.05
    shaft = base + [(r * (1 - 0.14 * (k ** 1.8)), 0.42 + (top - 0.42) * k) for k in np.linspace(0, 1, 40)]
    rt = r * 0.86
    shaft += [(rt * 1.08, top + 0.02), (rt * 1.14, top + 0.06), (rt * 1.02, top + 0.10)]
    fl = lambda a, z: 1 - 0.075 * np.sqrt(np.maximum(0, np.cos(a * 22) * 0.5 + 0.5)) * smoothstep(0.55, 0.75, z) * smoothstep(top - 0.12, top - 0.30, z)
    lower = 3.0
    gold = lambda z: np.where((z < 0.42) | (z > top - 0.02), 1.0, 0.0)
    o = lathe("column", shaft, PLASTER, 264, None, step=0.05, gold=gold, flute=fl)
    parts = [o]
    # Capital: a bell with two rows of leaves, corner scrolls, a square plate.
    na, nz = 480, 90
    a, z = np.arange(na) * TAU / na, np.linspace(0, 0.78, nz)
    A, Z = np.meshgrid(a, z, indexing="ij")
    bell = rt * (1.0 + 0.10 * (Z / 0.78) + 0.45 * np.clip(Z / 0.78 - 0.45, 0, 1) ** 1.6)
    h1, h2 = (sample(ORNAMENT["leaves_row"], A / TAU * 8 + s, Z / hgt) for s, hgt in ((0, 0.44), (0.5, 0.74)))
    hh1, hh2 = (sample(HOLLOW["leaves_row"], A / TAU * 8 + s, Z / hgt) for s, hgt in ((0, 0.44), (0.5, 0.74)))
    curl = lambda z_, top_: 0.5 + 1.0 * np.clip(z_ / top_, 0, 1) ** 2.5
    lift = np.maximum(h2 * 0.09 * curl(Z, 0.72), h1 * 0.15 * curl(Z, 0.42) + 0.0)
    R = bell + lift
    P = np.stack([R * np.cos(A), R * np.sin(A), top + 0.10 + Z], -1)
    paint = np.stack([np.ones_like(R), np.where(h1 * 0.15 > h2 * 0.09, hh1, hh2), 0 * R], -1)
    parts.append(grid("capital", P, PLASTER, paint, close=(True, False), where=None))
    d = Parts()
    for k in range(4):
        b = math.pi / 4 + k * math.pi / 2
        c = np.array([math.cos(b), math.sin(b), 0])
        t = np.linspace(0, 1, 40)
        rad = 0.135 * (1 - 0.75 * t)
        ang = -math.pi / 2 + t * 1.6 * TAU
        q = np.outer(rt * 1.55 + rad * np.cos(ang), c) + np.outer(top + 0.74 + rad * np.sin(ang), [0, 0, 1])
        v, f = tube(q, 0.045 * (1 - 0.4 * t), 10)
        d.add(v, f, 0, (1, 0.05, 0))
    s = rt * 1.62
    for z0_, z1_, g in ((top + 0.88, top + 0.95, 1.0), (top + 0.95, H, 1.08)):
        v = [(x * s * g, y * s * g, w) for x in (-1, 1) for y in (-1, 1) for w in (z0_, z1_)]
        d.add(v, [(0, 1, 3, 2), (4, 6, 7, 5), (0, 4, 5, 1), (2, 3, 7, 6), (0, 2, 6, 4), (1, 5, 7, 3)], 0, (1, 0, 0))
    parts.append(d.mesh("capital2", [PLASTER]))
    parts[0] = o
    return parts


def place_all(meshes, matrix, where="hall"):
    for me in meshes:
        link(bpy.data.objects.new(me.name, me), where, matrix)


def panelled(name, w, h, matrix, mat, rows=1, cols=1, gold_line=True):
    """Wall panelling: raised fields with bevelled frames."""
    step = 0.02
    x, z = np.linspace(0, w, int(w / step)), np.linspace(0, h, int(h / step))
    X, Z = np.meshgrid(x, z, indexing="ij")
    cw, ch = w / cols, h / rows
    d = np.minimum(np.minimum(X % cw, cw - X % cw), np.minimum(Z % ch, ch - Z % ch))
    Y = -0.035 * smoothstep(0.13, 0.15, d) + 0.02 * np.exp(-((d - 0.165) / 0.02) ** 2) + 0.03 * smoothstep(0.22, 0.30, d)
    paint = np.zeros((*X.shape, 3))
    paint[..., 0] = np.exp(-((d - 0.165) / 0.022) ** 4) if gold_line else 0
    return grid(name, np.stack([X, Y, Z], -1), mat, paint, matrix=matrix, flip=False)


def picture_frame(name, w, h, matrix, arch_r=0.0, scale=1.0):
    """Gilded moulding around a wall field; local x centred, z from 0."""
    if arch_r:
        pts = [(-w / 2, 0), (w / 2, 0)] + [(w / 2 * math.cos(a), h - w / 2 * arch_r + w / 2 * arch_r * math.sin(a)) for a in np.linspace(0, math.pi, 30)]
    else:
        pts = [(-w / 2, 0), (w / 2, 0), (w / 2, h), (-w / 2, h)]
    path = [(x, 0, z) for x, z in pts]
    q = np.array([(0, 0), (0, 0.03)] + arc(0.035, 0.035, 0.03, 180, 40, 7) + [(0.07, 0.035), (0.15, 0.075), (0.17, 0.08), (0.19, 0.06), (0.20, 0)]) * scale
    p, s = resample(q, 0.012)
    at = lambda c: s[np.argmin(np.hypot(p[:, 0] - c[0] * scale, p[:, 1] - c[1] * scale))]
    moulding(name, path, (0, 1, 0), q, [(at((0.07, 0.035)), at((0.15, 0.075)), "leaves_row", 0.12 * scale, 0.022 * scale, 1, 1)], PLASTER, 0.012, closed=True, side=1, gold=1.0, matrix=matrix)


def silk_wall(name, w, h, matrix, y=0.0):
    P = np.array([[(0, y, 0), (0, y, h)], [(w, y, 0), (w, y, h)]], float)
    uv = np.array([[(0, 0), (0, h / 1.35)], [(w / 0.9, 0), (w / 0.9, h / 1.35)]])
    grid(name, P, SILK, uv=uv, matrix=matrix, flip=False, smooth=False)


_sconce = None


def sconce(matrix, watt=26, scale=1.0):
    """Wall lamp: gilded plate, three arms with candles and small shades."""
    global _sconce
    if _sconce is None:
        d, g = Parts(), Parts()
        for x in (-0.24, 0.0, 0.24):
            t = np.linspace(0, 1, 26)
            reach = 0.26 if x else 0.34
            p = np.stack([x * smoothstep(0, 0.9, t), 0.03 + reach * np.sin(t * math.pi / 2), -0.12 - 0.13 * np.sin(t * math.pi) + 0.16 * t ** 2 + (0.06 if not x else 0)], 1)
            d.add(*tube(p, 0.016 * (1.3 - 0.5 * t)), 0, (1, 0, 0))
            e = p[-1]
            prof = [(0.001, -0.01), (0.03, 0), (0.055, 0.03), (0.045, 0.035), (0.02, 0.045), (0.016, 0.06), (0.016, 0.15)]
            a = np.arange(16) * TAU / 16
            v = np.array([[e[0] + r * math.cos(b), e[1] + r * math.sin(b), e[2] + z] for r, z in prof for b in a])
            d.add(v, grid_quads(len(prof), 16, close_n=True)[:, ::-1], 0, (1, 0, 0))
            v = np.array([[e[0] + r * math.cos(b), e[1] + r * math.sin(b), e[2] + z] for r, z in ((0.095, 0.13), (0.055, 0.27)) for b in np.arange(28) * TAU / 28])
            g.add(v, grid_quads(2, 28, close_n=True)[:, ::-1])
        _sconce = d.mesh("sconce", [PLASTER]), g.mesh("sconce_shades", [SHADE])
    s = Matrix.Diagonal((scale, scale, scale, 1))
    link(bpy.data.objects.new("sconce", _sconce[0]), matrix=matrix @ s)
    look_only(link(bpy.data.objects.new("sconce_shades", _sconce[1]), matrix=matrix @ s))
    plaque("sconce_plate", "crest", 0.62 * scale, 0.80 * scale, 0.07 * scale, PLASTER, matrix @ Matrix.Translation((0, 0.0, -0.08 * scale)), 0.008)
    for x in (-0.2, 0.2):
        for state, part in (("house", 0.5), ("film", 0.003)):
            lamp("POINT", state, matrix @ Matrix.Translation((x * scale, 0.36 * scale, 0.2 * scale)).to_translation(), watt * part, (1.0, 0.66, 0.36), 0.07)
    stand_in = bpy.data.objects.new("sconce", mesh_of("sconce_box", *box_of((-0.32, 0, -0.45), (0.32, 0.32, 0.28)), PLASTER))
    link(stand_in, "depth", matrix @ s)


def box_of(low, high):
    x, y, z = zip(low, high)
    return [(x[i], y[j], z[k]) for i in (0, 1) for j in (0, 1) for k in (0, 1)], [(0, 1, 3, 2), (4, 6, 7, 5), (0, 4, 5, 1), (2, 3, 7, 6), (0, 2, 6, 4), (1, 5, 7, 3)]


def parapet(name, w, bow, z0, matrix, height=1.0, panels=1, where="hall"):
    """Bowed box front: hollow under it, gilded field, velvet rail."""
    n = 40
    t = np.linspace(0, 1, n)
    y = bow * np.sin(np.pi * t) ** 0.8
    path = np.stack([t * w, y, np.full(n, z0)], 1)
    prof = [(-0.75, -0.34), (-0.55, -0.34)] + [(-0.55 + 0.50 * math.sin(a), -0.34 + 0.24 * (1 - math.cos(a))) for a in np.linspace(0, math.pi / 2, 10)][1:]
    prof += [(-0.03, -0.08)] + arc(-0.02, -0.035, 0.045, -90, 90, 8) + [(-0.03, 0.02), (-0.03, 0.08), (0.0, 0.10), (0.0, height - 0.22), (0.03, height - 0.20), (0.09, height - 0.12), (0.10, height - 0.08), (0.02, height - 0.08)]
    p, s = resample(prof, 0.014)
    at = lambda q: s[np.argmin(np.hypot(p[:, 0] - q[0], p[:, 1] - q[1]))]
    a, b = at((-0.0, 0.12)), at((0.0, height - 0.24))
    length = float(np.linalg.norm(np.diff(path, axis=0), axis=1).sum())
    moulding(name, path, (0, 0, 1), prof, [(at((-0.55, -0.34)), at((-0.05, -0.10)), "leaves_row", 0.34, 0.07, 0, 1), (at((-0.03, -0.08)), at((-0.03, 0.02)), None, 0, 0, 1, 1),
             (a, b, "panel", length / panels, 0.10, 0, 1), (at((0.03, height - 0.20)), at((0.09, height - 0.12)), "egg_dart", 0.09, 0.03, 1, 1), (at((0.10, height - 0.10)), s[-1], None, 0, 0, 1, 1)],
             PLASTER, 0.014, side=1, matrix=matrix, where=where)
    k = arc(0, 0, 1, 0, 360, 15)[:-1]
    P = np.stack([np.stack([path[:, 0], path[:, 1] - 0.02 + 0.12 * c, np.full(n, z0 + height - 0.03 + 0.065 * d)], 1) for c, d in k], 1)
    grid(name + "_rail", P, VELVET, close=(False, True), matrix=matrix, where=where, flip=False)


LINTEL = 7.1 + UP * 0.7  # top of the upper boxes


def boxes_and_walls():
    col = column(-1.5, CORNICE_Z + 0.02, 0.40)
    pedestal = lambda m: box("pedestal", (-0.62, -0.5, -6), (0.62, 0.60, -1.5), PLASTER, matrix=m, bevel=0.03)
    for sx in (-1, 1):
        a, b = np.array([sx * WALL_X, SPLAY_Y, 0.0]), np.array([sx * (ARCH_X + 1.55), ARCH_Y, 0.0])
        d = (b - a) / np.linalg.norm(b - a)
        out = np.array([-d[1], d[0], 0]) * (1 if (np.array([-d[1], d[0], 0]) @ -a) > 0 else -1)
        L = np.linalg.norm(b - a)
        w = L / 3
        for i in range(3):
            m = frame(a + d * i * w, d, out)
            # The box rooms: silk walls, wooden back, ceilings.
            for z0, z1 in ((-0.9, 2.65 + UP / 3), (3.35 + UP / 3, LINTEL)):
                silk_wall("box_back", w, z1 - z0, m @ Matrix.Translation((0, -1.9, z0)))
                for x, k in ((0.0, 1), (w, -1)):
                    side_m = m @ Matrix(((0, k, 0, x), (1, 0, 0, -1.9), (0, 0, 1, z0), (0, 0, 0, 1)))
                    silk_wall("box_side", 2.4, z1 - z0, side_m)
                box("box_ceiling", (0, -2, z1), (w, 0.0, z1 + 0.15), PLASTER, matrix=m)
                box("box_floor", (0, -2, z0 - 0.35), (w, 0.0, z0 - 0.15), WALNUT, matrix=m)
                picture_frame("box_frame", 1.5, 1.9, m @ Matrix.Translation((w / 2, -1.88, z0 + 0.95)), scale=0.8)
                sconce(m @ Matrix.Translation((w / 2, -1.86, z0 + 1.95)), 20, 0.9)
                for k in (0, 1):  # tied-back curtains at the sides of the opening
                    x0, x1 = (0.30, 1.05) if k == 0 else (w - 0.30, w - 1.05)
                    thin = lambda v, z0=z0, z1=z1: 0.34 + 0.66 * np.clip(np.abs(v - 0.34) / 0.66, 0, 1) ** 1.2 + 0.12 * (v < 0.34)
                    curtain("box_curtain", x0, x1, z0 + 0.1, z1, 0.15, 0.07, 100 + i * 7 + k + (sx > 0) * 50, matrix=m @ Matrix.Translation((0, -0.16, 0)), step=0.02, thin=thin)
                    x = x0 + (x1 - x0) * 0.17
                    v, q = tube([(x + 0.15 * math.cos(t), 0.10 * math.sin(t), 0) for t in np.linspace(0, TAU, 24)], 0.028, 8)
                    grid_parts = Parts().add(v, q, 0, (1, 0, 0)).mesh("tie", [FRINGE])
                    link(bpy.data.objects.new("tie", grid_parts), matrix=m @ Matrix.Translation((0, -0.16, z0 + 0.1 + (z1 - z0 - 0.1) * 0.34)))
                curtain("box_valance", 0.25, w - 0.25, z1 - 0.42, z1 + 0.05, 0.16, 0.05, 140 + i, matrix=m @ Matrix.Translation((0, -0.05, 0)), step=0.02, fringe=0.10)
            parapet("parapet_low", w - 0.55, 0.50, -1.0, m @ Matrix.Translation((0.275, 0.10, 0)))
            parapet("parapet_high", w - 0.55, 0.50, 3.05 + UP / 3, m @ Matrix.Translation((0.275, 0.10, 0)))
            panelled("dado", w, 4.6, m @ Matrix.Translation((0, 0.04, -5.9)), WALNUT_UP, 1, 3)
            # Field over the upper box up to the cornice.
            box("lintel", (0, -0.3, LINTEL), (w, 0.04, CORNICE_Z + 0.1), PLASTER_DEEP, matrix=m)
            box("lintel_top", (0, -0.3, CORNICE_Z), (w, 0.0, CEILING_Z + 0.1), PLASTER, matrix=m)
            picture_frame("lintel_frame", w - 1.25, CORNICE_Z - LINTEL - 0.75, m @ Matrix.Translation((w / 2, 0.04, LINTEL + 0.32)), scale=0.9)
            plaque("lintel_ornament", "panel", w - 1.7, (w - 1.7) / 3 * 1.35, 0.13, PLASTER, m @ Matrix.Translation((w / 2, 0.05, LINTEL + 0.32 + (CORNICE_Z - LINTEL - 0.75) / 2)), 0.012)
            v = moulding("lintel_edge", [(0, 0, LINTEL), (w, 0, LINTEL)], (0, 0, 1), [(-0.3, -0.02), (0.05, -0.02), (0.09, 0.02), (0.09, 0.08), (0.05, 0.12), (0.04, 0.12)], [], PLASTER, 0.02, side=1, gold=1.0, matrix=m)
        for i in range(4):
            c = frame(a + d * i * w + out * 0.18, d, out)
            pedestal(c)
            place_all(col, c @ Matrix.Translation((0, 0, -1.5)))
        # Side walls beside and behind the seat.
        a2 = np.array([sx * WALL_X, REAR_Y, 0.0])
        d2, out2 = np.array([0, 1.0, 0]), np.array([-sx, 0.0, 0])
        w2 = (SPLAY_Y - REAR_Y) / 3
        for i in range(3):
            m = frame(a2 + d2 * i * w2, d2, out2)
            box("side_wall", (0, -0.3, -6), (w2, 0, CEILING_Z + 0.1), PLASTER, matrix=m)
            panelled("side_dado", w2, 3.2, m @ Matrix.Translation((0, 0.04, -2.3)), WALNUT_UP, 1, 2)
            moulding("chair_rail", [(0, 0, 0.90), (w2, 0, 0.90)], (0, 0, 1), [(0, -0.05), (0.06, -0.03), (0.10, 0.02), (0.10, 0.06), (0.0, 0.09)], [], PLASTER, 0.02, side=1, gold=1.0, matrix=m)
            silk_wall("side_silk", w2 - 1.5, 5.3 + UP, m @ Matrix.Translation((0.75, 0.02, 1.6)))
            picture_frame("side_frame", w2 - 1.5, 5.6 + UP, m @ Matrix.Translation((w2 / 2, 0.02, 1.5)), 0.45, 1.25)
            plaque("side_crest", "crest", 1.5, 0.95, 0.14, PLASTER, m @ Matrix.Translation((w2 / 2, 0.10, 7.25 + UP)), 0.012)
            picture_frame("side_top", w2 - 1.3, 1.25, m @ Matrix.Translation((w2 / 2, 0.02, 8.05 + UP)), scale=0.8)
            plaque("side_ornament", "rinceau", w2 - 1.75, 0.8, 0.09, PLASTER, m @ Matrix.Translation((w2 / 2, 0.03, 8.67 + UP)), 0.012)
            sconce(m @ Matrix.Translation((w2 / 2, 0.06, 3.4)), 70, 1.7)
        for i in range(3):
            c = frame(a2 + d2 * i * w2 + out2 * 0.18, d2, out2)
            pedestal(c)
            place_all(col, c @ Matrix.Translation((0, 0, -1.5)))


def rear():
    """Rear wall, dress circle over the last rows, doors."""
    m = frame((-WALL_X, REAR_Y, 0), (1, 0, 0), (0, 1, 0))
    W = 2 * WALL_X
    box("rear_wall", (0, -0.3, -2), (W, 0, 15), PLASTER, matrix=m)
    panelled("rear_dado", W, 1.7, m @ Matrix.Translation((0, 0.03, -0.75)), WALNUT_UP, 1, 20)
    silk_wall("rear_silk", W, 2.3, m @ Matrix.Translation((0, 0.02, 0.95)))
    for x in (6.0, W - 6.0):  # double doors
        box("door_case", (x - 1.15, 0, -0.8), (x + 1.15, 0.14, 2.35), WALNUT_UP, matrix=m, bevel=0.02)
        panelled("door", 1.9, 2.75, m @ Matrix.Translation((x - 0.95, 0.19, -0.78)), WALNUT_UP, 3, 2)
        picture_frame("door_frame", 2.2, 3.1, m @ Matrix.Translation((x, 0.14, -0.80)), scale=0.7)
    for x in np.linspace(2.5, W - 2.5, 8):
        if min(abs(x - 6), abs(x - W + 6)) > 1.6:
            sconce(m @ Matrix.Translation((x, 0.05, 1.9)), 22, 1.0)
    # Dress circle.
    x = np.linspace(-WALL_X, WALL_X, 60)
    y = BALCONY_Y - 1.5 * (x / WALL_X) ** 2 * -1.0
    path = np.stack([x, y, np.full(60, BALCONY_Z)], 1)
    n = 60
    prof = [(-0.9, -0.42), (-0.62, -0.42)] + [(-0.62 + 0.56 * math.sin(a), -0.42 + 0.30 * (1 - math.cos(a))) for a in np.linspace(0, math.pi / 2, 10)][1:]
    prof += [(-0.03, -0.09)] + arc(-0.02, -0.04, 0.05, -90, 90, 8) + [(-0.03, 0.02), (-0.03, 0.08), (0.0, 0.10), (0.0, 0.88), (0.03, 0.90), (0.10, 0.98), (0.10, 1.03), (0.0, 1.03)]
    p, s = resample(prof, 0.016)
    at = lambda q: s[np.argmin(np.hypot(p[:, 0] - q[0], p[:, 1] - q[1]))]
    moulding("circle_front", path[::-1], (0, 0, 1), prof, [(at((-0.62, -0.42)), at((-0.07, -0.13)), "leaves_row", 0.40, 0.08, 0, 1), (at((-0.03, -0.09)), at((-0.03, 0.02)), None, 0, 0, 1, 1),
             (at((0, 0.12)), at((0, 0.86)), "panel", 2.35, 0.10, 0, 1), (at((0.03, 0.90)), at((0.10, 0.98)), "egg_dart", 0.11, 0.03, 1, 1)], PLASTER, 0.016, side=-1)
    k = arc(0, 0, 1, 0, 360, 15)[:-1]
    P = np.stack([np.stack([path[:, 0], path[:, 1] - 0.03 + 0.12 * c, np.full(n, BALCONY_Z + 1.08 + 0.065 * e)], 1) for c, e in k], 1)
    grid("circle_rail", P, VELVET, close=(False, True), flip=False)
    t = np.linspace(0, 1, 40)
    P = np.stack([np.repeat(x[:, None], 40, 1), y[:, None] - 0.7 + (REAR_Y - y[:, None] + 0.7) * t, np.full((n, 40), BALCONY_Z - 0.40)], -1)
    grid("circle_under", P, PLASTER, np.zeros(P.shape), flip=False)
    d = Parts()
    for i in range(9):  # small lamps under it
        cx = -13 + i * 3.25
        cy = -5.6
        a = np.arange(28) * TAU / 28
        v = np.concatenate([[(cx, cy, BALCONY_Z - 0.415)], np.stack([cx + 0.11 * np.cos(a), cy + 0.11 * np.sin(a), np.full(28, BALCONY_Z - 0.41)], 1)])
        d.add(v, [(0, 1 + (j + 1) % 28, 1 + j) for j in range(28)])
        link(bpy.data.objects.new("downlight_ring", Parts().add(*tube([(cx + 0.14 * math.cos(b), cy + 0.14 * math.sin(b), BALCONY_Z - 0.40) for b in np.linspace(0, TAU, 33)], 0.03)).mesh("ring", [PLASTER])))
        lamp("SPOT", "house", (cx, cy, BALCONY_Z - 0.45), 60, (1.0, 0.72, 0.44), 0.08, (cx, cy, -3), angle=110)
    look_only(link(bpy.data.objects.new("downlights", d.mesh("downlights", [BULB]))))


def chandelier():
    """Crystal: strands from a small crown to a gilded ring and a basket below, two rings of candles."""
    cx, cy, cz, s = CHANDELIER
    m = Matrix.Translation((cx, cy, cz)) @ Matrix.Diagonal((s, s, s, 1))
    beads, metal, bulbs = Parts(), Parts(), Parts()

    def strand(points, size, a):
        """Cut drops along a line."""
        p, l = resample(points, 0.01)
        n = max(2, int(l[-1] / (size * 1.55)))
        at = np.stack([np.interp(np.linspace(0, l[-1], n), l, p[:, k]) for k in range(3)], 1)
        o = np.array([(1, 0, 0), (0, 1, 0), (-1, 0, 0), (0, -1, 0), (0, 0, 1), (0, 0, -1)], float) * (0.5, 0.5, 0.78) * size
        f = np.array([(0, 1, 4), (1, 2, 4), (2, 3, 4), (3, 0, 4), (1, 0, 5), (2, 1, 5), (3, 2, 5), (0, 3, 5)])
        turn = rng.random(n) * TAU
        c, k = np.cos(turn), np.sin(turn)
        v = np.stack([o[:, 0] * c[:, None] - o[:, 1] * k[:, None], o[:, 0] * k[:, None] + o[:, 1] * c[:, None], np.repeat(o[None, :, 2], n, 0)], -1) + at[:, None]
        beads.add(v, (f[None] + np.arange(n)[:, None, None] * 6).reshape(-1, 3))

    t = np.linspace(0, 1, 40)
    for r0, z0, r1, z1, sag, count, size in ((0.32, 2.05, 1.46, 0.28, 0.42, 84, 0.040), (1.46, 0.16, 0.16, -0.98, -0.36, 96, 0.040), (0.20, 0.55, 0.80, -0.10, 0.10, 48, 0.034),
                                             (0.12, 2.75, 0.36, 2.10, 0.06, 36, 0.034)):
        for i in range(count):
            a = i * TAU / count
            r = r0 + (r1 - r0) * t
            z = z0 + (z1 - z0) * t
            bow = sag * np.sin(math.pi * t)
            nx, nz = (z1 - z0), -(r1 - r0)
            q = math.hypot(nx, nz)
            r, z = r + bow * nx / q, z + bow * nz / q
            strand(np.stack([r * math.cos(a), r * math.sin(a), z], 1), size, a)
    for i in range(48):  # drops under the ring
        a = (i + 0.5) * TAU / 48
        strand([(1.50 * math.cos(a), 1.50 * math.sin(a), 0.12), (1.50 * math.cos(a), 1.50 * math.sin(a), -0.12)], 0.05, a)

    def ring(r, z, h, k=96):
        a = np.arange(k + 1) * TAU / k
        path = np.stack([r * np.cos(a), r * np.sin(a), np.full(k + 1, z)], 1)[:-1]
        moulding("chandelier_ring", path, (0, 0, 1), [(-0.02, -h), (0.03, -h), (0.045, -h * 0.8), (0.02, -h * 0.65), (0.02, h * 0.65), (0.045, h * 0.8), (0.03, h), (-0.02, h)],
                 [(h * 0.55, h * 1.8, "guilloche", 0.16, 0.02, 1, 1)], PLASTER, 0.012, closed=True, side=-1, gold=1.0, matrix=m)

    ring(1.46, 0.22, 0.085)
    ring(0.33, 2.08, 0.06, 48)
    for r, z, count, reach in ((1.46, 0.24, 24, 0.24), (0.98, 0.72, 12, 0.10)):
        for i in range(count):
            a = i * TAU / count
            c = np.array([math.cos(a), math.sin(a), 0])
            q = np.stack([np.outer(r + reach * np.sin(t * math.pi / 2), c)[:, k] + (np.array([0, 0, 1])[k] * (z - 0.10 * np.sin(t * math.pi) + 0.10 * t)) for k in range(3)], 1)
            metal.add(*tube(q, 0.013, 8))
            e = q[-1]
            for rr, zz in ((0.045, 0.0),):
                v, f = ball(0.045, 12, 0.5)
                metal.add(v + e, f)
            metal.add(*tube([e, e + (0, 0, 0.13)], 0.014, 8))
            v, f = ball(0.027, 12, 1.9)
            bulbs.add(v + e + (0, 0, 0.17), f)
    metal.add(*tube([(0, 0, z) for z in np.linspace(-1.0, 3.0, 40)], 0.045 + 0.03 * np.abs(np.sin(np.linspace(0, 14, 40))), 16))
    v, f = ball(0.13, 20)
    metal.add(v + (0, 0, -1.10), f)
    rod = np.array([(0, 0, z) for z in np.linspace(3.0, (CEILING_Z + DOME[4] + 0.2 - cz) / s, 60)])
    metal.add(*tube(rod, 0.020 + 0.008 * np.abs(np.sin(np.arange(60) * 1.3)), 10))
    crystal = link(bpy.data.objects.new("chandelier_crystal", beads.mesh("crystal", [CRYSTAL])), matrix=m)
    crystal.visible_shadow = False
    for p in crystal.data.polygons:
        p.use_smooth = False
    link(bpy.data.objects.new("chandelier_metal", metal.mesh("chandelier_metal", [PLASTER])), matrix=m)
    look_only(link(bpy.data.objects.new("chandelier_bulbs", bulbs.mesh("chandelier_bulbs", [BULB])), matrix=m))
    lamp("POINT", "house", (cx, cy, cz + 0.35 * s), 2300, (1.0, 0.76, 0.50), 0.75 * s)
    prof = [(0.05, 3.0), (0.14, 2.75), (0.38, 2.08), (0.55, 1.5), (0.95, 0.95), (1.25, 0.75), (1.72, 0.48), (1.72, 0.12), (1.46, 0.0), (1.25, -0.45), (0.80, -0.85), (0.16, -1.2), (0.0, -1.25)]
    lathe("chandelier", prof, PLASTER, 40, "depth", m)


# --- seats ----------------------------------------------------------------------------------------------------------

def rounded(points, radii, n):
    """Corners of a closed outline rounded off."""
    p = np.asarray(points, float)
    out = []
    for i in range(len(p)):
        a, b, c = p[i - 1], p[i], p[(i + 1) % len(p)]
        u, v = (a - b) / np.linalg.norm(a - b), (c - b) / np.linalg.norm(c - b)
        ang = math.acos(np.clip(u @ v, -1, 1))
        d = radii[i] / math.tan(ang / 2)
        s, e = b + u * d, b + v * d
        for t in np.linspace(0, 1, n):
            out.append((1 - t) ** 2 * s + 2 * t * (1 - t) * (b + (u + v) * d * 0.13) + t * t * e)
    return np.array(out)


def even(outline, n):
    p = np.vstack([outline, outline[:1]])
    s = np.concatenate([[0], np.cumsum(np.linalg.norm(np.diff(p, axis=0), axis=1))])
    t = np.arange(n) * s[-1] / n
    return np.stack([np.interp(t, s, p[:, k]) for k in (0, 1)], 1)


def pillow(outline, thick, edge, rings, crown=0.0, relief=None, base=0.0):
    """A padded shape over an outline (n, 2): rounded at the edge, slightly fuller in the middle. -> (a, b, height), quads"""
    n = len(outline)
    c = (outline.max(0) + outline.min(0)) / 2
    half = (outline.max(0) - outline.min(0)) / 2
    reach = half.min() * 0.9999
    d = np.concatenate([edge * (1 - np.cos(np.linspace(0, math.pi / 2, max(3, rings // 2)))), np.linspace(edge, reach, max(2, rings - rings // 2))[1:]])
    P = []
    for k in d:
        q = c + (outline - c) * (1 - k / half)
        h = base + thick * math.sqrt(max(0, 1 - (1 - min(k / edge, 1)) ** 2)) + crown * math.sin(math.pi / 2 * k / reach)
        h = np.full(n, h)
        if relief is not None:
            h = h + relief(q[:, 0], q[:, 1], k)
        P.append(np.column_stack([q, h]))
    return np.concatenate(P), grid_quads(len(d), n, close_n=True)


def seat_mesh(name, level, folded=True, arms=(-1, 1)):
    """level 0 = for rendering; 1, 2 = the triangles the headset draws: the same bodies with fewer points; what lies on
    their surface (wood panel, beads, piping, arm pads) is in the picture already."""
    n, rings, bar = ((192, 26, 14), (60, 7, 7), (30, 5, 5))[level]
    corner = (12, 6, 4)[level]
    d = Parts()
    V, W, B, I = 0, 1, 2, 3

    def bent(p, sign=1):
        """(x, z, height) of the back rest -> seat space: hollow across, leaning, top rolled to the rear."""
        x, z, h = p[:, 0], p[:, 1], p[:, 2] * sign
        lean = 0.22 * (z - 0.30) + 0.10 * np.clip(z - 0.78, 0, None) ** 1.5 * 2
        y = 0.13 - lean + h - 0.35 * (0.09 - x ** 2) * 0.9
        return np.stack([x, y, z], 1)

    top = lambda x: 1.0

    def crowned(half, low, high, drop, r):
        """Flat foot, straight sides, an arched top that runs into rounded shoulders."""
        t = np.linspace(1, -1, 41)[1:-1]
        x = half * np.sign(t) * (1 - (1 - np.abs(t)) ** 1.0)
        arch_ = [(a, high - drop * (abs(a) / half) ** 2.2 - 0.6 * r * max(0, (abs(a) - half + r) / r) ** 3) for a in x]
        pts = [(-half, low), (half, low), (half, high - drop - 0.6 * r)] + arch_ + [(-half, high - drop - 0.6 * r)]
        soft = [0.03, 0.03, 0.02] + [0.004] * len(arch_) + [0.02]
        return even(rounded(pts, soft, 3), n)

    outline = crowned(0.278, 0.27, 1.015, 0.055, 0.075)
    # Front padding: upright channels; back: velvet frame around a wooden panel.
    channels = (lambda x, z, k: 0.012 * np.sqrt(np.abs(np.cos(x / 0.079 * math.pi / 1.0))) * min(1, k / 0.05) - 0.006 * min(1, k / 0.05)) if level == 0 else None
    v, q = pillow(outline, 0.055, 0.050, rings, 0.022, channels)
    d.add(bent(v), q[:, ::-1], V)
    v, q = pillow(outline, 0.034, 0.034, rings, 0.0)
    d.add(bent(v, -1), q, V)
    if level == 0:
        inner = crowned(0.215, 0.33, 0.888, 0.040, 0.055)
        v, q = pillow(inner, 0.010, 0.012, max(4, rings // 2), 0.004, base=0.030)
        d.add(bent(v, -1), q, W)
        for line, r, out in ((inner, 0.0055, 0.037), (outline, 0.0075, 0.0)):  # brass bead, piping
            p = bent(np.column_stack([line, np.full(n, out)]), -1)
            p = np.vstack([p, p[:1]])
            v, q = tube(p, r, bar)
            d.add(v, q, B if out else V)
    # Seat cushion, tipped up or down, on a hinge.
    size = even(rounded([(-0.245, 0.0), (0.245, 0.0), (0.252, 0.43), (-0.252, 0.43)], (0.04, 0.04, 0.08, 0.08), corner), n)
    up, qu = pillow(size, 0.060, 0.055, rings, 0.035)
    lo, ql = pillow(size, 0.040, 0.035, max(4, rings // 2), 0.0)
    ang = math.radians(84 if folded else 4)
    for p, q, s in ((up, qu[:, ::-1], 1), (lo, ql, -1)):
        y, z = p[:, 1], p[:, 2] * s
        v = np.stack([p[:, 0], 0.185 + y * math.cos(ang) - z * math.sin(ang) + (0.045 if folded else -0.02), 0.425 + y * math.sin(ang) + z * math.cos(ang)], 1)
        ring = np.arange(len(q)) // n  # the pan under the cushion is wood, its edge upholstered (a glossy rim would flicker)
        d.add(v, q, V if s > 0 else np.where(ring >= rings // 4 + 1, W, V))
    # Arm rests with scrolled fronts on closed side pieces; two seats share one, so only one of them may have it.
    for sx in arms:
        t = np.linspace(0, 1, (40, 12, 7)[level])
        x = sx * SEAT_PITCH / 2
        k = (18, 8, 6)[level]
        a = np.arange(k) * TAU / k
        y, z = -0.02 + 0.50 * t, 0.635 + 0.022 * np.sin(t * 2.6) - 0.055 * np.clip(t - 0.86, 0, 1) ** 2 * 30
        wide = 0.026 + 0.012 * np.sin(np.clip(t, 0, 1) * math.pi) + 0.006 * t
        sec = np.sign(np.cos(a)) * np.abs(np.cos(a)) ** 0.7, np.sign(np.sin(a)) * np.abs(np.sin(a)) ** 0.7
        P = np.stack([x + wide[:, None] * sec[0], np.repeat(y[:, None], k, 1), z[:, None] + 0.021 * sec[1]], -1)
        ends = grid_quads(len(t), k, close_n=True)
        cap = [(0, i, i + 1, i + 1) for i in range(1, k - 1)]
        cap2 = [((len(t) - 1) * k + 0, (len(t) - 1) * k + i + 1, (len(t) - 1) * k + i, (len(t) - 1) * k + i) for i in range(1, k - 1)]
        d.add(P, np.concatenate([ends, cap, cap2]), W)
        if level == 0:  # velvet pad on the arm
            t2 = np.linspace(0.06, 0.80, len(t))
            y2, z2 = -0.02 + 0.50 * t2, 0.650 + 0.022 * np.sin(t2 * 2.6)
            r2 = np.sqrt(np.clip(1 - (2 * np.linspace(0, 1, len(t)) - 1) ** 8, 0.02, 1))
            P = np.stack([x + 0.030 * r2[:, None] * sec[0], np.repeat(y2[:, None], k, 1), z2[:, None] + 0.017 * r2[:, None] * sec[1]], -1)
            d.add(P, grid_quads(len(t), k, close_n=True), V)
        side = even(rounded([(-0.02, 0.0), (0.42, 0.0), (0.45, 0.36), (0.47, 0.62), (0.0, 0.62), (-0.05, 0.36)], (0.02, 0.02, 0.08, 0.02, 0.02, 0.08), corner), max(20, n // 2))
        for s in (-1, 1):
            v, q = pillow(side, 0.018, 0.010, (12, 4, 3)[level], 0.0)
            v = np.stack([x + s * v[:, 2], v[:, 0], v[:, 1]], 1)
            d.add(v, q[:, ::-1] if s > 0 else q, V)
        if level == 0:
            for s in (-1, 1):
                line = np.vstack([side * 0.86 + side.mean(0) * 0.14, (side * 0.86 + side.mean(0) * 0.14)[:1]])
                v, q = tube(np.column_stack([np.full(len(line), x + s * 0.018), line]), 0.005, 8)
                d.add(v, q, B)
    return d.mesh(name, [VELVET, WALNUT_UP, OLD_BRASS, IRON])


def seats():
    """Every place in the hall; the near ones also as light meshes for the headset (near_seats.npz)."""
    arms_of = lambda x: (-1, 1) if abs(x) < 0.01 or abs(abs(x) - AISLE_X[1] - 0.33) < 0.01 else (-1,) if x < 0 else (1,)
    kinds = [(o, k) for o in (False, True) for k in ((-1, 1), (-1,), (1,))]
    fine = {(o, k): seat_mesh("seat", 0, not o, k) for o, k in kinds}
    light = {(level, o, k): seat_mesh("t", level, not o, k) for level in (1, 2) for o, k in kinds}
    near = {g: [] for g in ("near_a", "near_b", "near_c", "near_d")}
    for row in range(BACK_ROWS, FRONT_ROWS + 1):
        for x in seat_xs(row):
            y, z = row_y(row) + float(row_bend(x)), row_floor(row)
            open_ = row == 0 and abs(x) < 0.01
            m = Matrix.Translation((x, y, z)) @ Matrix.Rotation(math.atan(float(row_slope(x))), 4, "Z")
            group = near_group(row, x, y)
            link(bpy.data.objects.new("seat", fine[open_, arms_of(x)]), group or "hall", m)
            if group:
                t = triangles_of(light[1 if math.hypot(x, y) < NEAR_FINE else 2, open_, arms_of(x)])
                r = np.array(m.to_3x3())
                near[group].append((t["v"] @ r.T + np.array(m.translation), t["n"] @ r.T, t["t"]))
    from mathutils.bvhtree import BVHTree
    v = np.concatenate([p[0] for g in near.values() for p in g])
    t, at = [], 0
    for g in near.values():
        for p in g:
            t.append(p[2] + at)
            at += len(p[0])
    tree = BVHTree.FromPolygons([tuple(p) for p in v.tolist()], [tuple(p) for p in np.concatenate(t).tolist()])
    eyes = np.array([(0, 0, 0), (0.25, 0, 0), (-0.25, 0, 0), (0, 0.25, 0), (0, -0.15, 0), (0, 0, 0.25), (0, 0, -0.2), (0.3, 0.2, 0.15), (-0.3, 0.2, 0.15)])
    from mathutils import Vector
    out = {}
    for g, parts in near.items():
        n = np.cumsum([0] + [len(p[0]) for p in parts])
        P, N = np.concatenate([p[0] for p in parts]), np.concatenate([p[1] for p in parts])
        T = np.concatenate([p[2] + k for p, k in zip(parts, n)])
        corner = P[T]
        face = np.cross(corner[:, 1] - corner[:, 0], corner[:, 2] - corner[:, 0])
        face /= np.maximum(np.linalg.norm(face, axis=1), 1e-12)[:, None]
        mid = corner.mean(1)
        spots = np.concatenate([mid[:, None], mid[:, None] * 0.15 + corner * 0.85], 1) + face[:, None] * 0.002
        seen = np.zeros(len(T), bool)
        if g == "near_c":  # so close that every part can come into view
            seen[:] = True
        for e in eyes:  # what no place of the head sees is left out
            todo = np.where(~seen & (((e - mid) * face).sum(1) > 0))[0]
            for k in range(4):
                still = todo[~seen[todo]]
                d = e - spots[still, k]
                for i, o, w, far in zip(still, spots[still, k].tolist(), d.tolist(), np.linalg.norm(d, axis=1).tolist()):
                    if tree.ray_cast(Vector(o), Vector(w), far)[0] is None:
                        seen[i] = True
        out |= {f"{g}_v": P, f"{g}_n": N, f"{g}_t": T[seen]}
        print("near", g, len(T), "->", int(seen.sum()), flush=True)
    np.savez(WORK / "near_seats.npz", **out)


def triangles_of(me):
    me.calc_loop_triangles()
    v = np.empty(len(me.vertices) * 3, np.float32)
    me.vertices.foreach_get("co", v)
    n = np.empty(len(me.vertices) * 3, np.float32)
    me.vertices.foreach_get("normal", n)
    t = np.empty(len(me.loop_triangles) * 3, np.int32)
    me.loop_triangles.foreach_get("vertices", t)
    return {"v": v.reshape(-1, 3), "n": n.reshape(-1, 3), "t": t.reshape(-1, 3)}


def audience_light():
    """Soft light from the coffers and from the front of the dress circle: the backs of the rows must not be black."""
    for x in (-10.5, -3.5, 3.5, 10.5):
        for y in (-5.0, -0.8):
            lamp("SPOT", "house", (x, y, CEILING_Z - 0.1), 620, (1.0, 0.78, 0.53), 0.5, (x * 0.9, y + 4.5, -3), angle=95)
    for x in (-9, -3, 3, 9):
        lamp("AREA", "house", (x, BALCONY_Y + 0.5, BALCONY_Z + 0.9), 120, (1.0, 0.74, 0.47), 2.5, (x * 0.9, 6.0, -3.5), 0.5)


def upper_rear():
    """The wall over the dress circle: silk fields, half columns' frames, lamps."""
    m = frame((-WALL_X, REAR_Y, 0), (1, 0, 0), (0, 1, 0))
    n, w = 7, 2 * WALL_X / 7
    for i in range(n):
        at = m @ Matrix.Translation(((i + 0.5) * w, 0.03, 4.9))
        silk_wall("upper_silk", w - 1.2, 3.8, at @ Matrix.Translation((-(w - 1.2) / 2, 0, 0)))
        picture_frame("upper_frame", w - 1.1, 4.1, at @ Matrix.Translation((0, 0, -0.1)), 0.4, 1.2)
        plaque("upper_crest", "crest", 1.5, 0.95, 0.14, PLASTER, at @ Matrix.Translation((0, 0.08, 4.05)), 0.014)
        sconce(at @ Matrix.Translation((0, 0.05, 1.7)), 60, 1.6)


floor()
screen_and_stage()
screen_bounce()
film_trace()
audience_light()
upper_rear()
stage_curtains()
arch()
cornice()
ceiling()
boxes_and_walls()
rear()
chandelier()
seats()
bpy.ops.wm.save_as_mainfile(filepath=str(WORK / "grand.blend"), compress=False)
print("vertices:", sum(len(o.data.vertices) for o in scene.objects if o.type == "MESH"))
