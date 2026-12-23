// P5.1 VR projections (D88, ARCHITECTURE-render.md 3.10): GLSL ES 3.00 fragment code of the reprojection copy shaders
// (quad_renderer.cpp, only with NUVIO_REPROJECT defined). The copy pass redraws fisheye / cubemap / EAC pictures as an
// equirectangular picture, once per video frame, which the compositor shows as an XrCompositionLayerEquirect2KHR.
//
// TWIN: com.nuvio.xr.runtime.math.VrProjectionMath (Kotlin, VrProjectionTest) has the same formulas; change both.
//
// uProj = (VrProjection.nativeValue, horizontal angle of the output picture (rad), fisheye field of view (rad), -)
// uEyeU / uEyeV / uEyeO: eye-picture UV (v = 0 at the bottom) -> texture UV (source rect and SurfaceTexture transform)
// uEyeTexel = half a source texel in eye-picture UV
// vFisheye (from the vertex grid) = (eye-picture u, v, angle from the centre / (fov / 2)), fisheye only
R"GLSL(
uniform highp vec4 uProj;
uniform highp vec2 uEyeU;
uniform highp vec2 uEyeV;
uniform highp vec2 uEyeO;
uniform highp vec2 uEyeTexel;
in highp vec3 vFisheye;
highp float gMask = 1.0;

const highp float VR_PI = 3.14159265358979;

// View direction of a point of the output picture: x right, y up, z forward.
highp vec3 vrDirection(highp vec2 p) {
    highp float lon = (p.x - 0.5) * uProj.y;
    highp float lat = (p.y - 0.5) * VR_PI;
    return vec3(sin(lon) * cos(lat), sin(lat), cos(lon) * cos(lat));
}

// Cube layouts. st = position on the face in the frame, -1..1 (t down); cell = column and row (from the top).
highp vec2 vrCubeUv(highp vec3 d, int kind) {
    highp vec3 a = abs(d);
    highp vec2 st;
    int face;  // 0 right, 1 left, 2 up, 3 down, 4 front, 5 back
    if (a.x >= a.y && a.x >= a.z) {
        face = d.x > 0.0 ? 0 : 1;
        st = vec2(d.x > 0.0 ? -d.z : d.z, -d.y) / a.x;
    } else if (a.y >= a.z) {
        face = d.y > 0.0 ? 2 : 3;
        st = vec2(d.x, d.y > 0.0 ? d.z : -d.z) / a.y;
    } else {
        face = d.z > 0.0 ? 4 : 5;
        st = vec2(d.z > 0.0 ? d.x : -d.x, -d.y) / a.z;
    }
    highp vec2 cells = vec2(3.0, 2.0);
    highp vec2 cell;
    if (kind == 7) {  // EAC: left front right / down back up, the bottom row turned; equal angles instead of tangents
        cell = face == 1 ? vec2(0.0, 0.0) : face == 4 ? vec2(1.0, 0.0) : face == 0 ? vec2(2.0, 0.0)
             : face == 3 ? vec2(0.0, 1.0) : face == 5 ? vec2(1.0, 1.0) : vec2(2.0, 1.0);
        if (face == 3 || face == 2) st = vec2(st.y, -st.x);
        else if (face == 5) st = vec2(-st.y, st.x);
        st = atan(st) * (4.0 / VR_PI);
    } else if (kind == 6) {  // 6x1: right left up down front back
        cells = vec2(6.0, 1.0);
        cell = vec2(float(face), 0.0);
    } else {  // 3x2: right left up / down front back
        cell = vec2(float(face - (face / 3) * 3), float(face / 3));
    }
    // Keep half a texel away from the neighbouring faces, which are not neighbours on the sphere.
    highp vec2 half_ = uEyeTexel * cells;
    highp vec2 f = clamp(st * 0.5 + 0.5, half_, 1.0 - half_);
    highp vec2 uv = (cell + f) / cells;
    return vec2(uv.x, 1.0 - uv.y);
}

highp vec2 synthUv() {
    highp vec2 e;
    if (uProj.x < 4.5) {
        e = vFisheye.xy;
        gMask = 1.0 - smoothstep(0.996, 1.0, vFisheye.z);  // outside the image circle: transparent (black)
    } else {
        e = vrCubeUv(vrDirection(vLocal), int(uProj.x + 0.5));
    }
    return uEyeO + uEyeU * e.x + uEyeV * e.y;
}
)GLSL"
