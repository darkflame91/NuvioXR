package com.nuvio.xr.runtime

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * P7.2: runs src/test/cpp/glow_math_test.cpp, so the back-glow's native code itself is tested and not a Kotlin copy of it.
 * Also head_fallback_test.cpp, the picture while the head's direction is unknown. Skipped where there is no C++ compiler named `c++`.
 */
class GlowMathTest {
    @Test
    fun nativeGlowMath() = runNative("glow_math_test")

    @Test
    fun nativeHeadFallback() = runNative("head_fallback_test")

    private fun runNative(name: String) {
        val binary = File.createTempFile(name, "")
        try {
            val compile = runCatching {
                run("c++", "-std=c++17", "-O1", "-Wall", "-I", "src/main/cpp", "src/test/cpp/$name.cpp", "-o", binary.path)
            }.getOrNull()
            assumeTrue("no C++ compiler", compile != null)
            assertEquals(compile!!.second, 0, compile.first)
            val test = run(binary.path)
            assertEquals(test.second, 0, test.first)
        } finally {
            binary.delete()
        }
    }

    private fun run(vararg command: String): Pair<Int, String> {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(2, TimeUnit.MINUTES))
        return process.exitValue() to output
    }
}
