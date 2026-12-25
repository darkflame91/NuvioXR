"""Grand theater (P7.5), run inside Blender on grand.blend: the pictures from the seated eye.

    Blender -b <work>/grand.blend --python xr-scripts/rooms/grand_render.py -- <work> preview <state> <yaw> <pitch> <fov> <size> <samples> <out.png>
    Blender -b <work>/grand.blend --python xr-scripts/rooms/grand_render.py -- <work> views <samples> [view,view... [state,state...]]

"views" writes <work>/views/<view>_<state>.exr (linear) and <view>_depth.exr (distance from the eye) for grand_pack.py.
The three states are light alone: film (step lamps), house (all lamps, no film), screen (only a white film).
"""

import math
import sys
from pathlib import Path

import bpy

sys.path.insert(0, str(Path(__file__).resolve().parent))
from grand_views import STATES, VIEWS  # noqa: E402

args = sys.argv[sys.argv.index("--") + 1:]
WORK = Path(args[0])
scene = bpy.context.scene
C = bpy.data.collections
HOUSE_EXPOSURE = 0.0
EMIT = {"house": {"bulb": 9.0, "shade": 2.4, "step_lamp": 1.6}, "film": {"bulb": 0.004, "shade": 0.03, "step_lamp": 0.25}, "screen": {}}


def setup(samples):
    prefs = bpy.context.preferences.addons["cycles"].preferences
    prefs.compute_device_type = "METAL"
    prefs.get_devices()
    for d in prefs.devices:
        d.use = d.type == "METAL"
    scene.render.engine = "CYCLES"
    c = scene.cycles
    c.device, c.samples = "GPU", samples
    c.use_adaptive_sampling, c.adaptive_threshold = True, 0.015
    c.use_denoising, c.denoiser = True, "OPENIMAGEDENOISE"
    c.max_bounces, c.diffuse_bounces, c.glossy_bounces, c.transmission_bounces = 8, 5, 4, 8
    c.sample_clamp_indirect, c.sample_clamp_direct = 3.0, 0
    c.caustics_reflective = c.caustics_refractive = False
    c.blur_glossy = 1.0
    c.use_light_tree = True
    scene.render.use_persistent_data = True
    scene.view_settings.view_transform = "Standard"
    scene.world = bpy.data.worlds.new("dark")  # no light from outside
    scene.world.use_nodes = True
    scene.world.node_tree.nodes["Background"].inputs[1].default_value = 0


def set_state(state):
    for s in STATES:
        C["lights_" + s].hide_render = s != state
    for m in ("bulb", "shade", "step_lamp"):
        bpy.data.materials[m].node_tree.nodes["emission"].inputs[1].default_value = EMIT[state].get(m, 0)


def set_layer(layer, solid=False):
    """Which things the camera sees; everything else still gives shadow and bounced light."""
    C["depth"].hide_render = not solid
    for name in ("hall", "near_a", "near_b", "near_c", "near_d"):
        seen = layer == "all" or name == layer
        for o in C[name].objects:
            if o.get("visible0") is None:
                o["visible0"] = o.visible_camera
            o.visible_camera = seen and bool(o["visible0"])
            if solid and o.name.startswith(("chandelier", "sconce")):
                o.visible_camera = False


def camera():
    cam = bpy.data.objects.get("eye")
    if cam is None:
        cam = bpy.data.objects.new("eye", bpy.data.cameras.new("eye"))
        scene.collection.objects.link(cam)
    cam.data.clip_start, cam.data.clip_end = 0.02, 200
    scene.camera = cam
    return cam


def keep_array(path, state):
    """The picture as <name>.npy, row 0 at the bottom, so that grand_pack.py needs no EXR library. The house picture is
    developed like a photograph (AgX): it only ever shows as it is."""
    import numpy as np
    image = bpy.data.images.load(str(path))
    if state == "house":
        view = scene.view_settings
        view.view_transform, view.look, view.exposure = "AgX", "AgX - Medium High Contrast", HOUSE_EXPOSURE
        r = scene.render.image_settings
        r.file_format, r.color_mode, r.color_depth = "PNG", "RGBA", "16"
        image.save_render(str(path.with_suffix(".png")), scene=scene)
        view.view_transform, view.look, view.exposure = "Standard", "None", 0
        bpy.data.images.remove(image)
        image = bpy.data.images.load(str(path.with_suffix(".png")))
        image.colorspace_settings.name = "sRGB"
    w, h = image.size
    a = np.empty(w * h * 4, np.float32)
    image.pixels.foreach_get(a)
    np.save(path.with_suffix(".npy"), a.reshape(h, w, 4).astype(np.float32 if state == "depth" else np.float16))
    bpy.data.images.remove(image)


def output(path, w, h, exr):
    r = scene.render
    r.resolution_x, r.resolution_y, r.resolution_percentage = w, h, 100
    i = r.image_settings
    i.file_format = "OPEN_EXR" if exr else "PNG"
    i.color_mode = "RGBA" if exr else "RGB"
    i.color_depth = "16" if exr else "8"
    r.filepath = str(path)


if args[1] == "preview":
    state, yaw, pitch, fov, size, samples, out = args[2], *map(float, args[3:8]), args[8]
    setup(int(samples))
    set_state(state)
    set_layer("all")
    cam = camera()
    cam.data.type, cam.data.angle = "PERSP", math.radians(fov)
    cam.rotation_euler = (math.radians(90 + pitch), 0, math.radians(-yaw))
    output(out, int(size), int(size), False)
    if state == "house":
        scene.view_settings.view_transform = "AgX"
        scene.view_settings.look = "AgX - Medium High Contrast"
    if state == "film":
        scene.view_settings.exposure = 3
    bpy.ops.render.render(write_still=True)
else:
    samples = int(args[2])
    names = args[3].split(",") if len(args) > 3 else list(VIEWS)
    states = args[4].split(",") if len(args) > 4 else [*STATES, "depth"]
    setup(samples)
    (WORK / "views").mkdir(exist_ok=True)
    cam = camera()
    scene.render.film_transparent = True
    for name in names:
        v = VIEWS[name]
        if v["kind"] == "pano":
            cam.data.type = "PANO"
            cam.data.panorama_type = "EQUIRECTANGULAR"
            cam.data.longitude_min, cam.data.longitude_max = (math.radians(a) for a in v["lon"])
            cam.data.latitude_min, cam.data.latitude_max = (math.radians(a) for a in v["lat"])
            cam.rotation_euler = (math.radians(90), 0, math.radians(-v.get("turn", 0)))
        else:
            cam.data.type, cam.data.angle = "PERSP", math.radians(v["fov"])
            cam.rotation_euler = (math.radians(180 if v["kind"] == "up" else 0), 0, 0)
        for state in states:
            depth = state == "depth"
            set_layer(v["layer"], depth)
            w, h = v["size"]
            out = WORK / "views" / f"{name}_{state}.exr"
            if depth:
                if v["layer"] != "hall":
                    continue
                # The distance as a colour: one straight ray per point, nothing filtered.
                set_state("film")
                over = bpy.data.materials.get("distance") or bpy.data.materials.new("distance")
                over.use_nodes = True
                n = over.node_tree.nodes
                n.clear()
                ray, emit, end = n.new("ShaderNodeCameraData"), n.new("ShaderNodeEmission"), n.new("ShaderNodeOutputMaterial")
                over.node_tree.links.new(ray.outputs["View Distance"], emit.inputs[1])
                over.node_tree.links.new(emit.outputs[0], end.inputs[0])
                layer = scene.view_layers[0]
                layer.material_override = over
                c = scene.cycles
                keep = c.samples, c.use_denoising, c.max_bounces, c.filter_width, c.use_adaptive_sampling
                c.samples, c.use_denoising, c.max_bounces, c.filter_width, c.use_adaptive_sampling = 1, False, 0, 0.01, False
                output(out, w // 4, h // 4, True)
                scene.render.image_settings.color_depth = "32"
                bpy.ops.render.render(write_still=True)
                c.samples, c.use_denoising, c.max_bounces, c.filter_width, c.use_adaptive_sampling = keep
                layer.material_override = None
            else:
                set_state(state)
                output(out, w, h, True)
                bpy.ops.render.render(write_still=True)
            keep_array(out, state)
            print("done", out.name, flush=True)
