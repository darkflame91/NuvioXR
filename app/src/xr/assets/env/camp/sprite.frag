// Camp: see sprite.vert. Added to what is there.
in highp vec2 vCorner;
in mediump vec4 vColor;
out vec4 fragColor;
void main() {
    highp float r2 = dot(vCorner, vCorner);
    if (r2 >= 1.0) discard;
    mediump float fade = (1.0 - r2) * (1.0 - r2);
    mediump float a;
    if (vColor.a < 0.5) a = exp(-4.5 * r2) - 0.0111;                      // the quad ends at 3 standard deviations
    else if (vColor.a < 1.5) a = 1.15 * exp(-72.0 * r2) + 0.20 * fade * fade * fade;   // light at 12, soft halo
    else a = fade * 0.10;
    highp vec3 c = vColor.rgb * a;
    fragColor = vec4(max(c + (EnvDither(c) - c) * step(0.0002, c), 0.0), 1.0);
}
