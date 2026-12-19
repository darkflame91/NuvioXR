package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.math.StereoLayout

/**
 * P3.1 debug override of the theater's frame-packed stereo layout (ARCHITECTURE-render-stereo.md §3.11). Only the xrDebug
 * `XrHandoffDebugReceiver` sets it (`--es stereo hsbs|fsbs|htb|ftb|mono [--ez swap true]`, `--es stereo auto` clears),
 * so the device check can force a layout before detection (P3.2b) and the HMD menu (P3.3) exist. Nothing in release
 * builds sets it. While set it wins over [XrTheater.stereoLayout], for the current theater (applied at once) and for
 * later ones in this process. Main thread only.
 */
object TheaterStereoOverride {
    var layout: StereoLayout? = null
        private set

    /** The live theater's screen update ([XrTheater.start] / [XrTheater.close]). */
    internal var listener: (() -> Unit)? = null

    /** [layout] null = no override (the theater's own layout). */
    fun set(layout: StereoLayout?) {
        this.layout = layout
        listener?.invoke()
    }
}
