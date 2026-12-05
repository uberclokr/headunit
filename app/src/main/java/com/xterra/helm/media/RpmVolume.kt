package com.xterra.helm.media

import android.content.Context
import android.media.AudioManager
import com.xterra.helm.HelmApp
import com.xterra.helm.system.HelmSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * RPM-compensated media volume, RELATIVE model (owner spec 2026-12-04 v2):
 * the operator's manual volume is always the anchor; this only ADDS a boost
 * that scales 0 → maxBoost% between the idle and upper RPM set-points
 * (Settings → RPM VOLUME; AUTO chip on the dock's volume pill toggles it).
 *
 *   applied = base + boost(rpm)
 *
 * [base] is derived, never configured: whenever the operator moves the
 * volume — dock, hardware keys, anything — the next tick recomputes
 * base = (what they set) − boost(current RPM), so the level they chose
 * holds at the RPM where they chose it and scales from there. v1 used
 * absolute set-points and kept overriding the operator's level — exactly
 * backwards. Base is re-derived from the live volume whenever steering
 * resumes (enable, key-on, engine start), so it can never go stale.
 *
 * Mechanics: 1 Hz tick, EMA-smoothed RPM (α 0.3 ≈ 3 s settle), at most one
 * volume index step per tick, ¾-step deadband against boundary oscillation.
 * Hands off entirely when disabled, ECU-offline, or engine not running.
 */
class RpmVolume(context: Context) {
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    /** What the dock shows while steering: the operator's boost-free anchor
     *  and the boost currently riding on top of it. Null = not steering
     *  (disabled / ECU offline / engine not running) — volume is all manual. */
    data class Anchor(val basePct: Int, val boostPct: Int)
    private val _anchor = MutableStateFlow<Anchor?>(null)
    val anchor: StateFlow<Anchor?> = _anchor

    private var emaRpm = 0.0
    private var lastAppliedIdx = -1   // -1 = not steering; next tick re-derives base
    private var basePct = -1          // operator's anchor volume, boost-free

    fun start() {
        scope.launch { while (true) { runCatching { tick() }; delay(1_000) } }
    }

    /**
     * Dock −/+ while steering: move the ANCHOR one stream step and apply the
     * result immediately — a user tap must not wait for the next tick (the
     * 1 Hz re-derive lag read as "the buttons are slow"). Raising is clamped
     * so base + FULL boost never exceeds 100%: headroom for the boost is
     * reserved up front instead of silently saturating at high RPM.
     * Synchronized against [tick] — both mutate basePct/lastAppliedIdx.
     */
    @Synchronized
    fun bumpBase(up: Boolean) {
        val s = HelmApp.instance.settings.state.value
        val boost = _anchor.value?.boostPct ?: 0
        if (basePct < 0)
            basePct = (pct(am.getStreamVolume(AudioManager.STREAM_MUSIC)) - boost)
                .coerceIn(0, 100)
        val capIdx = maxIdx * (100 - s.rpmVolBoostPct) / 100
        val curIdx = (basePct * maxIdx + 50) / 100
        // Never raise past the cap, but never JUMP DOWN to it either (the cap
        // can move under an already-higher base when settings change).
        val baseIdx = if (up) (curIdx + 1).coerceAtMost(maxOf(capIdx, curIdx))
                      else (curIdx - 1).coerceAtLeast(0)
        basePct = pct(baseIdx)
        val next = (((basePct + boost).coerceIn(0, 100)) * maxIdx + 50) / 100
        am.setStreamVolume(AudioManager.STREAM_MUSIC, next.coerceIn(0, maxIdx), 0)
        lastAppliedIdx = next.coerceIn(0, maxIdx)
        _anchor.value = Anchor(basePct, boost)
    }

    @Synchronized
    private fun tick() {
        val s = HelmApp.instance.settings.state.value
        val v = HelmApp.instance.can.state.value
        if (!s.rpmVolEnabled || !v.connected) {
            lastAppliedIdx = -1; basePct = -1; emaRpm = 0.0
            _anchor.value = null
            return
        }
        if (v.rpm < 400) {   // cranking/stalled
            lastAppliedIdx = -1
            _anchor.value = null
            return
        }
        emaRpm = if (emaRpm == 0.0) v.rpm.toDouble()
                 else emaRpm + (v.rpm - emaRpm) * 0.3

        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val boost = boostPct(s, emaRpm)
        if (basePct < 0 || (lastAppliedIdx >= 0 && cur != lastAppliedIdx)) {
            // Steering just resumed, or the operator moved the volume:
            // their current level at the current RPM defines the anchor.
            basePct = (pct(cur) - boost).coerceIn(0, 100)
        }
        val targetPct = (basePct + boost).coerceIn(0, 100)
        val stepPct = 100.0 / maxIdx
        if (abs(targetPct - pct(cur)) > stepPct * 0.75) {
            val next = (cur + if (targetPct > pct(cur)) 1 else -1).coerceIn(0, maxIdx)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
            lastAppliedIdx = next
        } else lastAppliedIdx = cur
        _anchor.value = Anchor(basePct, boost)
    }

    /** 0 at/below the idle set-point → full boost at/above the upper one. */
    private fun boostPct(s: HelmSettings, rpm: Double): Int {
        val lo = s.rpmVolLowRpm.toDouble()
        val span = (s.rpmVolHighRpm - s.rpmVolLowRpm).coerceAtLeast(1).toDouble()
        val f = ((rpm - lo) / span).coerceIn(0.0, 1.0)
        return (f * s.rpmVolBoostPct).roundToInt()
    }

    private fun pct(idx: Int) = (idx * 100.0 / maxIdx).roundToInt()
}
