package com.xterra.helm.widgets

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.xterra.helm.HelmApp
import com.xterra.helm.sdr.SdrBand
import com.xterra.helm.sdr.SdrBands
import com.xterra.helm.ui.theme.HelmColors

/**
 * SDR pane. A band selector (FM/AM broadcast, aviation, NOAA weather, and the
 * voice-comms services — FRS, GMRS, MURS, marine, CB, ham 2m/70cm) picks the
 * demodulator + channel plan. Fixed-plan bands show a scrollable channel list;
 * broadcast/aviation bands tune continuously with a spectrum/waterfall, band
 * scan (FM) and auto-tune (drift correction). Explicit start/stop releases the
 * dongle when unused.
 */
@Composable
fun SdrWidget() {
    val repo = HelmApp.instance.sdr
    val state by repo.state.collectAsState()
    val row by repo.spectrum.collectAsState()
    val band = state.band
    var showInfo by remember { mutableStateOf(false) }

    val history = remember { ArrayDeque<FloatArray>() }
    LaunchedEffect(row) {
        history.addFirst(row)
        while (history.size > 90) history.removeLast()
    }

    Column(Modifier.fillMaxSize().padding(14.dp)) {
        // Band selector (scrollable) + power toggle pinned right.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SdrBands.ALL.forEach { b ->
                    Chip(b.label, active = state.bandId == b.id) { repo.setBand(b) }
                }
            }
            Spacer(Modifier.width(8.dp))
            // TX scaffold: RX-only hardware today. Present so the layout + band
            // TX metadata are ready for a transmit-capable SDR; tapping explains
            // the current status + this band's TX rules. Flip TX_RADIO when the
            // TX hardware + a mic path land, then wire PTT to key the radio.
            // IQ source: in-app USB driver, or an rtl_tcp server on localhost
            // (e.g. the "SDR driver" app) — bisects driver vs DSP problems.
            Chip(if (state.forceTcp) "SRC·TCP" else "SRC·USB", active = state.forceTcp,
                disabled = state.running) { repo.toggleSource() }
            Spacer(Modifier.width(8.dp))
            Chip("🎙 PTT", active = false, disabled = !TX_RADIO) { showInfo = true }
            Spacer(Modifier.width(8.dp))
            if (state.running) {
                Chip("■ STOP", active = false, danger = true) { repo.stop() }
            } else {
                Chip("▶ START", active = true) { repo.start() }
            }
        }
        Spacer(Modifier.height(10.dp))

        if (!state.running) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("SDR STOPPED — press START",
                    style = MaterialTheme.typography.bodyMedium, color = HelmColors.TextDim)
            }
            return
        }

        // Frequency + signal
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("%.3f".format(state.freqHz / 1e6),
                style = MaterialTheme.typography.displayLarge,
                color = if (state.connected) HelmColors.Amber else HelmColors.TextDim)
            Text(" MHz ${band.label}", style = MaterialTheme.typography.bodyMedium,
                color = HelmColors.TextDim)
            Spacer(Modifier.weight(1f))
            // Live channel measurement: in-channel level, SNR over the floor
            // (what squelch/scan act on), carrier offset from centre (what
            // AUTO corrects), and the crystal ppm in effect.
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    when {
                        state.autoTuning -> "AUTO-TUNING…"
                        state.connected  -> "%.0f dBFS · SNR %.0f dB".format(state.rssiDb, state.snrDb)
                        else             -> "NO SDR — check dongle / rtl_tcp"
                    },
                    style = MaterialTheme.typography.labelSmall, color = HelmColors.Cyan)
                if (state.connected) {
                    val off = state.offsetHz
                    Text(
                        (if (off == null) "Δ ——" else "Δ %+.1f kHz".format(off / 1000)) +
                            "  ·  ${state.ppm} ppm",
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            off == null -> HelmColors.TextDim
                            kotlin.math.abs(off) < 1500f -> HelmColors.Ok
                            else -> HelmColors.Amber
                        })
                }
            }
        }
        // Station metadata (RDS/RBDS) — callsign from PI, PS name, programme
        // type, stereo pilot, then RadioText. Only WBFM carries it.
        state.rds?.let { r ->
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                r.callsign?.let { Text(it, style = MaterialTheme.typography.titleMedium, color = HelmColors.Cyan) }
                if (r.ps.isNotBlank()) Text(r.ps, style = MaterialTheme.typography.titleMedium, color = HelmColors.Amber)
                if (r.ptyLabel.isNotEmpty()) Text(r.ptyLabel.uppercase(), style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
                if (r.stereo) Text("ST", style = MaterialTheme.typography.labelSmall, color = HelmColors.Ok)
                if (r.ta) Text("TA", style = MaterialTheme.typography.labelSmall, color = HelmColors.Alert)
                Spacer(Modifier.weight(1f))
                Text(if (r.groups > 0) "RDS %d".format(r.groups) else "RDS —",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (r.groups > 0) HelmColors.Cyan else HelmColors.TextDim)
            }
            if (r.rt.isNotBlank()) Text(r.rt, style = MaterialTheme.typography.bodyMedium,
                color = HelmColors.TextDim, maxLines = 1)
        }
        Spacer(Modifier.height(8.dp))

        // Spectrum + waterfall, with an antenna/TX info button bottom-right.
        Box(Modifier.fillMaxWidth().weight(1f)
            .clip(RoundedCornerShape(10.dp)).background(HelmColors.Glass)) {
            // Vertical scale rides the measured noise floor (−6 … +54 dB above
            // it) so the display holds its shape as the tuner AGC moves the
            // absolute level; the floor sits just above the bottom of the trace.
            val lo = state.noiseDb - 6f
            Canvas(Modifier.fillMaxSize()) {
                val n = row.size
                if (n == 0) return@Canvas
                val wStep = size.width / n
                val traceH = size.height * 0.35f
                var prev = Offset(0f, traceH)
                for (i in 0 until n) {
                    val v = ((row[i] - lo) / 60f).coerceIn(0f, 1f)
                    val pt = Offset(i * wStep, traceH * (1f - v))
                    drawLine(HelmColors.Cyan, prev, pt, strokeWidth = 1.5f)
                    prev = pt
                }
                // center-tune reference line + the measured channel window
                val halfW = state.ifBwHz / 2f / com.xterra.helm.sdr.SdrRepository.BIN_HZ * wStep
                drawRect(HelmColors.AmberDim.copy(alpha = 0.18f),
                    topLeft = Offset(size.width / 2 - halfW, 0f),
                    size = androidx.compose.ui.geometry.Size(halfW * 2, traceH))
                drawLine(HelmColors.AmberDim,
                    Offset(size.width / 2, 0f), Offset(size.width / 2, traceH),
                    strokeWidth = 1f)
                val rows = history.toList()
                val rh = (size.height - traceH) / 90f
                rows.forEachIndexed { r, arr ->
                    val y = traceH + r * rh
                    for (i in 0 until n step 2) {
                        val v = ((arr[i] - lo) / 60f).coerceIn(0f, 1f)
                        drawRect(Color(v, v * 0.62f, 0.18f * (1 - v), 1f),
                            topLeft = Offset(i * wStep, y),
                            size = androidx.compose.ui.geometry.Size(wStep * 2, rh + 1f))
                    }
                }
            }
            Chip("ⓘ", active = showInfo,
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)) { showInfo = !showInfo }
            if (showInfo) BandInfoPanel(band, state.freqHz,
                Modifier.align(Alignment.BottomEnd).padding(end = 8.dp, bottom = 46.dp)) { showInfo = false }
        }
        Spacer(Modifier.height(8.dp))

        // Squelch: gate audio on carrier power (kills idle-channel hiss). The
        // live dot shows whether the gate is currently open (signal present).
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("SQ +${state.squelchDb.toInt()} dB", active = state.squelchOn) { repo.toggleSquelch() }
            Chip("−", false) { repo.adjustSquelch(-2f) }
            Chip("+", false) { repo.adjustSquelch(2f) }
            // Channel filter width: AUTO tracks the measured occupied bandwidth.
            Chip(
                (if (state.bwAuto) "BW·AUTO " else "BW ") + "%.0fk".format(state.ifBwHz / 1000),
                active = state.bwAuto,
            ) { repo.cycleBandwidth() }
            // Tuner gain: AGC or a fixed step. Compare the SNR readout across
            // steps on a known station — that's the antenna/front-end check.
            Chip(state.gainTenthsDb?.let { "GAIN %.0f dB".format(it / 10f) }
                ?: "GAIN·AUTO %.0f".format(state.swGainTenths / 10f),
                active = state.gainTenthsDb == null) { repo.cycleGain() }
            Chip(if (state.tunerIfHz == 0) "IF·AUTO" else "IF %.1fM".format(state.tunerIfHz / 1e6),
                active = state.tunerIfHz == 0) { repo.cycleTunerIf() }
            Text(
                when {
                    !state.squelchOn -> "OPEN (squelch off)"
                    state.squelchOpen -> "● SIGNAL"
                    else -> "○ muted"
                },
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    !state.squelchOn -> HelmColors.TextDim
                    state.squelchOpen -> HelmColors.Ok
                    else -> HelmColors.TextDim
                })
            // Decoded CTCSS/PL tone (NBFM), when one is present on the signal.
            state.toneLabel?.let {
                Text("PL $it", style = MaterialTheme.typography.labelSmall, color = HelmColors.Cyan)
            }
        }
        Spacer(Modifier.height(8.dp))

        // Known-channel list for this band (FRS/GMRS/CB/marine/WX/AIR/ham…).
        if (band.channels.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                band.channels.forEach { ch ->
                    Chip(ch.label, active = ch.hz == state.freqHz) { repo.tune(ch.hz) }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        // NWR SAME/WAT alert banner (weather band only).
        state.wxAlert?.let {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(it, style = MaterialTheme.typography.bodyMedium,
                    color = HelmColors.Alert, modifier = Modifier.weight(1f))
                Chip("CLEAR", false) { repo.clearWxAlert() }
            }
            Spacer(Modifier.height(8.dp))
        }

        // FM band-scan finds (tap to tune).
        if (band.id == "fm" && state.stations.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.stations.forEach { f ->
                    Chip("%.1f".format(f / 1e6), f == state.freqHz) { repo.tune(f) }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        // Controls: continuous bands get band-scaled tune steps + drift auto-tune;
        // FM (station sweep) and any channel band (channel hunt) get SCAN.
        val canScan = band.id == "fm" || band.channels.isNotEmpty()
        state.autoResult?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
            Spacer(Modifier.height(6.dp))
        }
        if (band.continuous || canScan) {
            val s = band.stepKhz
            // Fine row: 1 kHz / 10 kHz nudges for landing on an off-grid
            // carrier by hand (the Δ readout above shows the residual).
            if (band.continuous) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("FINE", style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
                    listOf(10, 1).filter { it != s }.forEach { f ->
                        Chip("−${f}k", false) { repo.step(-f) }
                    }
                    listOf(1, 10).filter { it != s }.forEach { f ->
                        Chip("+${f}k", false) { repo.step(f) }
                    }
                    Spacer(Modifier.width(6.dp))
                    // Manual crystal correction, for when AUTO has nothing
                    // strong enough to measure against (or to check its sign).
                    Chip("PPM ${state.ppm}", false) { repo.adjustPpm(0) }     // tap = reset to 0
                    Chip("−10", false) { repo.adjustPpm(-10) }
                    Chip("+10", false) { repo.adjustPpm(10) }
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (band.continuous) {
                    Chip("−${s * 4}k", false) { repo.step(-s * 4) }
                    Chip("−${s}k", false) { repo.step(-s) }
                    Chip("+${s}k", false) { repo.step(s) }
                    Chip("+${s * 4}k", false) { repo.step(s * 4) }
                }
                Spacer(Modifier.weight(1f))
                if (canScan) Chip(if (state.scanning) "SCANNING…" else "SCAN", state.scanning) {
                    repo.scan()
                }
                if (band.continuous) Chip(if (state.autoTuning) "TUNING…" else "◎ AUTO", state.autoTuning) {
                    if (!state.autoTuning) repo.autoTune()
                }
            }
        }
    }
}

/** TX-capable radio present? RX-only today; flip when the TX SDR + mic land. */
private const val TX_RADIO = false

/**
 * Antenna + TX info for the current band, popped from the ⓘ button. Shows the
 * ideal antenna type/length, a live λ/4·λ/2 for the tuned frequency (VHF/UHF),
 * and — for the eventual transmit-capable radio — this band's TX legality and
 * whether TX hardware is present.
 */
@Composable
private fun BandInfoPanel(band: SdrBand, freqHz: Long, modifier: Modifier, onClose: () -> Unit) {
    val fMHz = freqHz / 1e6
    Column(
        modifier.widthIn(max = 360.dp).clip(RoundedCornerShape(10.dp))
            .background(HelmColors.Panel.copy(alpha = 0.97f)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${band.label} · ANTENNA", style = MaterialTheme.typography.titleSmall,
                color = HelmColors.Amber, modifier = Modifier.weight(1f))
            Text("✕", style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim,
                modifier = Modifier.clip(RoundedCornerShape(6.dp))
                    .clickable { onClose() }.padding(horizontal = 8.dp, vertical = 2.dp))
        }
        Text(band.antenna, style = MaterialTheme.typography.bodyMedium, color = HelmColors.Text)
        if (fMHz >= 20) Text(
            "λ/4 ≈ %.0f cm · λ/2 ≈ %.0f cm @ %.3f MHz".format(7500 / fMHz, 15000 / fMHz, fMHz),
            style = MaterialTheme.typography.labelSmall, color = HelmColors.Cyan)
        if (band.demod == com.xterra.helm.sdr.Demod.NBFM) Text(
            "Tones: CTCSS/PL decoded live; DCS not decoded.",
            style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
        Text(
            "TX: " + if (!TX_RADIO) "no transmit-capable radio installed (RX only). "
            else "" + band.tx.ifBlank { "receive-only band." },
            style = MaterialTheme.typography.labelSmall,
            color = if (TX_RADIO && band.tx.isNotBlank()) HelmColors.Text else HelmColors.TextDim)
        if (band.tx.isNotBlank()) Text("Band rule: ${band.tx}",
            style = MaterialTheme.typography.labelSmall, color = HelmColors.TextDim)
    }
}

@Composable
private fun Chip(
    text: String, active: Boolean, danger: Boolean = false, disabled: Boolean = false,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val fg = when {
        disabled -> HelmColors.TextDim; danger -> HelmColors.Alert
        active -> HelmColors.Amber; else -> HelmColors.Text
    }
    val edge = when { danger -> HelmColors.Alert; active -> HelmColors.Amber; else -> HelmColors.PanelEdge }
    Box(
        modifier.clip(RoundedCornerShape(9.dp))
            .background(if (active) HelmColors.AmberDim.copy(alpha = 0.4f) else HelmColors.Panel)
            .border(1.dp, edge, RoundedCornerShape(9.dp))
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 8.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = fg)
    }
}
