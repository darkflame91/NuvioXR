"""Grand theater (P7.5): sizes shared by the scripts, metres at scale 1. Eye = origin, y = towards the screen, z = up."""

import math

import numpy as np

# The largest film area the hall has room for. Width, 74 degrees = the opening between the curtains (2.39:1);
# height = a 16:9 film 70 degrees wide. grand_pack.py --screen-deg makes the 16:9 film smaller, --scale all of it.
SCREEN_W, SCREEN_H, SCREEN_D, SCREEN_Z, SCREEN_CURVE = 21.0, 11.14, 15.0, 1.87, 0.3
UP = 1.1  # how much higher everything above the screen sits than in the first design (63 degrees)

STAGE_Z, STAGE_Y = -4.0, 11.2           # stage floor, its front edge in the middle
ARCH_X, ARCH_Z, ARCH_Y = 12.4, 8.0 + UP, 12.8  # half width and top of the opening, plane of the arch
CURTAIN_X, CURTAIN_Y = 10.38, 13.75       # inner edge and plane of the drawn curtains
WALL_X, SPLAY_Y, REAR_Y = 16.0, 2.0, -8.0  # side walls; from SPLAY_Y on they run in towards the arch
CORNICE_Z, CEILING_Z = 9.75 + UP, 11.6 + UP
DOME = (0.0, 6.0, 8.2, 5.2, 1.9)          # centre x y, radii, height
COFFER = 1.9
CHANDELIER = (0.0, 6.2, 8.3 + UP, 1.15)        # x y z of its ring, size
BALCONY_Y, BALCONY_Z = -4.6, 3.2

ROW_PITCH, SEAT_PITCH = 1.05, 0.62
FRONT_ROWS, BACK_ROWS = 9, -5
AISLE_X = (5.40, 6.55)
NEAR, NEAR_FINE = 5.0, 2.7                # seats closer than this get their own triangles / the finer ones


def film_size(deg):
    """Width (along the curve) and height of a 16:9 film that the eye sees `deg` degrees wide."""
    r = SCREEN_D / SCREEN_CURVE
    a = np.linspace(0, 0.4, 100001)
    seen = np.arctan2(r * np.sin(a), SCREEN_D - r + r * np.cos(a))
    w = 2 * r * float(np.interp(math.radians(deg / 2), seen, a))
    return w, w * 9 / 16


def row_y(n):
    """Rear foot of the seats in row n; row 0 = the viewer's."""
    return -0.30 + ROW_PITCH * n


def row_floor(n):
    return -1.2 - (0.38 * n if n > 0 else 0.16 * n)


def row_bend(x):
    return np.asarray(x) ** 2 / 90.0


def row_slope(x):
    return np.asarray(x) / 45.0


def seat_xs(row):
    middle = [SEAT_PITCH * i for i in range(-8, 9)]
    if row > FRONT_ROWS - 2:
        return middle
    side = [AISLE_X[1] + 0.33 + SEAT_PITCH * i for i in range(12)]
    return [-x for x in side[::-1]] + middle + side


def near_group(row, x, y):
    """The picture layer of a near seat: two seats of one layer never stand behind each other; None = part of the hall."""
    if math.hypot(x, y) > NEAR or abs(x) > AISLE_X[0]:
        return None
    if row == 0 and abs(x) < 0.01:
        return "near_c"
    if row == 0:
        return "near_d"
    return "near_a" if row % 2 else "near_b"
