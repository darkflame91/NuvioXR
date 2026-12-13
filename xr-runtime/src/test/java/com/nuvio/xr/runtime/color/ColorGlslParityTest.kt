package com.nuvio.xr.runtime.color

import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Keeps the GLSL (color_glsl.inc) and its Kotlin twin (ColorMath) in step: every `const` in the shader has the same
 * value in ColorMath.GLSL_CONSTANTS (and vice versa), and every twin function exists in the shader. Function bodies
 * are compared by review; their behaviour is pinned by ColorMathTest.
 */
class ColorGlslParityTest {

    private fun glsl(): String {
        val candidates = listOf(File("src/main/cpp/color_glsl.inc"), File("xr-runtime/src/main/cpp/color_glsl.inc"))
        val file = candidates.firstOrNull { it.isFile } ?: fail("color_glsl.inc not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun constantsMatch() {
        val source = glsl()
        val pattern = Regex("""const\s+highp\s+(float|vec3|mat3)\s+(\w+)\s*=\s*([^;]+);""")
        val parsed = pattern.findAll(source).associate { match ->
            val numbers = Regex("""-?\d+\.?\d*(?:[eE][-+]?\d+)?""").findAll(match.groupValues[3].substringAfter('('))
                .map { it.value.toDouble() }.toList()
            match.groupValues[2] to numbers
        }
        assertEquals(ColorMath.GLSL_CONSTANTS.keys, parsed.keys, "constant names")
        for ((name, expected) in ColorMath.GLSL_CONSTANTS) {
            val actual = parsed.getValue(name)
            assertEquals(expected.size, actual.size, "$name size")
            expected.forEachIndexed { i, v -> assertTrue(abs(v - actual[i]) < 1e-12, "$name[$i]: Kotlin $v, GLSL ${actual[i]}") }
        }
    }

    @Test
    fun functionsExist() {
        val source = glsl()
        for (name in ColorMath.GLSL_FUNCTIONS) {
            assertTrue(Regex("""highp\s+(float|vec3)\s+$name\s*\(""").containsMatchIn(source), "GLSL function $name")
        }
    }

    @Test
    fun uniformLayoutIsDocumented() {
        assertEquals(24, ColorMath.PARAM_COUNT)
        val header = File(if (File("src/main/cpp").isDirectory) "src/main/cpp/quad_renderer.h" else "xr-runtime/src/main/cpp/quad_renderer.h")
        assertTrue(header.readText().contains("constexpr int kColorParamCount = ${ColorMath.PARAM_COUNT};"))
    }
}
