// Camp: the lake's surface.
layout(location = 0) in vec3 aPos;
out highp vec3 vPos;
out highp vec3 vEye;
void main() {
    vPos = aPos;
    vEye = ENV_EYE;
    gl_Position = ENV_VIEW_PROJ * vec4(aPos, 1.0);
}
