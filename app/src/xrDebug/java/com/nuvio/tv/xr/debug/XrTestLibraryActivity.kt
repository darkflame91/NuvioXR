package com.nuvio.tv.xr.debug

import android.app.Activity
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.border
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Debug-only "XR Test Library": lists the items of the local test-media server (`xr-scripts/serve_test_media.py`,
 * reached through `adb reverse tcp:8765 tcp:8765`) and plays the tapped one like [XrTestLaunchActivity] does: the app's normal player route (same PlayerViewModel), then, in "VR theater" mode, the normal Watch-in-VR handoff.
 * Pointer and D-pad friendly (plain Material 3 components). Debug builds only; no launcher entry: opened from Settings >
 * About ([XrDebugHooksInstaller]), by adb or `xr-scripts/device.sh library`.
 */
class XrTestLibraryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    TestLibraryScreen()
                }
            }
        }
    }
}

private sealed interface LibraryState {
    data object Loading : LibraryState
    data class Error(val message: String) : LibraryState
    data class Ready(val manifest: XrTestManifest) : LibraryState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TestLibraryScreen() {
    val context = LocalContext.current
    var state by remember { mutableStateOf<LibraryState>(LibraryState.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    var engine by rememberSaveable { mutableStateOf<XrLaunchEngine?>(null) }
    var immersive by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(reload) {
        state = LibraryState.Loading
        state = withContext(Dispatchers.IO) {
            runCatching { fetchTestManifest() }
                .fold(
                    onSuccess = { LibraryState.Ready(it) },
                    onFailure = {
                        Log.w(XR_TAG, "Test library: cannot load manifest", it)
                        LibraryState.Error(it.message ?: it.javaClass.simpleName)
                    }
                )
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("XR Test Library", fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { reload++ }) { Text("Refresh") }
        }
        SpatialSoundSwitch()
        Text(
            "Server: $XR_TEST_SERVER_BASE (adb reverse)",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier.padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Engine:")
            FilterChip(selected = engine == null, onClick = { engine = null }, label = { Text("keep") })
            FilterChip(selected = engine == XrLaunchEngine.EXO, onClick = { engine = XrLaunchEngine.EXO }, label = { Text("ExoPlayer") })
            FilterChip(selected = engine == XrLaunchEngine.MPV, onClick = { engine = XrLaunchEngine.MPV }, label = { Text("mpv") })
            Text("  Mode:")
            FilterChip(selected = !immersive, onClick = { immersive = false }, label = { Text("2D window") })
            FilterChip(selected = immersive, onClick = { immersive = true }, label = { Text("VR theater") })
        }

        when (val s = state) {
            LibraryState.Loading -> CenteredMessage { CircularProgressIndicator() }
            is LibraryState.Error -> CenteredMessage {
                Text("Test media server not reachable", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                Text(
                    "The test server on the Mac has to be running. Connect the headset to the Mac by USB and run there:\n" +
                        "xr-scripts/device.sh serve\nxr-scripts/device.sh connect\nThen press Retry.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
                Text(s.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                Button(onClick = { reload++ }) { Text("Retry") }
            }
            is LibraryState.Ready -> {
                if (s.manifest.items.isEmpty()) {
                    CenteredMessage { Text("The server returned an empty manifest.") }
                } else {
                    ItemList(s.manifest) { item ->
                        val request = XrLaunchRequest(
                            url = item.url ?: return@ItemList,
                            title = item.title,
                            mode = if (immersive) XrLaunchMode.IMMERSIVE else XrLaunchMode.TWO_D,
                            engine = engine
                        )
                        launchXrPlayback(context, request)
                        (context as? Activity)?.finish() // HF19: Back in the player must not return to a stale list
                    }
                }
            }
        }
    }
}

/** Sound fields are off in the app (D105); on here, the next film that starts plays them head tracked. */
@Composable
private fun SpatialSoundSwitch() {
    val context = LocalContext.current
    var on by remember { mutableStateOf(XrDebugSettings.spatialSound(context)) }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Row(
        modifier = Modifier
            .padding(vertical = 8.dp)
            .border(3.dp, if (focused) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(12.dp))
            .toggleable(value = on, interactionSource = interaction, indication = LocalIndication.current, role = Role.Switch) {
                on = it
                XrDebugSettings.setSpatialSound(context, it)
            }
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Spatial sound (test)", style = MaterialTheme.typography.titleMedium)
        Switch(checked = on, onCheckedChange = null)
        Text(
            if (on) "On for the next film you start (ExoPlayer)" else "Off",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun CenteredMessage(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) { content() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ItemList(manifest: XrTestManifest, onPlay: (XrTestItem) -> Unit) {
    val missing = manifest.items.count { it.missing }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
        item {
            Text(
                "${manifest.items.size} items" + if (missing > 0) ", $missing missing on the server (greyed out)" else "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        manifest.groups.forEach { (group, items) ->
            item(key = "group:$group") {
                Text(
                    group.uppercase(),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
            items(items, key = { it.id }) { item -> ItemRow(item, onPlay) }
        }
    }
}

@Composable
private fun ItemRow(item: XrTestItem, onPlay: (XrTestItem) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Card(
        onClick = { onPlay(item) },
        enabled = !item.missing,
        interactionSource = interaction,
        border = if (focused) BorderStroke(3.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(item.title, style = MaterialTheme.typography.titleMedium)
            Text(
                "expect: ${item.format}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            item.truth?.let {
                Text("truth: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                if (item.missing) "MISSING on server: ${item.path}" else "${item.id}  ·  ${item.path}" + (item.size?.let { "  ·  ${it / 1024} KiB" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = if (item.missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
            )
        }
    }
}
