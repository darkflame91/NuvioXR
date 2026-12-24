// Camp: all solid things. Moonlight is in the vertex colours; the fire and the film add their light here, per vertex.
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec4 aNormal;   // w: sway phase
layout(location = 2) in vec4 aColor;    // sRGB; a: own glow
layout(location = 3) in vec4 aAlbedo;   // sRGB; a: sway
uniform float uExposure;
uniform float uEmber;
uniform vec4 uWind;          // xyz: metres of sway for aAlbedo.a = 1; w: turn of the slow swing
uniform vec3 uFirePos;
uniform vec3 uFireLight;
uniform vec4 uScreenRect;    // centre x, y; half width, half height of the film
uniform float uScreenZ;
uniform vec3 uScreenLight;
uniform vec3 uClothBleed;    // the cloth only: light that spreads in the fabric around the picture
out highp vec3 vColor;

vec3 toLin(vec3 c) { return c * c * (c * 0.305306011 + 0.682171111) + c * 0.012522878; }

void main() {
    float swing = 0.65 + 0.35 * sin(uWind.w + aNormal.w * 12.566);
    vec3 p = aPos + uWind.xyz * (aAlbedo.a * swing);
    gl_Position = ENV_VIEW_PROJ * vec4(p, 1.0);

    vec3 n = aNormal.xyz;
    vec3 base = toLin(aColor.rgb);
    vec3 albedo = toLin(aAlbedo.rgb);

    vec3 toFire = uFirePos - p;
    float fireD2 = dot(toFire, toFire);
    float fire = clamp(dot(n, toFire) * inversesqrt(fireD2) * 0.72 + 0.28, 0.0, 1.0) / (0.55 + fireD2 * 0.8);

    // The film as a soft area light: from its nearest point, only to its front side.
    vec3 q = vec3(clamp(p.x, uScreenRect.x - uScreenRect.z, uScreenRect.x + uScreenRect.z),
                  clamp(p.y, uScreenRect.y - uScreenRect.w * 0.6, uScreenRect.y + uScreenRect.w * 0.6), uScreenZ);
    vec3 toFilm = q - p;
    float filmD2 = dot(toFilm, toFilm) + 0.01;
    float inv = inversesqrt(filmD2);
    float film = max(-toFilm.z * inv, 0.0) * clamp(dot(n, toFilm) * inv * 0.6 + 0.4, 0.0, 1.0) / (1.0 + 0.22 * filmD2);

    vec2 out2 = max(abs(p.xy - uScreenRect.xy) - uScreenRect.zw, 0.0);
    float bleed = exp(-6.0 * length(out2));

    vColor = base * mix(uExposure, uEmber, aColor.a)
           + albedo * (uFireLight * fire + uScreenLight * film + uClothBleed * bleed);
}
