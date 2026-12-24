// Camp: colour of the night sky in a direction (unit vector, scene space). Used by the sky and by the lake's mirror image.
uniform highp vec3 uMoonDir;

highp vec3 skyColor(highp vec3 dir) {
    highp float up = max(dir.y, 0.0);
    // Three soft washes: dusky teal at the hills, blue, then deep indigo overhead.
    highp vec3 low = vec3(0.0420, 0.1010, 0.1650);
    highp vec3 mid = vec3(0.0128, 0.0335, 0.0800);
    highp vec3 top = vec3(0.0042, 0.0092, 0.0300);
    highp vec3 c = mix(low, mid, smoothstep(0.02, 0.36, up));
    c = mix(c, top, smoothstep(0.22, 0.88, up));
    // The moon's side is a little warmer and lighter; three nested glows instead of one sharp halo.
    highp float m = max(dot(dir, uMoonDir), 0.0);
    highp float m2 = m * m, m8 = m2 * m2 * m2 * m2;
    highp float m64 = m8 * m8; m64 = m64 * m64; m64 = m64 * m64;
    highp float m512 = m64 * m64; m512 = m512 * m512; m512 = m512 * m512;
    c += vec3(0.0100, 0.0215, 0.0270) * m8 + vec3(0.0190, 0.0290, 0.0300) * m64 + vec3(0.0420, 0.0480, 0.0400) * m512;
    return c;
}
