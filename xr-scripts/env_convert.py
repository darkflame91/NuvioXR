#!/usr/bin/env python3
# /// script
# requires-python = ">=3.11"
# dependencies = ["numpy", "pillow"]
# ///
"""Makes the baked scene files that the headset's MeshScene reads (P7.1, D98; xr-runtime/src/main/cpp/env/mesh_scene.cpp).

    uv run xr-scripts/env_convert.py pack --gltf hall.glb --config hall.json --out app/src/xr/assets/env/grand_theater \\
        --light-film film.png --light-house house.png --light-screen screen.png --screen 1.2,15,18,9,0.3
    uv run xr-scripts/env_convert.py testroom --out app/src/xrDebug/assets/env/testroom
    uv run xr-scripts/env_convert.py check app/src/xr/assets/env/grand_theater

The model: glTF 2.0 (.gltf / .glb, no Draco), metres, +Y up; second UV set (TEXCOORD_1) = light map. The seated eye must
be the origin and the screen straight ahead at -Z: give --eye x,y,z and --yaw degrees when the model is not built so.
Light maps: made offline (a renderer's bake), 8-bit sRGB images of the whole TEXCOORD_1 square; the brightness of each is
restored at run time from "lightScale" [film, house, screen]. The screen map (grey, 8 or 16 bit) = how much light a white screen sends there.
--screen-floor 0.25: stores that map as a square root above a floor in alpha. Use it for real rooms: ImageIO spoils the colours of
blocks whose alpha is near 0 (red and green squares in the dark film state), and dark gradients get finer steps.
Config (JSON, optional): {"lightScale": [1, 1, 1], "materials": {"<glTF material name>": {"gloss": 0.04, "roughness": 0.3,
"emissiveFilm": [r, g, b], "emissiveHouse": [r, g, b], "skip": true}}}.

What the packer does, because the viewer sits still: drops triangles that face away from everywhere the head can be
(--head-box, metres each way), splits by direction in 8 sectors for the frustum test, sorts by material, writes 28-byte
vertices, ASTC textures with mips. ASTC: `astcenc` from the PATH if there (any block size), else macOS ImageIO (4x4, 8x8).
"""

import argparse
import io
import json
import math
import shutil
import struct
import subprocess
import sys
import tempfile
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
from PIL import Image

ALPHA_TEST, BLEND, DOUBLE_SIDED, GLOSS = 1, 2, 4, 8
RGBA8 = 1
SECTORS = 8
VERTEX = np.dtype([("position", "<f4", 3), ("uv", "<f4", 2), ("light", "<u2", 2), ("normal", "i1", 4)])
MAX_TRIANGLES, MAX_BATCHES, MAX_MB = 250_000, 120, 60  # whole scene; the budget in view is 100k triangles, 60 draws


# --- textures -------------------------------------------------------------------------------------------------------

def linear(srgb):
    s = np.asarray(srgb, np.float32)
    return np.where(s <= 0.04045, s / 12.92, ((s + 0.055) / 1.055) ** 2.4)


def srgb(lin):
    v = np.clip(np.asarray(lin, np.float32), 0, 1)
    return np.where(v <= 0.0031308, v * 12.92, 1.055 * v ** (1 / 2.4) - 0.055)


def to_bytes(unit):
    return np.clip(np.rint(np.asarray(unit) * 255), 0, 255).astype(np.uint8)


def mip_chain(rgba, levels, colour):
    """Box-filtered mips; colour maps are averaged in linear light, alpha as it is."""
    level = rgba.astype(np.float32) / 255
    if colour:
        level = np.concatenate([linear(level[..., :3]), level[..., 3:]], axis=2)
    out = []
    while True:
        stored = np.concatenate([srgb(level[..., :3]), level[..., 3:]], axis=2) if colour else level
        out.append(to_bytes(stored))
        h, w = level.shape[:2]
        if len(out) == levels or (w == 1 and h == 1):
            return out
        nh, nw = max(1, h // 2), max(1, w // 2)
        level = level[: nh * 2 if h > 1 else 1, : nw * 2 if w > 1 else 1]
        level = level.reshape(nh, 2 if h > 1 else 1, nw, 2 if w > 1 else 1, 4).mean(axis=(1, 3))


_encoder = None


def astc_blocks(rgba, block):
    """One level, ASTC blocks without the file header."""
    global _encoder
    h, w = rgba.shape[:2]
    tool = shutil.which("astcenc")
    if tool:
        with tempfile.TemporaryDirectory() as tmp:
            Image.fromarray(rgba, "RGBA").save(f"{tmp}/in.png")
            subprocess.run([tool, "-cl", f"{tmp}/in.png", f"{tmp}/out.astc", f"{block}x{block}", "-thorough"], check=True,
                           stdout=subprocess.DEVNULL)
            data = Path(f"{tmp}/out.astc").read_bytes()
    else:
        if block not in (4, 8):
            sys.exit(f"ASTC {block}x{block} needs astcenc on the PATH (ImageIO only knows 4x4 and 8x8)")
        if _encoder is None:
            _encoder = Path(tempfile.mkdtemp()) / "astc_encode"
            source = Path(__file__).resolve().parent / "envpreview/astc_encode.cpp"
            subprocess.run(["clang++", "-std=c++17", "-O1", str(source), "-framework", "CoreGraphics", "-framework",
                            "ImageIO", "-framework", "CoreFoundation", "-o", str(_encoder)], check=True)
        data = subprocess.run([str(_encoder), str(w), str(h), str(block)], input=rgba.tobytes(), check=True,
                              capture_output=True).stdout
    size = math.ceil(w / block) * math.ceil(h / block) * 16
    if data[:4] != b"\x13\xab\xa1\x5c" or data[4] != block or len(data) != 16 + size:
        sys.exit("the ASTC encoder gave something unexpected")
    return data[16:]


def write_ntex(path, rgba, colour, block, levels=14):
    """block 0 = plain RGBA8. Layout: NtexHeader in env_gl.cpp."""
    chain = mip_chain(rgba, levels, colour)
    data = [m.tobytes() if block == 0 else astc_blocks(m, block) for m in chain]
    h, w = rgba.shape[:2]
    fmt = RGBA8 if block == 0 else block << 4 | block
    Path(path).write_bytes(struct.pack("<4s7I", b"NTEX", 1, fmt, w, h, len(chain), int(colour), 0) + b"".join(data))


def read_ntex(path):
    raw = Path(path).read_bytes()
    magic, version, fmt, w, h, levels, colour, _ = struct.unpack_from("<4s7I", raw)
    if magic != b"NTEX" or version != 1:
        raise ValueError(f"{path}: not an ntex file")
    block, size = 0 if fmt == RGBA8 else fmt & 15, 0
    for i in range(levels):
        lw, lh = max(1, w >> i), max(1, h >> i)
        size += lw * lh * 4 if block == 0 else math.ceil(lw / block) * math.ceil(lh / block) * 16
    if len(raw) != 32 + size:
        raise ValueError(f"{path}: {len(raw)} bytes, expected {32 + size}")
    return {"format": fmt, "width": w, "height": h, "levels": levels, "srgb": bool(colour), "bytes": size, "data": raw[32:]}


# --- scene ----------------------------------------------------------------------------------------------------------

@dataclass
class Material:
    name: str = ""
    color: tuple = (1, 1, 1, 1)  # linear
    texture: str = ""            # file name of its .ntex, "" = none
    flags: int = 0
    emissive_film: tuple = (0, 0, 0)
    emissive_house: tuple = (0, 0, 0)
    reflectance: float = 0.0
    roughness: float = 0.5


@dataclass
class Mesh:
    """One glTF primitive in scene space."""
    material: int
    position: np.ndarray
    normal: np.ndarray
    uv: np.ndarray
    light: np.ndarray
    index: np.ndarray  # (n, 3)


@dataclass
class Scene:
    materials: list = field(default_factory=list)
    meshes: list = field(default_factory=list)
    light_scale: tuple = (1, 1, 1)
    screen_floor: float = 0.0    # see write_light_maps
    light_bias: float = 0.0      # see FileHeader in mesh_scene.cpp, also the next one
    foveation: int = 0
    repeat: dict = field(default_factory=dict)  # texture file -> wraps


def visible(mesh, double_sided, head_box):
    """Triangles that some point of the head box sees from the front, without degenerate ones."""
    a, b, c = (mesh.position[mesh.index[:, i]] for i in range(3))
    n = np.cross(b - a, c - a)
    keep = np.linalg.norm(n, axis=1) > 1e-10
    if not double_sided:
        # Farthest reach of the box towards the triangle's front side.
        keep &= np.abs(n) @ np.full(3, head_box) - np.einsum("ij,ij->i", n, a) > 0
    return keep


def pack(scene, head_box=0.6):
    """-> (vertices, indices, batches [(material, first, count, centre, radius)])"""
    vertices, indices, batches = [], [], []
    base = first = 0
    chunks = []
    for m_id, material in enumerate(scene.materials):
        sectors = {}
        for mesh in scene.meshes:
            if mesh.material != m_id:
                continue
            index = mesh.index[visible(mesh, material.flags & DOUBLE_SIDED, head_box)]
            if not len(index):
                continue
            middle = mesh.position[index].mean(axis=1)
            sector = ((np.arctan2(middle[:, 0], -middle[:, 2]) / (2 * np.pi) + 0.5 / SECTORS) % 1 * SECTORS).astype(int)
            for s in np.unique(sector):
                sectors.setdefault(int(s), []).append((mesh, index[sector == s]))
        for parts in sectors.values():
            chunk_v, chunk_i, n = [], [], 0
            for mesh, index in parts:
                used, remapped = np.unique(index, return_inverse=True)
                v = np.zeros(len(used), VERTEX)
                v["position"] = mesh.position[used]
                v["uv"] = mesh.uv[used]
                v["light"] = np.rint(np.clip(mesh.light[used], 0, 1) * 65535)
                normal = mesh.normal[used]
                normal = normal / np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-9)
                v["normal"][:, :3] = np.rint(normal * 127)
                chunk_v.append(v)
                chunk_i.append(remapped.reshape(-1).astype(np.uint32) + n)
                n += len(used)
            v = np.concatenate(chunk_v)
            low, high = v["position"].min(axis=0), v["position"].max(axis=0)
            centre = (low + high) / 2
            radius = float(np.linalg.norm(v["position"] - centre, axis=1).max())
            chunks.append((m_id, v, np.concatenate(chunk_i), centre, radius))

    def order(chunk):
        flags, distance = scene.materials[chunk[0]].flags, float(np.linalg.norm(chunk[3]))
        # Opaque first, one program after the other, near before far; blended last, far before near.
        return (1, 0, 0, -distance) if flags & BLEND else (0, flags & (ALPHA_TEST | GLOSS), chunk[0], distance)

    for m_id, v, i, centre, radius in sorted(chunks, key=order):
        vertices.append(v)
        indices.append(i + base)
        batches.append((m_id, first, len(i), centre, radius))
        base += len(v)
        first += len(i)
    return np.concatenate(vertices), np.concatenate(indices).astype("<u4"), batches


def write_nmesh(path, scene, vertices, indices, batches):
    """Layout: FileHeader … FileVertex in mesh_scene.cpp."""
    textures = sorted({m.texture for m in scene.materials if m.texture})
    out = [struct.pack("<4s6I5f4I", b"NMSH", 1, len(textures), len(scene.materials), len(batches), len(vertices),
                       len(indices), *scene.light_scale, scene.screen_floor, scene.light_bias, scene.foveation, *[0] * 3)]
    for t in textures:
        name = t.encode()
        if len(name) > 59:
            sys.exit(f"texture name too long: {t}")
        out.append(struct.pack("<60sI", name, int(scene.repeat.get(t, True))))
    for m in scene.materials:
        out.append(struct.pack("<iI4f3f3f4f", textures.index(m.texture) if m.texture else -1, m.flags, *m.color,
                               *m.emissive_film, *m.emissive_house, m.reflectance, m.roughness, 0, 0))
    for m_id, start, count, centre, radius in batches:
        out.append(struct.pack("<4I4f", m_id, start, count, 0, *map(float, centre), radius))
    Path(path).write_bytes(b"".join(out) + vertices.tobytes() + indices.tobytes())


def read_nmesh(path):
    raw = Path(path).read_bytes()
    magic, version, nt, nm, nb, nv, ni, *scale = struct.unpack_from("<4s6I3f", raw)
    if magic != b"NMSH" or version != 1 or len(raw) != 64 + 64 * nt + 64 * nm + 32 * nb + VERTEX.itemsize * nv + 4 * ni:
        raise ValueError(f"{path}: damaged")
    at = 64
    textures = [struct.unpack_from("<60sI", raw, at + 64 * i) for i in range(nt)]
    at += 64 * nt
    materials = [struct.unpack_from("<iI4f3f3f4f", raw, at + 64 * i) for i in range(nm)]
    at += 64 * nm
    batches = [struct.unpack_from("<4I4f", raw, at + 32 * i) for i in range(nb)]
    at += 32 * nb
    return {"lightScale": scale, "textures": [(n.rstrip(b"\0").decode(), bool(r)) for n, r in textures],
            "materials": materials, "batches": batches, "vertices": np.frombuffer(raw, VERTEX, nv, at),
            "indices": np.frombuffer(raw, "<u4", ni, at + VERTEX.itemsize * nv), "bytes": len(raw)}


def finish(out, scene, head_box, screen, licence):
    """Packs, writes scene.nmesh and scene.json, prints the cost."""
    vertices, indices, batches = pack(scene, head_box)
    write_nmesh(out / "scene.nmesh", scene, vertices, indices, batches)
    y, distance, width, height, curvature = screen
    info = {"screen": {"centerYM": y, "distanceM": distance, "maxWidthM": width, "maxHeightM": height,
                       "curvature": curvature}, "licence": licence}
    (out / "scene.json").write_text(json.dumps(info, indent=2) + "\n")
    p = vertices["position"]
    ahead = (p[:, 2] < -0.1) & (p[:, 2] > -distance + 0.02)
    on_plane = p[:, :2] * (distance / np.where(ahead, -p[:, 2], 1))[:, None]  # as the eye sees it on the screen
    inside = ahead & (np.abs(on_plane[:, 0]) < width / 2 * 0.98) & (np.abs(on_plane[:, 1] - y) < height / 2 * 0.98)
    if inside.any():
        print(f"WARNING: {int(inside.sum())} vertices between the eye and the screen area; the film is drawn over them")
    check(out)


def check(folder):
    folder = Path(folder)
    mesh = read_nmesh(folder / "scene.nmesh")
    names = [n for n, _ in mesh["textures"]] + ["light_film.ntex", "light_house.ntex"]
    size = mesh["bytes"] + sum(read_ntex(folder / n)["bytes"] for n in names)
    triangles = len(mesh["indices"]) // 3
    if len(mesh["indices"]) and mesh["indices"].max() >= len(mesh["vertices"]):
        raise ValueError("index out of range")
    print(f"{folder.name}: {triangles} triangles, {len(mesh['batches'])} batches, {len(mesh['materials'])} materials, "
          f"{len(names)} textures, {size / 1048576:.1f} MB on the GPU")
    for value, limit, what in ((triangles, MAX_TRIANGLES, "triangles"), (len(mesh["batches"]), MAX_BATCHES, "batches"),
                               (size / 1048576, MAX_MB, "MB")):
        if value > limit:
            print(f"WARNING: over the budget of {limit} {what}")
    return mesh


# --- glTF ------------------------------------------------------------------------------------------------------------

COMPONENT = {5120: "i1", 5121: "u1", 5122: "<i2", 5123: "<u2", 5125: "<u4", 5126: "<f4"}
WIDTH = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}


class Gltf:
    def __init__(self, path):
        path = Path(path)
        raw = path.read_bytes()
        binary = None
        if raw[:4] == b"glTF":
            at, text = 12, None
            while at < len(raw):
                length, kind = struct.unpack_from("<II", raw, at)
                body = raw[at + 8: at + 8 + length]
                if kind == 0x4E4F534A:
                    text = body
                elif kind == 0x004E4942 and binary is None:
                    binary = body
                at += 8 + length
            raw = text
        self.doc = json.loads(raw)
        self.folder = path.parent
        bad = set(self.doc.get("extensionsRequired", [])) - {"KHR_materials_emissive_strength", "KHR_mesh_quantization"}
        if bad:
            sys.exit(f"{path.name} needs {', '.join(sorted(bad))}: export it without")
        self.buffers = [binary if "uri" not in b else self.uri(b["uri"]) for b in self.doc.get("buffers", [])]

    def uri(self, uri):
        if uri.startswith("data:"):
            import base64
            return base64.b64decode(uri.split(",", 1)[1])
        from urllib.parse import unquote
        file = (self.folder / unquote(uri)).resolve()
        if self.folder.resolve() not in file.parents:
            sys.exit(f"file outside the model's folder: {uri}")
        return file.read_bytes()

    def view(self, i):
        v = self.doc["bufferViews"][i]
        start = v.get("byteOffset", 0)
        return self.buffers[v["buffer"]][start: start + v["byteLength"]], v.get("byteStride", 0)

    def accessor(self, i):
        a = self.doc["accessors"][i]
        if "sparse" in a or "bufferView" not in a:
            sys.exit("sparse accessors are not supported")
        dtype, n, count = np.dtype(COMPONENT[a["componentType"]]), WIDTH[a["type"]], a["count"]
        data, stride = self.view(a["bufferView"])
        stride = stride or dtype.itemsize * n
        out = np.ndarray((count, n), dtype, data, a.get("byteOffset", 0), (stride, dtype.itemsize)).copy()
        if a.get("normalized"):
            out = np.maximum(out.astype(np.float32) / np.iinfo(dtype).max, -1)
        return out

    def image(self, texture):
        source = self.doc["images"][self.doc["textures"][texture]["source"]]
        data = self.uri(source["uri"]) if "uri" in source else self.view(source["bufferView"])[0]
        return Image.open(io.BytesIO(bytes(data))).convert("RGBA")

    def nodes(self):
        """(world matrix, mesh index) of every node of the default scene."""
        doc = self.doc

        def walk(i, parent):
            node = doc["nodes"][i]
            if "matrix" in node:
                local = np.array(node["matrix"], np.float64).reshape(4, 4).T
            else:
                x, y, z, w = node.get("rotation", (0, 0, 0, 1))
                r = np.array([[1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
                              [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
                              [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)]])
                local = np.eye(4)
                local[:3, :3] = r * np.array(node.get("scale", (1, 1, 1)))
                local[:3, 3] = node.get("translation", (0, 0, 0))
            world = parent @ local
            if "mesh" in node:
                yield world, node["mesh"]
            for child in node.get("children", []):
                yield from walk(child, world)

        for root in doc["scenes"][doc.get("scene", 0)]["nodes"]:
            yield from walk(root, np.eye(4))


def import_gltf(path, config, out, eye=(0, 0, 0), yaw=0.0, max_size=2048, block=8):
    """Reads the model into a Scene and writes its albedo textures to `out`."""
    gltf, scene = Gltf(path), Scene(light_scale=tuple(config.get("lightScale", (1, 1, 1))))
    overrides, files = config.get("materials", {}), {}
    skip = set()
    for i, m in enumerate(gltf.doc.get("materials", []) or [{}]):
        pbr, extra = m.get("pbrMetallicRoughness", {}), overrides.get(m.get("name", ""), {})
        strength = m.get("extensions", {}).get("KHR_materials_emissive_strength", {}).get("emissiveStrength", 1)
        emissive = tuple(c * strength for c in m.get("emissiveFactor", (0, 0, 0)))
        flags = {"MASK": ALPHA_TEST, "BLEND": BLEND}.get(m.get("alphaMode"), 0)
        flags |= DOUBLE_SIDED if m.get("doubleSided") else 0
        gloss = float(extra.get("gloss", 0))
        name = ""
        if "baseColorTexture" in pbr:
            texture = pbr["baseColorTexture"]["index"]
            if texture not in files:
                picture = gltf.image(texture)
                scale = min(1, max_size / max(picture.size))
                if scale < 1:
                    picture = picture.resize([max(1, round(s * scale)) for s in picture.size], Image.LANCZOS)
                files[texture] = f"albedo{len(files)}.ntex"
                write_ntex(out / files[texture], np.asarray(picture), True, block)
                sampler = gltf.doc["textures"][texture].get("sampler")
                wrap = gltf.doc["samplers"][sampler].get("wrapS", 10497) if sampler is not None else 10497
                scene.repeat[files[texture]] = wrap != 33071
            name = files[texture]
        scene.materials.append(Material(
            m.get("name", ""), tuple(pbr.get("baseColorFactor", (1, 1, 1, 1))), name, flags | (GLOSS if gloss > 0 else 0),
            tuple(extra.get("emissiveFilm", emissive)), tuple(extra.get("emissiveHouse", emissive)), gloss,
            float(extra.get("roughness", pbr.get("roughnessFactor", 1)))))
        if extra.get("skip"):
            skip.add(i)
    unknown = set(overrides) - {m.name for m in scene.materials}
    if unknown:
        print(f"WARNING: the config names materials the model does not have: {', '.join(sorted(unknown))}")

    turn = math.radians(yaw)
    place = np.array([[math.cos(turn), 0, math.sin(turn), 0], [0, 1, 0, 0], [-math.sin(turn), 0, math.cos(turn), 0], [0, 0, 0, 1]])
    place = place @ np.block([[np.eye(3), -np.array(eye, float).reshape(3, 1)], [np.zeros((1, 3)), np.ones((1, 1))]])
    for world, mesh in gltf.nodes():
        matrix = place @ world
        normal_matrix = np.linalg.inv(matrix[:3, :3]).T
        for p in gltf.doc["meshes"][mesh]["primitives"]:
            m_id = p.get("material", 0)
            if p.get("mode", 4) != 4 or m_id in skip:
                continue
            a = p["attributes"]
            if "NORMAL" not in a or "TEXCOORD_1" not in a:
                sys.exit(f"mesh {gltf.doc['meshes'][mesh].get('name', mesh)}: needs normals and a second UV set (light map)")
            position = gltf.accessor(a["POSITION"]).astype(np.float64) @ matrix[:3, :3].T + matrix[:3, 3]
            index = gltf.accessor(p["indices"]).reshape(-1, 3) if "indices" in p else np.arange(len(position)).reshape(-1, 3)
            if np.linalg.det(matrix[:3, :3]) < 0:  # mirrored: keep the front sides
                index = index[:, ::-1]
            uv = gltf.accessor(a["TEXCOORD_0"]) if "TEXCOORD_0" in a else np.zeros((len(position), 2))
            scene.meshes.append(Mesh(m_id, position.astype(np.float32), gltf.accessor(a["NORMAL"]) @ normal_matrix.T,
                                     uv.astype(np.float32), gltf.accessor(a["TEXCOORD_1"]).astype(np.float32), index.astype(np.int64)))
    return scene


def write_light_maps(out, film, house, screen, levels, block=4, floor=0.0):
    """film, house: (h, w, 3) sRGB bytes; screen: (h, w), linear, bytes or (with a floor) 0..1. A floor f > 0 stores f + (1 - f) * sqrt."""
    if floor > 0:
        screen = to_bytes(floor + (1 - floor) * np.sqrt(np.clip(screen, 0, 1)))
    write_ntex(out / "light_film.ntex", np.dstack([film, screen]), True, block, levels)
    write_ntex(out / "light_house.ntex", np.dstack([house, np.full(screen.shape, 255, np.uint8)]), True, block, levels)


# --- the debug test room ---------------------------------------------------------------------------------------------

def testroom(out):
    """Boxes with ray-traced soft light: tests lights, screen light, reflections and the fixed screen; not meant to be pretty."""
    rng = np.random.default_rng(7)
    materials = [Material("wall", (0.30, 0.31, 0.34, 1), flags=0), Material("floor", (0.16, 0.10, 0.07, 1), flags=GLOSS, reflectance=0.05, roughness=0.12),
                 Material("ceiling", (0.55, 0.55, 0.55, 1)), Material("panel", (0.10, 0.13, 0.22, 1)),
                 Material("black", (0.03, 0.03, 0.035, 1), flags=GLOSS, reflectance=0.06, roughness=0.25),
                 Material("sofa", (0.22, 0.09, 0.08, 1)),
                 Material("lamp", (0, 0, 0, 1), emissive_film=(0.02, 0.012, 0.006), emissive_house=(1.0, 0.85, 0.62))]
    ids = {m.name: i for i, m in enumerate(materials)}
    floor, top, side, front, back = -1.1, 1.75, 2.6, -3.95, 2.6
    # (low, high, material, inside: the room itself, seen from within)
    boxes = [((-side, floor, front), (side, top, back), None, True)]

    def box(x0, y0, z0, x1, y1, z1, material):
        boxes.append(((x0, y0, z0), (x1, y1, z1), material, False))

    for s in (-1, 1):
        box(*sorted((s * 1.95, s * 2.3))[:1], floor, front + 0.1, sorted((s * 1.95, s * 2.3))[1], 0.35, front + 0.55, "black")  # speakers
        for z in (-2.9, -1.5, -0.1, 1.3):
            low, high = sorted((s * (side - 0.06), s * side))
            box(low, -0.5, z, high, 1.2, z + 1.0, "panel")
        low, high = sorted((s * 1.15, s * 2.05))
        box(low, floor, -0.55, high, floor + 0.42, 0.35, "sofa")
        box(low, floor, 0.35, high, floor + 0.95, 0.6, "sofa")
    box(-0.8, floor, front + 0.1, 0.8, floor + 0.28, front + 0.5, "black")  # console under the screen
    lamps = [((x, top - 0.03, z), (x + 0.5, top - 0.03, z + 0.5)) for x in (-1.9, 1.4) for z in (-2.4, 0.6)]
    for low, high in lamps:
        box(low[0], top - 0.03, low[2], high[0], top + 0.01, high[2], "lamp")

    lows, highs = np.array([b[0] for b in boxes[1:]], np.float32), np.array([b[1] for b in boxes[1:]], np.float32)

    def blocked(origin, target):
        """Whether a box other than the lamps stands between the points (n, 3) and (3,)."""
        solid = [i for i, b in enumerate(boxes[1:]) if b[2] != "lamp"]
        d = target - origin
        d = np.where(np.abs(d) < 1e-6, 1e-6, d)[:, None]
        t0, t1 = (lows[solid] - origin[:, None]) / d, (highs[solid] - origin[:, None]) / d
        near, far = np.minimum(t0, t1).max(axis=2), np.maximum(t0, t1).min(axis=2)
        return ((near < far) & (far > 1e-3) & (near < 0.999) & (near > -1e-3)).any(axis=1)

    def area_light(points, normals, low, high, facing, samples):
        total = np.zeros(len(points), np.float32)
        low, high = np.array(low, np.float32), np.array(high, np.float32)
        area = np.prod([s for s in high - low if s > 0])
        for _ in range(samples):
            target = low + (high - low) * rng.random(3, np.float32)
            to = target - points
            r2 = np.maximum((to * to).sum(axis=1), 0.02)
            unit = to / np.sqrt(r2)[:, None]
            gain = np.maximum((unit * normals).sum(axis=1), 0) * np.maximum(-(unit @ np.array(facing, np.float32)), 0) / r2
            lit = gain > 1e-5
            lit[lit] = ~blocked(points[lit] + normals[lit] * 2e-3, target)
            total += np.where(lit, gain, 0)
        return total * area / samples / math.pi

    size, density, pad = 512, 26, 4
    film, house, screen = (np.zeros((size, size, c), np.float32) for c in (3, 3, 1))
    scene, cursor = Scene(materials=materials), [0, 0, 0]
    faces = []
    for low, high, material, inside in boxes:
        low, high = np.array(low, np.float32), np.array(high, np.float32)
        for axis in range(3):
            for sign in (-1, 1):
                u, v = [(2, 1), (0, 2), (0, 1)][axis]
                normal = np.zeros(3, np.float32)
                normal[axis] = -sign if inside else sign
                name = material or ("floor" if axis == 1 and sign < 0 else "ceiling" if axis == 1 else "wall")
                plane = high[axis] if sign > 0 else low[axis]
                if not inside and normal @ (np.zeros(3) - np.where(np.arange(3) == axis, plane, 0)) <= -0.6:
                    continue
                faces.append((low, high, axis, u, v, plane, normal, name))
    faces.sort(key=lambda f: -(f[1] - f[0])[f[4]])
    for low, high, axis, u, v, plane, normal, name in faces:
        w, h = (max(4, int(round((high - low)[k] * density))) for k in (u, v))
        if cursor[0] + w + 2 * pad > size:
            cursor = [0, cursor[1] + cursor[2], 0]
        x, y = cursor[0], cursor[1]
        cursor = [x + w + 2 * pad, y, max(cursor[2], h + 2 * pad)]
        if cursor[1] + cursor[2] > size:
            sys.exit("test room light map is full")
        gu, gv = np.meshgrid(np.clip(np.arange(-pad, w + pad) + 0.5, 0.5, w - 0.5) / w, np.clip(np.arange(-pad, h + pad) + 0.5, 0.5, h - 0.5) / h)
        points = np.empty((gu.size, 3), np.float32)
        points[:, axis] = plane
        points[:, u] = low[u] + gu.ravel() * (high - low)[u]
        points[:, v] = low[v] + gv.ravel() * (high - low)[v]
        normals = np.broadcast_to(normal, points.shape)
        lamp = sum(area_light(points, normals, a, b, (0, -1, 0), 12) for a, b in lamps)
        glow = area_light(points, normals, (-1.7, 0.15 - 0.96, -3.6), (1.7, 0.15 + 0.96, -3.6), (0, 0, 1), 32)
        up = 0.55 + 0.45 * normal[1]
        region = (slice(y, y + h + 2 * pad), slice(x, x + w + 2 * pad))
        shape = gu.shape
        house[region] = (np.outer(lamp * 10.0 + 0.16 * up, (1.0, 0.86, 0.66))).reshape(*shape, 3)
        film[region] = (np.outer(lamp * 0.05 + 0.006 * up, (0.7, 0.8, 1.0))).reshape(*shape, 3)
        screen[region] = glow.reshape(*shape, 1)
        corners = [(0, 0), (1, 0), (1, 1), (0, 1)]
        position = np.empty((4, 3), np.float32)
        for k, (cu, cv) in enumerate(corners):
            position[k, axis] = plane
            position[k, u] = (low, high)[cu][u]
            position[k, v] = (low, high)[cv][v]
        light = np.array([((x + pad + cu * w) / size, (y + pad + cv * h) / size) for cu, cv in corners], np.float32)
        index = np.array([(0, 1, 2), (0, 2, 3)])
        if np.cross(position[1] - position[0], position[2] - position[0]) @ normal < 0:
            index = index[:, ::-1]
        scene.meshes.append(Mesh(ids[name], position, np.repeat(normal[None], 4, 0), np.zeros((4, 2), np.float32), light, index))
    scales = [float(m.max()) or 1.0 for m in (film, house, screen)]
    scene.light_scale = tuple(scales)
    write_light_maps(out, to_bytes(srgb(film / scales[0])), to_bytes(srgb(house / scales[1])),
                     to_bytes(screen[..., 0] / scales[2]), levels=3)
    finish(out, scene, 0.6, (0.15, 3.6, 3.4, 1.92, 0.0), "made by env_convert.py")


def numbers(text, count):
    values = [float(v) for v in text.split(",")]
    if len(values) != count:
        raise argparse.ArgumentTypeError(f"{count} numbers, comma separated")
    return values


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("pack")
    p.add_argument("--gltf", required=True)
    p.add_argument("--config")
    p.add_argument("--out", required=True, type=Path)
    p.add_argument("--light-film", required=True)
    p.add_argument("--light-house", required=True)
    p.add_argument("--light-screen", required=True)
    p.add_argument("--screen", required=True, type=lambda t: numbers(t, 5), help="centerY,distance,maxWidth,maxHeight,curvature as in EnvironmentSpec.kt")
    p.add_argument("--eye", default=[0, 0, 0], type=lambda t: numbers(t, 3), help="the seated eye in the model")
    p.add_argument("--yaw", default=0.0, type=float, help="turns the model about the eye, + = left")
    p.add_argument("--head-box", default=0.6, type=float)
    p.add_argument("--max-size", default=2048, type=int, help="largest albedo texture side")
    p.add_argument("--block", default=8, type=int, help="ASTC block of the albedo textures (light maps: 4)")
    p.add_argument("--light-levels", default=3, type=int, help="mips of the light maps; needs 2^(n-1) texels between islands")
    p.add_argument("--screen-floor", default=0.0, type=float, help="0.25 for real rooms, see above")
    p.add_argument("--licence", required=True, help="source and licence, goes into scene.json (also add a row to OPEN_SOURCE.md)")
    p = sub.add_parser("testroom")
    p.add_argument("--out", required=True, type=Path)
    p = sub.add_parser("check")
    p.add_argument("folder", type=Path)
    a = parser.parse_args()
    if a.command == "check":
        check(a.folder)
        return
    a.out.mkdir(parents=True, exist_ok=True)
    if a.command == "testroom":
        testroom(a.out)
        return
    config = json.loads(Path(a.config).read_text()) if a.config else {}
    scene = import_gltf(a.gltf, config, a.out, a.eye, a.yaw, a.max_size, a.block)
    film, house = (np.asarray(Image.open(f).convert("RGB")) for f in (a.light_film, a.light_house))
    screen = np.asarray(Image.open(a.light_screen))
    if screen.dtype != np.uint16:
        screen = np.asarray(Image.open(a.light_screen).convert("L"))
    if a.screen_floor > 0:
        screen = screen / (65535 if screen.dtype == np.uint16 else 255)
    elif screen.dtype == np.uint16:
        screen = to_bytes(screen / 65535)
    scene.screen_floor = a.screen_floor
    if not film.shape[:2] == house.shape[:2] == screen.shape:
        sys.exit("the three light maps must have the same size")
    write_light_maps(a.out, film, house, screen, a.light_levels, floor=a.screen_floor)
    finish(a.out, scene, a.head_box, a.screen, a.licence)


if __name__ == "__main__":
    main()
