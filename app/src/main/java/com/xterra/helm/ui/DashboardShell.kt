package com.xterra.helm.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xterra.helm.HelmApp
import com.xterra.helm.nav.SolarCalc
import com.xterra.helm.ui.theme.HelmColors
import com.xterra.helm.ui.theme.HelmThemeState
import com.xterra.helm.ui.theme.ThemeMode
import com.xterra.helm.widgets.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shell layout:
 *  ┌──────────────────────────────────────────────┐
 *  │ status strip: time · link states · temps · V │
 *  ├───────────────┬─╢drag╟────────────────────────┤
 *  │   left pane   │        right pane            │
 *  ├───────────────┴──────────────────────────────┤
 *  │ dock: widget shortcuts + split controls      │
 *  └──────────────────────────────────────────────┘
 */
@OptIn(kotlinx.coroutines.FlowPreview::class)
@Composable
fun DashboardShell(panes: PaneManager) {
    // Startup layout is FIXED (owner spec 2026-12-04): VEHICLE | MEDIA every
    // launch — the last-used panes are deliberately not restored; a dash
    // should come up the same way every drive. Only the split fraction
    // persists (setPaneLayout still stores the pane names for the day this
    // decision reverses). awaitLoaded() avoids racing the defaults that
    // state.value holds before the disk read lands.
    LaunchedEffect(Unit) {
        val s = HelmApp.instance.settings.awaitLoaded()
        panes.left = Widget.GAUGES
        panes.right = Widget.MEDIA
        panes.split = s.paneSplit.coerceIn(0.28f, 0.72f)
        // Startup backup cam (Settings → REVERSE CAMERA): this truck has no
        // reverse-lamp wire into the hat yet, and the head unit is
        // house-battery powered — the app outlives ignition by days, so
        // "app launch" is the wrong trigger (v1 of this keyed on launch and
        // never fired again after the install). The ELM327 link IS the key:
        // its poll loop exits on a dead bus and reconnects ~5 s after key-on,
        // so each `connected` rising edge marks an ignition cycle
        // (CanRepository already treats it as a new trip). On every key-on —
        // and at app launch itself — the left pane shows the rear cam until
        // the truck first passes 10 mph (the first move is almost always
        // backing out). Skipped when already moving, so a mid-drive ELM/USB
        // flap can't cover the gauges; a manual pane change while the cam is
        // up cancels that cycle's auto-switch (never fight the operator).
        launch {
            val app = HelmApp.instance
            val mph = combine(app.can.state, app.gps.state) { c, g ->
                maxOf(c.speedKmh * 0.621371, g.speedMps * 2.23694)
            }
            app.can.state.map { it.connected }.distinctUntilChanged()
                .onStart { emit(true) }        // app launch counts as a start
                .collectLatest { up ->         // key-off cancels a pending wait
                    if (!up || !app.settings.state.value.startupRearCam)
                        return@collectLatest
                    if (mph.first() > 10.0) return@collectLatest
                    panes.left = Widget.CAM_REAR
                    mph.first { it > 10.0 }    // OBD or GPS — either proves motion
                    if (panes.left == Widget.CAM_REAR) panes.left = Widget.GAUGES
                }
        }
        snapshotFlow { Triple(panes.left, panes.right, panes.split) }
            .drop(1)   // skip the restore emission itself
            .debounce(700)
            .collect { (l, r, sp) ->
                HelmApp.instance.settings.setPaneLayout(l.name, r?.name ?: "", sp)
            }
    }
    // AUTO theme: day/night from solar elevation at the GPS position. Falls
    // back to local clock hours when there's no fix (e.g. parked in a garage).
    LaunchedEffect(Unit) {
        while (true) {
            val fix = HelmApp.instance.gps.state.value
            HelmThemeState.autoIsDay = if (fix.hasFix)
                SolarCalc.isDaylight(fix.lat, fix.lon, System.currentTimeMillis())
            else java.util.Calendar.getInstance()
                .get(java.util.Calendar.HOUR_OF_DAY) in 7..18
            delay(60_000)
        }
    }
    Column(Modifier.fillMaxSize().background(HelmColors.Glass)) {
        StatusStrip()
        WxAlertBanner()
        Row(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            val hasRight = panes.right != null
            Pane(
                widget = panes.left,
                onPick = { panes.pickerFor = 0 },
                modifier = Modifier
                    .weight(if (hasRight) panes.split else 1f)
                    .fillMaxHeight(),
            )
            if (hasRight) {
                SplitHandle(panes)
                Pane(
                    widget = panes.right!!,
                    onPick = { panes.pickerFor = 1 },
                    onClose = { panes.closeRight() },
                    modifier = Modifier.weight(1f - panes.split).fillMaxHeight(),
                )
            }
        }
        Dock(panes)
    }
    panes.pickerFor?.let { slot ->
        WidgetPicker(onSelect = { panes.assign(slot, it) }, onDismiss = { panes.pickerFor = null })
    }
}

/**
 * NOAA/SAME alert strip across the whole shell — an EAS header (or the
 * 1050 Hz warning tone) decoded by the SDR's WX mode shows here regardless
 * of which panes are docked. Sticks until dismissed.
 */
@Composable
private fun WxAlertBanner() {
    val sdr by HelmApp.instance.sdr.state.collectAsState()
    val alert = sdr.wxAlert ?: return
    Row(
        Modifier.fillMaxWidth().background(HelmColors.Alert.copy(alpha = 0.22f))
            .border(1.dp, HelmColors.Alert)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("⚠ WX ALERT", style = MaterialTheme.typography.titleMedium,
            color = HelmColors.Alert)
        Text(alert, style = MaterialTheme.typography.bodyMedium,
            color = HelmColors.Text, modifier = Modifier.weight(1f))
        Text("DISMISS", style = MaterialTheme.typography.labelSmall,
            color = HelmColors.Alert,
            modifier = Modifier.clickable { HelmApp.instance.sdr.clearWxAlert() })
    }
}

@Composable
private fun StatusStrip() {
    val can by HelmApp.instance.can.state.collectAsState()
    val batt by HelmApp.instance.battery.state.collectAsState()
    val home by HelmApp.instance.homeLink.state.collectAsState()
    val cam by HelmApp.instance.viofo.state.collectAsState()
    val gps by HelmApp.instance.gps.state.collectAsState()
    var clock by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            clock = SimpleDateFormat("HH:mm", Locale.US).format(Date()); delay(5_000)
        }
    }
    Row(
        Modifier.fillMaxWidth().height(34.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(clock, style = MaterialTheme.typography.headlineMedium, color = HelmColors.Text)
        StatusDot("CAN", can.connected)
        StatusDot("PWR", batt.connected)
        StatusDot("HOME", home.reachable)
        // Amber = camera is on the network but its storage is faulted or it
        // isn't recording (ViofoLocator.health) — reachable yet useless.
        val camHealth by com.xterra.helm.HelmApp.instance.viofo.health.collectAsState()
        StatusDot("CAM", cam.reachable, warn = cam.reachable && camHealth?.fault == true)
        StatusDot("GPS", gps.hasFix)
        if (gps.hasFix) StatTiny(
            if (gps.fixDim == 3) "3D" else if (gps.fixDim == 2) "2D" else "FIX",
            "${gps.sats}·${"%.1f".format(gps.hdop)}")
        home.latencyMs?.let { StatTiny("WG", "${it}ms") }
        can.coolantC?.let { StatTiny("ECT", "$it°") }
        Spacer(Modifier.weight(1f))
        if (can.reverse) Text("REVERSE", color = HelmColors.Alert,
            style = MaterialTheme.typography.titleMedium)
        // Both batteries, right-aligned, each with a level-filled icon.
        // HOUSE = Renogy LiFePO4 pack (true coulomb SOC). ECM = starter/charging
        // bus voltage read from the engine module (no SOC, so level is inferred
        // from voltage; >13 V = alternator charging).
        BatteryStat("HOUSE", batt.socPct / 100f,
            if (batt.connected) "${batt.socPct}%·${"%.1fV".format(batt.volts)}" else "—",
            batt.charging, batt.connected)
        if (can.connected) can.batteryV?.let { v ->
            val charging = v > 13.0f
            BatteryStat("ECM",
                if (charging) 1f else ((v - 11.8f) / 0.9f).coerceIn(0f, 1f),
                "%.1fV".format(v), charging, connected = true)
        }
    }
}

/** A battery readout: label + a level-filled icon + value ("—"/dim when down). */
@Composable
private fun BatteryStat(
    label: String, level: Float, value: String, charging: Boolean, connected: Boolean,
) {
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
        BatteryIcon(level, charging, connected)
        Text(value, style = MaterialTheme.typography.bodyMedium,
            color = if (connected) HelmColors.Cyan else HelmColors.TextDim)
    }
}

/**
 * Dynamic battery glyph: an outlined cell whose fill tracks [level] (0..1) and
 * whose colour tracks state — cyan while charging, else green/amber/red by
 * charge. A bolt overlays the fill when charging. When the link is down the
 * cell is drawn empty and dim (no misleading red "flat" fill).
 */
@Composable
private fun BatteryIcon(level: Float, charging: Boolean, connected: Boolean) {
    val fill = when {
        !connected -> Color.Transparent
        charging -> HelmColors.Cyan
        level > 0.5f -> HelmColors.Ok
        level > 0.2f -> HelmColors.Amber
        else -> HelmColors.Alert
    }
    val outline = HelmColors.TextDim
    Canvas(Modifier.size(width = 24.dp, height = 12.dp)) {
        val termW = size.width * 0.07f
        val bodyW = size.width - termW
        val r = size.height * 0.2f
        drawRoundRect(outline, Offset(0f, 0f), Size(bodyW, size.height),
            CornerRadius(r, r), style = Stroke(width = size.height * 0.12f))
        drawRoundRect(outline, Offset(bodyW, size.height * 0.3f),
            Size(termW, size.height * 0.4f), CornerRadius(termW / 2, termW / 2))
        val pad = size.height * 0.2f
        val innerMax = bodyW - 2 * pad
        if (connected) drawRoundRect(fill, Offset(pad, pad),
            Size((innerMax * level.coerceIn(0f, 1f)).coerceAtLeast(0f), size.height - 2 * pad),
            CornerRadius(r * 0.5f, r * 0.5f))
        if (charging && connected) {
            val w = size.width; val h = size.height; val cx = bodyW / 2
            val bolt = Path().apply {
                moveTo(cx + w * 0.03f, h * 0.16f)
                lineTo(cx - w * 0.07f, h * 0.56f)
                lineTo(cx + w * 0.005f, h * 0.56f)
                lineTo(cx - w * 0.03f, h * 0.84f)
                lineTo(cx + w * 0.09f, h * 0.40f)
                lineTo(cx + w * 0.01f, h * 0.40f)
                close()
            }
            drawPath(bolt, HelmColors.Glass)
        }
    }
}

@Composable
fun StatusDot(label: String, ok: Boolean, warn: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // Online = filled green; offline = hollow red ring; online-but-
        // degraded (e.g. camera up, storage dead) = filled amber.
        // Distinguished by both fill and hue so it reads at a glance.
        val dot = Modifier.size(9.dp).clip(RoundedCornerShape(50))
        Box(
            when {
                ok && warn -> dot.background(HelmColors.Amber)
                ok -> dot.background(HelmColors.Ok)
                else -> dot.border(1.5.dp, HelmColors.Alert, RoundedCornerShape(50))
            }
        )
        Text(label, style = MaterialTheme.typography.labelSmall,
            color = when {
                ok && warn -> HelmColors.Amber
                ok -> HelmColors.TextDim
                else -> HelmColors.Alert
            })
    }
}

@Composable
fun StatTiny(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = HelmColors.Cyan)
    }
}

@Composable
private fun Pane(
    widget: Widget,
    onPick: () -> Unit,
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
) {
    Column(
        modifier
            .padding(vertical = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(HelmColors.Panel)
            .border(1.dp, HelmColors.PanelEdge, RoundedCornerShape(14.dp)),
    ) {
        Row(
            Modifier.fillMaxWidth().height(36.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(widget.label, style = MaterialTheme.typography.titleMedium,
                color = HelmColors.Amber, modifier = Modifier.clickable { onPick() })
            Spacer(Modifier.weight(1f))
            Icon(Icons.Filled.Apps, null, tint = HelmColors.TextDim,
                modifier = Modifier.size(20.dp).clickable { onPick() })
            if (onClose != null) {
                Spacer(Modifier.width(14.dp))
                Icon(Icons.Filled.Close, null, tint = HelmColors.TextDim,
                    modifier = Modifier.size(20.dp).clickable { onClose() })
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { WidgetContent(widget) }
    }
}

@Composable
private fun SplitHandle(panes: PaneManager) {
    val screenPx = LocalConfiguration.current.screenWidthDp
    Box(
        Modifier
            .width(14.dp)
            .fillMaxHeight()
            .pointerInput(Unit) {
                detectDragGestures { change, drag ->
                    change.consume()
                    panes.split = (panes.split + drag.x / (screenPx * density))
                        .coerceIn(0.28f, 0.72f)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(3.dp).height(52.dp)
            .clip(RoundedCornerShape(2.dp)).background(HelmColors.PanelEdge))
    }
}

@Composable
private fun Dock(panes: PaneManager) {
    Row(
        Modifier.fillMaxWidth().height(58.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Off the dock quick-bar (still reachable via the pane picker):
        //  - DRONE (CAM_DRONE): platform still WIP.
        //  - TILT (INCLINE): the level bubble now lives on the vehicle pane's
        //    dash row and its gauges are a tap away via the VEHICLE trend slot.
        listOf(Widget.MAP, Widget.MEDIA, Widget.GAUGES, Widget.CAM_REAR,
               Widget.SDR, Widget.NET).forEach { w ->
            DockChip(w.label, active = panes.left == w || panes.right == w) {
                // Chips drive the PRIMARY (left) pane in split view (owner
                // spec 2026-12-05). Tapping the widget that's already on the
                // right swaps the panes instead, so one widget never shows
                // in both panes at once.
                if (panes.right == w) panes.swap() else panes.left = w
            }
        }
        // No external-app chips here (owner spec 2026-12-04): Plex and
        // friends are reached through the MEDIA pane's ■ STOP → app picker;
        // the dock stays widgets-only.
        // Volume controls, centered in the dock's empty middle — a distinct
        // grouped module, set apart from the pane chips and split controls.
        Spacer(Modifier.weight(1f))
        VolumeGroup()
        Spacer(Modifier.weight(1f))
        DockChip(
            when (HelmThemeState.mode) {
                ThemeMode.AUTO -> if (HelmThemeState.isDay) "☀ AUTO" else "☾ AUTO"
                ThemeMode.DAY -> "☀ DAY"
                ThemeMode.NIGHT -> "☾ NIGHT"
            },
            active = HelmThemeState.mode != ThemeMode.AUTO,
        ) { HelmThemeState.cycle() }
        DockChip("⇄", false) { panes.swap() }
        DockChip(if (panes.right == null) "SPLIT" else "SINGLE", panes.right != null) {
            if (panes.right == null) panes.right = Widget.MEDIA else panes.closeRight()
        }
    }
}

/**
 * One distinct pill in the dock's centre: a media-volume stepper (−/level/+
 * on STREAM_MUSIC) adjoining the transport controls (prev / play-pause / next)
 * for whatever's playing. The volume readout polls so it tracks hardware keys;
 * the transport binds to the active MediaSession and dims when nothing plays.
 */
@Composable
private fun VolumeGroup() {
    val ctx = LocalContext.current
    val am = remember {
        ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
    }
    val music = android.media.AudioManager.STREAM_MUSIC
    var vol by remember { mutableStateOf(volPct(am, music)) }
    LaunchedEffect(Unit) { while (true) { vol = volPct(am, music); delay(1500) } }
    fun bump(up: Boolean) {
        val rv = HelmApp.instance.rpmVol
        if (rv.anchor.value != null) {
            // Auto volume is steering: the buttons move the BASELINE one
            // stream step, applied synchronously (display + audio react on
            // the tap, not on the controller's next 1 Hz tick), raise capped
            // so base + full boost stays ≤ 100%.
            rv.bumpBase(up)
        } else {
            // Manual path — but while AUTO is enabled, cap raises the same
            // way, or a parked 100% becomes a zero-headroom baseline the
            // moment the engine starts steering.
            val s = HelmApp.instance.settings.state.value
            val maxIdx = am.getStreamMaxVolume(music)
            val capIdx = if (s.rpmVolEnabled)
                maxIdx * (100 - s.rpmVolBoostPct) / 100 else maxIdx
            val cur = am.getStreamVolume(music)
            val next = if (up) (cur + 1).coerceAtMost(maxOf(capIdx, cur))
                       else (cur - 1).coerceAtLeast(0)
            am.setStreamVolume(music, next, 0)
        }
        vol = volPct(am, music)
    }
    val repo = HelmApp.instance.media
    val np by repo.active.collectAsState()
    val hasSession = np.packageName.isNotEmpty()

    // Sized for gloved fingers at arm's length in a moving truck: 60×44 dp
    // targets (Android minimum is 48 dp; the old 34 dp invited fat-fingering),
    // 10 dp gaps, filling the dock's otherwise-empty middle.
    Row(
        Modifier.clip(RoundedCornerShape(12.dp))
            .background(HelmColors.Glass.copy(alpha = 0.65f))
            .border(1.dp, HelmColors.PanelEdge, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("VOL", style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
        VolBtn(Icons.Filled.Remove, enabled = true) { bump(false) }
        // While RPM volume is steering, the big number is the operator's
        // BASELINE (boost-free anchor from RpmVolume) and the dim "+X" is
        // the boost currently riding on it — applied = base + boost. When
        // not steering, it's simply the live stream volume.
        val anchor by HelmApp.instance.rpmVol.anchor.collectAsState()
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.widthIn(min = 40.dp)) {
            Text("%d%%".format(anchor?.basePct ?: vol),
                style = MaterialTheme.typography.bodyMedium, color = HelmColors.Cyan)
            anchor?.takeIf { it.boostPct > 0 }?.let {
                Text("+%d".format(it.boostPct),
                    style = MaterialTheme.typography.labelSmall,
                    color = HelmColors.TextDim,
                    modifier = Modifier.padding(start = 3.dp))
            }
        }
        VolBtn(Icons.Filled.Add, enabled = true) { bump(true) }

        // RPM-volume toggle (media/RpmVolume.kt): lit = volume follows the
        // tach; the curve itself is set in Settings → RPM VOLUME.
        val set by HelmApp.instance.settings.state.collectAsState()
        Box(
            Modifier.clip(RoundedCornerShape(9.dp))
                .background(if (set.rpmVolEnabled) HelmColors.Amber.copy(alpha = 0.18f)
                            else Color.Transparent)
                .border(1.dp, if (set.rpmVolEnabled) HelmColors.Amber else HelmColors.PanelEdge,
                    RoundedCornerShape(9.dp))
                .clickable {
                    HelmApp.instance.settings.setRpmVolume(!set.rpmVolEnabled,
                        set.rpmVolLowRpm, set.rpmVolHighRpm, set.rpmVolBoostPct)
                }
                .padding(horizontal = 10.dp, vertical = 12.dp),
        ) {
            Text("AUTO", style = MaterialTheme.typography.labelSmall,
                color = if (set.rpmVolEnabled) HelmColors.Amber else HelmColors.TextDim)
        }

        Box(Modifier.width(1.dp).height(34.dp).background(HelmColors.PanelEdge))

        VolBtn(Icons.Filled.SkipPrevious, enabled = hasSession) { repo.prev(np.packageName) }
        VolBtn(if (np.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            enabled = hasSession) { repo.playPause(np.packageName) }
        VolBtn(Icons.Filled.SkipNext, enabled = hasSession) { repo.next(np.packageName) }
    }
}

private fun volPct(am: android.media.AudioManager, stream: Int): Int {
    val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
    return am.getStreamVolume(stream) * 100 / max
}

@Composable
private fun VolBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(width = 60.dp, height = 44.dp).clip(RoundedCornerShape(10.dp))
            .background(HelmColors.Panel)
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null,
            tint = if (enabled) HelmColors.Amber else HelmColors.TextDim.copy(alpha = 0.4f),
            modifier = Modifier.size(26.dp))
    }
}

@Composable
private fun DockChip(text: String, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) HelmColors.AmberDim.copy(alpha = 0.35f) else HelmColors.Panel)
            .border(1.dp, if (active) HelmColors.Amber else HelmColors.PanelEdge, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall,
            color = if (active) HelmColors.Amber else HelmColors.TextDim)
    }
}

@Composable
private fun WidgetPicker(onSelect: (Widget) -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.clip(RoundedCornerShape(16.dp)).background(HelmColors.Panel)
                .border(1.dp, HelmColors.PanelEdge, RoundedCornerShape(16.dp)).padding(18.dp),
        ) {
            Text("DOCK WIDGET", style = MaterialTheme.typography.titleMedium, color = HelmColors.Amber)
            Spacer(Modifier.height(12.dp))
            LazyVerticalGrid(GridCells.Fixed(2), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(Widget.entries) { w ->
                    Box(Modifier.clip(RoundedCornerShape(10.dp)).background(HelmColors.Glass)
                        .border(1.dp, HelmColors.PanelEdge, RoundedCornerShape(10.dp))
                        .clickable { onSelect(w) }.padding(16.dp),
                        contentAlignment = Alignment.Center) {
                        Text(w.label, color = HelmColors.Text,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
