package com.xterra.helm.media

import android.content.Context
import android.media.AudioManager
import com.xterra.helm.HelmApp
import com.xterra.helm.system.HelmSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * RPM-compensated media volume (owner spec 2026-12-04): cabin noise tracks
 * engine RPM — through gearing, which road speed misses — so STREAM_MUSIC
 * interpolates linearly between a baseline at the idle set-point and a
 * ceiling at the upper set-point (both in Settings → RPM VOLUME, toggle
 * also on the dock next to VOL).
 *
 * Operator rules:
 *  - A manual volume change while steering becomes a trim offset on the
 *    whole curve — the curve is re-anchored through the operator's choice
 *    and keeps tracking RPM from there. Never fight the operator.
 *  - Trim lasts the ignition cycle; key-off (ELM link down) clears it.
 *  - Hands off entirely when disabled, ECU-offline, or engine not running
 *    (<400 RPM) — parked volume is purely manual.
 *
 * Mechanics: 1 Hz tick, RPM smoothed by EMA (α 0.3 ≈ 3 s settle), at most
 * one volume index step per tick so shifts can't pump the volume, and a
 * ¾-step deadband so an EMA hovering at an index boundary can't oscillate.
 */
class RpmVolume(context: Context) {
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    private var emaRpm = 0.0
    private var lastAppliedIdx = -1   // -1 = not currently steering the volume
    private var trimPct = 0           // operator's manual offset, per ignition cycle

    fun start() {
        scope.launch { while (true) { runCatching { tick() }; delay(1_000) } }
    }

    private fun tick() {
        val s = HelmApp.instance.settings.state.value
        val v = HelmApp.instance.can.state.value
        if (!s.rpmVolEnabled || !v.connected) {
            lastAppliedIdx = -1; trimPct = 0; emaRpm = 0.0
            return
        }
        if (v.rpm < 400) { lastAppliedIdx = -1; return }   // cranking/stalled: keep trim
        emaRpm = if (emaRpm == 0.0) v.rpm.toDouble()
                 else emaRpm + (v.rpm - emaRpm) * 0.3

        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val curve = curvePct(s, emaRpm)
        if (lastAppliedIdx >= 0 && cur != lastAppliedIdx) {
            trimPct = pct(cur) - curve                     // re-anchor through operator's set
        }
        val targetPct = (curve + trimPct).coerceIn(0, 100)
        val stepPct = 100.0 / maxIdx
        if (abs(targetPct - pct(cur)) > stepPct * 0.75) {
            val next = cur + if (targetPct > pct(cur)) 1 else -1
            am.setStreamVolume(AudioManager.STREAM_MUSIC, next.coerceIn(0, maxIdx), 0)
            lastAppliedIdx = next
        } else lastAppliedIdx = cur
    }

    private fun curvePct(s: HelmSettings, rpm: Double): Int {
        val lo = s.rpmVolLowRpm.toDouble()
        val span = (s.rpmVolHighRpm - s.rpmVolLowRpm).coerceAtLeast(1).toDouble()
        val f = ((rpm - lo) / span).coerceIn(0.0, 1.0)
        return (s.rpmVolLowPct + f * (s.rpmVolHighPct - s.rpmVolLowPct)).roundToInt()
    }

    private fun pct(idx: Int) = (idx * 100.0 / maxIdx).roundToInt()
}
