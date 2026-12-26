package com.nuvio.xr.runtime.depth

import android.content.Context
import android.content.res.AssetManager
import java.io.File

/** BL52 b: where a depth model runs. */
enum class DepthRuntime { CPU, GPU }

/** BL52 b: whether the graphics chip can run the depth model. */
object DepthGpu {
    /** It could not run the model in this process: the processor does it until the app is started again. */
    @Volatile var failed = false
        internal set

    /** LiteRT exists for this device's processor type (the app unpacks its libraries when it is installed). */
    fun available(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, "libLiteRtClGlAccelerator.so").exists()
}

/** One loaded depth model. The worker thread of [DepthEstimator] creates it, uses it and closes it. */
internal interface DepthEngine {
    /** The size of the picture it takes and of the map it gives. */
    val width: Int
    val height: Int
    /** For the log. */
    val provider: String

    /** The picture for the next [run]: RGBA8, row 0 = top. */
    fun load(rgba: ByteArray)

    /** Relative inverse depth of the loaded picture into [output] (row 0 = top); microseconds, or -1 on failure. */
    fun run(output: FloatArray): Long

    fun close()
}

/** The processor: ONNX Runtime ([ZipDepthNative]). */
internal class OrtDepthEngine private constructor(private val handle: Long, override val width: Int, override val height: Int) : DepthEngine {
    override val provider: String = ZipDepthNative.nativeProvider(handle)
    private val input = FloatArray(3 * width * height)

    override fun load(rgba: ByteArray) = DepthTensor.rgbaToPlanarRgb(rgba, width, height, input)
    override fun run(output: FloatArray): Long = ZipDepthNative.nativeRun(handle, input, output)
    override fun close() = ZipDepthNative.nativeDestroy(handle)

    companion object {
        /** Null when the model does not load. Throws UnsatisfiedLinkError if a build ever drops the sherpa-onnx runtime. */
        fun create(assets: AssetManager, asset: String, threads: Int, tuning: DepthTuning): OrtDepthEngine? {
            System.loadLibrary("onnxruntime")
            val handle = ZipDepthNative.nativeCreate(assets, asset, threads, xnnpack = true, tuning.cpuMask ?: 0L, tuning.spin ?: false)
            if (handle == 0L) return null
            val size = ZipDepthNative.nativeInputSize(handle)
            if (size == null) {
                ZipDepthNative.nativeDestroy(handle)
                return null
            }
            return OrtDepthEngine(handle, width = size[1], height = size[0])
        }
    }
}
