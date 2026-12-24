"""python3 with numpy and pillow: uv run --with numpy --with pillow python3 -m unittest discover -s xr-scripts/tests"""

import json
import struct
import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import env_convert as ec  # noqa: E402


def glb(path):
    """A square 2 m wide in front of the eye (normal +Z), and the same mesh again turned round by its node (seen from behind)."""
    position = np.array([(-1, -1, 0), (1, -1, 0), (1, 1, 0), (-1, 1, 0)], "<f4")
    normal = np.tile(np.array([(0, 0, 1)], "<f4"), (4, 1))
    uv = np.array([(0, 0), (3, 0), (3, 2), (0, 2)], "<f4")
    light = np.array([(0, 0), (1, 0), (1, 1), (0, 1)], "<f4")
    index = np.array([0, 1, 2, 0, 2, 3], "<u2")
    parts, views, at = [], [], 0
    for a in (position, normal, uv, light, index):
        data = a.tobytes() + b"\0" * (-a.nbytes % 4)
        views.append({"buffer": 0, "byteOffset": at, "byteLength": a.nbytes})
        parts.append(data)
        at += len(data)
    accessor = lambda i, kind, n, t: {"bufferView": i, "componentType": t, "type": kind, "count": n}  # noqa: E731
    doc = {"asset": {"version": "2.0"}, "scenes": [{"nodes": [0, 1]}], "buffers": [{"byteLength": at}], "bufferViews": views,
           "nodes": [{"mesh": 0, "translation": [0, 1, -4]}, {"mesh": 0, "translation": [0, 0, -3], "rotation": [0, 1, 0, 0]}],
           "accessors": [accessor(0, "VEC3", 4, 5126), accessor(1, "VEC3", 4, 5126), accessor(2, "VEC2", 4, 5126),
                         accessor(3, "VEC2", 4, 5126), accessor(4, "SCALAR", 6, 5123)],
           "materials": [{"name": "cloth", "pbrMetallicRoughness": {"baseColorFactor": [0.5, 0.25, 0.125, 1]}}],
           "meshes": [{"primitives": [{"attributes": {"POSITION": 0, "NORMAL": 1, "TEXCOORD_0": 2, "TEXCOORD_1": 3},
                                       "indices": 4, "material": 0}]}]}
    text = json.dumps(doc).encode()
    text += b" " * (-len(text) % 4)
    body = b"".join(parts)
    path.write_bytes(struct.pack("<4sII", b"glTF", 2, 28 + len(text) + len(body)) + struct.pack("<II", len(text), 0x4E4F534A) +
                     text + struct.pack("<II", len(body), 0x004E4942) + body)


class EnvConvertTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.out = Path(self.tmp.name)
        self.addCleanup(self.tmp.cleanup)

    def convert(self, config, **options):
        glb(self.out / "m.glb")
        scene = ec.import_gltf(self.out / "m.glb", config, self.out, **options)
        ec.write_nmesh(self.out / "scene.nmesh", scene, *ec.pack(scene))
        return ec.read_nmesh(self.out / "scene.nmesh")

    def test_round_trip_keeps_what_the_viewer_can_see(self):
        mesh = self.convert({"lightScale": [0.5, 2, 1], "materials": {"cloth": {"gloss": 0.04, "roughness": 0.25}}})
        self.assertEqual([0.5, 2, 1], mesh["lightScale"])
        self.assertEqual(6, len(mesh["indices"]), "the square that shows its back is gone")
        self.assertEqual(4, len(mesh["vertices"]))
        corners = {tuple(p) for p in mesh["vertices"]["position"].tolist()}
        self.assertEqual({(-1, 0, -4), (1, 0, -4), (1, 2, -4), (-1, 2, -4)}, corners)
        self.assertEqual([3, 2], mesh["vertices"]["uv"].max(axis=0).tolist())
        self.assertEqual([65535, 65535], mesh["vertices"]["light"].max(axis=0).tolist())
        self.assertEqual([0, 0, 127, 0], mesh["vertices"]["normal"][0].tolist())
        albedo, flags, r, g, b, a, *_, reflectance, roughness, _, _ = mesh["materials"][0]
        self.assertEqual((-1, ec.GLOSS, 0.5, 0.25, 0.125, 1), (albedo, flags, r, g, b, a))
        self.assertAlmostEqual(0.04, reflectance, 6)
        self.assertEqual(0.25, roughness)
        material, first, count, _, x, y, z, radius = mesh["batches"][0]
        self.assertEqual((0, 0, 6), (material, first, count))
        self.assertEqual((0, 1, -4), (x, y, z))
        self.assertAlmostEqual(2 ** 0.5, radius, 5)

    def test_the_seat_becomes_the_origin(self):
        # Looking from (0, 1, -8) back towards +Z: the first square shows its back, the second one its front.
        mesh = self.convert({}, eye=(0, 0, -8), yaw=180)
        self.assertEqual(6, len(mesh["indices"]))
        np.testing.assert_allclose([-5] * 4, mesh["vertices"]["position"][:, 2], atol=1e-5)
        self.assertEqual([0, 0, 127, 0], mesh["vertices"]["normal"][0].tolist())

    def test_batches_split_by_direction(self):
        square = np.array([(-1, -1, 0), (1, -1, 0), (1, 1, 0), (-1, 1, 0)], np.float32)
        index = np.array([(0, 1, 2), (0, 2, 3)])
        zero, scene = np.zeros((4, 2), np.float32), ec.Scene(materials=[ec.Material("a"), ec.Material("glass", flags=ec.BLEND)])
        for material, z in ((1, -3), (0, -9), (1, -6), (0, -4)):
            scene.meshes.append(ec.Mesh(material, square + (0, 0, z), np.tile([0, 0, 1.0], (4, 1)), zero, zero, index))
        side = np.stack([square[:, 2] - 5, square[:, 1], -square[:, 0]], axis=1).astype(np.float32)  # to the left, facing the eye
        scene.meshes.append(ec.Mesh(0, side, np.tile([1.0, 0, 0], (4, 1)), zero, zero, index))
        _, _, batches = ec.pack(scene)
        self.assertEqual([0, 0, 1], [b[0] for b in batches], "opaque first, one batch per direction, blended last")

    def test_textures(self):
        rng = np.random.default_rng(1)
        rgba = np.kron(rng.integers(0, 255, (16, 24, 4)), np.ones((4, 4, 1))).astype(np.uint8)
        ec.write_ntex(self.out / "a.ntex", rgba, True, 0)
        t = ec.read_ntex(self.out / "a.ntex")
        self.assertEqual((96, 64, 7, True), (t["width"], t["height"], t["levels"], t["srgb"]))
        self.assertEqual(rgba.tobytes(), t["data"][: rgba.nbytes])
        grey = ec.mip_chain(np.dstack([np.tile(np.array([[0, 255], [255, 0]], np.uint8), (8, 8))] * 4), 2, True)[1]
        self.assertEqual([188, 188, 188, 128], grey[0, 0].tolist(), "colour is averaged in linear light, alpha as it is")

    @unittest.skipUnless(sys.platform == "darwin", "ImageIO encodes ASTC")
    def test_astc_keeps_the_first_row_first(self):
        rgba = np.zeros((16, 16, 4), np.uint8)
        rgba[:8] = (200, 40, 10, 128)
        rgba[8:] = (10, 40, 200, 60)
        for block in (4, 8):
            data = ec.astc_blocks(rgba, block)
            self.assertEqual((16 // block) ** 2 * 16, len(data))
            self.assertEqual(b"\xfc\xfd", data[:2], "one-colour block")
            self.assertEqual([200, 40, 10, 128], [data[i + 1] for i in (8, 10, 12, 14)])

    def test_light_maps_and_scene_file(self):
        glb(self.out / "m.glb")
        scene = ec.import_gltf(self.out / "m.glb", {}, self.out)
        half = np.full((8, 8, 3), 128, np.uint8)
        ec.write_light_maps(self.out, half, half, np.full((8, 8), 77, np.uint8), 2, block=0)
        ec.finish(self.out, scene, 0.6, (0.15, 3.6, 3.4, 1.92, 0), "test")
        film = ec.read_ntex(self.out / "light_film.ntex")
        self.assertEqual([128, 128, 128, 77], list(film["data"][:4]))
        self.assertEqual(3.6, json.loads((self.out / "scene.json").read_text())["screen"]["distanceM"])


if __name__ == "__main__":
    unittest.main()
