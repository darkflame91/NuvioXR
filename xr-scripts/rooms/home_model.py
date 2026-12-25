"""Home theater (P7.6): the model. Used by home_build.py inside Blender 5.3; see there for how to run it.

Blender axes: metres, seated eye at the origin, +X right, +Y towards the screen, +Z up (glTF export turns that into the
app's -Z forward). All shapes are our own; the textures are CC0 (xr-local/assets/home/SOURCES.md).
"""
import math
import random

import bmesh
import bpy
from mathutils import Matrix, Vector

# --- room plan -------------------------------------------------------------------------------------------------------
SCREEN_Y, SCREEN_Z, SCREEN_W, SCREEN_H = 3.6, 0.32, 3.8, 2.1375  # = EnvironmentSpec HOME_THEATER
WALL_Y, BACK_Y, SIDE_X = 3.78, -1.95, 2.95
FLOOR_Z, RISER_Z, RISER_Y = -1.30, -1.10, 0.80      # lower floor, the platform the viewer sits on, its front edge
SOFFIT_Z, TRAY_Z = 1.60, 1.83                       # lowered rim of the ceiling, star field above it
TRAY = (-2.0, 2.0, -1.15, 2.75)                     # opening of the rim: x0, x1, y0, y1
COLUMNS = (2.92, 0.92, -1.08)                       # centres along Y
COLUMN_W, COLUMN_D = 0.30, 0.10
SCONCE_Z = 0.42

rng = random.Random(4)


# --- helpers ---------------------------------------------------------------------------------------------------------

def link(mesh, name, mat):
    ob = bpy.data.objects.new(name, mesh)
    bpy.context.scene.collection.objects.link(ob)
    ob.data.materials.clear()
    ob.data.materials.append(bpy.data.materials[mat])
    return ob


def bake_modifiers(ob):
    graph = bpy.context.evaluated_depsgraph_get()
    mesh = bpy.data.meshes.new_from_object(ob.evaluated_get(graph), preserve_all_data_layers=True, depsgraph=graph)
    old = ob.data
    ob.modifiers.clear()
    ob.data = mesh
    bpy.data.meshes.remove(old)
    return ob


def box_uv(ob, tile=1.0, grain="z", shuffle=True):
    """World-size box mapping. grain: local axis along which the texture's U (the wood grain) runs."""
    me = ob.data
    uv = me.uv_layers.get("UVMap") or me.uv_layers.new(name="UVMap")
    off = (rng.random(), rng.random()) if shuffle else (0, 0)
    g = "xyz".index(grain)
    for p in me.polygons:
        n = [abs(c) for c in p.normal]
        k = n.index(max(n))
        axes = [a for a in range(3) if a != k]
        u, v = (g, [a for a in axes if a != g][0]) if g in axes else axes
        for li in p.loop_indices:
            co = me.vertices[me.loops[li].vertex_index].co
            uv.data[li].uv = (co[u] / tile + off[0], co[v] / tile + off[1])


def smooth(ob, on=True):
    ob.data.polygons.foreach_set("use_smooth", [on] * len(ob.data.polygons))


def box(name, x, y, z, mat, bevel=0.004, seg=2, grain="z", tile=1.0):
    """x, y, z: (low, high)."""
    me = bpy.data.meshes.new(name)
    bm = bmesh.new()
    bmesh.ops.create_cube(bm, size=1)
    for v in bm.verts:
        v.co = Vector((lo + (c + 0.5) * (hi - lo) for c, (lo, hi) in zip(v.co, (x, y, z))))
    bm.to_mesh(me)
    bm.free()
    ob = link(me, name, mat)
    if bevel:
        smooth(ob)
        m = ob.modifiers.new("b", "BEVEL")
        m.width, m.segments, m.harden_normals = min(bevel, 0.49 * min(hi - lo for lo, hi in (x, y, z))), seg, True
        bake_modifiers(ob)
    box_uv(ob, tile, grain)
    return ob


def lathe(name, profile, mat, seg=40, axis="z", at=(0, 0, 0), sharp=40):
    """Turns (radius, height) points around an axis. axis "y-": the shape looks towards the viewer (-Y)."""
    me = bpy.data.meshes.new(name)
    verts, faces, rings = [], [], []
    for r, h in profile:
        if r < 1e-6:
            rings.append([len(verts)])
            verts.append((0, 0, h))
        else:
            rings.append(list(range(len(verts), len(verts) + seg)))
            verts += [(r * math.cos(2 * math.pi * i / seg), r * math.sin(2 * math.pi * i / seg), h) for i in range(seg)]
    for a, b in zip(rings, rings[1:]):
        for i in range(seg):
            j = (i + 1) % seg
            if len(a) == 1 and len(b) == 1:
                continue
            if len(a) == 1:
                faces.append((a[0], b[j], b[i]))
            elif len(b) == 1:
                faces.append((a[i], a[j], b[0]))
            else:
                faces.append((a[i], a[j], b[j], b[i]))
    turn = Matrix.Rotation(math.radians(90), 4, "X") if axis == "y-" else Matrix.Rotation(math.radians(90), 4, "Y") if axis == "x" else Matrix()
    me.from_pydata([turn @ Vector(v) + Vector(at) for v in verts], [], faces)
    ob = link(me, name, mat)
    bpy.context.view_layer.objects.active = ob
    ob.select_set(True)
    bpy.ops.object.shade_smooth_by_angle(angle=math.radians(sharp))
    bake_modifiers(ob)
    ob.select_set(False)
    box_uv(ob, 0.5)
    return ob


def tube(name, points, radius, mat, seg=8, closed=True):
    curve = bpy.data.curves.new(name, "CURVE")
    curve.dimensions, curve.bevel_depth, curve.bevel_resolution = "3D", radius, max(1, seg // 4)
    sp = curve.splines.new("POLY")
    sp.points.add(len(points) - 1)
    for p, c in zip(sp.points, points):
        p.co = (*c, 1)
    sp.use_cyclic_u = closed
    ob = bpy.data.objects.new(name, curve)
    bpy.context.scene.collection.objects.link(ob)
    graph = bpy.context.evaluated_depsgraph_get()
    me = bpy.data.meshes.new_from_object(ob.evaluated_get(graph))
    bpy.data.objects.remove(ob)
    ob = link(me, name, mat)
    smooth(ob)
    for layer in list(ob.data.uv_layers):
        ob.data.uv_layers.remove(layer)
    box_uv(ob, 0.4)
    return ob


def join(name, parts):
    bpy.ops.object.select_all(action="DESELECT")
    for p in parts:
        p.select_set(True)
    bpy.context.view_layer.objects.active = parts[0]
    bpy.ops.object.join()
    parts[0].name = name
    parts[0].select_set(False)
    return parts[0]


def place(ob, at=(0, 0, 0), turn=0.0, tilt=0.0):
    ob.data.transform(Matrix.Translation(at) @ Matrix.Rotation(math.radians(turn), 4, "Z") @ Matrix.Rotation(math.radians(tilt), 4, "X"))
    return ob


def rounded_loop(hx, hy, r, z, step=0.02):
    pts = []
    for cx, cy, a0 in ((hx - r, hy - r, 0), (-hx + r, hy - r, 90), (-hx + r, -hy + r, 180), (hx - r, -hy + r, 270)):
        n = max(3, int(r * math.pi / 2 / step) + 1)
        pts += [(cx + r * math.cos(math.radians(a0 + 90 * i / n)), cy + r * math.sin(math.radians(a0 + 90 * i / n)), z) for i in range(n + 1)]
    return pts


# --- upholstery ------------------------------------------------------------------------------------------------------

def cushion(name, w, d, h, mat="leather", radius=None, crown=0.25, slack=0.055, pressure=2.6, grid=0.022, keep=0.45,
            seams=True, frames=26, piping=0.0045, seam=0.62):
    """A stuffed leather pad, centred, h along Z: a leather cover a little too large for its seams, blown up by a cloth
    simulation, so it creases at the seams like the real thing."""
    r = radius or h * 0.42
    hx, hy, hz = w / 2, d / 2, h / 2
    n = [max(3, round(s / grid)) for s in (w, d, h)]
    verts, index, faces = [], {}, []

    def vert(i, j, k):
        if (i, j, k) not in index:
            p = Vector((-hx + w * i / n[0], -hy + d * j / n[1], -hz + h * k / n[2]))
            inner = Vector((max(-hx + r, min(hx - r, p.x)), max(-hy + r, min(hy - r, p.y)), max(-hz + r, min(hz - r, p.z))))
            out = p - inner
            p = inner + out.normalized() * r if out.length > 1e-9 else p
            p.z *= 1 + crown * (1 - (p.x / hx) ** 2) * (1 - (p.y / hy) ** 2)
            index[(i, j, k)] = len(verts)
            verts.append(p)
        return index[(i, j, k)]

    for a, b, c in ((0, 1, 2), (1, 2, 0), (2, 0, 1)):
        for side in (0, n[c]):
            for i in range(n[a]):
                for j in range(n[b]):
                    quad = []
                    for u, v in ((i, j), (i + 1, j), (i + 1, j + 1), (i, j + 1)):
                        key = [0, 0, 0]
                        key[a], key[b], key[c] = u, v, side
                        quad.append(vert(*key))
                    faces.append(quad if side else quad[::-1])
    me = bpy.data.meshes.new(name)
    me.from_pydata(verts, [], faces)
    ob = link(me, name, mat)
    noise = random.Random(name)
    for v in ob.data.vertices:  # something for the creases to start from
        v.co += v.normal * noise.uniform(-0.0012, 0.0012)
    seam_z = hz * seam
    pins = ob.vertex_groups.new(name="pin")
    rows = sorted({round(v.co.z, 4) for v in me.vertices if abs(v.co.x) > hx - 0.004 or abs(v.co.y) > hy - 0.004}, key=lambda z: abs(abs(z) - seam_z))
    level = abs(rows[0]) if rows else seam_z
    pins.add([v.index for v in me.vertices if abs(abs(v.co.z) - level) < 0.003 and (abs(v.co.x) > hx - r * 0.55 or abs(v.co.y) > hy - r * 0.55)], 1.0, "REPLACE")
    m = ob.modifiers.new("Cloth", "CLOTH")
    s = m.settings
    s.quality, s.mass, s.air_damping = 7, 0.25, 4
    s.tension_stiffness = s.compression_stiffness = 22
    s.shear_stiffness, s.bending_stiffness = 8, 0.35
    s.tension_damping = s.compression_damping = s.shear_damping = 12
    s.use_pressure, s.uniform_pressure_force = True, pressure
    s.shrink_min = -slack
    s.vertex_group_mass = "pin"
    s.effector_weights.gravity = 0
    m.collision_settings.use_collision = False
    m.point_cache.frame_end = frames + 1
    scene = bpy.context.scene
    for f in range(1, frames + 1):
        scene.frame_set(f)
    bake_modifiers(ob)
    scene.frame_set(1)
    smooth(ob)
    m = ob.modifiers.new("s", "SMOOTH")
    m.factor, m.iterations = 0.35, 2
    if keep < 1:
        d_ = ob.modifiers.new("d", "DECIMATE")
        d_.ratio, d_.use_collapse_triangulate = keep, True
    bake_modifiers(ob)
    smooth(ob)
    ob.vertex_groups.clear()
    box_uv(ob, 0.4, "x")
    if not seams:
        return ob
    parts = [ob]
    for sgn in (-1, 1) if seam > 0 else (1,):
        parts.append(tube(name + "p", rounded_loop(hx + 0.001, hy + 0.001, r * 0.9, sgn * level, 0.03), piping, mat, 4))
    return join(name, parts)


def stitches(name, points, mat="thread", pitch=0.011, length=0.0072, radius=0.0009):
    """Thread along a poly line."""
    out, rest = [], 0.0
    for a, b in zip(points, points[1:]):
        a, b = Vector(a), Vector(b)
        way = (b - a).length
        while rest < way:
            p = a.lerp(b, rest / way)
            out.append((p, (b - a).normalized()))
            rest += pitch
        rest -= way
    verts, faces = [], []
    for p, t in out:
        s = t.cross(Vector((0, 0, 1))).normalized()
        base = len(verts)
        for f, w in ((-0.5, 0.3), (0, 1), (0.5, 0.3)):
            c = p + t * length * f
            up = Vector((0, 0, radius * 0.8 * (w == 1)))
            verts += [c - s * radius * w + up, c + s * radius * w + up]
        faces += [(base, base + 1, base + 3, base + 2), (base + 2, base + 3, base + 5, base + 4)]
    me = bpy.data.meshes.new(name)
    me.from_pydata(verts, [], faces)
    ob = link(me, name, mat)
    smooth(ob)
    box_uv(ob, 0.1)
    return ob


def seat(name, seats, seat_w=0.60, arm=0.20, near=False, depth=0.62):
    """A sofa or armchair, its floor at z = 0, front towards +Y, middle of the seat front at the origin."""
    keep = 0.6 if near else 0.42
    grid = 0.016 if near else 0.024
    half = seats * seat_w / 2
    parts = []
    back = 0.20
    parts.append(box("base", (-half - 0.01, half + 0.01), (-depth - back, -0.035), (0.07, 0.25), "leather", 0.03, 4, "x", 0.4))
    parts.append(box("shell", (-half - arm + 0.02, half + arm - 0.02), (-depth - back - 0.05, -depth - back + 0.10), (0.07, 0.84), "leather", 0.05, 6, "x", 0.4))
    for i in range(seats):
        cx = -half + (i + 0.5) * seat_w
        parts.append(place(cushion(f"{name}s{i}", seat_w - 0.006, depth + 0.02, 0.19, keep=keep, grid=grid, crown=0.22, radius=0.065),
                           (cx, -depth / 2 - 0.005, 0.325)))
        parts.append(place(cushion(f"{name}b{i}", seat_w - 0.012, 0.40, 0.19, keep=keep, grid=grid, crown=0.28),
                           (cx, -depth - 0.045, 0.565), tilt=78))
        parts.append(place(cushion(f"{name}h{i}", seat_w - 0.02, 0.25, 0.17, keep=keep, grid=grid, crown=0.3),
                           (cx, -depth - 0.125, 0.85), tilt=80))
    for s in (-1, 1):
        cx = s * (half + arm / 2)
        parts.append(place(cushion(f"{name}a{s}", 0.44, depth + back + 0.06, arm - 0.02, keep=keep, grid=grid * 1.15, crown=0.05, slack=0.02, radius=0.05),
                           (0, 0, 0)))
        parts[-1].data.transform(Matrix.Translation((cx, -(depth + back) / 2 + 0.02, 0.29)) @ Matrix.Rotation(math.radians(90), 4, "Y"))
        parts.append(place(cushion(f"{name}t{s}", arm + 0.025, depth + back + 0.05, 0.10, keep=keep, grid=grid, crown=0.30, slack=0.05),
                           (cx, -(depth + back) / 2 + 0.025, 0.555)))
        for y in (-0.09, -depth - back + 0.05):
            parts.append(lathe("foot", [(0, 0), (0.018, 0), (0.024, 0.08)], "blackmetal", 16, at=(s * (half + arm / 2), y, 0)))
    return join(name, parts)


# --- equipment -------------------------------------------------------------------------------------------------------

def drill(ob, holes):
    """Round openings (x, z, radius, depth) in the front (low Y) of a box, so that the cones can sit inside it."""
    front = min(v.co.y for v in ob.data.vertices)
    for x, z, r, depth in holes:
        c = lathe("cutter", [(0, -depth), (r, -depth), (r, 0.05), (0, 0.05)], "satinblack", 48, "y-", (x, front, z))
        m = ob.modifiers.new("h", "BOOLEAN")
        m.operation, m.object, m.solver = "DIFFERENCE", c, "EXACT"
        bake_modifiers(ob)
        bpy.data.objects.remove(c)
    smooth(ob)
    m = ob.modifiers.new("n", "WEIGHTED_NORMAL")
    m.weight, m.keep_sharp = 100, True
    bake_modifiers(ob)
    return ob


def driver(r, at, metal=False):
    """A loudspeaker cone with rubber surround and trim ring, looking towards -Y."""
    p = [
        lathe("ring", [(r * 0.99, 0), (r * 1.10, 0.0035), (r * 1.12, 0.002), (r * 1.13, -0.004)][::-1], "blackmetal", 48, "y-", at),
        lathe("surround", [(r * (0.99 - 0.17 * i / 8), 0.009 * math.sin(math.pi * i / 8) - 0.001) for i in range(9)], "rubber", 48, "y-", at),
        lathe("cone", [(r * 0.82, -0.001), (r * 0.80, -0.004), (r * 0.62, -r * 0.13), (r * 0.44, -r * 0.23), (r * 0.30, -r * 0.29)], "cone", 48, "y-", at),
        lathe("cap", [(r * 0.30, -r * 0.29)] + [(r * 0.29 * math.cos(math.pi / 2 * i / 6), -r * 0.27 + r * 0.13 * math.sin(math.pi / 2 * i / 6)) for i in range(7)],
              "bronze" if metal else "cone", 40, "y-", at),
    ]
    return p


def tweeter(at):
    return [
        lathe("wave", [(0.052, -0.001), (0.050, 0.002), (0.046, 0.0015), (0.034, -0.006), (0.020, -0.011), (0.0155, -0.012)], "blackmetal", 40, "y-", at),
        lathe("dome", [(0.0155 * math.cos(math.pi / 2 * i / 5), -0.012 + 0.009 * math.sin(math.pi / 2 * i / 5)) for i in range(6)], "bronze", 24, "y-", at),
    ]


def tower(name):
    """Floor speaker, front at y = 0 towards -Y, floor at z = 0."""
    w, d, h = 0.29, 0.43, 1.24
    parts = [box("cab", (-w / 2, w / 2), (0.022, d), (0.05, h), "walnut", 0.018, 5, "z"),
             box("baffle", (-w / 2 + 0.002, w / 2 - 0.002), (0, 0.03), (0.052, h - 0.002), "walnut", 0.012, 4),
             box("plinth", (-w / 2 - 0.035, w / 2 + 0.035), (-0.02, d + 0.02), (0.018, 0.045), "satinblack", 0.006, 3)]
    for sx in (-1, 1):
        for y in (0.015, d - 0.015):
            parts.append(lathe("spike", [(0, 0), (0.004, 0.002), (0.016, 0.012), (0.018, 0.02)], "bronze", 16, at=(sx * (w / 2 + 0.018), y, 0)))
    holes = [(0, z, 0.095, 0.036) for z in (0.21, 0.43, 0.65)] + [(0, 0.86, 0.067, 0.028), (0, 1.02, 0.051, 0.016)]
    for part in parts[:2]:
        drill(part, holes)
        box_uv(part, 1.0, "z", False)
    for z in (0.21, 0.43, 0.65):
        parts += driver(0.094, (0, -0.001, z))
    parts += driver(0.066, (0, -0.001, 0.86), True)
    parts += tweeter((0, -0.001, 1.02))
    parts.append(box("badge", (-0.022, 0.022), (-0.002, 0.001), (1.135, 1.1385), "bronze", 0.0008, 1))
    return join(name, parts)


def knob(r, at, depth=0.022, mat="alu"):
    return lathe("knob", [(r * 1.0, -0.001), (r * 1.0, depth * 0.88), (r * 0.94, depth), (0, depth)], mat, 40, "y-", at)


def console():
    """Low walnut rack: receiver and disc player left, subwoofer in the middle, power amplifier right."""
    z0, top, y0, y1, half = FLOOR_Z, -0.865, 3.24, 3.70, 1.36
    p = [box("top", (-half, half), (y0 - 0.012, y1), (top - 0.034, top), "walnut", 0.004, 3, "x")]
    for x in (-half + 0.017, -0.285, 0.285, half - 0.017):
        p.append(box("side", (x - 0.017, x + 0.017), (y0, y1), (z0 + 0.06, top - 0.034), "walnut", 0.003, 2, "z"))
    for a, b in ((-half, -0.268), (0.268, half)):
        p.append(box("bottom", (a, b), (y0, y1), (z0 + 0.06, z0 + 0.09), "walnut", 0.003, 2, "x"))
        p.append(box("backpanel", (a + 0.02, b - 0.02), (y1 - 0.02, y1), (z0 + 0.09, top - 0.034), "satinblack", 0))
        p.append(box("kick", (a + 0.04, b - 0.04), (y0 + 0.05, y1 - 0.02), (z0, z0 + 0.06), "satinblack", 0))
        m = (a + b) / 2
        p.append(box("divider", (m + (0.09 if a < 0 else -0.09) - 0.011, m + (0.09 if a < 0 else -0.09) + 0.011), (y0 + 0.004, y1), (z0 + 0.09, top - 0.034), "walnut", 0.002, 2, "z"))
    # Receiver
    f, cx, z = y0 + 0.012, -0.985, z0 + 0.105
    p += [box("avr", (cx - 0.217, cx + 0.217), (f, f + 0.34), (z, z + 0.165), "satinblack", 0.005, 3),
          box("avrface", (cx - 0.217, cx + 0.217), (f - 0.008, f + 0.004), (z + 0.002, z + 0.163), "darkalu", 0.004, 3),
          box("avrglass", (cx - 0.10, cx + 0.10), (f - 0.0095, f), (z + 0.086, z + 0.138), "glass", 0.002, 2),
          box("avrdigits", (cx - 0.040, cx + 0.040), (f - 0.0099, f - 0.0095), (z + 0.103, z + 0.1155), "display", 0),
          knob(0.031, (cx + 0.158, f - 0.008, z + 0.108), 0.024, "alu"), knob(0.031, (cx - 0.158, f - 0.008, z + 0.108), 0.024, "alu"),
          box("flap", (cx - 0.20, cx + 0.20), (f - 0.0095, f), (z + 0.014, z + 0.058), "darkalu", 0.0015, 2),
          lathe("led", [(0.0022, 0), (0.002, 0.001), (0, 0.0012)], "ledamber", 12, "y-", (cx - 0.158, f - 0.009, z + 0.068))]
    for i in range(5):
        p.append(lathe("key", [(0.0045, 0), (0.0045, 0.002), (0.0038, 0.003), (0, 0.003)], "alu", 16, "y-", (cx - 0.06 + 0.03 * i, f - 0.0085, z + 0.072)))
    for dx in (-0.17, 0.17):
        p.append(lathe("foot", [(0.022, -0.013), (0.022, 0.002)], "blackmetal", 20, at=(cx + dx, f + 0.03, z - 0.002)))
    # Disc player on the receiver
    z += 0.178
    p += [box("disc", (cx - 0.215, cx + 0.215), (f + 0.01, f + 0.28), (z, z + 0.055), "darkalu", 0.004, 3),
          box("tray", (cx - 0.085, cx + 0.085), (f + 0.0085, f + 0.02), (z + 0.022, z + 0.036), "satinblack", 0.001, 1),
          lathe("led", [(0.0022, 0), (0.002, 0.001), (0, 0.0012)], "ledamber", 12, "y-", (cx + 0.17, f + 0.010, z + 0.028))]
    # Records or cases in the small bay
    x = -0.665
    for i in range(16):
        w = rng.uniform(0.010, 0.021)
        if x + w > -0.312:
            break
        h = rng.uniform(0.236, 0.262)
        p.append(box("case", (x, x + w - 0.001), (y0 + rng.uniform(0.05, 0.062), y0 + 0.30), (z0 + 0.09, z0 + 0.09 + h), f"case{i % 4}", 0.001, 1))
        x += w
    # Power amplifier with two meters, a slim streamer below
    cx, z = 0.985, z0 + 0.105
    p += [box("amp", (cx - 0.217, cx + 0.217), (f, f + 0.36), (z, z + 0.20), "satinblack", 0.005, 3),
          box("ampface", (cx - 0.217, cx + 0.217), (f - 0.012, f + 0.004), (z + 0.002, z + 0.198), "alu", 0.005, 3)]
    for dx in (-0.098, 0.098):
        p += [box("mframe", (cx + dx - 0.077, cx + dx + 0.077), (f - 0.0145, f), (z + 0.077, z + 0.170), "blackmetal", 0.003, 2),
              box("meter", (cx + dx - 0.070, cx + dx + 0.070), (f - 0.0149, f - 0.0140), (z + 0.084, z + 0.163), "meter", 0)]
        for k in range(11):  # scale and needle
            a = math.radians(-42 + 8.4 * k)
            p.append(box("tick", (-0.0006, 0.0006), (-0.0004, 0), (0.054, 0.0595 if k % 5 else 0.0625), "ink", 0))
            p[-1].data.transform(Matrix.Translation((cx + dx, f - 0.0150, z + 0.088)) @ Matrix.Rotation(a, 4, "Y"))
        p.append(box("needle", (-0.0006, 0.0006), (-0.0004, 0), (0.004, 0.058), "ink", 0))
        p[-1].data.transform(Matrix.Translation((cx + dx, f - 0.0153, z + 0.088)) @ Matrix.Rotation(math.radians(-38), 4, "Y"))
    p.append(knob(0.017, (cx, f - 0.012, z + 0.038), 0.018, "alu"))
    p += [box("vent", (cx - 0.21, cx + 0.21), (f + 0.02, f + 0.30), (z + 0.225, z + 0.262), "darkalu", 0.005, 3),
          lathe("led", [(0.0022, 0), (0.002, 0.001), (0, 0.0012)], "ledamber", 12, "y-", (cx - 0.18, f + 0.020, z + 0.243))]
    # small bay right: two storage boxes
    p.append(box("storage", (0.325, 0.655), (y0 + 0.03, y0 + 0.36), (z0 + 0.094, z0 + 0.30), "felt", 0.008, 3))
    p.append(box("pull", (0.455, 0.525), (y0 + 0.026, y0 + 0.032), (z0 + 0.225, z0 + 0.238), "leather", 0.002, 2))
    # Subwoofer
    p += [box("sub", (-0.215, 0.215), (y0 - 0.055, y0 + 0.36), (z0 + 0.025, z0 + 0.392), "satinblack", 0.022, 6)]
    drill(p[-1], [(0, z0 + 0.210, 0.149, 0.055)])
    p += driver(0.148, (0, y0 - 0.056, z0 + 0.210))
    for sx in (-0.17, 0.17):
        p.append(lathe("foot", [(0.02, 0), (0.024, 0.028)], "blackmetal", 20, at=(sx, y0, z0)))
    # Centre speaker on the console
    c = box("centre", (-0.31, 0.31), (y0 + 0.02, y0 + 0.27), (top + 0.012, top + 0.146), "matteblack", 0.010, 4)
    p.append(drill(c, [(-0.20, top + 0.079, 0.051, 0.022), (0.20, top + 0.079, 0.051, 0.022), (0, top + 0.079, 0.051, 0.016)]))
    for x in (-0.20, 0.20):
        p += driver(0.050, (x, y0 + 0.019, top + 0.079))
    p += tweeter((0, y0 + 0.019, top + 0.079))
    for x in (-0.22, 0.22):
        p.append(box("pad", (x - 0.03, x + 0.03), (y0 + 0.04, y0 + 0.24), (top, top + 0.012), "rubber", 0.002, 1))
    return p


def screen():
    hw, hh, z = SCREEN_W / 2, SCREEN_H / 2, SCREEN_Z
    p = [box("panel", (-hw - 0.003, hw + 0.003), (SCREEN_Y + 0.004, SCREEN_Y + 0.03), (z - hh - 0.003, z + hh + 0.003), "panel", 0)]
    b, f = 0.011, SCREEN_Y - 0.002
    for x in (-1, 1):
        a = sorted((x * (hw + 0.002), x * (hw + b)))
        p.append(box("bezel", a, (f, SCREEN_Y + 0.045), (z - hh - b, z + hh + b), "blackmetal", 0.002, 2))
    for s in (-1, 1):
        a = sorted((z + s * (hh + 0.002), z + s * (hh + b)))
        p.append(box("bezel", (-hw - b, hw + b), (f, SCREEN_Y + 0.045), a, "blackmetal", 0.002, 2))
    p.append(box("mount", (-0.9, 0.9), (SCREEN_Y + 0.045, WALL_Y), (z - 0.4, z + 0.4), "satinblack", 0))
    return p


# --- the room --------------------------------------------------------------------------------------------------------

def quad(name, corners, mat, tile=1.0, grain="x"):
    me = bpy.data.meshes.new(name)
    me.from_pydata([Vector(c) for c in corners], [], [(0, 1, 2, 3)])
    ob = link(me, name, mat)
    box_uv(ob, tile, grain, False)
    return ob


def pad(name, w, h, d, mat, n=9, bevel=0.03):
    """An upholstered wall panel looking towards +Z: slightly pillowed, with a soft rounded border."""
    r = bevel
    def cuts(s):
        inner = [-s / 2 + r + (s - 2 * r) * i / n for i in range(n + 1)]
        rim = [-s / 2 + r * (1 - math.cos(math.radians(a))) for a in (0, 22, 45, 68)]
        return rim + inner + [-x for x in rim[::-1]]
    xs, ys = cuts(w), cuts(h)
    def z(x, y):
        def edge(v, s):
            t = min(1.0, (s / 2 - abs(v)) / r)
            return math.sqrt(max(0.0, 1 - (1 - t) ** 2))
        puff = (1 - (2 * x / w) ** 4) * (1 - (2 * y / h) ** 4)
        return (d - r) + r * min(edge(x, w), edge(y, h)) + 0.010 * puff
    verts = [(x, y, z(x, y)) for y in ys for x in xs]
    nx = len(xs)
    faces = [(j * nx + i, j * nx + i + 1, (j + 1) * nx + i + 1, (j + 1) * nx + i) for j in range(len(ys) - 1) for i in range(nx - 1)]
    ring = [i for i in range(nx)] + [j * nx + nx - 1 for j in range(1, len(ys))] + [(len(ys) - 1) * nx + i for i in range(nx - 2, -1, -1)] + [j * nx for j in range(len(ys) - 2, 0, -1)]
    base = len(verts)
    verts += [(verts[i][0], verts[i][1], 0) for i in ring]
    for k in range(len(ring)):
        m = (k + 1) % len(ring)
        faces.append((base + k, base + m, ring[m], ring[k]))
    me = bpy.data.meshes.new(name)
    me.from_pydata(verts, [], faces)
    ob = link(me, name, mat)
    smooth(ob)
    box_uv(ob, 0.54, "x")
    return ob


def on_side(ob, s, y, z):
    """Puts a panel that looks towards +Z onto a side wall; s = -1 left, 1 right."""
    m = Matrix(((0, 0, -s, s * SIDE_X), (-s * -1, 0, 0, y), (0, 1, 0, z), (0, 0, 0, 1)))
    if s > 0:
        m = Matrix(((0, 0, -1, SIDE_X), (-1, 0, 0, y), (0, 1, 0, z), (0, 0, 0, 1)))
    else:
        m = Matrix(((0, 0, 1, -SIDE_X), (1, 0, 0, y), (0, 1, 0, z), (0, 0, 0, 1)))
    ob.data.transform(m)
    return ob


def side_wall(s):
    p = []
    x = s * SIDE_X
    p.append(quad("wall", [(x, BACK_Y, FLOOR_Z), (x, WALL_Y, FLOOR_Z), (x, WALL_Y, TRAY_Z), (x, BACK_Y, TRAY_Z)][::-s], "felt"))
    rail, wain = -0.46, FLOOR_Z + 0.10
    edges = [WALL_Y] + [e for c in COLUMNS for e in (c + COLUMN_W / 2, c - COLUMN_W / 2)] + [BACK_Y]
    for b, a in zip(edges[0::2], edges[1::2]):  # the bays between columns, front to back
        low = lambda y: RISER_Z if y < RISER_Y else FLOOR_Z
        xs = sorted((x, x - s * 0.035))
        xr = sorted((x, x - s * 0.050))
        p.append(box("rail", xr, (a, b), (rail, rail + 0.045), "walnut", 0.006, 3, "y"))
        p.append(box("skirt", xs, (a, b), (FLOOR_Z, FLOOR_Z + 0.10 if a > RISER_Y - 0.1 else RISER_Z + 0.10), "walnut", 0.004, 2, "y"))
        n = max(1, round((b - a) / 0.046))
        pitch = (b - a) / n
        for i in range(n):
            y = a + (i + 0.5) * pitch
            p.append(box("slat", sorted((x, x - s * 0.026)), (y - 0.0145, y + 0.0145), ((FLOOR_Z if a > RISER_Y - 0.1 else RISER_Z) + 0.10, rail), "walnut", 0.002, 1, "z"))
        cols = max(1, round((b - a) / 0.56))
        rows, z0, z1 = 3, rail + 0.045, SOFFIT_Z - 0.03
        pw, ph = (b - a) / cols, (z1 - z0) / rows
        for i in range(cols):
            for j in range(rows):
                deep = 0.045 + (0.035 if (i + j) % 2 else 0)
                pan = pad("pad", pw - 0.008, ph - 0.008, deep, "fabricA" if (i + j) % 2 else "fabricB", 6)
                p.append(on_side(pan, s, a + (i + 0.5) * pw, z0 + (j + 0.5) * ph))
    for c in COLUMNS:
        lo = RISER_Z if c < RISER_Y - 0.2 else FLOOR_Z
        p.append(box("column", sorted((x, x - s * COLUMN_D)), (c - COLUMN_W / 2, c + COLUMN_W / 2), (lo, SOFFIT_Z), "walnut", 0.006, 3, "z"))
        p.append(box("colbase", sorted((x, x - s * (COLUMN_D + 0.012))), (c - COLUMN_W / 2 - 0.012, c + COLUMN_W / 2 + 0.012), (lo, lo + 0.13), "walnut", 0.006, 3, "y"))
        # Lamp: a bronze cylinder that shines up and down along the column
        cx = x - s * (COLUMN_D + 0.075)
        p.append(lathe("lamp", [(0.040, -0.122), (0.0425, -0.128), (0.046, -0.128), (0.047, -0.125), (0.047, 0.125), (0.046, 0.128), (0.0425, 0.128), (0.040, 0.122)],
                       "bronze", 40, at=(cx, c, SCONCE_Z)))
        p.append(lathe("bulb", [(0, -0.112), (0.041, -0.112)], "bulb", 24, at=(cx, c, SCONCE_Z)))
        p.append(lathe("bulb", [(0.041, 0.112), (0, 0.112)], "bulb", 24, at=(cx, c, SCONCE_Z)))
        p.append(box("arm", sorted((x - s * COLUMN_D, cx + s * 0.03)), (c - 0.012, c + 0.012), (SCONCE_Z - 0.012, SCONCE_Z + 0.012), "bronze", 0.003, 2))
        p.append(box("rose", sorted((x - s * COLUMN_D, x - s * (COLUMN_D + 0.012))), (c - 0.035, c + 0.035), (SCONCE_Z - 0.08, SCONCE_Z + 0.08), "bronze", 0.004, 3))
    return p


def front_wall():
    p = [quad("frontwall", [(-SIDE_X, WALL_Y, FLOOR_Z), (SIDE_X, WALL_Y, FLOOR_Z), (SIDE_X, WALL_Y, TRAY_Z), (-SIDE_X, WALL_Y, TRAY_Z)], "felt")]
    cols, rows, z0, z1 = 5, 3, FLOOR_Z + 0.10, SOFFIT_Z - 0.03
    w, h = 2 * SIDE_X / cols, (z1 - z0) / rows
    for i in range(cols):
        for j in range(rows):
            ob = pad("frontpad", w - 0.008, h - 0.008, 0.03, "fabricF", 4, 0.02)
            ob.data.transform(Matrix(((1, 0, 0, -SIDE_X + (i + 0.5) * w), (0, 0, -1, WALL_Y), (0, 1, 0, z0 + (j + 0.5) * h), (0, 0, 0, 1))))
            p.append(ob)
    p.append(box("skirt", (-SIDE_X, SIDE_X), (WALL_Y - 0.03, WALL_Y), (FLOOR_Z, FLOOR_Z + 0.10), "walnut", 0.004, 2, "x"))
    return p


def back_wall():
    p = [quad("backwall", [(SIDE_X, BACK_Y, FLOOR_Z), (-SIDE_X, BACK_Y, FLOOR_Z), (-SIDE_X, BACK_Y, TRAY_Z), (SIDE_X, BACK_Y, TRAY_Z)], "felt")]
    # Wood diffuser: blocks of different depth, between two fabric panels and a door
    size, nx, nz, z0 = 0.12, 18, 15, -0.55
    depth = [0.02, 0.045, 0.07, 0.10, 0.13]
    last = None
    for i in range(nx):
        for j in range(nz):
            d = depth[(i * i + 2 * j * j + 3 * i * j) % 5]
            cx, z = -nx * size / 2 + i * size - 0.35, z0 + j * size
            p.append(box("block", (cx + 0.002, cx + size - 0.002), (BACK_Y, BACK_Y + d), (z + 0.002, z + size - 0.002), "walnut", 0.002, 1, "xz"[(i + j) % 2]))
    p.append(box("plinthback", (-SIDE_X, 1.55), (BACK_Y, BACK_Y + 0.05), (RISER_Z, z0 - 0.02), "walnut", 0.004, 2, "x"))
    for x0, x1 in ((-2.72, -1.47), (0.77, 1.55)):
        ob = pad("backpad", x1 - x0 - 0.01, 1.98, 0.06, "fabricA", 6)
        ob.data.transform(Matrix(((-1, 0, 0, (x0 + x1) / 2), (0, 0, 1, BACK_Y), (0, 1, 0, 0.465), (0, 0, 0, 1))))
        p.append(ob)
    p.append(box("door", (1.70, 2.56), (BACK_Y, BACK_Y + 0.03), (RISER_Z + 0.01, 1.0), "walnut", 0.003, 2, "z"))
    for a in ((1.62, 1.695), (2.565, 2.64)):
        p.append(box("frame", a, (BACK_Y, BACK_Y + 0.05), (RISER_Z, 1.08), "satinblack", 0.004, 2))
    p.append(box("frame", (1.62, 2.64), (BACK_Y, BACK_Y + 0.05), (1.005, 1.08), "satinblack", 0.004, 2))
    p.append(lathe("handle", [(0, 0), (0.011, 0.001), (0.011, 0.119), (0, 0.12)], "bronze", 16, "x", (1.76, BACK_Y + 0.08, -0.10)))
    p.append(lathe("handle", [(0.026, 0), (0.026, 0.006), (0.010, 0.010), (0.010, 0.05)][::-1], "bronze", 20, at=(0, 0, 0)))
    p[-1].data.transform(Matrix.Translation((1.77, BACK_Y + 0.03, -0.10)) @ Matrix.Rotation(math.radians(-90), 4, "X"))
    return p


def floors_and_ceiling():
    p = []
    def field(name, x0, x1, y0, y1, z, mat, up, nx, ny):
        for i in range(nx):
            for j in range(ny):
                a, b = x0 + (x1 - x0) * i / nx, x0 + (x1 - x0) * (i + 1) / nx
                c, d = y0 + (y1 - y0) * j / ny, y0 + (y1 - y0) * (j + 1) / ny
                q = [(a, c, z), (b, c, z), (b, d, z), (a, d, z)]
                p.append(quad(name, q if up else q[::-1], mat, 1.0))
    field("floor", -SIDE_X, SIDE_X, RISER_Y - 0.05, WALL_Y, FLOOR_Z, "carpet", True, 1, 1)
    field("riser", -SIDE_X, SIDE_X, BACK_Y, RISER_Y - 0.03, RISER_Z, "carpet", True, 1, 1)
    p.append(box("nosing", (-SIDE_X, SIDE_X), (RISER_Y - 0.075, RISER_Y), (RISER_Z - 0.038, RISER_Z + 0.004), "walnut", 0.010, 4, "x"))
    p.append(quad("riserface", [(-SIDE_X, RISER_Y - 0.045, FLOOR_Z), (SIDE_X, RISER_Y - 0.045, FLOOR_Z), (SIDE_X, RISER_Y - 0.045, RISER_Z - 0.02), (-SIDE_X, RISER_Y - 0.045, RISER_Z - 0.02)][::-1], "carpet"))
    x0, x1, y0, y1 = TRAY
    for a in ((-SIDE_X, x0, BACK_Y, WALL_Y), (x1, SIDE_X, BACK_Y, WALL_Y), (x0, x1, BACK_Y, y0), (x0, x1, y1, WALL_Y)):
        field("soffit", *a, SOFFIT_Z, "ceiling", False, 1, 1)
    e = 0.12  # the rim reaches this far below the tray: behind it lies the light strip
    p.append(quad("tray", [(x0 - e, y0 - e, TRAY_Z), (x1 + e, y0 - e, TRAY_Z), (x1 + e, y1 + e, TRAY_Z), (x0 - e, y1 + e, TRAY_Z)][::-1], "night"))
    for q in ([(x0 - e, y1 + e), (x1 + e, y1 + e)], [(x1 + e, y1 + e), (x1 + e, y0 - e)], [(x1 + e, y0 - e), (x0 - e, y0 - e)], [(x0 - e, y0 - e), (x0 - e, y1 + e)]):
        (ax, ay), (bx, by) = q
        p.append(quad("trayside", [(ax, ay, SOFFIT_Z), (bx, by, SOFFIT_Z), (bx, by, TRAY_Z), (ax, ay, TRAY_Z)], "ceiling"))
    t = 0.035  # lip
    for b in (((x0 - t, x1 + t), (y1, y1 + t)), ((x0 - t, x1 + t), (y0 - t, y0)), ((x0 - t, x0), (y0, y1)), ((x1, x1 + t), (y0, y1))):
        p.append(box("lip", *b, (SOFFIT_Z - 0.012, SOFFIT_Z + 0.045), "walnut", 0.004, 3, "x" if b[0][1] - b[0][0] > 1 else "y"))
    ledge = SOFFIT_Z + 0.002
    for b in ((x0 - e, x1 + e, y1, y1 + e), (x0 - e, x1 + e, y0 - e, y0), (x0 - e, x0, y0, y1), (x1, x1 + e, y0, y1)):
        field("ledge", *b, ledge, "ceiling", True, 1, 1)
    # Stars: small soft discs a little below the field
    for i in range(230):
        x, y = rng.uniform(x0 + 0.05, x1 - 0.05), rng.uniform(y0 + 0.05, y1 - 0.05)
        size = rng.choice((0.0022, 0.0022, 0.0028, 0.0036))
        p.append(lathe("star", [(0, 0), (size, 0)], f"star{rng.choice((0, 0, 1, 1, 2))}", 6, at=(x, y, TRAY_Z - 0.004)))
    for x, y in DOWNLIGHTS:
        p.append(lathe("spot", [(0.030, 0.0005), (0.033, -0.004), (0.043, -0.004), (0.046, 0.0)], "bronze", 32, at=(x, y, SOFFIT_Z)))
        p.append(lathe("spotlens", [(0, 0), (0.031, 0)], "spotlight", 24, at=(x, y, SOFFIT_Z - 0.0006)))
    return p


DOWNLIGHTS = [(-2.42, 1.75), (2.42, 1.75), (-2.46, 2.70), (2.46, 2.70), (-2.42, -0.35), (2.42, -0.35), (-0.75, -1.50), (0.75, -1.50), (-0.95, 2.92), (0.95, 2.92)]


def side_table():
    """Round walnut table right of the viewer's armchair with a mug and a remote control."""
    x, y, z = 0.80, 0.16, -0.56
    p = [lathe("tabletop", [(0, -0.026), (0.196, -0.026), (0.203, -0.022), (0.206, -0.013), (0.203, -0.004), (0.197, 0), (0, 0)], "walnut", 72, at=(x, y, z)),
         lathe("stem", [(0.150, 0), (0.150, 0.006), (0.140, 0.010), (0.020, 0.016), (0.014, 0.024), (0.014, z - RISER_Z - 0.026)], "blackmetal", 32, at=(x, y, RISER_Z))]
    mx, my = x + 0.065, y + 0.075
    p.append(lathe("mug", [(0, 0.004), (0.026, 0), (0.034, 0.004), (0.040, 0.018), (0.0415, 0.045), (0.0405, 0.082), (0.0395, 0.0835), (0.038, 0.082), (0.0385, 0.062)], "ceramic", 48, at=(mx, my, z)))
    p.append(lathe("tea", [(0.0386, 0.063), (0, 0.063)][::1], "tea", 32, at=(mx, my, z)))
    p.append(tube("ear", [(mx + 0.040 + 0.022 * math.sin(a), my + 0.0, z + 0.044 + 0.021 * math.cos(a)) for a in (math.pi * i / 12 for i in range(13))], 0.0045, "ceramic", 8, False))
    r = box("remote", (-0.022, 0.022), (-0.085, 0.085), (0, 0.015), "satinblack", 0.006, 4)
    keys = [r]
    for j in range(6):
        for i in range(3):
            if j != 3:
                keys.append(lathe("rkey", [(0.0042, 0), (0.0042, 0.0012), (0.0034, 0.0018), (0, 0.0018)], "rubberkey", 12, at=(-0.012 + 0.012 * i, -0.058 + 0.017 * j - (0.004 if j < 3 else -0.012), 0.015)))
    keys.append(lathe("ringkey", [(0.0145, 0), (0.0145, 0.0014), (0.0135, 0.002), (0.0085, 0.002), (0.0078, 0)], "alu", 32, at=(0, -0.003, 0.015)))
    r = join("remote", keys)
    p.append(place(r, (x - 0.075, y - 0.035, z), 24))
    return p


def throw(sofa):
    """A woven blanket laid over the left arm of a sofa (its own axes), down the outside and onto the seat."""
    from mathutils.bvhtree import BVHTree
    tree = BVHTree.FromPolygons([v.co for v in sofa.data.vertices], [tuple(p.vertices) for p in sofa.data.polygons])
    path = [Vector(c) for c in ((-0.785, 0.27), (-0.785, 0.42), (-0.785, 0.55), (-0.765, 0.615), (-0.70, 0.640), (-0.62, 0.640), (-0.555, 0.615),
                                (-0.532, 0.545), (-0.515, 0.475), (-0.45, 0.450), (-0.36, 0.450), (-0.24, 0.450))]
    points = []
    for a, b in zip(path, path[1:]):
        n = max(1, round((b - a).length / 0.017))
        points += [a.lerp(b, k / n) for k in range(n)]
    points.append(path[-1])
    for _ in range(4):
        points = [points[0]] + [(a + 2 * b + c) / 4 for a, b, c in zip(points, points[1:], points[2:])] + [points[-1]]
    width, rows, n = 0.46, 30, len(points)
    verts = []
    for j in range(rows + 1):
        v = j / rows
        for i, p in enumerate(points):
            u = i / (n - 1)
            t = (points[min(n - 1, i + 1)] - points[max(0, i - 1)]).normalized()
            out = Vector((-t.y, t.x))
            hang = max(0.0, 1 - u / 0.42) + 0.55 * max(0.0, (u - 0.62) / 0.38)  # folds open towards both ends
            fold = 0.5 + 0.5 * math.sin(2 * math.pi * (3.1 * v + 0.35 * math.sin(3 * u) + 0.12)) * (0.75 + 0.25 * math.sin(9 * v + 2))
            y = -0.27 + (v - 0.5) * width * (1 - 0.13 * hang) + 0.025 * math.sin(4 * u) - 0.05 * (u - 0.4)
            q = p + out * (0.004 + 0.022 * hang * fold)
            co = Vector((q.x, y, q.y))
            normal = Vector((out.x, 0, out.y))
            hit = tree.ray_cast(co + normal * 0.12, -normal, 0.20)  # stay outside the leather, close to it
            if hit[0] is not None:
                lift = (hit[0] - co).dot(normal) + 0.004 + 0.018 * hang * fold
                co += normal * (lift if lift > 0 else 0.65 * lift)
            verts.append(co)
    me = bpy.data.meshes.new("throw")
    me.from_pydata(verts, [], [(j * n + i, j * n + i + 1, (j + 1) * n + i + 1, (j + 1) * n + i) for j in range(rows) for i in range(n - 1)])
    ob = link(me, "throw", "oat")
    m = ob.modifiers.new("s", "SMOOTH")
    m.iterations, m.factor = 3, 0.4
    m = ob.modifiers.new("t", "SOLIDIFY")
    m.thickness, m.offset = 0.006, 0
    bake_modifiers(ob)
    bm = bmesh.new()
    bm.from_mesh(ob.data)
    bmesh.ops.recalc_face_normals(bm, faces=bm.faces)
    bm.to_mesh(ob.data)
    bm.free()
    smooth(ob)
    uv = ob.data.uv_layers.new(name="UVMap")
    for p in ob.data.polygons:
        for li in p.loop_indices:
            k = ob.data.loops[li].vertex_index % len(verts)
            uv.data[li].uv = (k % n * 0.017 / 0.27, k // n * width / rows / 0.27)
    return ob


def rug():
    """Low pile, not quite square to the room; its quiet drawing is in the texture T_rug (home_bake.py)."""
    w, l = 2.5, 1.55
    ob = box("rug", (-w / 2, w / 2), (-l / 2, l / 2), (0, 0.014), "rug", 0.006, 3)
    for p in ob.data.polygons:
        for li in p.loop_indices:
            co = ob.data.vertices[ob.data.loops[li].vertex_index].co
            ob.data.uv_layers["UVMap"].data[li].uv = (co.x / w + 0.5, co.y / l + 0.5)
    return place(ob, (-0.06, 2.14, FLOOR_Z), 3)


def build():
    parts = []
    parts += floors_and_ceiling() + front_wall() + side_wall(-1) + side_wall(1) + back_wall() + screen() + console() + side_table()
    for s in (-1, 1):
        parts.append(place(tower(f"tower{s}"), (s * 2.52, 3.16, FLOOR_Z), -s * 14))
    left = seat("sofa", 2, 0.56)
    right = left.copy()
    right.data = left.data.copy()
    bpy.context.scene.collection.objects.link(right)
    pillow = place(cushion("pillow", 0.44, 0.44, 0.13, "petrol", radius=0.05, crown=0.55, slack=0.05, grid=0.02, keep=0.5, piping=0.004, seam=0), (0, 0, 0), 9)
    pillow.data.transform(Matrix.Translation((-0.30, -0.465, 0.645)) @ Matrix.Rotation(math.radians(-24), 4, "Z") @ Matrix.Rotation(math.radians(66), 4, "X"))
    blanket = throw(right)
    parts += [place(o, (-1.56, 1.98, FLOOR_Z), -46) for o in (left, pillow)] + [place(o, (1.66, 1.98, FLOOR_Z), 60) for o in (right, blanket)]
    parts.append(rug())
    own = seat("chair", 1, 0.58, 0.19, near=True, depth=0.70)
    # double stitching beside the seams of the arm tops, where the eye is close: laid onto the finished leather
    from mathutils.bvhtree import BVHTree
    tree = BVHTree.FromPolygons([v.co for v in own.data.vertices], [tuple(q.vertices) for q in own.data.polygons])
    for s in (-1, 1):
        for off in (-0.079, -0.073, 0.056, 0.062):
            line = []
            for i in range(80):
                hit = tree.ray_cast(Vector((s * (0.385 + off), -0.80 + 0.0098 * i, 1.0)), Vector((0, 0, -1)))
                if hit[0] is not None:
                    line.append(hit[0] + Vector((0, 0, 0.0004)))
            parts.append(place(stitches("stitch", line), (0, 0.50, RISER_Z)))
    parts.append(place(own, (0, 0.50, RISER_Z)))
    return parts
