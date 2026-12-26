package com.nuvio.xr.runtime.depth

/**
 * One bundled depth model (BL52, ARCHITECTURE-render-zipdepth.md ZD-8): the APK [asset] and the [name] of the log and
 * the stats. The input size comes from the model itself. [duty] is the share of the time its inference may run
 * ([DepthPacer]): an int8 model does the same work in about half the time, so it may use more of it.
 *
 * BL52 b: [runtime] says where it runs. A model for the graphics chip names the one for the processor that takes over
 * when the graphics chip fails ([orProcessor]).
 */
data class DepthModelSpec(
    val asset: String,
    val name: String,
    val duty: Float = DepthPacer.DEFAULT_DUTY,
    val runtime: DepthRuntime = DepthRuntime.CPU,
    val processor: DepthModelSpec? = null,
) {
    /** What really runs: this one, or [processor] once the graphics chip [failed]. */
    fun orProcessor(failed: Boolean): DepthModelSpec =
        if (failed && runtime == DepthRuntime.GPU) processor ?: this else this
}
