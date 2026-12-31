package com.xterra.helm.widgets

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.xterra.helm.HelmApp
import com.xterra.helm.cameras.RtspView
import com.xterra.helm.cameras.ThermalView
import com.xterra.helm.cameras.ViofoLocator
import com.xterra.helm.ui.theme.HelmColors
import kotlinx.coroutines.launch

/**
 * The Viofo pane. One RTSP stream carries whichever channel is selected
 * (cmd 3028 — the A329S serves a single live source), so the chips switch
 * content, not URLs. Reverse forces REAR while the overlay is up, then the
 * pane's choice is restored. MIR mirrors the pane image (rear-view-mirror
 * sense) — the overlay has its own persisted mirror setting.
 */
@Composable
fun CamWidget() {
    val viofo = HelmApp.instance.viofo
    val link by viofo.state.collectAsState()
    val ch by viofo.paneChannel.collectAsState()
    var mirror by remember { mutableStateOf(false) }
    var showClips by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var playUrl by remember { mutableStateOf<String?>(null) }
    // Thermal is nested here as just another camera view (its own USB/UVC core),
    // not a Viofo channel — so it's a mode toggle, not a channel switch.
    var thermal by remember { mutableStateOf(false) }
    val cam = HelmApp.instance.cameras.byId("rear")
    val s by HelmApp.instance.settings.state.collectAsState()

    Box(Modifier.fillMaxSize()) {
        when {
            // Clip playback takes over the frame; back returns to live.
            playUrl != null -> {
                RtspView(playUrl!!, lowLatency = false)
                CamChip("✕ LIVE", active = false,
                    modifier = Modifier.align(Alignment.TopStart).padding(10.dp)) {
                    playUrl = null
                }
            }
            // Thermal core: separate UVC source, occupies the frame like any cam.
            thermal -> ThermalView()
            // While the clip browser is open, DON'T run the live stream — it
            // shares the one WiFi hop with the camera, and a saturated link
            // stalls the 1.4 MB clip-index download.
            showClips -> Box(Modifier.fillMaxSize().background(HelmColors.Glass))
            link.reachable && cam != null -> com.xterra.helm.cameras.CamView(
                cam.url, cam.lowLatency, mirror = mirror)
            else -> Text(
                "camera offline — waiting for helmnet association",
                style = MaterialTheme.typography.bodyMedium, color = HelmColors.TextDim,
                modifier = Modifier.align(Alignment.Center),
            )
        }
        // Backup guides only over the LIVE rear channel — never clips,
        // thermal, or the other Viofo channels.
        if (s.revGuide && playUrl == null && !thermal && !showClips &&
            link.reachable && cam != null && ch == ViofoLocator.CH_REAR)
            com.xterra.helm.cameras.RearGuideOverlay(s, mirror = mirror)
        if (playUrl == null) {
            Row(
                Modifier.align(Alignment.TopEnd).padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Viofo channels — selecting one leaves thermal mode.
                listOf(
                    "REAR" to ViofoLocator.CH_REAR,
                    "FRONT" to ViofoLocator.CH_FRONT,
                    "CABIN" to ViofoLocator.CH_INTERIOR,
                ).forEach { (label, c) ->
                    CamChip(label, active = !thermal && ch == c) {
                        thermal = false; viofo.selectPaneChannel(c)
                    }
                }
                CamChip("THERMAL", active = thermal) { thermal = true }
                CamChip("MIR", active = mirror) { mirror = !mirror }
                CamChip("▦ CLIPS", active = false) {
                    showClips = true; HelmApp.instance.clips.refresh()
                }
                CamChip("⚙", active = showSettings) { showSettings = true }
            }
        }
        // Storage-health alarm: the camera can sit on the AP looking healthy
        // while recording NOTHING (dead SSD/SD, found 2026-12-31). Surface it
        // where the operator is already looking.
        val health by HelmApp.instance.viofo.health.collectAsState()
        if (health?.fault == true && playUrl == null && !showClips && !showSettings) {
            Box(
                Modifier.align(Alignment.BottomStart).padding(10.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(HelmColors.Panel.copy(alpha = 0.9f))
                    .clickable { showSettings = true }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    if (health?.storageFault == true)
                        "⚠ STORAGE FAULT — NOT RECORDING · tap to manage"
                    else "⚠ NOT RECORDING · tap to manage",
                    style = MaterialTheme.typography.labelSmall, color = HelmColors.Alert)
            }
        }
        if (showClips) ClipBrowser(
            onPlay = { url -> playUrl = url; showClips = false },
            onDismiss = { showClips = false })
        if (showSettings) CamSettingsSheet(onDismiss = { showSettings = false })
    }
}

/**
 * Full camera control panel — every safe, settable A329S option over
 * WIFIAPP (ViofoCatalog), live-valued from a cmd=3014 dump, plus storage
 * health and in-pane SD/SSD format (two-tap confirm; it ERASES footage).
 * Values apply instantly on tap; the dump re-reads after every set so the
 * panel shows what the camera actually accepted, never what we hoped.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun CamSettingsSheet(onDismiss: () -> Unit) {
    val viofo = HelmApp.instance.viofo
    val link by viofo.state.collectAsState()
    val health by viofo.health.collectAsState()
    var values by remember { mutableStateOf<Map<Int, Int>?>(null) }
    var expanded by remember { mutableStateOf<Int?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var confirmFmt by remember { mutableStateOf<String?>(null) }   // "SD" / "SSD"
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun refresh() {
        val ip = link.ip ?: return
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            values = com.xterra.helm.cameras.ViofoApi.dumpSettings(ip)
        }
    }
    LaunchedEffect(link.ip, link.reachable) { refresh() }

    Column(
        Modifier.fillMaxSize().background(HelmColors.Glass.copy(alpha = 0.97f)).padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("CAMERA SETTINGS", style = MaterialTheme.typography.titleMedium,
                color = HelmColors.Amber)
            Spacer(Modifier.weight(1f))
            CamChip("↻", active = false) { refresh() }
            CamChip("✕", active = false) { onDismiss() }
        }
        // Health strip: the numbers that matter, straight from the camera.
        val h = health
        Text(
            if (h == null) "health: camera offline / not probed yet"
            else buildString {
                append("card ").append(when (h.cardStatus) {
                    1L -> "present"; 0L -> "MISSING"; else -> "?${h.cardStatus}" })
                append(" · active free ").append(
                    if ((h.activeFree ?: -1) < 0) "UNREADABLE"
                    else "%.1f GB".format(h.activeFree!! / 1e9))
                h.ssdFree?.let { append(" · ssd ").append(
                    if (it < 0) "UNREADABLE" else "%.1f GB".format(it / 1e9)) }
                append(" · ").append(if (h.notRecording) "NOT RECORDING" else "recording ${h.recSeconds}s")
                values?.get(9315)?.let { append(" · writes to ").append(if (it == 1) "SSD" else "SD") }
            },
            style = MaterialTheme.typography.labelSmall,
            color = if (h?.fault == true) HelmColors.Alert else HelmColors.TextDim)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            listOf("SD", "SSD").forEach { t ->
                CamChip(
                    if (confirmFmt == t) "ERASE $t — CONFIRM" else "FORMAT $t",
                    active = confirmFmt == t,
                ) {
                    if (busy) return@CamChip
                    if (confirmFmt != t) { confirmFmt = t; return@CamChip }
                    confirmFmt = null; busy = true
                    msg = "formatting $t — takes up to a minute…"
                    viofo.formatStorage(ssd = t == "SSD") { ok ->
                        busy = false
                        msg = if (ok) "$t formatted — recording restarted"
                              else "$t format FAILED — see log / try in-camera"
                    }
                }
            }
            if (confirmFmt != null) CamChip("CANCEL", active = false) { confirmFmt = null }
            msg?.let {
                Text(it, style = MaterialTheme.typography.labelSmall,
                    color = if (it.contains("FAILED")) HelmColors.Alert else HelmColors.Cyan)
            }
        }
        Spacer(Modifier.height(8.dp))
        when {
            !link.reachable -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("camera offline", color = HelmColors.TextDim) }
            values == null -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("reading camera settings…", color = HelmColors.TextDim) }
            else -> LazyColumn(Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                com.xterra.helm.cameras.ViofoCatalog.GROUPS.forEach { group ->
                    item(key = group) {
                        Text(group, style = MaterialTheme.typography.labelMedium,
                            color = HelmColors.Cyan,
                            modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                    }
                    items(
                        com.xterra.helm.cameras.ViofoCatalog.SETTINGS.filter { it.group == group },
                        key = { it.id },
                    ) { s ->
                        val cur = values?.get(s.id)
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(HelmColors.Panel.copy(
                                    alpha = if (expanded == s.id) 0.85f else 0.55f))
                                .clickable { expanded = if (expanded == s.id) null else s.id }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(s.name, style = MaterialTheme.typography.bodyMedium,
                                    color = HelmColors.Text, modifier = Modifier.weight(1f))
                                Text(
                                    cur?.let { s.options.getOrNull(it) ?: "#$it" } ?: "—",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = HelmColors.Cyan)
                            }
                            if (expanded == s.id) {
                                Spacer(Modifier.height(6.dp))
                                androidx.compose.foundation.layout.FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    s.options.forEachIndexed { idx, label ->
                                        CamChip(label, active = idx == cur) {
                                            val ip = link.ip ?: return@CamChip
                                            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                                val ok = com.xterra.helm.cameras.ViofoApi.ok(
                                                    com.xterra.helm.cameras.ViofoApi.get(ip, s.id, par = idx))
                                                if (!ok) msg = "${s.name} refused par=$idx"
                                                values = com.xterra.helm.cameras.ViofoApi.dumpSettings(ip)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CamChip(
    text: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    Box(
        modifier.clip(RoundedCornerShape(8.dp))
            .background(if (active) HelmColors.AmberDim.copy(alpha = 0.85f)
                        else HelmColors.Panel.copy(alpha = 0.7f))
            .clickable { onClick() }
            .padding(horizontal = 11.dp, vertical = 7.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall,
            color = if (active) HelmColors.Amber else HelmColors.Text)
    }
}

/**
 * Recent-recordings browser. One row per moment (front/interior/rear folded
 * by shared timestamp): tap a view to play it over the wire, ⤓ to save it to
 * the head unit for cloud backup. Parking clips are hidden behind a toggle —
 * there are thousands.
 */
@Composable
private fun ClipBrowser(onPlay: (String) -> Unit, onDismiss: () -> Unit) {
    val clips = HelmApp.instance.clips
    val groups by clips.groups.collectAsState()
    val loading by clips.loading.collectAsState()
    val error by clips.error.collectAsState()
    val saved by clips.saved.collectAsState()
    val dl by clips.download.collectAsState()
    var showParking by remember { mutableStateOf(false) }

    val shown = remember(groups, showParking) {
        groups.filter { showParking || !it.parking }.take(if (showParking) 40 else 12)
    }

    Column(
        Modifier.fillMaxSize().background(HelmColors.Glass.copy(alpha = 0.97f)).padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("RECORDINGS", style = MaterialTheme.typography.titleMedium,
                color = HelmColors.Amber)
            Spacer(Modifier.weight(1f))
            CamChip("PARKING", active = showParking) { showParking = !showParking }
            CamChip("↻", active = false) { clips.refresh() }
            CamChip("✕", active = false) { onDismiss() }
        }
        dl?.let {
            Spacer(Modifier.height(6.dp))
            if (it.error != null) {
                Text("download failed: ${it.error}",
                    style = MaterialTheme.typography.labelSmall, color = HelmColors.Alert)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("saving ${it.name}", maxLines = 1,
                        style = MaterialTheme.typography.labelSmall, color = HelmColors.Cyan)
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { it.pct / 100f },
                        modifier = Modifier.weight(1f).height(6.dp),
                        color = HelmColors.Cyan,
                        trackColor = HelmColors.Panel,
                    )
                    Text("${it.pct}%", style = MaterialTheme.typography.labelSmall,
                        color = HelmColors.Cyan)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        when {
            loading && groups.isEmpty() -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("loading clip index…", color = HelmColors.TextDim)
            }
            error != null && groups.isEmpty() -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text(error!!, color = HelmColors.TextDim)
            }
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(shown, key = { it.prefix }) { g -> ClipRow(g, saved, onPlay, clips::save) }
            }
        }
    }
}

@Composable
private fun ClipRow(
    g: com.xterra.helm.cameras.ViofoClips.ClipGroup,
    saved: Set<String>,
    onPlay: (String) -> Unit,
    onSave: (com.xterra.helm.cameras.ViofoClips.ClipFile) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(HelmColors.Panel.copy(alpha = 0.6f)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(g.time.removePrefix("2026/"),   // year is implicit; keep it tight
                style = MaterialTheme.typography.bodyMedium, color = HelmColors.Text)
            Spacer(Modifier.weight(1f))
            Text("%.1f GB".format(g.totalBytes / 1_073_741_824.0),
                style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            com.xterra.helm.cameras.ViofoClips.View.entries.forEach { v ->
                val f = g.files[v] ?: return@forEach
                val isSaved = f.name in saved
                // Tap label = play; ⤓ = save (✓ once local).
                CamChip(v.label, active = false) { onPlay(f.url) }
                CamChip(if (isSaved) "✓" else "⤓", active = isSaved) {
                    if (!isSaved) onSave(f)
                }
            }
        }
    }
}
