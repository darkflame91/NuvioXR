package com.nuvio.tv.xr.view

import com.nuvio.tv.xr.env.EnvironmentProblem
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.VrProjection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * P3.3a: the theater's live view settings (ARCHITECTURE.md §9 "View settings (P3.3a)"). Combines the profile defaults
 * and the per-title override from [repository] with the detected layout ([onDetected]) and the debug override
 * ([debugLayout]) through [XrViewResolver], and calls [apply] with every changed [XrEffectiveView].
 *
 * The P3.3b menu calls [updateDefaults], [setTitleStereoMode], [setTitleSwapEyes], [resetTitleOverride] and [recenter]
 * on [current] and reads [state]. Changes apply at once (local state first, then the store write), so a slider drag
 * does not wait for DataStore; store emissions are ignored while own writes are pending or in flight.
 *
 * P3.3b fixes: rapid changes (menu steps) are coalesced into at most one write per [writeDelayMs] per kind (defaults,
 * title); [close] and a title change flush the pending write at once. Writes run in [writeScope] (the theater passes
 * the app-lifetime [appWriteScope]) under `NonCancellable`, so they survive the theater closing. Store read errors
 * (DataStore `IOException`) are logged and the last values kept, never thrown into the theater.
 *
 * Main thread only ([scope] and [writeScope] must run on it; the theater passes `Dispatchers.Main.immediate`).
 */
class TheaterViewSettings(
    private val repository: XrViewSettingsRepository,
    private val scope: CoroutineScope,
    private val headPose: () -> Pose? = { null },
    private val debugLayout: () -> StereoLayout? = { null },
    private val writeScope: CoroutineScope = scope,
    private val writeDelayMs: Long = WRITE_DELAY_MS,
    private val apply: (XrEffectiveView) -> Unit,
) {
    /** What the menu shows. [titleKey] null: no stream identified (the title actions do nothing). */
    data class State(
        val defaults: XrViewSettings = XrViewSettings.DEFAULT,
        val titleKey: String? = null,
        val titleOverride: XrTitleOverride = XrTitleOverride.NONE,
        val detected: StereoLayout? = null,
        /** HF5: the detected stream layout behind [detected] (MV_HEVC / MVC name the menu's Auto label), null = unknown. */
        val detectedFormat: com.nuvio.tv.xr.detect.StereoLayout? = null,
        /** P5.1: the detected VR projection (null = flat) and the frame's width / height (0 = unknown). */
        val detectedProjection: VrProjection? = null,
        val frameAspect: Float = 0f,
        val recenterYawDeg: Float = 0f,
        /** P4.5h: the disc sets the depth of the subtitles that show now; the user's setting waits. */
        val discSubtitleDepth: Boolean = false,
        /** P7.1: the surroundings this APK has, in menu order, and those that could not be shown when last chosen. */
        val environments: List<XrEnvironmentMode> = listOf(XrEnvironmentMode.BLACK, XrEnvironmentMode.PASSTHROUGH),
        val failedEnvironments: Map<XrEnvironmentMode, EnvironmentProblem> = emptyMap(),
        /** P7.1: the glow was switched off because the headset could not keep up; until the user chooses it again. */
        val glowTooSlow: Boolean = false,
        val effective: XrEffectiveView = XrViewResolver.resolve(XrViewSettings.DEFAULT),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var closed = false
    private var lastApplied: XrEffectiveView? = null
    private var titleJob: Job? = null
    private val writeLock = Mutex()
    /** Own writes pending (coalesced, not started) or in flight; store emissions are ignored while > 0. */
    private var defaultsWrites = 0
    private var titleWrites = 0
    private var pendingDefaults: XrViewSettings? = null
    private var pendingDefaultsJob: Job? = null
    private var pendingTitle: Pair<String, XrTitleOverride>? = null
    private var pendingTitleJob: Job? = null

    /** Starts reading the store and applies the defaults once (today's behaviour until the store answers). */
    fun start() {
        if (closed) return
        scope.launch {
            repository.defaults
                .catch { XrLog.w(COMPONENT, "view settings read failed (defaults kept)", throwable = it) }
                .collect { d -> if (defaultsWrites == 0) update { it.copy(defaults = d) } }
        }
        resolveAndApply()
    }

    // --- theater inputs ---

    /** P3.2b detection result (MONO when undetermined). */
    fun onDetected(
        layout: StereoLayout,
        format: com.nuvio.tv.xr.detect.StereoLayout? = null,
        projection: VrProjection? = null,
        frameAspect: Float = 0f,
    ) = update { it.copy(detected = layout, detectedFormat = format, detectedProjection = projection, frameAspect = frameAspect) }

    /** The playing stream's [XrTitleKey] (null = unknown); a change loads that title's override. */
    fun onTitle(key: String?) {
        if (closed || key == _state.value.titleKey) return
        flushTitle()
        titleJob?.cancel()
        titleWrites = 0
        update { it.copy(titleKey = key, titleOverride = XrTitleOverride.NONE) }
        if (key == null) return
        titleJob = scope.launch {
            repository.titleOverride(key)
                .catch { XrLog.w(COMPONENT, "view settings read failed (title override kept)", throwable = it) }
                .collect { o ->
                    if (titleWrites == 0 && _state.value.titleKey == key) update { it.copy(titleOverride = o) }
                }
        }
    }

    /** P4.5h: whether the disc's own subtitle depth is used now. */
    fun onDiscSubtitleDepth(inUse: Boolean) {
        if (inUse != _state.value.discSubtitleDepth) update { it.copy(discSubtitleDepth = inUse) }
    }

    /** P7.1: the surroundings this APK can show ([com.nuvio.tv.xr.env.EnvironmentCatalog]). */
    fun onEnvironments(offered: List<XrEnvironmentMode>) = update { it.copy(environments = offered) }

    /** P7.1: [mode] could not be shown (no passthrough, a scene that did not load): black until it is chosen again. */
    fun onEnvironmentFailed(mode: XrEnvironmentMode, problem: EnvironmentProblem = EnvironmentProblem.FAILED) =
        update { it.copy(failedEnvironments = it.failedEnvironments + (mode to problem)) }

    fun onGlowTooSlow() = update { it.copy(glowTooSlow = true) }

    /** Re-resolves (the debug override changed). */
    fun refresh() = resolveAndApply()

    // --- menu API (P3.3b) ---

    /** Changes the profile defaults (clamped), applied at once and stored. */
    fun updateDefaults(transform: (XrViewSettings) -> XrViewSettings) {
        if (closed) return
        val next = transform(_state.value.defaults).clamped()
        if (next == _state.value.defaults) return
        update { it.copy(defaults = next, glowTooSlow = it.glowTooSlow && next.glow == it.defaults.glow) }
        storeDefaults(next)
    }

    private fun storeDefaults(next: XrViewSettings) {
        if (pendingDefaults == null) defaultsWrites++
        pendingDefaults = next
        if (pendingDefaultsJob == null) pendingDefaultsJob = scope.launch { delay(writeDelayMs); pendingDefaultsJob = null; flushDefaults() }
    }

    /** P7.1: the surroundings of all titles of this profile; choosing one that failed tries it again. */
    fun setEnvironment(mode: XrEnvironmentMode) {
        if (closed || mode == _state.value.defaults.environment) return
        update { it.copy(failedEnvironments = it.failedEnvironments - mode, defaults = it.defaults.copy(environment = mode)) }
        storeDefaults(_state.value.defaults)
    }

    /** This title's stereo mode; null = follow the profile default. */
    fun setTitleStereoMode(mode: XrStereoMode?) = updateTitle { it.copy(stereoMode = mode) }

    /** This title's swap eyes; null = follow the profile default. */
    fun setTitleSwapEyes(swap: Boolean?) = updateTitle { it.copy(swapEyes = swap) }

    /** P5.1: this title's projection; null = automatic. */
    fun setTitleProjection(mode: XrProjectionMode?) = updateTitle { it.copy(projection = mode) }

    /** P7.8: this film's position; 0 = automatic. */
    fun setTitleFilmPosition(extra: Int) = updateTitle { it.copy(filmPosition = extra.takeIf { v -> v != 0 }) }

    /** Forgets this title's override. */
    fun resetTitleOverride() = updateTitle { XrTitleOverride.NONE }

    /**
     * "Use for all titles" (P3.3b, D75): this title's stereo mode / swap eyes become the profile defaults and the title
     * override is cleared, so the title keeps its look and every title without its own choice gets it too. P5.1: the
     * projection stays with the title ([XrProjectionMode]), and so does the film's position (P7.8).
     */
    fun saveTitleAsDefaults() {
        if (closed) return
        val o = _state.value.titleOverride
        if (o.stereoMode == null && o.swapEyes == null) return
        updateDefaults { it.copy(stereoMode = o.stereoMode ?: it.stereoMode, swapEyes = o.swapEyes ?: it.swapEyes) }
        updateTitle { XrTitleOverride(projection = it.projection, filmPosition = it.filmPosition) }
    }

    /** Puts the screen in front of where the head looks (yaw only; not stored). False when no head pose is known. */
    fun recenter(): Boolean {
        if (closed) return false
        val yaw = headPose()?.let(XrRecenter::yawDegFor) ?: return false
        XrLog.i(COMPONENT, "recenter", "yawDeg" to yaw)
        update { it.copy(recenterYawDeg = yaw) }
        return true
    }

    /** Debug runs only (`--es view yaw=<deg>`): turns the scene as [recenter] would, for a headset that cannot turn its head. */
    fun debugYaw(yawDeg: Float) = update { it.copy(recenterYawDeg = yawDeg) }

    fun close() {
        if (closed) return
        flushDefaults()
        flushTitle()
        closed = true
        if (current === this) current = null
        scope.cancel()
    }

    // --- internals ---

    private fun updateTitle(transform: (XrTitleOverride) -> XrTitleOverride) {
        if (closed) return
        val key = _state.value.titleKey ?: return
        val next = transform(_state.value.titleOverride)
        if (next == _state.value.titleOverride) return
        update { it.copy(titleOverride = next) }
        if (pendingTitle == null) titleWrites++
        pendingTitle = key to next
        if (pendingTitleJob == null) pendingTitleJob = scope.launch { delay(writeDelayMs); pendingTitleJob = null; flushTitle() }
    }

    /** Starts the pending defaults write now (the delay ran out, or [close]). */
    private fun flushDefaults() {
        pendingDefaultsJob?.cancel()
        pendingDefaultsJob = null
        val v = pendingDefaults ?: return
        pendingDefaults = null
        persist(isTitle = false) { repository.setDefaults(v) }
    }

    /** Starts the pending title write now (the delay ran out, a title change, or [close]). */
    private fun flushTitle() {
        pendingTitleJob?.cancel()
        pendingTitleJob = null
        val (key, o) = pendingTitle ?: return
        pendingTitle = null
        persist(isTitle = true) { repository.setTitleOverride(key, o) }
    }

    /** The write itself: [writeScope] + NonCancellable, so closing the theater never drops it. The counter was taken when it was scheduled. */
    private fun persist(isTitle: Boolean, write: suspend () -> Unit) {
        val titleJobAtStart = titleJob
        writeScope.launch {
            try {
                withContext(NonCancellable) { writeLock.withLock { write() } }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                XrLog.w(COMPONENT, "view settings write failed", throwable = t)
            } finally {
                if (isTitle) {
                    if (titleJob === titleJobAtStart && titleWrites > 0) titleWrites--
                } else if (defaultsWrites > 0) {
                    defaultsWrites--
                }
            }
        }
    }

    private inline fun update(transform: (State) -> State) {
        if (closed) return
        _state.value = transform(_state.value)
        resolveAndApply()
    }

    private fun resolveAndApply() {
        if (closed) return
        val s = _state.value
        val effective = XrViewResolver.resolve(s.defaults, s.titleOverride, s.detected, debugLayout(), s.recenterYawDeg,
            s.detectedProjection, s.frameAspect,
            unavailable = s.failedEnvironments.keys + (XrEnvironmentMode.entries - s.environments.toSet()))
            .let { if (s.glowTooSlow) it.copy(glow = null) else it }
        if (effective != s.effective) _state.value = s.copy(effective = effective)
        if (effective == lastApplied) return
        lastApplied = effective
        XrLog.i(COMPONENT, "apply", "stereo" to "${effective.stereo.packing}${if (effective.stereo.swapEyes) "+swap" else ""}",
            "source" to effective.stereoSource, "projection" to (effective.projection ?: "FLAT"), "widthM" to effective.rig.widthM, "distanceM" to effective.rig.distanceM,
            "curvature" to effective.rig.curvature, "tiltDeg" to effective.rig.tiltDeg, "heightM" to effective.rig.heightM,
            "yawDeg" to effective.rig.yawDeg, "subtitleDepthM" to effective.subtitleDepthM, "environment" to effective.environment)
        apply(effective)
    }

    companion object {
        private const val COMPONENT = "view"

        /** Coalescing window of store writes (menu steps). */
        const val WRITE_DELAY_MS = 300L

        /** App-lifetime scope for the store writes, so they survive the theater (main thread; DataStore does its own IO). */
        val appWriteScope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

        /** The live theater's settings (set by `XrTheater.start`, cleared on close); the P3.3b menu's entry point. Main thread. */
        var current: TheaterViewSettings? = null
    }
}
