// Camp: still water. It mirrors the sky, the hills and the wood (from a small skyline texture) and draws the moon's path as
// flat dashes. Up to three rings of ripples.
in highp vec3 vPos;
in highp vec3 vEye;
uniform float uExposure;
uniform highp float uDrift;          // very slow
uniform highp sampler2D uHorizon;    // x: wood, y: hills; tangent of the mirrored height per azimuth
uniform highp vec4 uRipple[3];       // x, z, age, strength
uniform highp vec2 uMoonAngles;      // azimuth (radians), tangent of the elevation
uniform float uPath;                 // 1 inside the shore line, 0 under the bank: the moon's path stops at the shore
uniform highp vec2 uPathEnd;         // the path fades out between these two slopes, before the near shore
out vec4 fragColor;

void main() {
    highp vec3 d = vPos - vEye;
    highp float flatDist = length(d.xz);
    highp float slope = -d.y / flatDist;            // tangent of the angle below the horizon = of the mirrored height
    highp float az = atan(d.x, -d.z);

    // Rings.
    highp float ring = 0.0;
    for (int i = 0; i < 3; ++i) {
        highp vec4 r = uRipple[i];
        highp float q = length(vPos.xz - r.xy) - r.z * 0.42;
        highp float a = q * 5.5, b = (q + 0.45) * 5.5, c = (q + 0.9) * 5.5;
        ring += r.w * (exp(-a * a) + 0.6 * exp(-b * b) + 0.3 * exp(-c * c));
    }
    // Lazy, wide unevenness that bends the mirror image: long flat waves, finer towards the horizon.
    highp float lg = log2(flatDist);
    highp float wave = sin(lg * 34.0 + az * 9.0 + uDrift) * 0.6 + sin(lg * 71.0 - az * 23.0 - uDrift * 1.3) * 0.4;
    highp float mirrored = slope + wave * 0.006 + ring * 0.02;
    highp float mirrorAz = az + wave * 0.0022;

    highp vec3 dir = normalize(vec3(d.x, flatDist * mirrored, d.z));
    highp vec3 sky = skyColor(dir);
    highp vec2 h = texture(uHorizon, vec2(mirrorAz * 0.15915494 + 0.5, 0.5)).xy;
    highp vec3 c = sky;
    c = mix(c, vec3(0.0165, 0.0420, 0.0760), 1.0 - smoothstep(h.y - 0.006, h.y + 0.006, mirrored));
    highp float wood = 1.0 - smoothstep(h.x - 0.008, h.x + 0.008, mirrored);
    c = mix(c, vec3(0.0048, 0.0150, 0.0250), wood * 0.88);
    // Deeper and darker where one looks down into it.
    highp float deep = smoothstep(0.10, 0.55, slope);
    c = mix(c * 0.86, vec3(0.0045, 0.0155, 0.0290), deep * 0.72);

    // The moon's path: dashes that get longer near the mirrored moon and end softly to both sides.
    highp float off = az - uMoonAngles.x;
    highp float along = (slope - uMoonAngles.y) / uMoonAngles.y;           // -1 horizon, 0 mirrored moon, > 0 nearer
    highp float reach = 0.046 * exp(-along * along * 2.2) + 0.007;
    highp float rows = lg * 11.0;
    highp float row = floor(rows), inRow = abs(fract(rows) - 0.5) * 2.0;
    highp float r1 = fract(sin(row * 12.9898) * 43758.547), r2 = fract(r1 * 57.31), r3 = fract(r1 * 113.7);
    // Two dashes of unequal length per row, each a flat lens; now and then a row stays empty at the ends of the path.
    highp float a1 = (off - (r1 - 0.5) * reach * 0.8) / (reach * (0.45 + 0.55 * r2));
    highp float a2 = (off - (r2 - 0.5) * reach * 2.6) / (reach * (0.12 + 0.30 * r3));
    highp float thick = 1.6 + 2.2 * r3;
    highp float shape = max(1.0 - a1 * a1 - inRow * inRow * thick, 0.8 - a2 * a2 - inRow * inRow * thick * 1.6);
    highp float edge = clamp(fwidth(shape), 0.02, 0.6);
    highp float dash = smoothstep(0.0, edge * 1.5, shape) * smoothstep(0.05, 0.10, slope) * step(0.16 * abs(along) * 2.0, r2) * uPath * (1.0 - smoothstep(uPathEnd.x, uPathEnd.y, slope));
    c += vec3(0.31, 0.30, 0.24) * dash * (0.25 + 0.75 * exp(-along * along * 1.6)) * (1.0 - 0.2 * wood);
    c += vec3(0.060, 0.105, 0.120) * ring;

    fragColor = finish(c * uExposure);
}
