package com.nuvio.tv.xr

import android.os.Bundle
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * NuvioXR diagnostics screen (2D panel). P0.2 stub: shows build/device basics and the OpenXR availability probe.
 * P0.3 replaces it with the full capability report (decoders, audio, OpenXR details) and the probe runner.
 * Launch: `adb shell am start -n <appId>/com.nuvio.tv.xr.XrDiagnosticsActivity`.
 */
class XrDiagnosticsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        setContentView(ScrollView(this).apply { addView(text) })

        val header = buildString {
            appendLine("NuvioXR diagnostics (stub, P0.3 will extend)")
            appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (SDK ${android.os.Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${android.os.Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("XR system feature: ${XrRuntime.hasXrSystemFeature(packageManager)}")
        }
        text.text = header + "OpenXR probe: running…"

        lifecycleScope.launch {
            val probe = withContext(Dispatchers.IO) { XrRuntime.probe(this@XrDiagnosticsActivity) }
            XrLog.i("XrDiagnosticsActivity", "probe shown", "status" to probe.status)
            text.text = header + buildString {
                appendLine("OpenXR probe: ${probe.status} (${probe.xrResultName}, stage ${probe.stage})")
                appendLine("Runtime: ${probe.runtimeName ?: "-"} ${probe.runtimeVersion ?: ""}")
                appendLine("System: ${probe.systemName ?: "-"}")
                appendLine("Instance extensions: ${probe.extensionCount}")
            }
        }
    }
}
