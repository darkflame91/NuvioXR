package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.math.StereoLayout

/**
 * Debug override of the theater's frame-packed stereo layout. Only the xrDebug `XrHandoffDebugReceiver` sets it (`--es
 * stereo hsbs|fsbs|htb|ftb|mono [--ez swap true]`, `--es stereo auto` clears); nothing in release builds does. While
 * set it wins over [XrTheater.stereoLayout], for the current theater (applied at once) and for later ones in this
 * process. Main thread only.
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
