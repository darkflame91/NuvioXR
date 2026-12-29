package com.nuvio.xr.runtime

import java.io.File
import kotlin.test.fail

/** A file of src/main/cpp, for the tests that keep Kotlin and C++ in step. */
internal fun nativeSource(name: String): String =
    listOf(File("src/main/cpp/$name"), File("xr-runtime/src/main/cpp/$name")).firstOrNull { it.isFile }?.readText()
        ?: fail("$name not found from ${File(".").absolutePath}")

/** The text of the function [name] of [file], from its parameters to the closing brace. */
internal fun nativeFunction(file: String, name: String): String {
    val source = nativeSource(file)
    val start = Regex("""\b$name\(""").find(source) ?: fail("$name not found in $file")
    return source.substring(start.range.last).substringBefore("\n}")
}
