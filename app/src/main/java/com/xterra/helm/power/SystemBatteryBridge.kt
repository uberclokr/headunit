package com.xterra.helm.power

import java.io.DataOutputStream

/**
 * Makes Android believe the Renogy pack IS the device battery.
 *
 * Android's BatteryService accepts debug overrides via `dumpsys battery set`.
 * Once set, the status-bar icon, quick-settings percentage, and every app
 * reading BatteryManager/ACTION_BATTERY_CHANGED see the injected values.
 * The override persists until `dumpsys battery reset` or reboot, so we
 * re-push on every poll.
 *
 * Requires root (`su`), which you have on the Edge2. Commands used:
 *   dumpsys battery unplug                 # else Android pins level to AC behavior
 *   dumpsys battery set status 3           # always discharging — see push()
 *   dumpsys battery set level <0-100>
 *
 * Side effects to know about:
 *  - Battery Saver may engage at low SOC. Either desired (dims the unit as
 *    the pack drains — arguably a feature) or disable: `settings put global
 *    low_power_trigger_level 0`.
 *  - `reset` on shutdown returns control to the (nonexistent) charger state.
 *
 * Root-free alternative for a permanent image: a tiny kernel module or DT
 * node exposing a power_supply class device whose sysfs values a root
 * helper writes — healthd then treats it as genuine hardware. The su path
 * below achieves the same result with zero image changes.
 */
class SystemBatteryBridge {
    private var lastLevel = -1

    fun push(b: BattState) {
        if (b.socPct == lastLevel) return
        lastLevel = b.socPct
        // Level only — charging status is deliberately NOT mirrored. Solar/
        // alternator charge starts many times a day, and each status 2
        // transition fired the OS charging animation on the dash (owner veto,
        // 2026-12-04). Charge state lives on the Helm power pane instead.
        su(
            "dumpsys battery unplug",
            "dumpsys battery set status 3",   // always "discharging": no events
            "dumpsys battery set level ${b.socPct}",
        )
    }

    fun restore() = su("dumpsys battery reset")

    private fun su(vararg cmds: String) {
        try {
            val p = Runtime.getRuntime().exec("su")
            DataOutputStream(p.outputStream).use { os ->
                cmds.forEach { os.writeBytes(it + "\n") }
                os.writeBytes("exit\n")
            }
            p.waitFor()
        } catch (_: Exception) { /* no root: silently skip mirroring */ }
    }
}
