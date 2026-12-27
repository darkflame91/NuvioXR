# /// script
# requires-python = ">=3.11"
# dependencies = ["numpy", "pillow", "scipy"]
# ///
"""Grand theater (P7.5): turns the pictures from the seat into the packed scene. All steps, from nothing:

    uv run xr-scripts/rooms/grand_ornament.py xr-local/assets/grand/work/ornament
    B=/Applications/Blender.app/Contents/MacOS/Blender; W=$PWD/xr-local/assets/grand
    $B -b --factory-startup --python xr-scripts/rooms/grand_build.py -- $W/work $W
    $B -b --factory-startup $W/work/grand.blend --python xr-scripts/rooms/grand_render.py -- $W/work views 256
    uv run xr-scripts/rooms/grand_pack.py $W/work app/src/xr/assets/env/grand_theater --scale 0.75

The idea: the viewer sits in one place, so the hall (31 million vertices, real gold and velvet) is rendered by Cycles
from exactly there, and the pictures are laid back onto light geometry: a sheet through the measured distances for the
hall, real triangles for the seats within 5 m. From the seat it is the render itself, and stereo and small head movements
are right because the distances are.

--scale: the size of the hall and its screen about the eye. It changes no angle and needs no new pictures, so it costs
seconds; EnvironmentSpec.GRAND_THEATER must get the numbers printed at the end. Things nearer than NEAR_REAL keep their
true size (a seat 0.6 m high would tell the eyes that the hall is a model), farther ones go over to the scale smoothly.

--screen-deg: how wide a 16:9 film looks, up to the 70 degrees the hall was built for. Needs no new pictures either: the
cloth around the film is black. The widest films always reach from curtain to curtain.
"""

import argparse
import sys
from pathlib import Path

import numpy as np
from PIL import Image
from scipy import ndimage

sys.path[:0] = [str(Path(__file__).resolve().parent), str(Path(__file__).resolve().parents[1])]
import env_convert as ec  # noqa: E402
from grand_layout import SCREEN_CURVE, SCREEN_D, SCREEN_H, SCREEN_W, SCREEN_Z, film_size  # noqa: E402
from grand_views import VIEWS  # noqa: E402

CLOSE = 1 / 7.5  # what is nearer than 7.5 m gets the finest cells
NEAR_REAL = (1.5, 8.0)  # metres: up to here true size, from there on the full scale
LICENCE = "made for NuvioXR by xr-scripts/rooms/grand_*.py; velvet and walnut textures: Poly Haven, CC0 1.0"
ATLAS_W = 4608  # times FINE at most 8192, height too
FLOOR = 0.25  # see env_convert.write_light_maps()
ec.SECTORS = 14  # narrower draws: most of the hall is out of view
GAP = 8
FINE, COARSE = 1.375, 1.0  # size of the house and film maps, times the atlas
LIGHT_BIAS = -0.7  # the pictures are finer than the eye buffer: plain trilinear reading blurs them (D122)
FOVEATION = 1  # walls and arch lie where level 2 already draws at half resolution


# --- pictures -------------------------------------------------------------------------------------------------------

def load(work, name, state):
    return np.load(work / "views" / f"{name}_{state}.npy").astype(np.float32)[::-1]  # row 0 = top


def bleed(rgb, solid):
    """Colours of the nearest solid pixel in the empty ones."""
    if solid.all():
        return rgb
    i = ndimage.distance_transform_edt(~solid, return_distances=False, return_indices=True)
    return rgb[tuple(i)]


def prepare(work, name):
    """-> film, house, screen (h, w, 3), linear light as shown; empty places filled."""
    out = []
    solid = None
    for state in ("film", "house", "screen"):
        a = load(work, name, state)
        if solid is None:
            solid = ndimage.binary_erosion(a[..., 3] > 0.995, iterations=1, border_value=1) if a[..., 3].min() < 0.995 else np.ones(a.shape[:2], bool)
        out.append(bleed(np.maximum(a[..., :3], 0), solid))
    return out


def resized(rgba, factor):
    """Channel by channel, because alpha is a map of its own here."""
    size = tuple(int(round(n * factor)) for n in rgba.shape[1::-1])
    return np.dstack([np.asarray(Image.fromarray(rgba[..., c]).resize(size, Image.LANCZOS)) for c in range(4)])


def tint_of(house, screen):
    """The colour that all three light maps are multiplied by: what white light from the screen makes of each place, so
    that one grey number per texel is enough for it. Where the screen does not reach: the colour under the house lights."""
    c = screen + house * 0.004 + 1e-5
    c = ndimage.uniform_filter(c, (3, 3, 0))
    c = c / c.max(axis=2, keepdims=True)
    return np.clip(c, 0.035, 1)


# --- directions -----------------------------------------------------------------------------------------------------

def to_uv(view, p):
    """Blender-space points (n, 3) -> position in the picture, 0..1 from the left / top."""
    if view["kind"] == "pano":
        lon = np.degrees(np.arctan2(p[:, 0], p[:, 1])) - view["turn"]
        lon = (lon + 180) % 360 - 180
        lat = np.degrees(np.arctan2(p[:, 2], np.hypot(p[:, 0], p[:, 1])))
        (a, b), (c, d) = view["lon"], view["lat"]
        return np.stack([(lon - a) / (b - a), (d - lat) / (d - c)], 1)
    t = 2 * np.tan(np.radians(view["fov"] / 2))
    # Straight up: the picture's top is towards the rear; straight down: towards the screen.
    s = 1 if view["kind"] == "up" else -1
    z = np.maximum(p[:, 2] * s, 1e-4)
    return np.stack([p[:, 0] / z / t + 0.5, 0.5 + s * p[:, 1] / z / t], 1)


def to_direction(view, uv):
    u, v = uv[:, 0], uv[:, 1]
    if view["kind"] == "pano":
        (a, b), (c, d) = view["lon"], view["lat"]
        lon, lat = np.radians(a + u * (b - a) + view["turn"]), np.radians(d - v * (d - c))
        return np.stack([np.sin(lon) * np.cos(lat), np.cos(lon) * np.cos(lat), np.sin(lat)], 1)
    t = 2 * np.tan(np.radians(view["fov"] / 2))
    s = 1 if view["kind"] == "up" else -1
    d = np.stack([(u - 0.5) * t, s * (v - 0.5) * t, np.full(len(u), float(s))], 1)
    return d / np.linalg.norm(d, axis=1)[:, None]


def resize_distance(p, scale):
    r = np.linalg.norm(p, axis=1)
    t = np.clip((r - NEAR_REAL[0]) / (NEAR_REAL[1] - NEAR_REAL[0]), 0, 1)
    return p * (1 + (scale - 1) * t * t * (3 - 2 * t))[:, None]


# --- the hall as a sheet through the distances -----------------------------------------------------------------------

def sheet(distance, tolerance, finest=1, coarse=16):
    """Quadtree over the distance picture: small cells where the distance jumps, big ones on plain walls.
    -> uv (n, 2), distance (n), triangles. Neighbouring cells of different size share their points, so no cracks."""
    H, W = distance.shape
    near = 1 / np.maximum(distance, 0.3)
    # Distance at the corners: the nearest of the four pixels around, so that an edge belongs to the thing in front.
    pad = np.pad(near, 1, mode="edge")
    corner = np.maximum.reduce([pad[:-1, :-1], pad[1:, :-1], pad[:-1, 1:], pad[1:, 1:]])
    cells = []

    def split(x, y, n):
        x1, y1 = min(x + n, W), min(y + n, H)
        if x >= W or y >= H:
            return
        c = corner[y:y1 + 1, x:x1 + 1]
        if n > (finest // 2 if c.max() > CLOSE else finest):
            u, v = np.linspace(0, 1, x1 - x + 1)[None], np.linspace(0, 1, y1 - y + 1)[:, None]
            flat = (c[0, 0] * (1 - u) + c[0, -1] * u) * (1 - v) + (c[-1, 0] * (1 - u) + c[-1, -1] * u) * v
            if np.abs(c - flat).max() > tolerance:
                h = n // 2
                for dx, dy in ((0, 0), (h, 0), (0, h), (h, h)):
                    split(x + dx, y + dy, h)
                return
        cells.append((x, y, x1, y1))

    for y in range(0, H, coarse):
        for x in range(0, W, coarse):
            split(x, y, coarse)
    used = np.zeros((H + 1, W + 1), bool)
    for x, y, x1, y1 in cells:
        used[[y, y, y1, y1], [x, x1, x, x1]] = True
    number = np.full((H + 1, W + 1), -1)
    gy, gx = np.nonzero(used)
    number[gy, gx] = np.arange(len(gy))
    uv, inv, tris = [np.stack([gx / W, gy / H], 1)], [corner[gy, gx]], []
    count = len(gy)
    for x, y, x1, y1 in cells:
        ring = [*number[y, x:x1], *number[y:y1, x1], *number[y1, x1:x:-1], *number[y1:y:-1, x]]
        ring = [i for i in ring if i >= 0]
        if len(ring) == 4:
            a, b, c, d = ring
            if abs(corner[y, x] - corner[y1, x1]) <= abs(corner[y, x1] - corner[y1, x]):
                tris += [(a, c, b), (a, d, c)]
            else:
                tris += [(a, d, b), (b, d, c)]
        else:  # a neighbour is finer: a fan from the middle
            uv.append([[(x + x1) / 2 / W, (y + y1) / 2 / H]])
            inv.append([corner[(y + y1) // 2, (x + x1) // 2]])
            tris += [(count, ring[(i + 1) % len(ring)], ring[i]) for i in range(len(ring))]
            count += 1
    return np.concatenate(uv), 1 / np.concatenate(inv), np.array(tris)


def trimmed(name, view, uv, tris):
    """Leaves out what a neighbouring picture shows better."""
    d = to_direction(view, uv)
    lat = np.degrees(np.arcsin(d[:, 2]))
    if name == "up":
        keep = (lat[tris] > 47.5).any(1)
    elif name == "down":
        keep = (lat[tris] < -45.5).any(1)
    elif name == "low":
        keep = (lat[tris] < -25.8).any(1)
    else:
        keep = np.ones(len(tris), bool)
    return tris[keep]


def refine(p, n, t, view, size, limit):
    """Halves the edges along which the picture would bend by more than `limit` texels between the corners."""
    p, n = np.asarray(p, float), np.asarray(n, float)
    for _ in range(6):
        e = np.sort(np.concatenate([t[:, [0, 1]], t[:, [1, 2]], t[:, [2, 0]]]), axis=1)
        e, where = np.unique(e, axis=0, return_inverse=True)
        a, b = to_uv(view, p[e[:, 0]]), to_uv(view, p[e[:, 1]])
        m = to_uv(view, (p[e[:, 0]] + p[e[:, 1]]) / 2)
        off = np.linalg.norm(((a + b) / 2 - m) * size, axis=1)
        cut = off > limit
        if not cut.any():
            break
        new = np.full(len(e), -1)
        new[cut] = len(p) + np.arange(cut.sum())
        p = np.concatenate([p, (p[e[cut, 0]] + p[e[cut, 1]]) / 2])
        n = np.concatenate([n, (n[e[cut, 0]] + n[e[cut, 1]]) / 2])
        w = new[where.reshape(3, -1).T]
        out = []
        for (i, j, k), (x, y, z) in zip(t, w):
            c = (x >= 0) + 2 * (y >= 0) + 4 * (z >= 0)
            if c == 0:
                out.append((i, j, k))
            elif c == 7:
                out += [(i, x, z), (x, j, y), (z, y, k), (x, y, z)]
            elif c in (1, 2, 4):
                a_, b_, c_, m_ = {1: (i, j, k, x), 2: (j, k, i, y), 4: (k, i, j, z)}[c]
                out += [(a_, m_, c_), (m_, b_, c_)]
            else:
                a_, b_, c_, m1, m2 = {3: (i, j, k, x, y), 6: (j, k, i, y, z), 5: (k, i, j, z, x)}[c]
                out += [(m1, b_, m2), (a_, m1, m2), (a_, m2, c_)]
        t = np.array(out)
    return p, n, t


# --- the packed scene -----------------------------------------------------------------------------------------------

def places(sizes):
    """Puts the pictures into the atlas, each as high up as it goes (skyline), in the best of many orders.
    -> {name: (x, y)}, height"""
    best = None
    rng = np.random.default_rng(1)
    names = sorted(sizes, key=lambda n: -sizes[n][1])
    for attempt in range(1500):
        sky, at = np.zeros(ATLAS_W // 8, int), {}
        for name in names if attempt == 0 else rng.permutation(names):
            w, h = sizes[name]
            n = -(-min(w + GAP, ATLAS_W) // 8)
            tops = np.lib.stride_tricks.sliding_window_view(sky, n).max(axis=1)
            i = int(np.argmin(tops))
            at[str(name)] = (i * 8, int(tops[i]))
            sky[i:i + n] = tops[i] + h + GAP
        if best is None or sky.max() < best[1]:
            best = at, sky.max()
    return best[0], int(-(-best[1] // 64) * 64)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("work", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument("--scale", type=float, default=0.75)
    p.add_argument("--screen-deg", type=float, default=70.0, help="width of a 16:9 film as the eye sees it, 60 to 70")
    p.add_argument("--house", type=float, default=0.8, help="brightness of the house light picture")
    p.add_argument("--screen", type=float, default=1.5, help="how much of the film's light the hall gets, 1 = as rendered")
    p.add_argument("--film", type=float, default=1.8, help="brightness of the hall while the film runs")
    p.add_argument("--tolerance", type=float, default=0.004, help="accuracy of the hall's distances, 1/metre")
    p.add_argument("--geometry-only", action="store_true", help="keep the textures that are there (new scale)")
    a = p.parse_args()
    if not 60 <= a.screen_deg <= 70:
        p.error("--screen-deg: 60 to 70; the hall has no room for more")
    a.out.mkdir(parents=True, exist_ok=True)
    sizes = {n: v["size"] for n, v in VIEWS.items()}
    at, atlas_h = places(sizes)
    print(f"atlas {ATLAS_W}x{atlas_h}")
    scale_file = a.work / "light_scale.npy"

    if not a.geometry_only:
        film, house, screen, tint = (np.zeros((atlas_h, ATLAS_W, 3), np.float32) for _ in range(4))
        filled = np.zeros((atlas_h, ATLAS_W), bool)
        for name, (x, y) in at.items():
            w, h = sizes[name]
            f, l, s = prepare(a.work, name)
            box = (slice(y, y + h), slice(x, x + w))
            film[box], house[box], screen[box], tint[box] = f * a.film, l * a.house, s * a.screen, tint_of(l, s)
            filled[box] = True
        for m in (film, house, screen, tint):
            m[:] = bleed(m, filled)
        # Half size for the tint; divide by what the headset will read there.
        small = tint.reshape(atlas_h // 2, 2, ATLAS_W // 2, 2, 3).mean(axis=(1, 3))
        big = np.stack([np.clip(ndimage.zoom(small[..., c], 2, order=1, mode="nearest", grid_mode=True), 0.02, 1) for c in range(3)], 2)
        film, house = film / big, house / big
        mask = (screen * big).sum(2) / (big * big).sum(2)
        scales = np.array([np.percentile(film, 99.9), np.percentile(house, 99.95), np.percentile(mask, 99.9)]) * 1.02
        np.save(scale_file, scales)
        print("light scales", scales.round(4))
        rgba = lambda rgb, alpha=None: np.dstack([ec.to_bytes(rgb), np.full(rgb.shape[:2], 255, np.uint8) if alpha is None else alpha])
        ec.write_ntex(a.out / "albedo0.ntex", rgba(ec.srgb(small)), True, 8, 5)
        # 8x8 blocks on a picture enlarged by FINE: half the bytes of 4x4 blocks at nearly the same sharpness (macOS knows no
        # sizes between). The dark film map is made smaller instead.
        ec.write_ntex(a.out / "light_house.ntex", resized(rgba(ec.srgb(house / scales[1])), FINE), True, 8, 4)
        ec.write_ntex(a.out / "light_film.ntex", resized(rgba(ec.srgb(film / scales[0]), ec.to_bytes(FLOOR + (1 - FLOOR) * np.sqrt(np.clip(mask / scales[2], 0, 1)))), COARSE), True, 8, 4)
        Image.fromarray(ec.to_bytes(ec.srgb(house * big))[::2, ::2]).save(a.work / "atlas_house.png")

    # One material; its copies only split the draws by height, so that the parts out of view can be skipped.
    scene = ec.Scene(materials=[ec.Material(n, texture="albedo0.ntex") for n in ("seats", "low", "middle", "high")], light_scale=tuple(np.load(scale_file)), screen_floor=FLOOR, light_bias=LIGHT_BIAS, foveation=FOVEATION, repeat={"albedo0.ntex": False})
    total = {}

    def put(name, points, normals, tris, uv):
        """Blender space -> scene space, position in the picture -> in the atlas."""
        w, h = sizes[name]
        x, y = at[name]
        uv = np.clip(uv, 0.5 / np.array([w, h]), 1 - 0.5 / np.array([w, h]))
        uv = (uv * (w, h) + (x, y)) / (ATLAS_W, atlas_h)
        q = resize_distance(points, a.scale)
        turn = lambda v: np.stack([v[:, 0], v[:, 2], -v[:, 1]], 1).astype(np.float32)
        up = np.degrees(np.arctan2(points[tris][:, :, 2].mean(1), np.linalg.norm(points[tris][:, :, :2].mean(1), axis=1)))
        part = np.full(len(tris), 0) if VIEWS[name]["layer"] != "hall" else 1 + (up > -12) + (up > 30)
        for i in np.unique(part):
            scene.meshes.append(ec.Mesh(int(i), turn(q), turn(normals), uv.astype(np.float32), uv.astype(np.float32), tris[part == i]))
        total[name] = len(tris)

    for name, view in VIEWS.items():
        if view["layer"] != "hall":
            continue
        d = load(a.work, name, "depth")[..., 0]
        d = np.where(d <= 0.05, 20.0, d)
        uv, r, t = sheet(d, a.tolerance if name in ("front", "left", "right") else 3 * a.tolerance, 2 if name in ("front", "left", "right") else 4)
        t = trimmed(name, view, uv, t)
        points = to_direction(view, uv) * r[:, None]
        put(name, points, -points / r[:, None], t, uv)

    seats = np.load(a.work / "near_seats.npz")
    for group, (front, rear) in {"near_a": ("a", "a_rear"), "near_b": ("b", "b_rear"), "near_c": ("c", None), "near_d": ("d", None)}.items():
        v, n, t = (seats[f"{group}_{k}"] for k in "vnt")
        behind = v[t][:, :, 1].mean(1) < 0 if rear else np.zeros(len(t), bool)
        for name, some in ((front, t[~behind]), (rear, t[behind])):
            if name is None or not len(some):
                continue
            points, normals, tris = refine(v, n, some, VIEWS[name], np.array(sizes[name]), 1.25 if name in "abc" else 2.5)
            put(name, points, normals, tris, to_uv(VIEWS[name], points))
    print("triangles", total)
    # finish() may warn about points before the film: it takes the screen for flat, here they are the cloth behind its bent edges.
    s = a.scale
    high = min(SCREEN_H, film_size(a.screen_deg)[1])
    screen = [round(v * s, 4) for v in (SCREEN_Z, SCREEN_D, SCREEN_W, high)]
    ec.finish(a.out, scene, 0.45, (*screen, SCREEN_CURVE), LICENCE)
    print('EnvironmentSpec("grand_theater", centerYM = {:g}f, distanceM = {:g}f, maxWidthM = {:g}f, maxHeightM = {:g}f, curvature = {:g}f)'
          .format(*screen, SCREEN_CURVE))


if __name__ == "__main__":
    main()
