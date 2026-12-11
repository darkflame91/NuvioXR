package com.nuvio.tv.xr.probe.input

import android.content.Intent
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.tv.xr.probe.XrProbes
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.util.concurrent.Executors

/**
 * Probe (f): what a Meta Quest (or any headset) delivers to a normal 2D panel app (P0.6f; input for P1.2 tap layer,
 * hook H5 and P1.3 key mapping). Logs every KeyEvent and MotionEvent the window receives (and the back callback, and
 * input device changes), shows the last ~20 (moves collapsed) plus a step-by-step checklist of controller/hand inputs
 * to try; each event is tagged with the current step. All events are passed on (Compose keeps working), except that
 * Back does not close the screen: use "Save & exit".
 *
 * On "Save", on "Save & exit", in onStop, and when started again with `--es action save` (automation) it writes the
 * detail file `xr-diag/probe-f-<runId>.detail.json`, then the `nuvioxr.probe` summary `probe-f-<runId>.json`
 * (+ `probe-f-latest.json`, `probes-latest.json`) through XrDiag.writeProbeReport. adb (debug builds; exported only in xrDebug):
 * `adb shell am start -n com.nuvio.xr.debug/com.nuvio.tv.xr.probe.input.XrInputProbeActivity --es runId ID`,
 * or `xr-scripts/device.sh probe f`. Extra `probe` is accepted and ignored.
 */
class XrInputProbeActivity : ComponentActivity() {

    private val startUptime = SystemClock.uptimeMillis()
    private val startedAt = XrDiag.timestamp("yyyy-MM-dd'T'HH:mm:ss'Z'")
    private var runId = ""
    private val records = ArrayList<InputEventRecord>()
    private var dropped = 0
    private var seq = 0
    private var dirty = false

    private var stepIndex by mutableIntStateOf(1)
    private var display by mutableStateOf<List<String>>(emptyList())
    private var counter by mutableIntStateOf(0)
    private var saveStatus by mutableStateOf("not saved yet")

    private val io = Executors.newSingleThreadExecutor { Thread(it, "probe-f-io").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private var refreshPosted = false

    private val inputManager by lazy { getSystemService(InputManager::class.java) }
    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = deviceEvent("ADDED", deviceId)
        override fun onInputDeviceRemoved(deviceId: Int) = deviceEvent("REMOVED", deviceId)
        override fun onInputDeviceChanged(deviceId: Int) = deviceEvent("CHANGED", deviceId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runId = intent?.getStringExtra(EXTRA_RUN_ID)?.takeIf { it.isNotBlank() }
            ?: "f-${XrDiag.timestamp("yyyyMMdd-HHmmss")}"
        XrLog.i(COMPONENT, "start", "runId" to runId)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                add(InputEventRecord(0, 0, "back", "callback", "BACK_INVOKED"))
            }
        })
        inputManager?.registerInputDeviceListener(deviceListener, main)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Screen()
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun Screen() {
        val steps = InputProbeSteps.STEPS
        val step = steps[stepIndex]
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Probe f: 2D input   runId $runId   events $counter", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text("Step ${stepIndex}/${steps.size - 1}: ${step.prompt}", fontSize = 18.sp, color = MaterialTheme.colorScheme.primary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { stepIndex = (stepIndex - 1).coerceAtLeast(0) }) { Text("Prev") }
                Button(onClick = { stepIndex = (stepIndex + 1).coerceAtMost(steps.size - 1) }) { Text("Next step") }
                OutlinedButton(onClick = { stepIndex = 0 }) { Text("Free mode") }
                Button(onClick = { save("button") }) { Text("Save") }
                Button(onClick = { save("exit"); finish() }) { Text("Save & exit") }
            }
            Text(saveStatus, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                LazyColumn(Modifier.width(300.dp)) {
                    itemsIndexed(steps) { i, s ->
                        val mark = when {
                            i == stepIndex -> "▶ "
                            i < stepIndex && i > 0 -> "✓ "
                            else -> "   "
                        }
                        Text("$mark$i. ${s.prompt}", fontSize = 12.sp,
                            color = if (i == stepIndex) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    }
                }
                LazyColumn(Modifier.fillMaxWidth()) {
                    itemsIndexed(display) { _, line -> Text(line, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        when (intent.getStringExtra(EXTRA_ACTION)) {
            "save" -> save("intent")
            "exit" -> { save("intent-exit"); finish() }
        }
    }

    override fun onStop() {
        if (dirty) save("onStop")
        super.onStop()
    }

    override fun onDestroy() {
        inputManager?.unregisterInputDeviceListener(deviceListener)
        io.shutdown()
        super.onDestroy()
    }

    // --- capture ---------------------------------------------------------------------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        add(keyRecord(event))
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        add(motionRecord(ev, "touch"))
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        add(motionRecord(ev, "generic"))
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTrackballEvent(ev: MotionEvent): Boolean {
        add(motionRecord(ev, "trackball"))
        return super.dispatchTrackballEvent(ev)
    }

    private fun keyRecord(e: KeyEvent) = InputEventRecord(
        seq = 0, tMs = 0, kind = "key", dispatch = "key",
        action = InputProbeFormat.keyActionName(e.action), actionCode = e.action,
        source = e.source, deviceId = e.deviceId, deviceName = e.device?.name,
        keyCode = e.keyCode, keyName = KeyEvent.keyCodeToString(e.keyCode), scanCode = e.scanCode,
        repeat = e.repeatCount, metaState = e.metaState, flags = e.flags,
    )

    private fun motionRecord(e: MotionEvent, dispatch: String): InputEventRecord {
        val axes = LinkedHashMap<String, Float>()
        val axisIds = LinkedHashSet<Int>()
        e.device?.motionRanges?.forEach { axisIds += it.axis }
        axisIds += EXTRA_AXES
        for (axis in axisIds) {
            if (axis == MotionEvent.AXIS_X || axis == MotionEvent.AXIS_Y) continue
            val v = runCatching { e.getAxisValue(axis) }.getOrDefault(0f)
            if (v != 0f) axes[MotionEvent.axisToString(axis) ?: "AXIS_$axis"] = v
        }
        return InputEventRecord(
            seq = 0, tMs = 0, kind = "motion", dispatch = dispatch,
            action = InputProbeFormat.motionActionName(e.actionMasked), actionCode = e.action,
            source = e.source, deviceId = e.deviceId, deviceName = e.device?.name,
            pointerCount = e.pointerCount, toolTypes = (0 until e.pointerCount).map { e.getToolType(it) },
            buttonState = e.buttonState, actionButton = if (Build.VERSION.SDK_INT >= 23) e.actionButton else null,
            x = e.x, y = e.y, axes = axes, historySize = e.historySize, flags = e.flags,
        )
    }

    private fun deviceEvent(action: String, deviceId: Int) {
        val name = InputDevice.getDevice(deviceId)?.name
        add(InputEventRecord(0, 0, "device", "listener", action, deviceId = deviceId, deviceName = name))
    }

    /** Main thread only. */
    private fun add(record: InputEventRecord) {
        val r = record.copy(
            seq = ++seq,
            tMs = SystemClock.uptimeMillis() - startUptime,
            step = InputProbeSteps.STEPS[stepIndex].id,
        )
        if (records.size >= MAX_EVENTS) dropped++ else records += r
        dirty = true
        if (r.kind != "motion" || (r.action != "MOVE" && r.action != "HOVER_MOVE")) {
            XrLog.d(COMPONENT, "event ${InputProbeFormat.line(r)}")
        }
        if (!refreshPosted) {
            refreshPosted = true
            main.postDelayed({
                refreshPosted = false
                display = InputProbeFormat.compactForDisplay(records.takeLast(400), 20)
                counter = records.size + dropped
            }, 50)
        }
    }

    // --- report ----------------------------------------------------------------------------------------------------

    /** Main thread: snapshots the events, writes on the io thread. */
    private fun save(reason: String) {
        val snapshot = ArrayList(records)
        val droppedNow = dropped
        val devices = inputDevices()
        dirty = false
        val dir = XrDiag.directory(this)
        val target = File(dir, "probe-f-${XrDiag.safeName(runId)}.detail.json")
        val deviceInfo = mapOf(
            "manufacturer" to Build.MANUFACTURER, "model" to Build.MODEL, "sdk" to Build.VERSION.SDK_INT.toString(),
            "release" to Build.VERSION.RELEASE, "app" to packageName,
        )
        val savedAt = XrDiag.timestamp("yyyy-MM-dd'T'HH:mm:ss'Z'")
        runCatching {
            io.execute {
                val result = runCatching {
                    val json = InputProbeJson.report(runId, startedAt, savedAt, reason, deviceInfo, devices, snapshot, droppedNow)
                    XrDiag.writeAtomically(target, PRETTY.encodeToString(JsonElement.serializer(), json))
                    val title = XrProbes.info("f")?.title ?: "2D input"
                    XrDiag.writeProbeReport(this, InputProbeJson.probeReport(
                        runId, title, savedAt, reason, devices, snapshot, droppedNow, target.name,
                    ))
                }
                XrLog.i(COMPONENT, "saved", "runId" to runId, "reason" to reason, "events" to snapshot.size,
                    "ok" to result.isSuccess, "path" to target.absolutePath)
                result.exceptionOrNull()?.let { XrLog.e(COMPONENT, "save failed", throwable = it) }
                XrDiag.flush()
                main.post { saveStatus = if (result.isSuccess) "saved ${snapshot.size} events ($reason) to ${target.absolutePath}" else "save failed: ${result.exceptionOrNull()?.message}" }
            }
        }.onFailure { XrLog.w(COMPONENT, "save skipped (io stopped)", "reason" to reason) }
    }

    private fun inputDevices(): List<InputDeviceRecord> = InputDevice.getDeviceIds().toList().mapNotNull { id ->
        val d = InputDevice.getDevice(id) ?: return@mapNotNull null
        val has = runCatching { d.hasKeys(*PROBE_KEYS) }.getOrNull()
        InputDeviceRecord(
            id = id,
            name = d.name,
            sources = d.sources,
            vendorId = d.vendorId,
            productId = d.productId,
            isVirtual = d.isVirtual,
            isExternal = if (Build.VERSION.SDK_INT >= 29) d.isExternal else null,
            keyboardType = d.keyboardType,
            controllerNumber = d.controllerNumber,
            motionRanges = d.motionRanges.map {
                "${MotionEvent.axisToString(it.axis)} src=0x%x %.2f..%.2f".format(it.source, it.min, it.max)
            },
            hasKeys = PROBE_KEYS.withIndex().associate { (i, code) -> KeyEvent.keyCodeToString(code) to (has?.getOrNull(i) == true) },
        )
    }

    companion object {
        const val EXTRA_RUN_ID = "runId"
        /** `save` writes the report now; `exit` saves and closes (automation via adb). */
        const val EXTRA_ACTION = "action"
        private const val COMPONENT = "probe-f"
        private const val MAX_EVENTS = 20_000
        private val PRETTY = Json { prettyPrint = true }
        private val EXTRA_AXES = intArrayOf(
            MotionEvent.AXIS_SCROLL, MotionEvent.AXIS_VSCROLL, MotionEvent.AXIS_HSCROLL, MotionEvent.AXIS_RELATIVE_X,
            MotionEvent.AXIS_RELATIVE_Y, MotionEvent.AXIS_PRESSURE, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
            MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER,
            MotionEvent.AXIS_GAS, MotionEvent.AXIS_BRAKE,
        ).toList()
        private val PROBE_KEYS = intArrayOf(
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
            KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        )
    }
}
