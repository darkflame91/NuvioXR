// Adapted from ISO Player (https://github.com/qualiaware/iso-player, GPL-3.0), commit ffa53b6,
// app/src/main/java/cc/qualia/depthplay/DoviGl.kt.
// Changes for NuvioXR (HF10): package and names; only the RPU path with SDR BT.709 output is kept (no HDR10 mode, Display P3
// or PQ output, frame packing or gain); constants folded; the tone numbers are a pure function ([tone]) with tests; the
// RPU maths is baked into a colour table once per RPU and looked up per pixel (4K stereo filled the GPU otherwise).
package com.nuvio.tv.xr.dovi

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.nuvio.xr.bitstream.dovi.DoviRpu
import com.nuvio.xr.runtime.XrMissing
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/**
 * Dolby Vision IPT-PQ-c2 (profiles 5 and 20) to SDR: raw code values (GL_EXT_YUV_target) -> RPU reshaping (polynomial or
 * MMR) -> IPT to L'M'S' -> PQ to linear LMS -> BT.2390 tone curve on the intensity -> BT.709, gamma 2.4.
 * Everything up to the tone-mapped L'M'S' (a smooth function of the code values) goes through a [GRID]^3 table; error
 * against the direct maths about 0.3/255 on average, greys stay neutral (a grid point sits at zero chroma).
 * GL thread with an OpenGL ES 3 context.
 */
class DoviShader {
    private var bake = 0
    private var apply = 0
    private var tableTexture = 0
    private var tableBuffer = 0
    private var coefTexture = 0
    private var quad = 0
    private val coef = ByteBuffer.allocateDirect(8 * 24 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val locations = HashMap<Pair<Int, String>, Int>()
    private var last: DoviRpu? = null

    /** Throws with the reason when the GPU cannot do it. */
    fun init() {
        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
        check(extensions.contains("GL_EXT_YUV_target") && "yuvtarget" !in XrMissing.current) { "no GL_EXT_YUV_target" }
        bake = link(BAKE)
        apply = link(APPLY)
        val names = IntArray(1)
        GLES30.glGenTextures(1, names, 0)
        coefTexture = names[0]
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, coefTexture)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, 8, 24, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, null)
        GLES30.glGenTextures(1, names, 0)
        tableTexture = names[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tableTexture)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, GRID * GRID, GRID, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        GLES30.glGenFramebuffers(1, names, 0)
        tableBuffer = names[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tableBuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tableTexture, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) { "colour table framebuffer 0x%x".format(status) }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glGenBuffers(1, names, 0)
        quad = names[0]
        val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        corners.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quad)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 32, corners, GLES30.GL_STATIC_DRAW)
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) { "GL error 0x%x".format(error) }
    }

    /** Draws the picture in [oesTexture] into the current surface of [width] x [height]. */
    fun draw(rpu: DoviRpu, oesTexture: Int, transform: FloatArray, width: Int, height: Int) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quad)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
        if (rpu !== last) bakeTable(rpu)
        last = rpu
        GLES30.glUseProgram(apply)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tableTexture)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES30.glUniformMatrix4fv(at(apply, "uM"), 1, false, transform, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() {
        GLES30.glDeleteProgram(bake)
        GLES30.glDeleteProgram(apply)
        GLES30.glDeleteTextures(2, intArrayOf(coefTexture, tableTexture), 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(tableBuffer), 0)
        GLES30.glDeleteBuffers(1, intArrayOf(quad), 0)
    }

    private fun at(program: Int, name: String) = locations.getOrPut(program to name) { GLES30.glGetUniformLocation(program, name) }

    private fun bakeTable(r: DoviRpu) {
        fun at(name: String) = at(bake, name)
        GLES30.glUseProgram(bake)
        // reshaping: pivots as uniforms, coefficients in the 8x24 float texture (row = component * 8 + piece)
        val pivots = FloatArray(28)
        val counts = IntArray(3)
        coef.clear()
        repeat(8 * 24 * 4) { coef.put(0f) }
        for (c in 0..2) {
            val p = r.pivots[c]
            counts[c] = p.size
            val scale = 1f / ((1 shl r.blBits) - 1)
            for (k in p.indices) pivots[c * 9 + k] = p[k] * scale
            for (i in 0 until p.size - 1) {
                val base = ((c * 8 + i) * 8) * 4
                if (r.method[c][i] == 0) {
                    for (k in 0..2) coef.put(base + k, r.poly[c][i][k].toFloat())
                    continue
                }
                coef.put(base + 3, r.mmrOrder[c][i].toFloat())
                coef.put(base + 4, r.mmrConst[c][i].toFloat())
                for (o in 0 until r.mmrOrder[c][i]) for (j in 0..6) {
                    val texel = 2 + o * 2 + (if (j < 3) 0 else 1)
                    coef.put(base + texel * 4 + (if (j < 3) j else j - 3), r.mmr[c][i][o * 7 + j].toFloat())
                }
            }
        }
        coef.position(0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, coefTexture)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, 8, 24, GLES30.GL_RGBA, GLES30.GL_FLOAT, coef)
        GLES30.glUniform4fv(at("uPiv"), 7, pivots, 0)
        GLES30.glUniform3i(at("uNum"), counts[0], counts[1], counts[2])
        GLES30.glUniform1i(at("uCoef"), 1)
        val dm = r.dm
        GLES30.glUniformMatrix3fv(at("uYcc"), 1, false, colMajor(dm?.yccToRgb ?: DEFAULT_YCC), 0)
        val off = dm?.yccOffset ?: DEFAULT_OFFSET
        GLES30.glUniform3f(at("uOff"), off[0].toFloat(), off[1].toFloat(), off[2].toFloat())
        GLES30.glUniformMatrix3fv(at("uLms"), 1, false, colMajor(dm?.rgbToLms ?: DEFAULT_LMS), 0)
        val t = tone(dm)
        GLES30.glUniform4f(at("uTone"), t.sourceMin.toFloat(), t.sourceMax.toFloat(), t.targetMax.toFloat(), if (t.compress) 1f else 0f)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tableBuffer)
        GLES30.glViewport(0, 0, GRID * GRID, GRID)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glUseProgram(apply)
        GLES30.glUniform1i(at(apply, "uTex"), 0)
        GLES30.glUniform1i(at(apply, "uTable"), 1)
        GLES30.glUniformMatrix3fv(at(apply, "uOut"), 1, false, colMajor(mul(BT2020_TO_709, LMS_TO_2020)), 0)
        GLES30.glUniform1f(at(apply, "uScale"), (10000.0 / t.whiteNits).toFloat())
    }

    private fun link(fragment: String): Int {
        fun compile(type: Int, source: String): Int {
            val id = GLES30.glCreateShader(type)
            GLES30.glShaderSource(id, source)
            GLES30.glCompileShader(id)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES30.glGetShaderInfoLog(id) }
            return id
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, VERTEX))
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fragment))
        GLES30.glBindAttribLocation(p, 0, "aPos")
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES30.glGetProgramInfoLog(p) }
        return p
    }

    /** PQ codes (0..1) of the scene's range and of SDR white, and the source brightness shown as full white. */
    data class Tone(val sourceMin: Double, val sourceMax: Double, val targetMax: Double, val whiteNits: Double) {
        val compress: Boolean get() = sourceMax > targetMax
    }

    companion object {
        /** Points per axis of the colour table, laid out as GRID slices (one per I) of GRID x GRID (P, T) side by side. */
        private const val GRID = 33

        /** Source brightness that becomes full white: the HDR reference white (BT.2408). */
        const val SDR_WHITE_NITS = 203.0

        /** Linear LMS -> linear BT.2020 (Dolby Vision's output space), row-major. */
        val LMS_TO_2020 = doubleArrayOf(3.06441879, -2.16597676, 0.10155818, -0.65612108, 1.78554118, -0.12943749, 0.01736321, -0.04725154, 1.03004253)
        val BT2020_TO_709 = doubleArrayOf(1.660491, -0.587641, -0.072850, -0.124550, 1.132900, -0.008349, -0.018151, -0.100579, 1.118730)
        private val DEFAULT_YCC = doubleArrayOf(1.0, 0.0975, 0.2052, 1.0, -0.1139, 0.1332, 1.0, 0.0326, -0.6769)
        private val DEFAULT_OFFSET = doubleArrayOf(0.0, 0.5, 0.5)
        private val DEFAULT_LMS = doubleArrayOf(1.0425, -0.0213, -0.0213, -0.0213, 1.0425, -0.0213, -0.0213, -0.0213, 1.0425)

        /**
         * The scene's range (level 1) if there is one, else the grade's. A grade that never goes above the SDR white (Dolby
         * Vision 3D is mastered to about 100 nits) would sit at half brightness, so its own peak is white then: the
         * grade's, not the scene's, so the level does not move from scene to scene.
         */
        fun tone(dm: DoviRpu.Dm?): Tone {
            val l1 = dm != null && dm.l1Max > 0
            val sourceMin = (if (l1) dm!!.l1Min else 0) / 4095.0
            val sourceMax = (if (l1) dm!!.l1Max else dm?.sourceMaxPq?.takeIf { it > 0 } ?: 3079) / 4095.0
            val grade = dm?.sourceMaxPq?.takeIf { it > 0 }?.let { pqEotf(it / 4095.0) * 10000 } ?: 0.0
            val white = if (grade > 0 && grade < SDR_WHITE_NITS) grade.coerceAtLeast(100.0) else SDR_WHITE_NITS
            return Tone(sourceMin, sourceMax, pqOetf(SDR_WHITE_NITS / 10000), white)
        }

        fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { val i = it / 3; val j = it % 3; a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j] }
        private fun colMajor(m: DoubleArray) = FloatArray(9) { m[(it % 3) * 3 + it / 3].toFloat() }
        fun pqEotf(e: Double): Double { val p = e.coerceAtLeast(0.0).pow(1 / 78.84375); return ((p - 0.8359375).coerceAtLeast(0.0) / (18.8515625 - 18.6875 * p)).pow(1 / 0.1593017578125) }
        fun pqOetf(y: Double): Double { val l = y.coerceAtLeast(0.0).pow(0.1593017578125); return ((0.8359375 + 18.8515625 * l) / (1 + 18.6875 * l)).pow(78.84375) }

        private const val VERTEX = """#version 300 es
in vec2 aPos;
out vec2 vUv;
void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
"""
        private const val PQ = """
const float M1 = 0.1593017578125, M2 = 78.84375, C1 = 0.8359375, C2 = 18.8515625, C3 = 18.6875;
vec3 pqEotf(vec3 e) { e = pow(max(e, 0.0), vec3(1.0 / M2)); return pow(max(e - C1, 0.0) / (C2 - C3 * e), vec3(1.0 / M1)); }
"""

        /** Per RPU: code values (from the position in the table) to tone-mapped L'M'S' (PQ). */
        private const val BAKE = """#version 300 es
precision highp float;
precision highp int;
out vec4 outColor;
uniform highp sampler2D uCoef;
uniform vec4 uPiv[7];
uniform ivec3 uNum;
uniform mat3 uYcc;
uniform vec3 uOff;
uniform mat3 uLms;
uniform vec4 uTone;
$PQ
vec3 pqOetf(vec3 l) { l = pow(max(l, 0.0), vec3(M1)); return pow((C1 + C2 * l) / (1.0 + C3 * l), vec3(M2)); }
float piv(int c, int k) { int i = c * 9 + k; return uPiv[i / 4][i % 4]; }

// one component of the RPU's reshaping: a polynomial or an MMR (all three input components) per piece
float reshape(int c, vec3 sig) {
    int n = uNum[c];
    float s = clamp(sig[c], piv(c, 0), piv(c, n - 1));
    int p = 0;
    for (int k = 1; k < 8; k++) if (k < n - 1 && s >= piv(c, k)) p = k;
    int row = c * 8 + p;
    vec4 a = texelFetch(uCoef, ivec2(0, row), 0);
    float r;
    if (a.w < 0.5) r = a.x + s * (a.y + s * a.z);
    else {
        vec3 t0 = sig;
        vec4 t1 = vec4(sig.x * sig.y, sig.x * sig.z, sig.y * sig.z, sig.x * sig.y * sig.z);
        r = texelFetch(uCoef, ivec2(1, row), 0).x;
        vec3 p0 = t0; vec4 p1 = t1;
        for (int o = 0; o < 3; o++) {
            if (float(o) >= a.w) break;
            r += dot(texelFetch(uCoef, ivec2(2 + o * 2, row), 0).xyz, p0) + dot(texelFetch(uCoef, ivec2(3 + o * 2, row), 0), p1);
            p0 *= t0; p1 *= t1;
        }
    }
    return clamp(r, 0.0, 1.0);
}

// BT.2390 knee in PQ, on the scene's range (libplacebo's knee offset of 1)
float tone(float x) {
    float smin = uTone.x, smax = uTone.y;
    float maxl = (uTone.z - smin) / (smax - smin);
    float ks = 2.0 * maxl - 1.0;
    float e = (clamp(x, smin, smax) - smin) / (smax - smin);
    if (ks < 1.0 && e > ks) {
        float tb = (e - ks) / (1.0 - ks); float tb2 = tb * tb; float tb3 = tb2 * tb;
        e = (2.0 * tb3 - 3.0 * tb2 + 1.0) * ks + (tb3 - 2.0 * tb2 + tb) * (1.0 - ks) + (-2.0 * tb3 + 3.0 * tb2) * maxl;
    }
    return x < smin ? x : e * (smax - smin) + smin;
}

const mat3 LMS2IPT = mat3(0.4, 4.455, 0.8056, 0.4, -4.851, 0.3572, 0.2, 0.396, -1.1628);
const mat3 IPT2LMS = mat3(1.0, 1.0, 1.0, 0.0975689, -0.1138765, 0.0326151, 0.2052264, 0.1332173, -0.6768872);

void main() {
    vec2 at = floor(gl_FragCoord.xy);
    float n = float($GRID);
    vec3 sig = vec3(floor(at.x / n), mod(at.x, n), at.y) / (n - 1.0);
    vec3 v = vec3(reshape(0, sig), reshape(1, sig), reshape(2, sig));
    vec3 codes = pqOetf(uLms * pqEotf(uYcc * (v - uOff)));
    if (uTone.w > 0.5) {
        vec3 ipt = LMS2IPT * codes;
        float i0 = ipt.x; float i1 = tone(i0);
        vec2 hull = vec2(i0, i1); hull = ((hull - 6.0) * hull + 9.0) * hull;
        ipt.yz *= min(i1 > 1e-6 ? i0 / i1 : 1.0, hull.x > 1e-9 ? hull.y / hull.x : 1.0);
        ipt.x = i1;
        codes = clamp(IPT2LMS * ipt, 0.0, 1.0);
    }
    outColor = vec4(codes, 1.0);
}
"""

        /** Per pixel: the table (bilinear in P and T, two slices for I), then BT.709 with SDR white, gamma 2.4. */
        private const val APPLY = """#version 300 es
#extension GL_EXT_YUV_target : require
precision highp float;
in vec2 vUv;
out vec4 outColor;
uniform __samplerExternal2DY2YEXT uTex;
uniform highp sampler2D uTable;
uniform mat4 uM;
uniform mat3 uOut;
uniform float uScale;
$PQ
void main() {
    float n = float($GRID);
    vec3 p = clamp(texture(uTex, (uM * vec4(vUv, 0.0, 1.0)).xy).xyz, 0.0, 1.0) * (n - 1.0);
    float slice = min(floor(p.x), n - 2.0);
    vec2 at = vec2((slice * n + p.y + 0.5) / (n * n), (p.z + 0.5) / n);
    vec3 codes = mix(texture(uTable, at).rgb, texture(uTable, at + vec2(1.0 / n, 0.0)).rgb, p.x - slice);
    vec3 rgb = pow(clamp(uOut * pqEotf(codes) * uScale, 0.0, 1.0), vec3(1.0 / 2.4));
    // a little noise before the 8-bit surface, against banding in dark gradients
    float grain = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
    outColor = vec4(rgb + grain / 255.0, 1.0);
}
"""
    }
}
