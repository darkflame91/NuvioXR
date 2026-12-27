package com.nuvio.tv.xr.view

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Remove
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.player.PlayerOverlayScaffold
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.xr.player.XrHmdMenu
import com.nuvio.tv.xr.player.XrMenuExit
import com.nuvio.tv.xr.env.EnvironmentProblem
import com.nuvio.tv.xr.theater.PictureSharpness
import com.nuvio.tv.xr.theater.TheaterGlow
import com.nuvio.tv.xr.theater.XrGlowMode
import com.nuvio.xr.runtime.depth.DepthGpu
import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.math.VrProjection
import kotlinx.coroutines.delay

/** The stereo row's value is wider than the other rows': its type names are long and its label short (HF13). */
private val STEREO_VALUE_WIDTH = 190.dp

/**
 * P3.3b: the HMD view-settings menu (R8; ARCHITECTURE.md §9 "Menu (P3.3b)"; D75, D76). Composed by
 * [com.nuvio.tv.xr.player.XrPlayerControlsSlot.PanelContent] on the immersive controls panel (the theater passes it),
 * under the 2D player's theme; shown while [XrHmdMenu.isOpen] (the HMD button, hook H7a).
 *
 * Looks like upstream's player panels: upstream's own [PlayerOverlayScaffold] (scrim, fade), title in
 * `headlineMedium`, white text, bordered step cards with the focus ring. Left column = surroundings and screen rig (profile defaults);
 * right column = 3D of this title (stereo mode, swap eyes) and the actions. All buttons are TV Material
 * cards: the VR pointer clicks them through the tap layer (semantics OnClick), the sticks move D-pad focus, and B/Y
 * closes the menu in the theater's back chain (`XrTheater.onBack`). Every change goes through [XrViewMenuActions].
 */
@Composable
fun XrViewMenu(settings: TheaterViewSettings) {
    val open = XrHmdMenu.isOpen
    val state by settings.state.collectAsState()
    val defaults = state.defaults
    val rows = XrViewMenuModel.titleRows(state)
    val firstFocus = remember { FocusRequester() }
    // P5.1: VR video surrounds the viewer; focus starts on the projection instead. P5.3: rows for a flat screen are gone.
    val flat = XrViewMenuModel.flatScreen(state)
    var menuFocused by remember { mutableStateOf(false) }
    // BL52 b: a failure comes a moment after the choice, while the menu is open.
    val context = LocalContext.current
    val gpuAvailable = remember { DepthGpu.available(context) }
    val gpuFailed by produceState(DepthGpu.failed, open) {
        while (open) {
            value = DepthGpu.failed
            delay(500)
        }
    }

    LaunchedEffect(open) {
        if (!open) return@LaunchedEffect
        delay(120)
        runCatching { firstFocus.requestFocus() }
    }
    // P5.3: the focused row may be one that VR video leaves out (the detection arrived while the menu was open).
    LaunchedEffect(flat, state.effective.real3d) {  // P7.8: real 3D changes a row too
        if (!open) return@LaunchedEffect
        delay(120)
        if (!menuFocused) runCatching { firstFocus.requestFocus() }
    }
    // P4.5h: the row that goes off may have the focus, and a lost focus would leave the sticks without a target.
    var depthRowFocused by remember { mutableStateOf(false) }
    LaunchedEffect(state.discSubtitleDepth) {
        if (open && state.discSubtitleDepth && depthRowFocused) runCatching { firstFocus.requestFocus() }
    }

    PlayerOverlayScaffold(
        visible = open,
        onDismiss = { XrHmdMenu.close() },
        captureKeys = false,
        contentPadding = PaddingValues(start = 40.dp, end = 40.dp, top = 24.dp, bottom = 40.dp),
    ) {
        Column(
            modifier = Modifier.align(Alignment.BottomStart).onFocusChanged { menuFocused = it.hasFocus },
            verticalArrangement = Arrangement.Bottom,
        ) {
            Row(  // P6.8c: the button for hands without BACK
                modifier = Modifier.padding(bottom = NuvioTheme.spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.xr_view_menu_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White,
                )
                XrMenuExit.LeaveButton({ XrHmdMenu.close() })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(36.dp), verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.width(410.dp)) {
                    SectionHeader(stringResource(R.string.xr_view_section_screen))
                    if (flat) {
                        // P7.1: first, because a scene decides whether the rows below do anything.
                        val environment = XrViewMenuModel.environmentRow(state)
                        StepRow(
                            label = stringResource(R.string.xr_view_environment),
                            note = when (environment.problem) {
                                EnvironmentProblem.VR_VIDEO -> null  // the row is not shown then
                                EnvironmentProblem.FAILED -> stringResource(R.string.xr_view_env_failed)
                                EnvironmentProblem.TOO_SLOW -> stringResource(R.string.xr_view_env_too_slow)
                                null -> null
                            },
                            value = stringResource(environment.chosen.labelRes()),
                            decIcon = Icons.Default.ChevronLeft,
                            incIcon = Icons.Default.ChevronRight,
                            canDec = environment.canDec,
                            canInc = environment.canInc,
                            onDec = { XrViewMenuActions.stepEnvironment(settings, up = false) },
                            onInc = { XrViewMenuActions.stepEnvironment(settings, up = true) },
                            firstFocus = firstFocus,
                        )
                    }
                    XrViewMenuModel.controls(state).forEach { control ->
                        val byDisc = XrViewMenuModel.setByDisc(control, state)  // P4.5h
                        val byScene = XrViewMenuModel.setByScene(control, state)  // P7.1
                        StepRow(
                            label = stringResource(control.labelRes()),
                            value = if (byDisc || byScene) NOT_USED
                            else control.format(XrViewMenuModel.value(control, state)),
                            note = when {
                                byDisc -> stringResource(R.string.xr_view_subtitle_depth_disc)
                                byScene -> stringResource(R.string.xr_view_env_sets)
                                else -> null
                            },
                            decIcon = Icons.Default.Remove,
                            incIcon = Icons.Default.Add,
                            canDec = XrViewMenuModel.canStep(control, state, up = false),
                            canInc = XrViewMenuModel.canStep(control, state, up = true),
                            onDec = { XrViewMenuActions.step(settings, control, up = false) },
                            onInc = { XrViewMenuActions.step(settings, control, up = true) },
                            modifier = if (control != XrViewControl.SUBTITLE_DEPTH) Modifier else Modifier.onFocusChanged {
                                // Not the loss that the row going off causes itself.
                                if (it.hasFocus || !settings.state.value.discSubtitleDepth) depthRowFocused = it.hasFocus
                            },
                        )
                    }
                    if (flat) {  // PQ3 (D115); VR video is not scaled down
                        StepRow(
                            label = stringResource(R.string.xr_view_sharpness),
                            value = if (defaults.sharpness == PictureSharpness.MIN) stringResource(R.string.subtitle_off)
                            else defaults.sharpness.toString(),
                            decIcon = Icons.Default.Remove,
                            incIcon = Icons.Default.Add,
                            canDec = defaults.sharpness > PictureSharpness.MIN,
                            canInc = defaults.sharpness < PictureSharpness.MAX,
                            onDec = { XrViewMenuActions.stepSharpness(settings, up = false) },
                            onInc = { XrViewMenuActions.stepSharpness(settings, up = true) },
                        )
                    }
                    // HF20: under the screen rows because this column has room for one more row above the video.
                    StepRow(
                        label = stringResource(R.string.xr_view_device_stats),
                        value = stringResource(if (defaults.deviceStats) R.string.subtitle_on else R.string.subtitle_off),
                        decIcon = Icons.Default.ChevronLeft,
                        incIcon = Icons.Default.ChevronRight,
                        canDec = true,
                        canInc = true,
                        onDec = { XrViewMenuActions.toggleDeviceStats(settings) },
                        onInc = { XrViewMenuActions.toggleDeviceStats(settings) },
                    )
                }
                Column(modifier = Modifier.width(420.dp)) {
                    SectionHeader(stringResource(R.string.xr_view_section_title))
                    StepRow(
                        label = stringResource(R.string.xr_view_projection),
                        note = sourceNote(rows.projectionFromTitle),
                        value = projectionLabel(rows.projectionMode, rows.projection),
                        valueWidth = STEREO_VALUE_WIDTH,
                        decIcon = Icons.Default.ChevronLeft,
                        incIcon = Icons.Default.ChevronRight,
                        canDec = rows.enabled,
                        canInc = rows.enabled,
                        onDec = { XrViewMenuActions.stepProjection(settings, up = false) },
                        onInc = { XrViewMenuActions.stepProjection(settings, up = true) },
                        firstFocus = if (flat) null else firstFocus,
                    )
                    // P5.3: the fisheye's lens angle, under the projection it belongs to.
                    XrViewMenuModel.lensRow(state)?.let { lens ->
                        StepRow(
                            label = stringResource(R.string.xr_view_lens_angle),
                            value = "${lens.angleDeg}°",
                            decIcon = Icons.Default.Remove,
                            incIcon = Icons.Default.Add,
                            canDec = lens.canDec,
                            canInc = lens.canInc,
                            onDec = { XrViewMenuActions.stepLens(settings, up = false) },
                            onInc = { XrViewMenuActions.stepLens(settings, up = true) },
                        )
                    }
                    StepRow(
                        label = stringResource(R.string.xr_view_stereo),
                        note = sourceNote(rows.stereoFromTitle),
                        value = stereoLabel(rows.stereoMode, rows.rendered),
                        valueWidth = STEREO_VALUE_WIDTH,
                        decIcon = Icons.Default.ChevronLeft,
                        incIcon = Icons.Default.ChevronRight,
                        canDec = rows.enabled,
                        canInc = rows.enabled,
                        onDec = { XrViewMenuActions.stepStereo(settings, up = false) },
                        onInc = { XrViewMenuActions.stepStereo(settings, up = true) },
                    )
                    StepRow(
                        label = stringResource(R.string.xr_view_swap_eyes),
                        note = sourceNote(rows.swapFromTitle),
                        value = stringResource(if (rows.swapEyes) R.string.subtitle_on else R.string.subtitle_off),
                        decIcon = Icons.Default.ChevronLeft,
                        incIcon = Icons.Default.ChevronRight,
                        canDec = rows.enabled,
                        canInc = rows.enabled,
                        onDec = { XrViewMenuActions.toggleSwap(settings) },
                        onInc = { XrViewMenuActions.toggleSwap(settings) },
                    )
                    if (flat) {  // P5.3: nothing of this applies to VR video
                        // P3.5, BL52: off or the depth model (all titles); applied live, only while the title plays as 2D.
                        StepRow(
                            label = stringResource(R.string.xr_view_depth3d),
                            value = stringResource(when {
                                !defaults.depth3d -> R.string.subtitle_off
                                XrViewMenuModel.depthOnGpu(defaults, gpuFailed) -> R.string.xr_view_depth3d_edgepad
                                else -> defaults.depth3dModel.labelRes()
                            }),
                            valueWidth = STEREO_VALUE_WIDTH,
                            decIcon = Icons.Default.ChevronLeft,
                            incIcon = Icons.Default.ChevronRight,
                            canDec = true,
                            canInc = true,
                            onDec = { XrViewMenuActions.stepDepth3d(settings, up = false) },
                            onInc = { XrViewMenuActions.stepDepth3d(settings, up = true) },
                        )
                        // BL52 b: where that model runs (all titles); live as well.
                        if (gpuAvailable) {
                            val onGpu = defaults.depth3dRuntime == DepthRuntime.GPU
                            StepRow(
                                label = stringResource(R.string.xr_view_depth_runs_on),
                                note = when {
                                    !defaults.depth3d || !onGpu -> null
                                    gpuFailed -> stringResource(R.string.xr_view_depth_gpu_failed)
                                    else -> stringResource(R.string.xr_view_depth_gpu_note)
                                },
                                value = if (!defaults.depth3d) NOT_USED
                                else stringResource(if (onGpu) R.string.xr_view_depth_on_gpu else R.string.xr_view_depth_on_cpu),
                                valueWidth = STEREO_VALUE_WIDTH,
                                decIcon = Icons.Default.ChevronLeft,
                                incIcon = Icons.Default.ChevronRight,
                                canDec = defaults.depth3d,
                                canInc = defaults.depth3d,
                                onDec = { XrViewMenuActions.toggleDepthRuntime(settings) },
                                onInc = { XrViewMenuActions.toggleDepthRuntime(settings) },
                            )
                        }
                        // P3.6 (D108): one row for the film's own 3D and for 2D to 3D, each with its own value (all titles).
                        val strength = XrViewMenuModel.depthStrengthRow(state)
                        StepRow(
                            label = stringResource(R.string.xr_view_depth_strength),
                            note = stringResource(R.string.xr_view_depth_strength_note),
                            value = strength.value ?: NOT_USED,
                            decIcon = Icons.Default.Remove,
                            incIcon = Icons.Default.Add,
                            canDec = strength.canDec,
                            canInc = strength.canInc,
                            onDec = { XrViewMenuActions.stepDepthStrength(settings, up = false) },
                            onInc = { XrViewMenuActions.stepDepthStrength(settings, up = true) },
                        )
                        // P7.2: light behind the screen (all titles).
                        val glowAllowed = XrViewMenuModel.glowAllowed(state)
                        StepRow(
                            label = stringResource(R.string.xr_view_glow),
                            note = when {
                                !glowAllowed -> stringResource(R.string.xr_view_glow_not_here)
                                state.glowTooSlow -> stringResource(R.string.xr_view_glow_too_slow)
                                else -> null
                            },
                            value = if (glowAllowed) stringResource(defaults.glow.labelRes()) else NOT_USED,
                            decIcon = Icons.Default.ChevronLeft,
                            incIcon = Icons.Default.ChevronRight,
                            canDec = glowAllowed,
                            canInc = glowAllowed,
                            onDec = { XrViewMenuActions.stepGlow(settings, up = false) },
                            onInc = { XrViewMenuActions.stepGlow(settings, up = true) },
                        )
                        val glows = glowAllowed && defaults.glow != XrGlowMode.OFF
                        StepRow(
                            label = stringResource(R.string.xr_view_glow_brightness),
                            value = if (glows) "${defaults.glowBrightnessPct} %" else NOT_USED,
                            decIcon = Icons.Default.Remove,
                            incIcon = Icons.Default.Add,
                            canDec = glows && defaults.glowBrightnessPct > TheaterGlow.MIN_BRIGHTNESS_PCT,
                            canInc = glows && defaults.glowBrightnessPct < TheaterGlow.MAX_BRIGHTNESS_PCT,
                            onDec = { XrViewMenuActions.stepGlowBrightness(settings, up = false) },
                            onInc = { XrViewMenuActions.stepGlowBrightness(settings, up = true) },
                        )
                    }
                    Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ActionCard(stringResource(R.string.xr_view_recenter), enabled = true, Modifier.width(110.dp)) {
                            settings.recenter()
                        }
                        ActionCard(stringResource(R.string.xr_view_reset_title), enabled = rows.hasOverride, Modifier.width(140.dp)) {
                            settings.resetTitleOverride()
                        }
                        ActionCard(stringResource(R.string.xr_view_use_for_all), enabled = rows.canUseForAll, Modifier.width(138.dp)) {
                            settings.saveTitleAsDefaults()
                        }
                    }
                }
            }
        }
    }
}

/** Value of a row that does not apply now: the disc or the surroundings set it, or the glow is not used here. */
private const val NOT_USED = "–"

/** P5.1: the projection's name; "Auto" goes above what Auto shows, as in the stereo row. */
@Composable
private fun projectionLabel(mode: XrProjectionMode, shown: VrProjection?): String {
    val text = stringResource(
        when (shown) {
            null -> R.string.xr_view_projection_flat
            VrProjection.ERP_180 -> R.string.xr_view_projection_180
            VrProjection.ERP_360 -> R.string.xr_view_projection_360
            VrProjection.FISHEYE_180, VrProjection.FISHEYE_190, VrProjection.FISHEYE_200, VrProjection.FISHEYE_220 ->
                R.string.xr_view_projection_fisheye
            VrProjection.EAC -> R.string.xr_view_projection_eac
            VrProjection.CUBEMAP_3X2 -> R.string.xr_view_projection_cubemap_3x2
            VrProjection.CUBEMAP_6X1 -> R.string.xr_view_projection_cubemap_6x1
        },
        shown?.fisheyeFovDeg?.toInt() ?: 0,
    )
    return if (mode == XrProjectionMode.AUTO) stringResource(R.string.xr_view_stereo_auto, text) else text
}

private fun XrDepthModel.labelRes(): Int = when (this) {  // BL52
    XrDepthModel.EDGEPAD -> R.string.xr_view_depth3d_edgepad
    XrDepthModel.EDGEPAD_INT8 -> R.string.xr_view_depth3d_edgepad_int8
    XrDepthModel.FP32 -> R.string.xr_view_depth3d_zipdepth
    XrDepthModel.INT8 -> R.string.xr_view_depth3d_zipdepth_int8
}

private fun XrGlowMode.labelRes(): Int = when (this) {  // P7.2
    XrGlowMode.OFF -> R.string.subtitle_off
    XrGlowMode.NEUTRAL -> R.string.xr_view_glow_neutral
    XrGlowMode.PICTURE -> R.string.xr_view_glow_picture
}

private fun XrEnvironmentMode.labelRes(): Int = when (this) {
    XrEnvironmentMode.BLACK -> R.string.xr_view_env_black
    XrEnvironmentMode.PASSTHROUGH -> R.string.xr_view_env_passthrough
    XrEnvironmentMode.GRAND_THEATER -> R.string.xr_view_env_grand_theater
    XrEnvironmentMode.HOME_THEATER -> R.string.xr_view_env_home_theater
    XrEnvironmentMode.CAMP -> R.string.xr_view_env_camp
    XrEnvironmentMode.TEST_ROOM -> R.string.xr_view_env_test_room
}

private fun XrViewControl.labelRes(): Int = when (this) {
    XrViewControl.SIZE -> R.string.sub_size
    XrViewControl.DISTANCE -> R.string.xr_view_distance
    XrViewControl.CURVE -> R.string.xr_view_curve
    XrViewControl.TILT -> R.string.xr_view_tilt
    XrViewControl.HEIGHT -> R.string.xr_view_height
    XrViewControl.SUBTITLE_DEPTH -> R.string.xr_view_subtitle_depth
}

@Composable
private fun sourceNote(fromTitle: Boolean): String =
    stringResource(if (fromTitle) R.string.xr_view_from_title else R.string.xr_view_from_default)

/** HF13: the mode's name; "Auto" goes on its own line above what Auto renders, so long names are never cut. */
@Composable
private fun stereoLabel(mode: XrStereoMode, rendered: XrRenderedType): String {
    val text = when (rendered) {
        XrRenderedType.DETECTING -> stringResource(R.string.xr_view_stereo_detecting)
        XrRenderedType.MONO -> stringResource(R.string.xr_view_stereo_mono)
        XrRenderedType.DEPTH_3D -> stringResource(R.string.xr_view_stereo_depth3d)
        XrRenderedType.SBS_HALF -> stringResource(R.string.xr_view_stereo_sbs_half)
        XrRenderedType.SBS_FULL -> stringResource(R.string.xr_view_stereo_sbs_full)
        XrRenderedType.TB_HALF -> stringResource(R.string.xr_view_stereo_tb_half)
        XrRenderedType.TB_FULL -> stringResource(R.string.xr_view_stereo_tb_full)
        XrRenderedType.FRAME_SEQUENTIAL_3D -> stringResource(R.string.xr_view_stereo_frame_sequential)
        XrRenderedType.MVC_3D ->
            stringResource(R.string.xr_view_stereo_mv_3d, stringResource(R.string.xr_view_stereo_codec_mvc))
        XrRenderedType.MV_HEVC_3D ->
            stringResource(R.string.xr_view_stereo_mv_3d, stringResource(R.string.xr_view_stereo_codec_mv_hevc))
        XrRenderedType.MVC_BASE_VIEW ->
            stringResource(R.string.xr_view_stereo_mv_base_view, stringResource(R.string.xr_view_stereo_codec_mvc))
        XrRenderedType.MV_HEVC_BASE_VIEW ->
            stringResource(R.string.xr_view_stereo_mv_base_view, stringResource(R.string.xr_view_stereo_codec_mv_hevc))
    }
    return if (mode == XrStereoMode.AUTO) stringResource(R.string.xr_view_stereo_auto, text) else text
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = Color.White.copy(alpha = 0.66f),
        modifier = Modifier.padding(bottom = NuvioTheme.spacing.xs),
    )
}

@Composable
private fun StepRow(
    label: String,
    value: String,
    decIcon: ImageVector,
    incIcon: ImageVector,
    canDec: Boolean,
    canInc: Boolean,
    onDec: () -> Unit,
    onInc: () -> Unit,
    note: String? = null,
    firstFocus: FocusRequester? = null,
    valueWidth: Dp = 150.dp,
    modifier: Modifier = Modifier,
) {
    // At the end of the range the pressed arrow goes off (subtitle depth: at 0, its default); focus moves to the other one.
    val decFocus = remember { FocusRequester() }
    val incFocus = remember { FocusRequester() }
    var pressed by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(value, canDec, canInc) {
        val up = pressed ?: return@LaunchedEffect
        pressed = null
        if (up && !canInc && canDec) runCatching { decFocus.requestFocus() }
        if (!up && !canDec && canInc) runCatching { incFocus.requestFocus() }
    }
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.92f))
            if (note != null) {
                Text(text = note, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.66f))
            }
        }
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            textAlign = TextAlign.End,
            modifier = Modifier.width(valueWidth).padding(end = 12.dp),
        )
        StepCard(decIcon, stringResource(R.string.cd_decrease), canDec, { pressed = false; onDec() }, if (canDec) firstFocus else null, Modifier.focusRequester(decFocus))
        Spacer(modifier = Modifier.width(6.dp))
        StepCard(incIcon, stringResource(R.string.cd_increase), canInc, { pressed = true; onInc() }, if (!canDec) firstFocus else null, Modifier.focusRequester(incFocus))
    }
}

/** Same look as upstream's private audio-panel `StepCard` (transparent, thin border, focus ring). */
@Composable
private fun StepCard(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    focusRequester: FocusRequester?,
    modifier: Modifier = Modifier,
) {
    MenuCard(enabled = enabled, onClick = onClick, focusRequester = focusRequester, modifier = modifier.width(52.dp)) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) Color.White else Color.White.copy(alpha = 0.35f),
        )
    }
}

@Composable
private fun ActionCard(text: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    MenuCard(enabled = enabled, onClick = onClick, focusRequester = null, modifier = modifier) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) Color.White else Color.White.copy(alpha = 0.35f),
            maxLines = 1,
        )
    }
}

@Composable
private fun MenuCard(
    enabled: Boolean,
    onClick: () -> Unit,
    focusRequester: FocusRequester?,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    Card(
        onClick = { if (enabled) onClick() },
        modifier = modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .focusProperties { canFocus = enabled },
        colors = CardDefaults.colors(
            containerColor = if (enabled) Color.Transparent else Color.White.copy(alpha = 0.06f),
            focusedContainerColor = if (enabled) Color.Transparent else Color.White.copy(alpha = 0.06f),
        ),
        shape = CardDefaults.shape(shape),
        border = CardDefaults.border(
            border = Border(
                border = BorderStroke(NuvioTheme.spacing.xxs, if (enabled) Color.White.copy(alpha = 0.18f) else Color.Transparent),
                shape = shape,
            ),
            focusedBorder = Border(
                border = NuvioTheme.focusRing.border(width = NuvioTheme.spacing.xxs, alpha = if (enabled) 1f else 0f),
                shape = shape,
            ),
        ),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) { content() }
    }
}
