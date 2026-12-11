package com.nuvio.tv.xr

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.diag.CapabilityCollector
import com.nuvio.xr.runtime.diag.CapabilitySummary
import com.nuvio.xr.runtime.diag.SummarySection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * NuvioXR diagnostics screen (2D panel): collects the capability report (build/device, displays, decoders, audio,
 * OpenXR), writes it to `xr-diag/` (see [XrDiag]) and shows a readable summary. Runs once on start, again on
 * "Run again" or a new launch intent. Plain Material 3 buttons and focusable cards: pointer and D-pad usable.
 *
 * adb (debug builds; the activity is exported only in xrDebug, see src/xrDebug/AndroidManifest.xml):
 * `adb shell am start -n com.nuvio.xr.debug/com.nuvio.tv.xr.XrDiagnosticsActivity --es runId ID [--ez openxrSession false]`
 * or `xr-scripts/device.sh diag`. Logs `[diag] done runId=ID path=...` when the report is on disk.
 *
 * The OpenXR part is skipped (and the report says so) while an immersive session is open in this process: Meta Quest
 * allows only one XrInstance per process.
 */
class XrDiagnosticsActivity : ComponentActivity() {

    private var state by mutableStateOf<DiagState>(DiagState.Running)
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    DiagnosticsScreen(state = state, onRunAgain = { run(intent) })
                }
            }
        }
        run(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        run(intent)
    }

    private fun run(intent: Intent?) {
        val runId = intent?.getStringExtra(EXTRA_RUN_ID)
        val withSession = intent?.getBooleanExtra(EXTRA_OPENXR_SESSION, true) ?: true
        job?.cancel()
        state = DiagState.Running
        XrLog.i(COMPONENT, "run", "runId" to runId, "openxrSession" to withSession)
        job = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val report = CapabilityCollector.collect(this@XrDiagnosticsActivity, runId, withSession)
                    val file = XrDiag.writeReport(this@XrDiagnosticsActivity, report)
                    DiagState.Done(CapabilitySummary.sections(report), file.absolutePath)
                }
            }
            state = result.getOrElse { error ->
                XrLog.e(COMPONENT, "diagnostics failed", throwable = error)
                DiagState.Failed("${error.javaClass.simpleName}: ${error.message}")
            }
            val done = state as? DiagState.Done
            XrLog.i(COMPONENT, "done", "runId" to runId, "ok" to (done != null), "path" to done?.reportPath)
            XrDiag.flush()
        }
    }

    companion object {
        /** Optional id echoed into the report (`runId`) and the "done" log line; used by `device.sh diag`. */
        const val EXTRA_RUN_ID = "runId"
        /** false = skip the short-lived XrSession (swapchain formats, refresh rates, reference spaces). */
        const val EXTRA_OPENXR_SESSION = "openxrSession"
        private const val COMPONENT = "diag"
    }
}

private sealed interface DiagState {
    data object Running : DiagState
    data class Done(val sections: List<SummarySection>, val reportPath: String) : DiagState
    data class Failed(val message: String) : DiagState
}

@Composable
private fun DiagnosticsScreen(state: DiagState, onRunAgain: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("NuvioXR diagnostics", fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
            Button(onClick = onRunAgain, enabled = state !is DiagState.Running) { Text("Run again") }
            if (state is DiagState.Running) CircularProgressIndicator(modifier = Modifier.padding(start = 8.dp))
        }
        when (state) {
            DiagState.Running -> Text("Collecting device, decoder, audio and OpenXR capabilities…")
            is DiagState.Failed -> Text("Failed: ${state.message}", color = MaterialTheme.colorScheme.error)
            is DiagState.Done -> {
                Text("Report: ${state.reportPath}", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                    items(state.sections, key = { it.title }) { section -> SectionCard(section) }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(section: SummarySection) {
    // Focusable so the D-pad can move through (and scroll) the list; pointer scrolling works as usual.
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Card(
        modifier = Modifier.fillMaxWidth().focusable(interactionSource = interaction),
        border = if (focused) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(section.title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            section.lines.forEach { Text(it, fontSize = 14.sp) }
        }
    }
}
