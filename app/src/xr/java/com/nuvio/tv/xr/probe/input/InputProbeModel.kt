package com.nuvio.tv.xr.probe.input

import com.nuvio.xr.runtime.diag.ProbeRecorder
import com.nuvio.xr.runtime.diag.ProbeReport
import com.nuvio.xr.runtime.diag.ProbeStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * One input event as the 2D window saw it (probe f). Filled from a `KeyEvent` / `MotionEvent` on the device; the
 * Android-specific names (key code, axis names) are resolved there, everything else here is pure and unit-tested.
 */
data class InputEventRecord(
    val seq: Int,
    /** ms since the probe started (uptime clock). */
    val tMs: Long,
    /** "key", "motion", "back" (OnBackPressedDispatcher callback) or "device" (added/removed/changed). */
    val kind: String,
    /** Which Activity dispatch method saw it: key, touch, generic, trackball, callback, listener. */
    val dispatch: String,
    val action: String,
    val actionCode: Int = 0,
    val source: Int = 0,
    val deviceId: Int = 0,
    val deviceName: String? = null,
    val step: String? = null,
    // Key events
    val keyCode: Int? = null,
    val keyName: String? = null,
    val scanCode: Int? = null,
    val repeat: Int? = null,
    val metaState: Int? = null,
    val flags: Int? = null,
    // Motion events
    val pointerCount: Int? = null,
    val toolTypes: List<Int> = emptyList(),
    val buttonState: Int? = null,
    val actionButton: Int? = null,
    val x: Float? = null,
    val y: Float? = null,
    /** Non-zero axis values of pointer 0 other than X/Y (name → value), e.g. AXIS_VSCROLL. */
    val axes: Map<String, Float> = emptyMap(),
    val historySize: Int? = null,
)

/** A connected input device (InputDevice) as seen by the probe. */
data class InputDeviceRecord(
    val id: Int,
    val name: String,
    val sources: Int,
    val vendorId: Int,
    val productId: Int,
    val isVirtual: Boolean,
    val isExternal: Boolean?,
    val keyboardType: Int,
    val controllerNumber: Int,
    /** axis name → "source=… min..max" */
    val motionRanges: List<String>,
    /** key name → supported (InputDevice.hasKeys) for the controller-relevant keys. */
    val hasKeys: Map<String, Boolean>,
)

/** The checklist shown to the user; events are tagged with the current step id. */
data class InputStep(val id: String, val prompt: String)

object InputProbeSteps {
    val STEPS: List<InputStep> = listOf(
        InputStep("free", "Free: anything (not part of the checklist)"),
        InputStep("r_trigger_click", "Point the RIGHT controller at the panel, press and release the TRIGGER (click)"),
        InputStep("r_trigger_drag", "RIGHT trigger: hold, move the pointer across the panel, release (drag)"),
        InputStep("l_trigger_click", "Point the LEFT controller at the panel, press and release the TRIGGER"),
        InputStep("r_grip", "Press and release the RIGHT GRIP"),
        InputStep("l_grip", "Press and release the LEFT GRIP"),
        InputStep("a", "Press and release A"),
        InputStep("b", "Press and release B"),
        InputStep("x", "Press and release X"),
        InputStep("y", "Press and release Y"),
        InputStep("r_stick_dirs", "RIGHT thumbstick: push up, down, left, right (release between)"),
        InputStep("r_stick_click", "RIGHT thumbstick: press it down (click)"),
        InputStep("l_stick_dirs", "LEFT thumbstick: push up, down, left, right"),
        InputStep("l_stick_click", "LEFT thumbstick: press it down (click)"),
        InputStep("menu", "Press the MENU button (left controller, three lines)"),
        InputStep("stick_scroll", "Point at the event list and scroll with the RIGHT thumbstick up/down"),
        InputStep("hover", "Move the pointer over the panel without pressing anything"),
        InputStep("hand_pinch", "Put the controllers down: with your hand, point and PINCH (click)"),
        InputStep("hand_pinch_drag", "Hand: pinch, hold, move, release (drag)"),
        InputStep("hand_scroll", "Hand: pinch and scroll the event list"),
    )
}

/** Pure name tables and formatting for [InputEventRecord] (Android constants, values from the SDK). */
object InputProbeFormat {
    /** InputDevice.SOURCE_* (full values; a source matches when all its bits are set). Order: specific first. */
    private val SOURCES = listOf(
        0x00000101 to "keyboard",
        0x00000201 to "dpad",
        0x00000401 to "gamepad",
        0x00001002 to "touchscreen",
        0x00002002 to "mouse",
        0x0000C002 to "bluetooth_stylus",
        0x00004002 to "stylus",
        0x00010004 to "trackball",
        0x00020004 to "mouse_relative",
        0x00100008 to "touchpad",
        0x00200000 to "touch_navigation",
        0x00400000 to "rotary_encoder",
        0x01000010 to "joystick",
        0x02000001 to "hdmi",
        0x04000000 to "sensor",
    )

    fun sourceNames(source: Int): List<String> {
        if (source == 0) return listOf("unknown")
        val names = mutableListOf<String>()
        var covered = 0
        for ((bits, name) in SOURCES) {
            if (source and bits == bits) {
                if (name == "stylus" && "bluetooth_stylus" in names) continue
                names += name
                covered = covered or bits
            }
        }
        val rest = source and covered.inv()
        if (rest != 0) names += "0x%x".format(Locale.ROOT, rest)
        return names
    }

    fun motionActionName(actionMasked: Int): String = when (actionMasked) {
        0 -> "DOWN"; 1 -> "UP"; 2 -> "MOVE"; 3 -> "CANCEL"; 4 -> "OUTSIDE"; 5 -> "POINTER_DOWN"; 6 -> "POINTER_UP"
        7 -> "HOVER_MOVE"; 8 -> "SCROLL"; 9 -> "HOVER_ENTER"; 10 -> "HOVER_EXIT"; 11 -> "BUTTON_PRESS"
        12 -> "BUTTON_RELEASE"; else -> "ACTION_$actionMasked"
    }

    fun keyActionName(action: Int): String = when (action) {
        0 -> "DOWN"; 1 -> "UP"; 2 -> "MULTIPLE"; else -> "ACTION_$action"
    }

    fun toolTypeName(toolType: Int): String = when (toolType) {
        0 -> "UNKNOWN"; 1 -> "FINGER"; 2 -> "STYLUS"; 3 -> "MOUSE"; 4 -> "ERASER"; 5 -> "PALM"; else -> "TOOL_$toolType"
    }

    /** MotionEvent.BUTTON_* flags. */
    fun buttonNames(buttons: Int): List<String> {
        if (buttons == 0) return emptyList()
        val table = listOf(1 to "PRIMARY", 2 to "SECONDARY", 4 to "TERTIARY", 8 to "BACK", 16 to "FORWARD",
            32 to "STYLUS_PRIMARY", 64 to "STYLUS_SECONDARY")
        val names = table.filter { buttons and it.first != 0 }.map { it.second }.toMutableList()
        val rest = buttons and table.fold(0) { acc, p -> acc or p.first }.inv()
        if (rest != 0) names += "0x%x".format(Locale.ROOT, rest)
        return names
    }

    /** Short signature used for the per-step summary, e.g. `key DOWN KEYCODE_BUTTON_A [gamepad]`. */
    fun signature(r: InputEventRecord): String = when (r.kind) {
        "key" -> "key ${r.action} ${r.keyName ?: r.keyCode} [${sourceNames(r.source).joinToString("|")}]"
        "motion" -> buildString {
            append("motion ").append(r.action).append(" [").append(sourceNames(r.source).joinToString("|")).append(']')
            if (r.toolTypes.isNotEmpty()) append(" tool=").append(r.toolTypes.joinToString("+") { toolTypeName(it) })
            r.buttonState?.let { if (it != 0) append(" btn=").append(buttonNames(it).joinToString("+")) }
            r.actionButton?.let { if (it != 0) append(" actionBtn=").append(buttonNames(it).joinToString("+")) }
            if (r.axes.isNotEmpty()) append(" axes=").append(r.axes.keys.sorted().joinToString("+"))
        }
        else -> "${r.kind} ${r.action}"
    }

    /** One display line. */
    fun line(r: InputEventRecord): String = buildString {
        append("%7.2fs ".format(Locale.ROOT, r.tMs / 1000.0))
        append(signature(r))
        if (r.kind == "key") {
            append(" sc=").append(r.scanCode).append(" rep=").append(r.repeat)
            if ((r.metaState ?: 0) != 0) append(" meta=0x%x".format(Locale.ROOT, r.metaState))
        }
        if (r.kind == "motion") {
            if (r.x != null) append(" x=%.0f y=%.0f".format(Locale.ROOT, r.x, r.y ?: 0f))
            r.axes.forEach { (k, v) -> append(' ').append(k.removePrefix("AXIS_").lowercase()).append('=').append("%.2f".format(Locale.ROOT, v)) }
        }
        if (r.kind != "back") append(" dev=").append(r.deviceName ?: "?").append('(').append(r.deviceId).append(')')
    }

    /** Last [max] display lines, collapsing runs of events with the same signature and device into one "×N" line. */
    fun compactForDisplay(records: List<InputEventRecord>, max: Int = 20): List<String> {
        val out = ArrayDeque<Pair<String, Int>>() // (key, count) for the newest entries first
        val lines = ArrayDeque<String>()
        for (r in records.asReversed()) {
            val key = signature(r) + "@" + r.deviceId
            val last = out.lastOrNull()
            if (last != null && last.first == key && (r.action == "MOVE" || r.action == "HOVER_MOVE" || r.action == "SCROLL")) {
                out.removeLast()
                out.addLast(key to last.second + 1)
                continue
            }
            if (out.size >= max) break
            out.addLast(key to 1)
            lines.addLast(line(r))
        }
        return lines.mapIndexed { i, l -> if (out[i].second > 1) "$l  ×${out[i].second}" else l }
    }
}

/**
 * Detail file `xr-diag/probe-f-<runId>.detail.json`, schema `nuvioxr.probe.f` v1, plus the `nuvioxr.probe` v1 summary
 * ([probeReport]) written through XrDiag.writeProbeReport as `probe-f-<runId>.json`. Pure: unit-tested.
 */
object InputProbeJson {
    const val SCHEMA = "nuvioxr.probe.f"
    const val VERSION = 1

    fun event(r: InputEventRecord): JsonObject = buildJsonObject {
        put("seq", r.seq)
        put("tMs", r.tMs)
        put("kind", r.kind)
        put("dispatch", r.dispatch)
        put("action", r.action)
        put("actionCode", r.actionCode)
        if (r.step != null) put("step", r.step)
        if (r.kind == "key" || r.kind == "motion") {
            put("source", "0x%x".format(Locale.ROOT, r.source))
            put("sources", JsonArray(InputProbeFormat.sourceNames(r.source).map { JsonPrimitive(it) }))
            put("deviceId", r.deviceId)
            put("deviceName", r.deviceName)
        } else if (r.deviceName != null) {
            put("deviceId", r.deviceId)
            put("deviceName", r.deviceName)
        }
        if (r.kind == "key") {
            put("keyCode", r.keyCode)
            put("keyName", r.keyName)
            put("scanCode", r.scanCode)
            put("repeat", r.repeat)
            put("metaState", r.metaState)
            put("flags", r.flags?.let { "0x%x".format(Locale.ROOT, it) })
        }
        if (r.kind == "motion") {
            put("pointerCount", r.pointerCount)
            put("toolTypes", JsonArray(r.toolTypes.map { JsonPrimitive(InputProbeFormat.toolTypeName(it)) }))
            put("buttonState", r.buttonState)
            put("buttons", JsonArray(InputProbeFormat.buttonNames(r.buttonState ?: 0).map { JsonPrimitive(it) }))
            put("actionButton", r.actionButton)
            put("x", r.x)
            put("y", r.y)
            put("axes", JsonObject(r.axes.mapValues { JsonPrimitive(it.value) }))
            put("historySize", r.historySize)
        }
    }

    fun device(d: InputDeviceRecord): JsonObject = buildJsonObject {
        put("id", d.id)
        put("name", d.name)
        put("sources", "0x%x".format(Locale.ROOT, d.sources))
        put("sourceNames", JsonArray(InputProbeFormat.sourceNames(d.sources).map { JsonPrimitive(it) }))
        put("vendorId", d.vendorId)
        put("productId", d.productId)
        put("isVirtual", d.isVirtual)
        put("isExternal", d.isExternal)
        put("keyboardType", d.keyboardType)
        put("controllerNumber", d.controllerNumber)
        put("motionRanges", JsonArray(d.motionRanges.map { JsonPrimitive(it) }))
        put("hasKeys", JsonObject(d.hasKeys.filterValues { it }.mapValues { JsonPrimitive(true) }))
    }

    /** Per step: distinct event signatures with counts (what each physical input produced). */
    fun summary(records: List<InputEventRecord>): JsonObject = buildJsonObject {
        val byStep = records.filter { it.kind != "device" }.groupBy { it.step ?: "none" }
        put("byStep", buildJsonObject {
            for ((step, list) in byStep) {
                put(step, buildJsonObject {
                    list.groupingBy { InputProbeFormat.signature(it) + " dev=" + (it.deviceName ?: it.deviceId) }
                        .eachCount().entries.sortedByDescending { it.value }
                        .forEach { (sig, count) -> put(sig, count) }
                })
            }
        })
        put("keyCodes", buildJsonObject {
            records.filter { it.kind == "key" }.groupingBy { it.keyName ?: it.keyCode.toString() }.eachCount()
                .toSortedMap().forEach { (k, v) -> put(k, v) }
        })
        put("motion", buildJsonObject {
            records.filter { it.kind == "motion" }
                .groupingBy { "${it.action} [${InputProbeFormat.sourceNames(it.source).joinToString("|")}]" }.eachCount()
                .toSortedMap().forEach { (k, v) -> put(k, v) }
        })
        put("axesSeen", JsonArray(records.flatMap { it.axes.keys }.distinct().sorted().map { JsonPrimitive(it) }))
    }

    fun report(
        runId: String,
        startedAt: String,
        savedAt: String,
        reason: String,
        device: Map<String, String>,
        devices: List<InputDeviceRecord>,
        records: List<InputEventRecord>,
        droppedEvents: Int,
    ): JsonObject = buildJsonObject {
        put("schema", SCHEMA)
        put("version", VERSION)
        put("runId", runId)
        put("startedAt", startedAt)
        put("savedAt", savedAt)
        put("saveReason", reason)
        put("device", JsonObject(device.mapValues { JsonPrimitive(it.value) }))
        put("inputDevices", buildJsonArray { devices.forEach { add(device(it)) } })
        put("steps", buildJsonArray {
            InputProbeSteps.STEPS.forEach { s -> add(buildJsonObject { put("id", s.id); put("prompt", s.prompt) }) }
        })
        put("eventCount", records.size)
        put("droppedEvents", droppedEvents)
        put("summary", summary(records))
        put("events", buildJsonArray { records.forEach { add(event(it)) } })
    }

    /**
     * `nuvioxr.probe` v1 summary of a save. What an input *means* needs a person (the probe only records), so the
     * single check `checklist` says how far the checklist got: PASS when every checklist step (all but `free`) received
     * at least one key/motion event, PARTIAL when some did, SKIPPED when none did; that is also the report status.
     * Event counts per step are metric `eventsByStep`; `needsUser` asks for the review and lists steps without events.
     */
    fun probeReport(
        runId: String,
        title: String,
        generatedAt: String,
        reason: String,
        devices: List<InputDeviceRecord>,
        records: List<InputEventRecord>,
        droppedEvents: Int,
        detailFile: String,
    ): ProbeReport {
        val recorder = ProbeRecorder("f", title, runId, clockMs = { 0L })
        val counts = records.filter { it.kind != "device" }.groupingBy { it.step ?: "none" }.eachCount()
        val checklist = InputProbeSteps.STEPS.filter { it.id != "free" }
        val missing = checklist.filter { (counts[it.id] ?: 0) == 0 }
        val done = checklist.size - missing.size
        val status = when {
            done == 0 -> ProbeStatus.SKIPPED
            missing.isEmpty() -> ProbeStatus.PASS
            else -> ProbeStatus.PARTIAL
        }
        recorder.check("checklist", status, "$done/${checklist.size} steps received input events")
        recorder.metric("saveReason", reason)
        recorder.metric("eventCount", records.size)
        recorder.metric("droppedEvents", droppedEvents)
        recorder.metric("inputDevices", devices.map { it.name })
        recorder.metric("eventsByStep", InputProbeSteps.STEPS.map { it.id }.plus(counts.keys).distinct()
            .associateWith { counts[it] ?: 0 })
        recorder.metric("keyCodes", records.filter { it.kind == "key" }
            .groupingBy { it.keyName ?: it.keyCode.toString() }.eachCount().toSortedMap())
        recorder.metric("axesSeen", records.flatMap { it.axes.keys }.distinct().sorted())
        recorder.metric("detailFile", detailFile)
        recorder.needsUser("review what each step produced (byStep in $detailFile) for the P1.2/P1.3 input mapping")
        if (missing.isNotEmpty()) recorder.needsUser("steps without events: ${missing.joinToString(", ") { it.id }}")
        val summary = "${records.size} events, $done/${checklist.size} checklist steps with input (saved: $reason); " +
            "details in $detailFile"
        return recorder.build(generatedAt, summary, status)
    }
}
