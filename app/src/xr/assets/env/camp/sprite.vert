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
uniform vec4 uFirefly[8];                // position, glow
out highp vec2 vCorner;
out mediump vec4 vColor;                 // linear; a: shape (0 light, 1 light with halo, 2 wide glow)

vec3 toLin(vec3 c) { return c * c * (c * 0.305306011 + 0.682171111) + c * 0.012522878; }

// Lights are Gaussians. One that is narrower than about a pixel of the eye buffer (1.7 mrad in the middle at 0.9 of the
// recommended size) falls between the pixels and flickers with every movement of the head, and MSAA does not help, as it
// only smooths the edges of triangles. So: never narrower than this, and the brightness goes down as the area goes up.
// Towards the edge of the view foveation makes the pixels two to four times as large; there the lights get wider.
const float kNarrowest = 0.0016;         // radians, standard deviation
float narrowest(vec3 toLight, float w) {
    return kNarrowest * (1.0 + 0.25 * smoothstep(0.09, 0.30, 1.0 - w / length(toLight)));
}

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
        bright *= (0.62 + 1.1 * t) * (0.35 + 0.65 * uExposure) * smoothstep(0.10, 0.42, p.y * 0.01);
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
        shape = 1.0;
    } else if (kind == 4) {
        bright *= uExposure;
        p += ENV_EYE;
    } else {
        bright *= uFire;
        shape = 2.0;
    }
    if (kind <= 2) {
        // `size` was the radius of the light; from here on it is the half width of the quad: 3 standard deviations.
        vec3 toLight = p - ENV_EYE;
        float away = length(toLight);
        float least = narrowest(toLight, (ENV_VIEW_PROJ * vec4(p, 1.0)).w) * away;
        // Fireflies are wider and do not fade with distance: they are there to be noticed.
        float wide = max(size, kind == 2 ? 1.35 * least : least);
        if (kind != 2) bright *= size * size / (wide * wide);
        size = wide * (kind == 2 ? 12.0 : 3.0);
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
