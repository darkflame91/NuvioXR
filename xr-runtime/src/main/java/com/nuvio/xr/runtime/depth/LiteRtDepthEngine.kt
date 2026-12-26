package com.nuvio.xr.runtime.depth

import android.content.Context
import android.os.SystemClock
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.nuvio.xr.runtime.XrLog

/**
 * BL52 b: the graphics chip: LiteRT's GPU engine on OpenGL ES (the Quest 2 has no OpenCL library), in a
 * [DepthGpuContext] of its own. Input NHWC RGB 0 … 1; the models' last step, putting the four values of each 2x2 block
 * into place, is done here ([DepthTensor.unpack2x2]): the exported graph leaves it out.
 *
 * Copies: the picture comes and the map goes through the CPU, as with [OrtDepthEngine], so that cut detection and
 * smoothing are the same. That costs about 3 ms of a map's 50 ms and more (Quest 2).
 */
internal class LiteRtDepthEngine private constructor(
    private val egl: DepthGpuContext,
    private val environment: Environment,
    private val model: CompiledModel,
    private val inputs: List<TensorBuffer>,
    private val outputs: List<TensorBuffer>,
    override val width: Int,
    override val height: Int,
) : DepthEngine {
    override val provider: String = "GPU/GLES, priority=${egl.priority}"
    private val input = FloatArray(3 * width * height)

    override fun load(rgba: ByteArray) = DepthTensor.rgbaToInterleavedRgb(rgba, width, height, input)

    override fun run(output: FloatArray): Long {
        val started = SystemClock.elapsedRealtimeNanos()
        return try {
            inputs[0].writeFloat(input)
            model.run(inputs, outputs)
            DepthTensor.unpack2x2(outputs[0].readFloat(), width, height, output)
            (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
        } catch (e: Exception) {
            XrLog.w(COMPONENT, "[depth3d] graphics: inference failed", throwable = e)
            -1L
        }
    }

    override fun close() {
        // Each on its own: whatever fails, the context goes.
        (inputs + outputs + model + environment).forEach { runCatching { it.close() } }
        egl.close()
    }

    companion object {
        private const val COMPONENT = "depth3d"

        /** Null or an exception when it cannot run here; nothing is left open then. */
        fun create(context: Context, spec: DepthModelSpec, tuning: DepthTuning): LiteRtDepthEngine? {
            val egl = DepthGpuContext.create(lowPriority = tuning.gpuLow != false) ?: return null
            val opened = ArrayList<AutoCloseable>()
            try {
                val environment = Environment.create(context).also { opened += it }
                val options = CompiledModel.Options(Accelerator.GPU).apply {
                    gpuOptions = CompiledModel.GpuOptions(
                        backend = CompiledModel.GpuOptions.Backend.OPENGL,
                        precision = if (tuning.gpuFp32 == true) CompiledModel.GpuOptions.Precision.FP32 else CompiledModel.GpuOptions.Precision.FP16,
                        priority = if (tuning.gpuLow != false) CompiledModel.GpuOptions.Priority.LOW else CompiledModel.GpuOptions.Priority.DEFAULT,
                    )
                    disableAutoFallbackToCpu()
                }
                val model = CompiledModel.create(context.assets, spec.asset, options, environment).also { opened += it }
                val inputs = model.createInputBuffers().also { opened += it }
                val outputs = model.createOutputBuffers().also { opened += it }
                val shape = model.getInputTensorType("image").layout?.dimensions ?: error("no input shape")  // NHWC
                val (height, width) = shape[1] to shape[2]
                XrLog.i(COMPONENT, "[depth3d] graphics", "priority" to egl.priority, "ownContext" to egl.isCurrent(),
                    "allOnGpu" to model.isNonCpuFullyAccelerated(), "buffers" to model.getInputBufferRequirements("image").supportedTypes,
                    "in" to shape, "out" to model.getOutputTensorType("Identity").layout?.dimensions)
                return LiteRtDepthEngine(egl, environment, model, inputs, outputs, width, height)
            } catch (t: Throwable) {
                opened.asReversed().forEach { runCatching { it.close() } }
                egl.close()
                throw t
            }
        }
    }
}
