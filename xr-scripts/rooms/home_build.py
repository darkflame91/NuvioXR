"""Home theater: builds the room in Blender, renders it, bakes its light. Blender 5.3, headless:

    B="/Applications/Blender.app/Contents/MacOS/Blender -b --factory-startup --disable-autoexec --python-exit-code 1"
    $B --python xr-scripts/rooms/home_build.py -- build            # work/home.blend, 1-2 min
    $B --python xr-scripts/rooms/home_build.py -- render [house|film|screen] [yaw,pitch,fov ...]   # Cycles, to judge
    $B --python xr-scripts/rooms/home_build.py -- bake [samples] [size]     # work/bake_<light>.exr + work/home.glb
    uv run xr-scripts/rooms/home_pack.py                           # mixes the lights, packs the scene

Needs the CC0 textures listed in xr-licenses/NOTICE-NUVIOXR.md, in the folder ASSETS below. How the light gets into the
scene: every light group is baked alone, seen from the viewer's eye (bake.view_from = camera), so soft reflections in
leather and wood are part of the light maps. All bake materials have one plain colour; the grain comes at run time from
textures whose mean is TEXTURE_MEAN.
"""
import math
import sys
import time
from pathlib import Path

import bpy
import numpy as np
from mathutils import Vector
from mathutils.bvhtree import BVHTree

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import home_model as M  # noqa: E402

ASSETS = HERE.parents[1] / "xr-local/assets/home"
WORK = ASSETS / "work"
PH, ACG = ASSETS / "polyhaven", ASSETS / "ambientcg"
TEXTURE_MEAN = 0.45

# name: colour (linear), roughness, specular level, metallic, texture used at run time, normal map for the bake
WOOD = ((0.150, 0.074, 0.037), 0.42, 0.35, 0, "walnut", None)
MATERIALS = {
    "walnut": WOOD,
    "leather": ((0.125, 0.052, 0.025), 0.40, 0.45, 0, "leather", "leather"),
    "fabricA": ((0.130, 0.122, 0.118), 0.95, 0.1, 0, "wool", None),
    "fabricB": ((0.205, 0.185, 0.168), 0.95, 0.1, 0, "wool", None),
    "fabricF": ((0.090, 0.084, 0.082), 0.95, 0.1, 0, "wool", None),
    "felt": ((0.018, 0.018, 0.019), 1.0, 0.0, 0, None, None),
    "carpet": ((0.095, 0.082, 0.074), 1.0, 0.0, 0, "carpet", None),
    "ceiling": ((0.240, 0.220, 0.200), 0.95, 0.1, 0, None, None),
    "night": ((0.030, 0.033, 0.046), 0.9, 0.1, 0, None, None),
    "petrol": ((0.022, 0.062, 0.072), 0.95, 0.1, 0, "wool", None),
    "oat": ((0.230, 0.180, 0.130), 0.95, 0.1, 0, "wool", None),
    "rug": ((0.165, 0.132, 0.106), 1.0, 0.0, 0, "rug", None),
    "satinblack": ((0.012, 0.012, 0.013), 0.38, 0.5, 0, None, None),
    "matteblack": ((0.014, 0.014, 0.015), 0.85, 0.15, 0, None, None),
    "blackmetal": ((0.020, 0.020, 0.022), 0.35, 0.6, 0, None, None),
    "darkalu": ((0.045, 0.045, 0.048), 0.42, 0.5, 0.6, None, None),
    "alu": ((0.42, 0.41, 0.40), 0.32, 0.5, 1, None, None),
    "bronze": ((0.40, 0.25, 0.12), 0.30, 0.5, 1, None, None),
    "rubber": ((0.012, 0.012, 0.012), 0.55, 0.4, 0, None, None),
    "rubberkey": ((0.05, 0.05, 0.053), 0.6, 0.4, 0, None, None),
    "cone": ((0.030, 0.030, 0.032), 0.45, 0.5, 0, None, None),
    "glass": ((0.006, 0.006, 0.007), 0.12, 0.5, 0, None, None),
    "panel": ((0.004, 0.004, 0.004), 0.5, 0.2, 0, None, None),
    "ceramic": ((0.30, 0.27, 0.23), 0.25, 0.5, 0, None, None),
    "tea": ((0.03, 0.010, 0.003), 0.05, 0.5, 0, None, None),
    "ink": ((0.01, 0.01, 0.01), 0.8, 0.1, 0, None, None),
    "case0": ((0.030, 0.045, 0.070), 0.45, 0.4, 0, None, None),
    "case1": ((0.080, 0.022, 0.018), 0.45, 0.4, 0, None, None),
    "case2": ((0.110, 0.100, 0.085), 0.45, 0.4, 0, None, None),
    "case3": ((0.025, 0.027, 0.026), 0.45, 0.4, 0, None, None),
}
# Shine by themselves; not lit. (paused, playing); home_pack.py reads them from the glTF's extras through this table.
EMISSIVE = {
    "bulb": ((1.0, 0.70, 0.40), (0.030, 0.017, 0.008)),
    "spotlight": ((1.0, 0.70, 0.40), (0.0, 0.0, 0.0)),
    "star0": ((0.10, 0.11, 0.14), (0.010, 0.011, 0.014)),
    "star1": ((0.22, 0.23, 0.27), (0.020, 0.021, 0.025)),
    "star2": ((0.42, 0.42, 0.45), (0.034, 0.034, 0.038)),
    "display": ((0.10, 0.26, 0.34), (0.0015, 0.0035, 0.0045)),
    "ledamber": ((0.55, 0.20, 0.03), (0.012, 0.004, 0.0005)),
    "meter": ((0.46, 0.30, 0.13), (0.0020, 0.0013, 0.0006)),
}
# Light map texels per degree, relative; the eye sits still, so density follows the distance.
DETAIL = {"carpet": 0.36, "rug": 0.45, "thread": 0.4, "ceiling": 0.4, "night": 0.3, "felt": 0.3, "fabricA": 0.7, "fabricB": 0.7, "fabricF": 0.45, "panel": 0.1,
          "walnut": 0.85, "leather": 1.0}


def image(path, data=False):
    im = bpy.data.images.load(str(path), check_existing=True)
    if data:
        im.colorspace_settings.name = "Non-Color"
    return im


def make_materials():
    for name, (color, rough, spec, metal, _, normal) in MATERIALS.items():
        m = bpy.data.materials.new(name)
        nodes, links = m.node_tree.nodes, m.node_tree.links
        p = next(n for n in nodes if n.type == "BSDF_PRINCIPLED")
        p.inputs["Base Color"].default_value = (*color, 1)
        p.inputs["Roughness"].default_value = rough
        p.inputs["Specular IOR Level"].default_value = spec
        p.inputs["Metallic"].default_value = metal
        if name.startswith("fabric") or name in ("carpet", "rug", "petrol", "oat"):
            p.inputs["Sheen Weight"].default_value = 0.15
            p.inputs["Sheen Roughness"].default_value = 0.6
        if normal:
            t = nodes.new("ShaderNodeTexImage")
            t.image = image(PH / "brown_leather/brown_leather_nor_gl_2k.jpg", True)
            uv = nodes.new("ShaderNodeUVMap")
            uv.uv_map = "UVMap"
            links.new(uv.outputs[0], t.inputs[0])
            n = nodes.new("ShaderNodeNormalMap")
            n.uv_map, n.inputs[0].default_value = "UVMap", 0.8
            links.new(t.outputs[0], n.inputs[1])
            # broad soft creases, too large for the scan
            noise = nodes.new("ShaderNodeTexNoise")
            noise.inputs["Scale"].default_value, noise.inputs["Detail"].default_value = 9, 5
            noise.inputs["Distortion"].default_value = 1.2
            co = nodes.new("ShaderNodeTexCoord")
            links.new(co.outputs["Object"], noise.inputs["Vector"])
            b = nodes.new("ShaderNodeBump")
            b.inputs["Strength"].default_value, b.inputs["Distance"].default_value = 0.35, 0.012
            links.new(noise.outputs[0], b.inputs["Height"])
            links.new(n.outputs[0], b.inputs["Normal"])
            links.new(b.outputs[0], p.inputs["Normal"])
    for name, (house, _) in EMISSIVE.items():
        m = bpy.data.materials.new(name)
        p = next(n for n in m.node_tree.nodes if n.type == "BSDF_PRINCIPLED")
        p.inputs["Base Color"].default_value = (0, 0, 0, 1)
        p.inputs["Specular IOR Level"].default_value = 0
        p.inputs["Emission Color"].default_value = (*house, 1)
        p.inputs["Emission Strength"].default_value = 1
    t = bpy.data.materials.new("thread")
    next(n for n in t.node_tree.nodes if n.type == "BSDF_PRINCIPLED").inputs["Base Color"].default_value = (0.26, 0.16, 0.09, 1)


# --- lights, in groups that are baked one by one ---------------------------------------------------------------------
WARM = (1.0, 0.72, 0.45)


def lamp(kind, group, at, aim, power, color=WARM, **settings):
    d = bpy.data.lights.new(group, kind)
    d.energy, d.color = power, color
    for k, v in settings.items():
        setattr(d, k, v)
    ob = bpy.data.objects.new(f"L_{group}", d)
    ob.location = at
    ob.rotation_euler = Vector(aim).to_track_quat("-Z", "Y").to_euler()
    bpy.context.scene.collection.objects.link(ob)
    ob["group"] = group
    return ob


def make_lights():
    x0, x1, y0, y1 = M.TRAY
    z = M.SOFFIT_Z + 0.03
    cx, cy, e = (x0 + x1) / 2, (y0 + y1) / 2, 0.075
    for at, aim, length, turn in (((cx, y1 + e, z), (0, -0.55, 1), x1 - x0, 0), ((cx, y0 - e, z), (0, 0.55, 1), x1 - x0, 0),
                                  ((x0 - e, cy, z), (0.55, 0, 1), y1 - y0, 90), ((x1 + e, cy, z), (-0.55, 0, 1), y1 - y0, 90)):
        ob = lamp("AREA", "cove", at, aim, 9.0 * length, (1.0, 0.68, 0.40), shape="RECTANGLE", size=length, size_y=0.02)
        f = Vector(aim).normalized()
        along = Vector((1, 0, 0)) if turn == 0 else Vector((0, 1, 0))
        side = (-f).cross(along).normalized()
        from mathutils import Matrix
        ob.matrix_world = Matrix.Translation(at) @ Matrix((along, side, -f)).transposed().to_4x4()
    for s in (-1, 1):
        for c in M.COLUMNS:
            at = s * (M.SIDE_X - M.COLUMN_D - 0.075)
            group = "sconce_front" if c > 2 else "sconce"
            for d in (1, -1):
                lamp("SPOT", group, (at, c, M.SCONCE_Z + d * 0.118), (s * 0.06, 0, d), 5, spot_size=math.radians(105), spot_blend=0.7, shadow_soft_size=0.03)
    for x, y in M.DOWNLIGHTS:
        aim = (0, 0.16, -1) if y > 2.8 else (0, 0.20, -1) if y > 2.5 else (-0.1 * x, 0.30, -1) if y < -1 else (-0.22 if x > 0 else 0.22, 0, -1)
        lamp("SPOT", "down_back" if y < -1 else "down_front" if y > 2.5 else "down", (x, y, M.SOFFIT_Z - 0.015), aim, 14 if y > 2.8 else 30 if y > 2.5 else 16 if y < -1 else 26, (1.0, 0.76, 0.50), spot_size=math.radians(50 if y > 2.8 else 74), spot_blend=1.0, shadow_soft_size=0.09)
    lamp("AREA", "step", (0, M.RISER_Y - 0.03, M.RISER_Z - 0.043), (0, 0.25, -1), 5.0, (1.0, 0.62, 0.32), shape="RECTANGLE", size=2 * M.SIDE_X - 0.1, size_y=0.01)
    lamp("AREA", "rack", (0, M.SCREEN_Y + 0.025, -0.755), (0, -0.35, -1), 1.6, (1.0, 0.66, 0.38), shape="RECTANGLE", size=2.5, size_y=0.02)
    area = M.SCREEN_W * M.SCREEN_H
    lamp("AREA", "screen", (0, M.SCREEN_Y - 0.004, M.SCREEN_Z), (0, -1, 0), math.pi * area, (1, 1, 1), shape="RECTANGLE", size=M.SCREEN_W, size_y=M.SCREEN_H)


GROUPS = ["cove", "sconce_front", "sconce", "down", "down_front", "down_back", "step", "rack", "screen"]
MIX = {  # how the groups make the pictures; home_pack.py has the last word for the scene
    "house": {"cove": 0.7, "sconce_front": 2.5, "sconce": 3.0, "down": 6.5, "down_front": 8.0, "down_back": 9.0, "step": 1.5, "rack": 2.0},
    "film": {"cove": 0.03, "sconce": 0.07, "step": 0.30},
    "screen": {"screen": 1.5},
}


def use_lights(weights):
    for ob in bpy.data.objects:
        if ob.type == "LIGHT":
            w = weights.get(ob["group"], 0)
            ob.hide_render = w == 0
            if "power" not in ob:
                ob["power"] = ob.data.energy
            ob.data.energy = ob["power"] * w


# --- stages ----------------------------------------------------------------------------------------------------------

def setup():
    s = bpy.context.scene
    s.render.engine = "CYCLES"
    prefs = bpy.context.preferences.addons["cycles"].preferences
    prefs.compute_device_type = "METAL"
    prefs.get_devices()
    for d in prefs.devices:
        d.use = d.type == "METAL"
    s.cycles.device = "GPU"
    s.cycles.max_bounces, s.cycles.diffuse_bounces, s.cycles.glossy_bounces = 8, 6, 3
    s.cycles.caustics_reflective = s.cycles.caustics_refractive = False
    s.cycles.sample_clamp_indirect = 4
    s.cycles.blur_glossy = 0.5
    s.world = bpy.data.worlds.new("w")
    s.world.node_tree.nodes["Background"].inputs[0].default_value = (0, 0, 0, 1)
    s.view_settings.view_transform = "Standard"
    cam = bpy.data.objects.new("eye", bpy.data.cameras.new("eye"))
    s.collection.objects.link(cam)
    cam.data.clip_start = 0.02
    cam.rotation_euler = (math.radians(90), 0, 0)
    s.camera = cam


def aim_camera(yaw, pitch, fov):
    cam = bpy.context.scene.camera
    cam.rotation_euler = (math.radians(90 + pitch), 0, math.radians(-yaw))
    cam.data.angle = math.radians(fov)


def build():
    bpy.ops.wm.read_factory_settings(use_empty=True)
    setup()
    make_materials()
    t = time.time()
    parts = M.build()
    print(f"model: {len(parts)} parts, {time.time() - t:.0f} s")
    make_lights()
    bpy.ops.object.select_all(action="DESELECT")
    totals = {}
    for p in parts:
        key = p.name.split(".")[0]
        totals[key] = totals.get(key, 0) + sum(len(f.vertices) - 2 for f in p.data.polygons)
    print({k: v for k, v in sorted(totals.items(), key=lambda kv: -kv[1])[:20]}, sum(totals.values()))
    WORK.mkdir(parents=True, exist_ok=True)
    bpy.ops.wm.save_as_mainfile(filepath=str(WORK / "home.blend"))


def render(mix, shots, samples=160, size=900):
    s = bpy.context.scene
    use_lights(MIX[mix])
    s.cycles.samples, s.cycles.use_denoising = samples, True
    s.cycles.denoiser = "OPENIMAGEDENOISE"
    s.render.resolution_x = s.render.resolution_y = size
    s.render.image_settings.file_format = "PNG"
    for yaw, pitch, fov in shots:
        aim_camera(yaw, pitch, fov)
        s.render.filepath = str(WORK / f"r_{mix}_{yaw:g}_{pitch:g}_{fov:g}.png")
        bpy.ops.render.render(write_still=True)


def main():
    args = sys.argv[sys.argv.index("--") + 1:]
    if args[0] == "build":
        build()
        return
    bpy.ops.wm.open_mainfile(filepath=str(WORK / "home.blend"), use_scripts=False)
    prefs = bpy.context.preferences.addons["cycles"].preferences
    prefs.compute_device_type = "METAL"
    prefs.get_devices()
    for d in prefs.devices:
        d.use = d.type == "METAL"
    if args[0] == "render":
        render(args[1], [tuple(float(v) for v in a.split(",")) for a in args[2:]] or [(0, 0, 95)])
    elif args[0] == "bake":
        import home_bake
        home_bake.run(sys.modules[__name__], int(args[1]) if len(args) > 1 else 256, int(args[2]) if len(args) > 2 else 2560)


if __name__ == "__main__":
    main()
