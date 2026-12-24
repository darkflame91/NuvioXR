// Camp: flames as flat shapes, three layers of colour per tongue, always turned to the viewer.
layout(location = 0) in vec3 aBase;
layout(location = 1) in vec2 aSize;      // height, half width
layout(location = 2) in vec4 aShape;     // side 0..1, height 0..1, layer 0..2 (of 255), phase 0..1
uniform highp float uTime;
uniform float uFire;
out highp vec3 vColor;

void main() {
    float side = aShape.x * 2.0 - 1.0, t = aShape.y, layer = floor(aShape.z * 255.0 + 0.5), phase = aShape.w * 30.0;
    float grow = uFire * (0.88 + 0.12 * sin(uTime * 5.1 + phase) + 0.07 * sin(uTime * 9.7 + phase * 2.0));
    float height = aSize.x * grow;
    // Drop shape: round foot, longest curve in the lower third, thin tip.
    float width = aSize.y * mix(0.45, 1.0, smoothstep(0.0, 0.7, uFire)) * pow(max(sin(3.14159 * pow(t, 0.62)), 0.0), 0.85) * (1.0 - 0.35 * t);
    float bend = (sin(t * 4.2 - uTime * 6.2 + phase) * 0.55 + sin(t * 7.5 - uTime * 9.1 + phase * 1.7) * 0.25) * t * t * 0.13 * grow;
    vec3 toEye = ENV_EYE - aBase;
    vec3 right = normalize(vec3(toEye.z, 0.0, -toEye.x));
    vec3 p = aBase + right * (side * width + bend) + vec3(0.0, height * t, 0.0);
    if (uFire < 0.02) p = aBase;
    gl_Position = ENV_VIEW_PROJ * vec4(p, 1.0);
    vec3 outer = mix(vec3(0.86, 0.16, 0.025), vec3(0.62, 0.075, 0.02), t);
    vec3 middle = mix(vec3(1.0, 0.44, 0.06), vec3(0.95, 0.27, 0.03), t);
    vec3 inner = mix(vec3(1.0, 0.82, 0.38), vec3(1.0, 0.62, 0.16), t);
    vColor = (layer < 0.5 ? outer : (layer < 1.5 ? middle : inner)) * mix(0.35, 1.0, smoothstep(0.0, 0.5, uFire));
}
