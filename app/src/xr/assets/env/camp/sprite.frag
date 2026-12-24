// Camp: see sprite.vert. Added to what is there.
in mediump vec2 vCorner;
in mediump vec4 vColor;
out vec4 fragColor;
void main() {
    mediump float r2 = dot(vCorner, vCorner);
    if (r2 >= 1.0) discard;
    mediump float fade = (1.0 - r2) * (1.0 - r2);
    mediump float a;
    if (vColor.a < 0.5) a = smoothstep(0.0, 0.55, 1.0 - r2);
    else if (vColor.a < 1.5) a = fade * fade * 0.30 + (1.0 - smoothstep(0.012, 0.030, r2)) * 0.9;
    else a = fade * 0.10;
    highp vec3 c = vColor.rgb * a;
    fragColor = vec4(max(c + (EnvDither(c) - c) * step(0.0002, c), 0.0), 1.0);
}
