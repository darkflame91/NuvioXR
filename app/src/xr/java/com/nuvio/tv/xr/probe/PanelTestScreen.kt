package com.nuvio.tv.xr.probe

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** State of the probe-d test panel; read by the probe script (main thread). PROBE-ONLY. */
class PanelTestState {
    var clicks by mutableIntStateOf(0)
    @Volatile var lastClickNs = 0L
    var slider by mutableFloatStateOf(0.5f)
    var sliderChanges = 0
    var source by mutableStateOf("-")
    val listState = LazyListState()
    @Volatile var buttonBounds: Rect? = null
    @Volatile var sliderBounds: Rect? = null
    @Volatile var listBounds: Rect? = null

    /** Scroll position of the list in px (first visible index × item size + offset). */
    fun listScrollPx(): Int {
        val itemSize = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: 0
        return listState.firstVisibleItemIndex * itemSize + listState.firstVisibleItemScrollOffset
    }
}

/** Plain Material 3 test screen: a button (click), a slider (drag) and a 60-row list (drag-scroll). */
@Composable
fun PanelTestScreen(state: PanelTestState) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF15181E)) {
            Column(modifier = Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("NuvioXR panel probe (d) — input: ${state.source}", fontSize = 20.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Button(
                        onClick = {
                            state.lastClickNs = System.nanoTime()
                            state.clicks++
                        },
                        modifier = Modifier.onGloballyPositioned { state.buttonBounds = it.boundsInWindow() },
                    ) { Text("Click me", fontSize = 18.sp) }
                    Text("clicks: ${state.clicks}", fontSize = 18.sp)
                    Text("slider: ${"%.2f".format(state.slider)}", fontSize = 18.sp)
                }
                Slider(
                    value = state.slider,
                    onValueChange = {
                        state.slider = it
                        state.sliderChanges++
                    },
                    modifier = Modifier.fillMaxWidth().onGloballyPositioned { state.sliderBounds = it.boundsInWindow() },
                )
                LazyColumn(
                    state = state.listState,
                    modifier = Modifier.fillMaxWidth().height(250.dp)
                        .onGloballyPositioned { state.listBounds = it.boundsInWindow() },
                ) {
                    items(60) { index ->
                        Text(
                            "Row #$index",
                            fontSize = 18.sp,
                            modifier = Modifier.fillMaxWidth().height(48.dp)
                                .background(if (index % 2 == 0) Color(0xFF263040) else Color(0xFF1C2430))
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }
}
