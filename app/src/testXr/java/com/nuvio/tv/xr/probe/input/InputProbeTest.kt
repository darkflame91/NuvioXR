package com.nuvio.tv.xr.probe.input

import com.nuvio.xr.runtime.diag.ProbeReportJson
import com.nuvio.xr.runtime.diag.ProbeStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InputProbeTest {

    private fun key(seq: Int, action: String, name: String, step: String = "a", source: Int = 0x501) = InputEventRecord(
        seq = seq, tMs = seq * 10L, kind = "key", dispatch = "key", action = action, actionCode = if (action == "DOWN") 0 else 1,
        source = source, deviceId = 7, deviceName = "Oculus Touch Right", step = step,
        keyCode = 96, keyName = name, scanCode = 304, repeat = 0, metaState = 0, flags = 8,
    )

    private fun motion(seq: Int, action: String, source: Int = 0x2002, axes: Map<String, Float> = emptyMap(), step: String = "hover") =
        InputEventRecord(
            seq = seq, tMs = seq * 10L, kind = "motion", dispatch = "generic", action = action, actionCode = 7,
            source = source, deviceId = 3, deviceName = "Virtual pointer", step = step, pointerCount = 1,
            toolTypes = listOf(3), buttonState = 0, actionButton = 0, x = 100f + seq, y = 200f, axes = axes, historySize = 0,
        )

    @Test
    fun `source names decode full source values`() {
        assertEquals(listOf("keyboard"), InputProbeFormat.sourceNames(0x101))
        assertEquals(listOf("keyboard", "dpad", "gamepad"), InputProbeFormat.sourceNames(0x101 or 0x201 or 0x401))
        assertEquals(listOf("touchscreen"), InputProbeFormat.sourceNames(0x1002))
        assertEquals(listOf("mouse"), InputProbeFormat.sourceNames(0x2002))
        assertEquals(listOf("bluetooth_stylus"), InputProbeFormat.sourceNames(0xC002))
        assertEquals(listOf("joystick"), InputProbeFormat.sourceNames(0x1000010))
        assertEquals(listOf("unknown"), InputProbeFormat.sourceNames(0))
        assertEquals(listOf("keyboard", "0x10000000"), InputProbeFormat.sourceNames(0x10000101))
    }

    @Test
    fun `action, tool and button names`() {
        assertEquals("HOVER_MOVE", InputProbeFormat.motionActionName(7))
        assertEquals("SCROLL", InputProbeFormat.motionActionName(8))
        assertEquals("BUTTON_PRESS", InputProbeFormat.motionActionName(11))
        assertEquals("ACTION_99", InputProbeFormat.motionActionName(99))
        assertEquals("UP", InputProbeFormat.keyActionName(1))
        assertEquals("MOUSE", InputProbeFormat.toolTypeName(3))
        assertEquals(listOf("PRIMARY", "BACK"), InputProbeFormat.buttonNames(1 or 8))
        assertEquals(listOf("SECONDARY", "0x100"), InputProbeFormat.buttonNames(2 or 0x100))
        assertTrue(InputProbeFormat.buttonNames(0).isEmpty())
    }

    @Test
    fun `signature and line`() {
        val k = key(1, "DOWN", "KEYCODE_BUTTON_A")
        assertEquals("key DOWN KEYCODE_BUTTON_A [keyboard|gamepad]", InputProbeFormat.signature(k))
        val line = InputProbeFormat.line(k)
        assertTrue(line.contains("sc=304") && line.contains("dev=Oculus Touch Right(7)"), line)
        val m = motion(2, "SCROLL", axes = mapOf("AXIS_VSCROLL" to -1f))
        assertEquals("motion SCROLL [mouse] tool=MOUSE axes=AXIS_VSCROLL", InputProbeFormat.signature(m))
        assertTrue(InputProbeFormat.line(m).contains("vscroll=-1.00"), InputProbeFormat.line(m))
    }

    @Test
    fun `display collapses runs of moves and keeps the newest first`() {
        val records = listOf(key(1, "DOWN", "KEYCODE_BUTTON_A")) +
            (2..30).map { motion(it, "HOVER_MOVE") } +
            listOf(key(31, "UP", "KEYCODE_BUTTON_A"))
        val lines = InputProbeFormat.compactForDisplay(records, 20)
        assertEquals(3, lines.size)
        assertTrue(lines[0].contains("key UP"), lines[0])
        assertTrue(lines[1].contains("HOVER_MOVE") && lines[1].endsWith("×29"), lines[1])
        assertTrue(lines[2].contains("key DOWN"), lines[2])

        // Discrete events are never collapsed; the list is capped.
        val many = (1..50).map { key(it, if (it % 2 == 0) "UP" else "DOWN", "KEYCODE_BUTTON_B") }
        assertEquals(20, InputProbeFormat.compactForDisplay(many, 20).size)
        val repeats = (1..5).map { key(it, "DOWN", "KEYCODE_DPAD_DOWN") }
        assertEquals(5, InputProbeFormat.compactForDisplay(repeats, 20).size)
    }

    @Test
    fun `event json for key and motion`() {
        val k = InputProbeJson.event(key(1, "DOWN", "KEYCODE_BUTTON_A"))
        assertEquals("KEYCODE_BUTTON_A", k["keyName"]!!.jsonPrimitive.content)
        assertEquals("0x501", k["source"]!!.jsonPrimitive.content)
        assertEquals(listOf("keyboard", "gamepad"), k["sources"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("0x8", k["flags"]!!.jsonPrimitive.content)
        assertFalse("toolTypes" in k)

        val m = InputProbeJson.event(motion(2, "SCROLL", axes = mapOf("AXIS_VSCROLL" to 1f)))
        assertEquals(listOf("MOUSE"), m["toolTypes"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("1.0", m["axes"]!!.jsonObject["AXIS_VSCROLL"]!!.jsonPrimitive.content)
        assertFalse("keyCode" in m)

        val back = InputProbeJson.event(InputEventRecord(3, 30, "back", "callback", "BACK_INVOKED", step = "b"))
        assertEquals("back", back["kind"]!!.jsonPrimitive.content)
        assertFalse("source" in back)
    }

    @Test
    fun `report has summary by step and round-trips`() {
        val records = listOf(
            key(1, "DOWN", "KEYCODE_BUTTON_A", step = "a"),
            key(2, "UP", "KEYCODE_BUTTON_A", step = "a"),
            motion(3, "HOVER_MOVE", step = "hover"),
            motion(4, "HOVER_MOVE", step = "hover"),
            motion(5, "SCROLL", axes = mapOf("AXIS_VSCROLL" to 1f), step = "stick_scroll"),
            InputEventRecord(6, 60, "device", "listener", "ADDED", deviceId = 9, deviceName = "Touch Left", step = "a"),
        )
        val device = InputDeviceRecord(7, "Oculus Touch Right", 0x501, 0x2833, 0x0137, false, true, 1, 0,
            listOf("AXIS_X src=0x2002 0.00..1.00"), mapOf("KEYCODE_BUTTON_A" to true, "KEYCODE_BUTTON_X" to false))
        val json = InputProbeJson.report("run-f", "2026-12-11T10:00:00Z", "2026-12-11T10:01:00Z", "button",
            mapOf("model" to "Quest 2"), listOf(device), records, droppedEvents = 0)
        val parsed = Json.parseToJsonElement(Json.encodeToString(JsonElement.serializer(), json)).jsonObject
        assertEquals("nuvioxr.probe.f", parsed["schema"]!!.jsonPrimitive.content)
        assertEquals(6, parsed["eventCount"]!!.jsonPrimitive.int)
        assertEquals(InputProbeSteps.STEPS.size, parsed["steps"]!!.jsonArray.size)
        val byStep = parsed["summary"]!!.jsonObject["byStep"]!!.jsonObject
        assertEquals(setOf("a", "hover", "stick_scroll"), byStep.keys)
        assertEquals(2, byStep["hover"]!!.jsonObject.values.single().jsonPrimitive.int)
        assertEquals(2, parsed["summary"]!!.jsonObject["keyCodes"]!!.jsonObject["KEYCODE_BUTTON_A"]!!.jsonPrimitive.int)
        assertEquals(listOf("AXIS_VSCROLL"), parsed["summary"]!!.jsonObject["axesSeen"]!!.jsonArray.map { it.jsonPrimitive.content })
        val dev = parsed["inputDevices"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("KEYCODE_BUTTON_A"), dev["hasKeys"]!!.jsonObject.keys)
        assertEquals("0x501", dev["sources"]!!.jsonPrimitive.content)
        assertEquals(6, parsed["events"]!!.jsonArray.size)
    }

    @Test
    fun `steps start with free mode and ids are unique`() {
        assertEquals("free", InputProbeSteps.STEPS.first().id)
        assertEquals(InputProbeSteps.STEPS.size, InputProbeSteps.STEPS.map { it.id }.toSet().size)
    }

    @Test
    fun `summary report status follows checklist coverage`() {
        val partial = InputProbeJson.probeReport("run-f", "2D input", "2026-12-11T10:01:00Z", "button", emptyList(),
            listOf(key(1, "DOWN", "KEYCODE_BUTTON_A", step = "a"), motion(2, "HOVER_MOVE", step = "free")), 0,
            "probe-f-run-f.detail.json")
        assertEquals(ProbeStatus.PARTIAL, partial.status)
        assertEquals("checklist", partial.checks.single().name)
        @Suppress("UNCHECKED_CAST")
        val byStep = partial.metrics["eventsByStep"] as Map<String, Int>
        assertEquals(1, byStep["a"])
        assertEquals(1, byStep["free"])
        assertEquals(0, byStep["b"])
        assertTrue(partial.needsUser.any { it.startsWith("steps without events:") && "r_grip" in it })
        val parsed = ProbeReportJson.parseOrNull(ProbeReportJson.encode(partial))!!
        assertEquals("f", parsed["probe"]!!.jsonPrimitive.content)
        assertEquals("run-f", parsed["runId"]!!.jsonPrimitive.content)

        val none = InputProbeJson.probeReport("run-f", "2D input", "t", "onStop", emptyList(),
            listOf(motion(1, "HOVER_MOVE", step = "free")), 0, "d.json")
        assertEquals(ProbeStatus.SKIPPED, none.status)

        val all = InputProbeSteps.STEPS.drop(1).mapIndexed { i, s -> key(i + 1, "DOWN", "KEYCODE_BUTTON_A", step = s.id) }
        val pass = InputProbeJson.probeReport("run-f", "2D input", "t", "exit", emptyList(), all, 0, "d.json")
        assertEquals(ProbeStatus.PASS, pass.status)
        assertEquals(1, pass.needsUser.size)
    }
}
