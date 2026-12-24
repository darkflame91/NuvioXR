// Camp: small lights that are added to the picture: stars, sparks, fireflies, the fire's glow.
layout(location = 0) in vec3 aPos;
layout(location = 1) in float aSize;
layout(location = 2) in vec2 aCorner;
layout(location = 3) in uvec2 aKind;     // kind, id
layout(location = 4) in vec4 aColor;
layout(location = 5) in float aPhase;
uniform highp float uTime;
uniform float uExposure;
uniform float uFire;
uniform vec2 uTwinkle[4];                // star id, amount
uniform vec4 uFirefly[2];                // position, glow
out mediump vec2 vCorner;
out mediump vec4 vColor;                 // linear; a: shape (0 dot, 1 dot with halo, 2 wide glow)

vec3 toLin(vec3 c) { return c * c * (c * 0.305306011 + 0.682171111) + c * 0.012522878; }

void main() {
    vec3 p = aPos;
    float size = aSize;
    float bright = aColor.a;
    float shape = 0.0;
    int kind = int(aKind.x), id = int(aKind.y);
    if (kind == 0) {
        float t = 0.0;
        for (int i = 0; i < 4; ++i) {
            if (abs(uTwinkle[i].x - float(id)) < 0.5) t = uTwinkle[i].y;
        }
        if (id == 255) t = 0.0;
        bright *= (0.62 + 0.75 * t) * (0.35 + 0.65 * uExposure) * smoothstep(0.10, 0.42, p.y * 0.01);
        size *= 1.0 + 0.45 * t;
        p += ENV_EYE;
    } else if (kind == 1) {
        float life = fract(uTime * (0.23 + 0.11 * aPhase) + aPhase * 7.0);
        float turn = aPhase * 40.0 + life * 3.0;
        p += vec3(sin(turn) * 0.13 * life, life * (0.7 + 0.5 * aPhase), cos(turn * 1.3) * 0.13 * life);
        bright *= uFire * uFire * smoothstep(0.0, 0.1, life) * (1.0 - smoothstep(0.35, 1.0, life));
        size *= 1.0 - 0.5 * life;
    } else if (kind == 2) {
        vec4 fly = uFirefly[id];
        p = fly.xyz;
        bright = fly.w;
        size *= 0.75 + 0.05 * length(p);
        shape = 1.0;
    } else if (kind == 4) {
        bright *= uExposure;
        p += ENV_EYE;
    } else {
        bright *= uFire;
        shape = 2.0;
    }
    vec3 forward = normalize(p - ENV_EYE);
    vec3 right = normalize(vec3(-forward.z, 0.0001, forward.x));
    vec3 up = cross(right, forward);
    if (bright <= 0.001 && kind != 4) size = 0.0;
    vec4 clip = ENV_VIEW_PROJ * vec4(p + (right * aCorner.x + up * aCorner.y) * size, 1.0);
    if (kind == 0 || kind == 4) clip.z = clip.w * 0.99998;
    gl_Position = clip;
    vCorner = aCorner;
    vColor = vec4(toLin(aColor.rgb) * bright, shape);
}
