// Camp: the sky, a cube around the viewer (drawn last of the opaque things, so only where nothing else is).
layout(location = 0) in vec3 aDir;
out highp vec3 vDir;
void main() {
    vDir = aDir;
    vec4 p = ENV_VIEW_PROJ * vec4(ENV_EYE + aDir * 50.0, 1.0);
    gl_Position = vec4(p.xy, p.w * 0.99999, p.w);
}
