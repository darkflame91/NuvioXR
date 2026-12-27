"""Grand theater (P7.5): the pictures taken from the seated eye. lon: degrees right of the screen, lat: up.
pano = equal steps of angle (longitude, latitude); up / down = ordinary square picture straight up / down.
Neighbours overlap; `lat`/`lon` limits of the hall's surface that each one paints are in "use" (default: all)."""

STATES = ("film", "house", "screen")


def pano(layer, lon, lat, density, turn=0):
    size = tuple(int(round((b - a) * density / 8)) * 8 for a, b in (lon, lat))
    return {"kind": "pano", "layer": layer, "lon": lon, "lat": lat, "size": size, "turn": turn}


VIEWS = {
    "front": pano("hall", (-52, 52), (-28, 49), 21),
    "left": pano("hall", (-41, 41), (-30, 49), 21, -91),
    "right": pano("hall", (-41, 41), (-30, 49), 21, 91),
    "rear": pano("hall", (-51, 51), (-26, 49), 10, 180),
    "up": {"kind": "up", "layer": "hall", "fov": 88, "size": (1408, 1408)},
    "low": pano("hall", (-180, 180), (-47, -25), 9),
    "down": {"kind": "down", "layer": "hall", "fov": 94, "size": (640, 640)},
    "a": pano("near_a", (-82, 82), (-68, -14), 17),
    "b": pano("near_b", (-80, 80), (-52, -12), 17),
    "a_rear": pano("near_a", (-86, 86), (-56, 18), 8, 180),
    "b_rear": pano("near_b", (-75, 75), (-36, 20), 8, 180),
    "c": {"kind": "down", "layer": "near_c", "fov": 114, "size": (1536, 1536)},
    "d": pano("near_d", (-140, 140), (-74, -6), 8.5),
}
print(sum(v["size"][0] * v["size"][1] for v in VIEWS.values()) / 2 ** 20, "million texels") if __name__ == "__main__" else None
