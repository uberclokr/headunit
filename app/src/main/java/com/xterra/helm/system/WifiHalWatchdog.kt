package com.xterra.helm.system

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Watchdog for the Broadcom Wi-Fi vendor HAL wedge (field event 2026-09-06
 * 10:29): a SoftAp `setCountryCode` binder call into the HAL never returned,
 * the framework's Wi-Fi lock stayed held, system_server's binder pool
 * starved, and every app ANR'd while Wi-Fi and the VPN died. A warm reboot
 * does NOT clear it (the module keeps power); killing the HAL process does —
 * init restarts it and the framework's death recipient aborts the stuck
 * calls, releasing the locks.
 *
 * Detection is deliberately out-of-process so a wedge can't eat our own
 * threads: `timeout 10 cmd wifi status` through the root shell exercises the
 * real wifi-service binder path. Three consecutive hangs (~90 s) → kill
 * `android.hardware.wifi-service`. Cooldown between recoveries; a cap per
 * boot so a hard-failing radio degrades to loud logging instead of a
 * kill loop.
 */
object WifiHalWatchdog {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private const val PROBE_EVERY_MS = 30_000L
    private const val HANGS_TO_ACT = 3
    private const val COOLDOWN_MS = 10 * 60_000L
    private const val MAX_RECOVERIES = 3
    private const val TAG = "Helm"

    fun start() {
        if (job != null) return
        job = scope.launch {
            var hangs = 0
            var recoveries = 0
            var cooldownUntil = 0L
            while (isActive) {
                delay(PROBE_EVERY_MS)
                // exit 0 fast whether wifi is on or off; only a wedged
                // wifi-service binder makes `cmd wifi` hang into the timeout.
                val out = RootShell.run(
                    "timeout 10 cmd wifi status >/dev/null 2>&1 && echo ok || echo hung", 20_000)
                val hung = out == null || !out.contains("ok")
                if (!hung) { hangs = 0; continue }
                hangs++
                Log.w(TAG, "wifi-hal watchdog: probe hung ($hangs/$HANGS_TO_ACT)")
                if (hangs < HANGS_TO_ACT) continue
                hangs = 0
                val now = System.currentTimeMillis()
                if (now < cooldownUntil) { Log.w(TAG, "wifi-hal watchdog: in cooldown, skipping"); continue }
                if (recoveries >= MAX_RECOVERIES) {
                    Log.e(TAG, "wifi-hal watchdog: recovery cap reached — radio needs a power cut")
                    continue
                }
                recoveries++
                cooldownUntil = now + COOLDOWN_MS
                Log.e(TAG, "wifi-hal watchdog: wifi service wedged — killing vendor HAL (recovery $recoveries/$MAX_RECOVERIES)")
                RootShell.run("kill \$(pidof android.hardware.wifi-service) 2>/dev/null; echo killed")
            }
        }
    }
}
