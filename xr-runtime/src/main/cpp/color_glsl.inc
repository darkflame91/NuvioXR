// P2.2 colour pipeline: GLSL ES 3.00 fragment code included by the external-texture shaders (quad_renderer.cpp).
//
// TWIN: com.nuvio.xr.runtime.color.ColorMath (Kotlin) implements the same functions with the same constants and is
// what the JVM tests check against BT.2100 / ST 2084 / BT.2390 reference values. ColorGlslParityTest reads this file
// and fails if any `const` below differs from ColorMath.GLSL_CONSTANTS or if a function listed there is missing here.
// Change both files together.
//
// Uniform layout (filled from ColorMath.uniforms, 24 floats, see ExternalTexture::color in quad_renderer.h):
//   uColorMode = (transfer 0 SDR / 1 PQ / 2 HLG, tone map 0 off / 1 clip / 2 bt2390 / 3 hable,
//                 gamut 0 clamp / 1 soft / 2 hard, YUV sampling 0 implicit / 1 GL_EXT_YUV_target)
//   uTone0 = (source peak nits, target peak nits, source peak PQ, target peak PQ)
//   uTone1 = (BT.2390 knee start KS, Hable 1 / f(exposure * white), convert BT.2020 -> BT.709 (1/0; also picks the HLG OOTF luma), video source flag (native side only; not read by the shader))
//   uYuvOffset, uYuvMatrix: Y'CbCr (normalized codes) -> non-linear R'G'B' (only with GL_EXT_YUV_target)
R"GLSL(
const highp float PQ_M1 = 0.1593017578125;
const highp float PQ_M2 = 78.84375;
const highp float PQ_C1 = 0.8359375;
const highp float PQ_C2 = 18.8515625;
const highp float PQ_C3 = 18.6875;
const highp float PQ_MAX_NITS = 10000.0;
const highp float HLG_A = 0.17883277;
const highp float HLG_B = 0.28466892;
const highp float HLG_C = 0.55991073;
const highp float HLG_PEAK_NITS = 1000.0;
const highp float HLG_GAMMA = 1.2;
const highp float HABLE_A = 0.15;
const highp float HABLE_B = 0.50;
const highp float HABLE_C = 0.10;
const highp float HABLE_D = 0.20;
const highp float HABLE_E = 0.02;
const highp float HABLE_F = 0.30;
const highp float HABLE_EXPOSURE = 2.0;
const highp float GAMUT_KNEE = 0.9;
const highp vec3 LUMA_2020 = vec3(0.2627, 0.6780, 0.0593);
const highp vec3 LUMA_709 = vec3(0.2126, 0.7152, 0.0722);
// Linear BT.2020 -> BT.709 (ITU-R BT.2087), column-major as GLSL mat3 constructors take it.
const highp mat3 BT2020_TO_BT709 = mat3(1.660491, -0.124550, -0.018151,
                                        -0.587641, 1.132900, -0.100579,
                                        -0.072850, -0.008349, 1.118730);

uniform ivec4 uColorMode;
uniform highp vec4 uTone0;
uniform highp vec4 uTone1;
uniform highp vec3 uYuvOffset;
uniform highp mat3 uYuvMatrix;

// sRGB piecewise EOTF / inverse EOTF (IEC 61966-2-1).
highp vec3 srgbToLinear(highp vec3 c) {
    return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c));
}
highp vec3 linearToSrgb(highp vec3 c) {
    c = clamp(c, 0.0, 1.0);
    return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}

// Y'CbCr normalized codes -> R'G'B' (matrix, range and bit depth folded into uYuvMatrix / uYuvOffset).
highp vec3 yuvToRgb(highp vec3 yuv) {
    return clamp(uYuvMatrix * (yuv - uYuvOffset), 0.0, 1.0);
}

// SMPTE ST 2084 EOTF: signal [0, 1] -> display light in nits.
highp vec3 pqToNits(highp vec3 e) {
    highp vec3 p = pow(clamp(e, 0.0, 1.0), vec3(1.0 / PQ_M2));
    return PQ_MAX_NITS * pow(max(p - PQ_C1, 0.0) / (PQ_C2 - PQ_C3 * p), vec3(1.0 / PQ_M1));
}
// Inverse EOTF: nits -> PQ signal.
highp float nitsToPq(highp float nits) {
    highp float y = pow(clamp(nits / PQ_MAX_NITS, 0.0, 1.0), PQ_M1);
    return pow((PQ_C1 + PQ_C2 * y) / (1.0 + PQ_C3 * y), PQ_M2);
}

// BT.2100 HLG: inverse OETF (signal -> scene light [0, 1]) then the OOTF of a 1000-nit display (system gamma 1.2,
// no black lift) -> display light in nits. The OOTF luminance uses the luma coefficients of the stream's primaries
// (uTone1.z: 1 = BT.2020, 0 = BT.709 / BT.601, the same flag that selects the gamut conversion).
highp vec3 hlgToNits(highp vec3 e) {
    e = clamp(e, 0.0, 1.0);
    highp vec3 lo = e * e / 3.0;
    highp vec3 hi = (exp((e - HLG_C) / HLG_A) + HLG_B) / 12.0;
    highp vec3 scene = mix(lo, hi, step(0.5, e));
    highp float ys = dot(uTone1.z > 0.5 ? LUMA_2020 : LUMA_709, scene);
    return HLG_PEAK_NITS * pow(max(ys, 0.0), HLG_GAMMA - 1.0) * scene;
}

// Hable (Uncharted 2) filmic curve.
highp float hable(highp float x) {
    return (x * (HABLE_A * x + HABLE_C * HABLE_B) + HABLE_D * HABLE_E) /
           (x * (HABLE_A * x + HABLE_B) + HABLE_D * HABLE_F) - HABLE_E / HABLE_F;
}

// Tone curve on one value in nits (the pixel's max(R, G, B)); returns nits <= target peak.
highp float toneMapNits(highp float m, int op) {
    highp float dstPeak = uTone0.y;
    if (op == 2) {
        // ITU-R BT.2390 EETF (Hermite roll-off in the PQ domain, normalized to the source peak; no black lift).
        highp float ks = uTone1.x;
        if (ks >= 1.0) return min(m, dstPeak);
        highp float e1 = min(nitsToPq(m) / uTone0.z, 1.0);
        if (e1 < ks) return m;
        highp float t = (e1 - ks) / (1.0 - ks);
        highp float t2 = t * t;
        highp float t3 = t2 * t;
        highp float maxLum = uTone0.w / uTone0.z;
        highp float e2 = (2.0 * t3 - 3.0 * t2 + 1.0) * ks + (t3 - 2.0 * t2 + t) * (1.0 - ks) +
                         (-2.0 * t3 + 3.0 * t2) * maxLum;
        return min(pqToNits(vec3(e2 * uTone0.z)).x, dstPeak);
    }
    if (op == 3) {
        return dstPeak * clamp(hable(HABLE_EXPOSURE * m / dstPeak) * uTone1.y, 0.0, 1.0);
    }
    return min(m, dstPeak);
}

// Gamut mapping of linear BT.709 (1.0 = display white): moves out-of-range colours toward their own luminance
// (hue kept, luminance kept). r = how far the colour reaches past the [0, 1] cube along that line (<= 1 inside).
// mode 1 (soft): r above GAMUT_KNEE is compressed smoothly into [GAMUT_KNEE, 1); mode 2 (hard): r clipped at 1;
// mode 0: per-channel clamp by the caller only.
highp vec3 gamutMap(highp vec3 c, int mode) {
    if (mode == 0) return c;
    highp float y = dot(LUMA_709, c);
    if (y <= 0.0) return vec3(0.0);
    if (y >= 1.0) return vec3(1.0);
    highp vec3 d = c - y;
    highp vec3 lim = mix((1.0 - y) / max(d, 1e-6), y / max(-d, 1e-6), step(d, vec3(0.0)));
    highp float tMax = min(min(lim.r, lim.g), lim.b);
    highp float r = 1.0 / max(tMax, 1e-6);
    highp float rOut = r;
    if (mode == 2) {
        rOut = min(r, 1.0);
    } else if (r > GAMUT_KNEE) {
        highp float over = r - GAMUT_KNEE;
        rOut = GAMUT_KNEE + over / (1.0 + over / (1.0 - GAMUT_KNEE));
    }
    return y + d * (rOut / r);
}

// HDR (PQ or HLG, non-linear R'G'B') -> linear BT.709 display light, 1.0 = display white (target peak).
highp vec3 hdrToSdr(highp vec3 rgb) {
    highp vec3 nits = uColorMode.x == 1 ? pqToNits(rgb) : hlgToNits(rgb);
    highp float m = max(max(nits.r, nits.g), nits.b);
    highp vec3 rel = m > 0.0 ? nits * (toneMapNits(m, uColorMode.y) / m) / uTone0.y : vec3(0.0);
    highp vec3 c = uTone1.z > 0.5 ? BT2020_TO_BT709 * rel : rel;
    return clamp(gamutMap(c, uColorMode.z), 0.0, 1.0);
}
)GLSL"
