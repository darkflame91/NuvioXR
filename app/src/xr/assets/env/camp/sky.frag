// Camp: sky gradient, moon glow, the crescent.
in highp vec3 vDir;
uniform float uExposure;
uniform highp vec3 uMoonRight;   // the crescent's own axes, scaled: 1 = the moon's radius
uniform highp vec3 uMoonUp;
out vec4 fragColor;
void main() {
    highp vec3 dir = normalize(vDir);
    highp vec3 c = skyColor(dir) * uExposure;
    highp vec2 q = vec2(dot(dir, uMoonRight), dot(dir, uMoonUp));
    // The width must be taken outside the branch: at its edge the neighbour pixels have no value to differ from.
    highp float disc = length(q);
    highp float w = fwidth(disc) * 0.75;
    if (dot(dir, uMoonDir) > 0.99 && disc < 1.18) {
        // A disc minus a shifted disc; edges one pixel soft.
        highp float bite = length(q - vec2(-0.42, 0.10)) / 0.86;
        highp float lit = (1.0 - smoothstep(1.0 - w, 1.0 + w, disc)) * smoothstep(1.0 - w, 1.0 + w, bite);
        highp vec3 cream = mix(vec3(0.80, 0.70, 0.50), vec3(0.95, 0.88, 0.70), smoothstep(-0.9, 0.9, q.x - q.y));
        highp float shade = (1.0 - smoothstep(1.0 - w, 1.0 + w, disc)) * (1.0 - lit);
        c = mix(c, c * 0.93, shade);
        c = mix(c, cream * mix(0.25, 0.95, uExposure), lit);
    }
    fragColor = finish(c);
}
