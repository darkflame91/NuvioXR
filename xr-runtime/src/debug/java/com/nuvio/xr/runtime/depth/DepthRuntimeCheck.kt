package com.nuvio.xr.runtime.depth

import android.content.Context
import com.nuvio.xr.runtime.XrLog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * BL52 b, debug builds: gives the same pictures to EdgePad on the processor and on the graphics chip and writes both raw
 * maps, to be compared on a computer. A graphics driver can take a model and still compute nonsense, so this belongs to
 * every new model, LiteRT version and headset.
 *
 * `--es depthcheck RUNS`: every `*.rgba` in the app's external files folder `depthcheck/` (RGBA8, the picture size WxH in
 * the name: `a_512x288.rgba`), RUNS inferences each. Not while a film plays.
 */
object DepthRuntimeCheck {
    fun start(context: Context, runs: String) = Thread({ run(context, runs.trim().toIntOrNull() ?: 1) }, "nuvio-depthcheck").start()

    private fun run(context: Context, runs: Int) {
        val dir = File(context.getExternalFilesDir(null), "depthcheck")
        val tuning = DepthTuning.current
        System.loadLibrary("nuvio_xr") // normally loaded with the first VR session
        val engines = mapOf(
            "cpu" to { OrtDepthEngine.create(context.assets, "zipdepth/zipdepth_wide_512x288.onnx", 3, tuning) },
            "gpu" to { LiteRtDepthEngine.create(context, DepthModelSpec("zipdepth/zipdepth-wide-512x288-edgepad-gpu.tflite", "EdgePad",
                runtime = DepthRuntime.GPU), tuning) },
        )
        for ((name, create) in engines) {
            val started = System.nanoTime()
            val engine = try { create() } catch (t: Throwable) { XrLog.w("depthcheck", name, throwable = t); null } ?: continue
            XrLog.i("depthcheck", "loaded", "on" to name, "provider" to engine.provider, "ms" to (System.nanoTime() - started) / 1_000_000)
            val output = FloatArray(engine.width * engine.height)
            for (file in dir.listFiles { f -> f.name.endsWith("_${engine.width}x${engine.height}.rgba") }.orEmpty().sorted()) {
                engine.load(file.readBytes())
                val us = List(runs) { engine.run(output) }.sorted()
                XrLog.i("depthcheck", "map", "on" to name, "picture" to file.name, "ms" to us[us.size / 2] / 1000f, "worstMs" to us.last() / 1000f)
                val bytes = ByteBuffer.allocate(output.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                bytes.asFloatBuffer().put(output)
                File(dir, "${file.nameWithoutExtension}.$name.f32").writeBytes(bytes.array())
            }
            engine.close()
        }
        XrLog.i("depthcheck", "done")
    }
}
