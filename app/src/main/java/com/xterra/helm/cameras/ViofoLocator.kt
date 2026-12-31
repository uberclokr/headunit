package com.xterra.helm.cameras

import android.util.Log
import com.xterra.helm.system.RootShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

data class ViofoLink(
    val ip: String? = null,
    val mac: String? = null,
    val reachable: Boolean = false,
    val lastOkAtMs: Long = 0,
)

/**
 * Camera storage/recording health, polled over WIFIAPP (~60 s). Diagnosed
 * live 2026-12-31: free space −1 with a card "inserted" and rec time 0 =
 * failed/corrupted active storage, camera silently NOT recording — exactly
 * the state this is built to surface on the dash.
 */
data class CamHealth(
    val cardStatus: Long?,    // 3024: 1 = present
    val sdFree: Long?,        // 3017: SD free — reads −1 here even while the
                              // SSD records fine, so it's SD-specific, NOT
                              // "active storage" (verified post-format)
    val ssdFree: Long?,       // 9326: SSD free; negative = fault code
    val recSeconds: Long?,    // 2016: current clip elapsed; 0 = not recording
    val atMs: Long = System.currentTimeMillis(),
) {
    // Fault only when no storage is readable — one dead slot while the other
    // carries recording (SSD here) is not a coverage hole.
    val storageFault: Boolean get() =
        cardStatus == 0L || ((sdFree ?: -1) < 0 && (ssdFree ?: -1) < 0)
    val notRecording: Boolean get() = recSeconds == 0L
    val fault: Boolean get() = storageFault || notRecording
}

/**
 * Finds the Viofo on the truck LAN by MAC, keeps a TCP heartbeat on its RTSP
 * port, and — because the WG VPN owns all app traffic (ip rule 13000 sends
 * uid 0-99999 to tun0) — pins a per-camera bypass so RTSP flows out [iface]:
 *
 *   ip neigh replace <ip> lladdr <mac> nud permanent dev wlan0   (sticky ARP)
 *   ip route replace <ip>/32 dev wlan0                           (static /32)
 *   ip rule add to <ip>/32 lookup main pref 5000                 (beats tun0)
 *
 * Only the camera's /32 is pinned: home base lives in the same 192.168.1.0/24
 * *behind* the tunnel, so a subnet-wide bypass would break the WG heartbeat.
 * On heartbeat loss the whole discover→pin cycle reruns, so a DHCP move or
 * camera reboot self-heals. Needs root (present on this image).
 */
class ViofoLocator(private val registry: CameraRegistry) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(ViofoLink())
    val state: StateFlow<ViofoLink> = _state

    /** null = camera offline / not yet probed. */
    val health = MutableStateFlow<CamHealth?>(null)

    // ── configure for your hardware ─────────────────────────────
    // Interfaces to search, in order. wlan1 = the head unit's own SoftAP
    // (the camera joins "helmnet" there now); wlan0 = the truck LAN, kept as
    // a fallback for when the camera is on an external router instead.
    var ifaces = listOf("wlan1", "wlan0")
    var macPrefixes = listOf("9c:b8:b4") // this truck's Viofo (AMPAK module).
        // Empty list falls back to RTSP-port fingerprinting; discovery logs
        // every neighbor's MAC.
    var rtspPort = 554
    var heartbeatMs = 10_000L
    // ────────────────────────────────────────────────────────────

    private var pinnedIp: String? = null
    private var pinnedIface = "wlan1"     // interface the current pin routes via

    fun start() {
        scope.launch {
            while (isActive) {
                val ip = _state.value.ip
                if (ip != null && (heartbeat(ip) || run { delay(2_000); heartbeat(ip) })) {
                    _state.value = _state.value.copy(
                        reachable = true, lastOkAtMs = System.currentTimeMillis())
                    delay(heartbeatMs)
                    continue
                }
                if (_state.value.reachable) Log.i(TAG, "Viofo heartbeat lost, rediscovering")
                _state.value = _state.value.copy(reachable = false)
                val found = discover()
                // Camera asleep (parking mode) is the common case — don't hammer
                // the AP with back-to-back sweeps; it shares air with the WG link.
                if (found == null) { delay(60_000); continue }
                val (foundIp, foundMac, foundIface) = found
                pin(foundIp, foundMac, foundIface)
                registry.retarget(foundIp)
                // One camera, one live source: default to rear so the stream is
                // always backup-ready. Verified on A329S fw V1.3: cmd 3028
                // par 0=front 1=interior 2=rear 5=three-channel composite.
                setLiveSource(foundIp, CH_REAR)
                _state.value = ViofoLink(foundIp, foundMac, true, System.currentTimeMillis())
                Log.i(TAG, "Viofo at $foundIp ($foundMac), pinned off-VPN via $foundIface")
            }
        }
        // Storage-health poll: a dashcam that quietly stops recording (dead
        // SD/SSD) is a coverage hole nobody notices until footage is needed.
        scope.launch {
            delay(15_000)
            while (isActive) {
                val st = _state.value
                health.value = if (st.reachable && st.ip != null) probeHealth(st.ip) else null
                delay(60_000)
            }
        }
        // Companion lease watchdog: when the phone stops refreshing its
        // channel request, revert the single live source to REAR.
        scope.launch {
            while (isActive) {
                delay(1_000)
                val until = companionLeaseUntil
                if (until != 0L && System.currentTimeMillis() > until) {
                    companionLeaseUntil = 0L
                    if (companionLeaseCh != CH_REAR && _state.value.ip != null) {
                        Log.i(TAG, "companion cam lease expired -> revert REAR")
                        selectChannel(CH_REAR)
                    }
                    companionLeaseCh = CH_REAR
                }
            }
        }
    }

    /**
     * The channel the CAM pane last chose. The reverse overlay forces REAR
     * while it's up, then restores this so the pane gets its view back.
     */
    val paneChannel = MutableStateFlow(CH_REAR)

    /**
     * Selects which channel the camera's (single) live stream carries, via
     * the WIFIAPP HTTP API. Idempotent and ~100 ms; safe to re-assert before
     * every overlay show. Plain in-process HTTP — the /32 pin routes it.
     */
    fun selectChannel(ch: Int) {
        val ip = _state.value.ip ?: return
        scope.launch { setLiveSource(ip, ch) }
    }

    /** Channel change from the CAM pane UI — remembered for overlay restore. */
    fun selectPaneChannel(ch: Int) {
        paneChannel.value = ch
        selectChannel(ch)
    }

    // ── companion camera lease ──────────────────────────────────
    // The phone companion commandeers the single live source to a chosen
    // channel while it's watching, refreshing the lease every couple seconds.
    // When it stops (backgrounded/closed) the lease expires and the watchdog
    // in start() reverts to REAR. Volatile: written from API request threads,
    // read by the watchdog coroutine. NOTE this shares the one physical
    // stream with the local CAM pane — an inherent single-source contention.
    @Volatile private var companionLeaseUntil = 0L
    @Volatile private var companionLeaseCh = CH_REAR

    /**
     * Companion channel request + keepalive. Repeat calls at the same channel
     * just extend the lease (no redundant camera HTTP); a changed channel is
     * pushed to the camera at once. Reverts to REAR [COMPANION_LEASE_MS] after
     * the last call — see the watchdog in [start].
     */
    fun requestCompanionChannel(ch: Int) {
        val changed = ch != companionLeaseCh || companionLeaseUntil == 0L
        companionLeaseCh = ch
        companionLeaseUntil = System.currentTimeMillis() + COMPANION_LEASE_MS
        if (changed) selectChannel(ch)
    }

    // 9315 (save location) refuses a bare query (Status -21) — it reads only
    // through the 3014 settings dump, so health sticks to the four pollables.
    private fun probeHealth(ip: String): CamHealth = CamHealth(
        cardStatus = ViofoApi.value(ViofoApi.get(ip, 3024)),
        sdFree = ViofoApi.value(ViofoApi.get(ip, 3017)),
        ssdFree = ViofoApi.value(ViofoApi.get(ip, 9326)),
        recSeconds = ViofoApi.value(ViofoApi.get(ip, 2016)),
    )

    /**
     * Format the SD (cmd 3010) or SSD (cmd 9317) from the head unit — no
     * phone app needed. ERASES that storage. Stops recording first, formats
     * (long timeout; a 1 TB SSD takes a while), restarts recording if the
     * camera didn't resume on its own, then re-probes health so the dash
     * reflects the outcome immediately.
     */
    fun formatStorage(ssd: Boolean, onDone: (Boolean) -> Unit = {}) {
        val ip = _state.value.ip ?: return onDone(false)
        scope.launch {
            Log.i(TAG, "formatting ${if (ssd) "SSD" else "SD"}…")
            ViofoApi.get(ip, 2001, par = 0)                       // stop recording
            val r = ViofoApi.get(ip, if (ssd) 9317 else 3010, par = 1, timeoutMs = 120_000)
            val ok = ViofoApi.ok(r)
            delay(4_000)
            if (ViofoApi.value(ViofoApi.get(ip, 2016)) == 0L)
                ViofoApi.get(ip, 2001, par = 1)                   // restart recording
            delay(2_000)
            health.value = probeHealth(ip)
            Log.i(TAG, "format ${if (ssd) "SSD" else "SD"} -> ${if (ok) "OK" else "FAILED"} · ${health.value}")
            onDone(ok)
        }
    }

    private fun setLiveSource(ip: String, ch: Int): Boolean = runCatching {
        val c = URL("http://$ip/?custom=1&cmd=3028&par=$ch")
            .openConnection() as HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 2000
        val ok = c.inputStream.bufferedReader().readText().contains("<Status>0</Status>")
        c.disconnect()
        if (!ok) Log.w(TAG, "Viofo live-source select ch=$ch refused")
        ok
    }.getOrElse { false }

    /** TCP probe of the RTSP port — exercises the exact path LibVLC uses. */
    private fun heartbeat(ip: String): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(ip, rtspPort), 1500); true }
    }.getOrElse { false }

    /**
     * Find the camera across candidate interfaces (hotspot first, then LAN).
     * Sweeps each as root — app-uid ICMP would ride the VPN — and returns the
     * first interface whose neighbor table shows the Viofo MAC.
     * Returns (ip, mac, iface).
     */
    private fun discover(): Triple<String, String, String>? {
        for (iface in ifaces) {
            val base = RootShell.run("ip -4 addr show dev $iface 2>/dev/null")
                ?.let { Regex("""inet (\d+\.\d+\.\d+)\.\d+/""").find(it)?.groupValues?.get(1) }
                ?: continue
            // 32-wide batches instead of 254-at-once: a full-burst sweep can
            // starve the AP (and the WG tunnel riding it) for seconds.
            RootShell.run(
                "i=1; while [ \$i -le 254 ]; do j=0; while [ \$j -lt 32 ] && [ \$i -le 254 ]; do " +
                "ping -I $iface -c1 -W1 $base.\$i >/dev/null 2>&1 & i=\$((i+1)); j=\$((j+1)); done; wait; done",
                timeoutMs = 60_000)
            val neigh = RootShell.run("ip neigh show dev $iface") ?: continue
            val hosts = Regex("""^(\d+\.\d+\.\d+\.\d+) lladdr ([0-9a-f:]{17})""", RegexOption.MULTILINE)
                .findAll(neigh)
                .map { it.groupValues[1] to it.groupValues[2] }
                .toList()
            if (hosts.isEmpty()) continue
            Log.i(TAG, "$iface neighbors: " + hosts.joinToString { "${it.first}=${it.second}" })

            val byMac = hosts.firstOrNull { (_, mac) ->
                macPrefixes.any { mac.startsWith(it.lowercase()) }
            }
            if (byMac != null) return Triple(byMac.first, byMac.second, iface)
            if (macPrefixes.isNotEmpty()) continue

            // No OUI configured: fingerprint by open RTSP port. Needs a temp
            // subnet bypass (probes would otherwise ride the VPN); removed in
            // finally — only the /32 pin is ever left behind.
            RootShell.run("ip rule add to $base.0/24 lookup main pref 4999")
            try {
                hosts.firstOrNull { (ip, _) -> heartbeat(ip) }
                    ?.let { return Triple(it.first, it.second, iface) }
            } finally {
                RootShell.run("ip rule del to $base.0/24 pref 4999")
            }
        }
        return null
    }

    private fun pin(ip: String, mac: String, iface: String) {
        // Tear down any prior pin (IP or interface may have changed).
        pinnedIp?.takeIf { it != ip || pinnedIface != iface }?.let { old ->
            RootShell.run("ip rule del to $old/32 pref 5000 2>/dev/null; " +
                          "ip route del $old/32 dev $pinnedIface 2>/dev/null; " +
                          "ip neigh del $old dev $pinnedIface 2>/dev/null")
        }
        RootShell.run(
            "ip neigh replace $ip lladdr $mac nud permanent dev $iface; " +
            "ip route replace $ip/32 dev $iface; " +
            "ip rule del to $ip/32 pref 5000 2>/dev/null; " +
            "ip rule add to $ip/32 lookup main pref 5000")
        pinnedIp = ip
        pinnedIface = iface
    }

    companion object {
        private const val TAG = "Helm"
        const val CH_FRONT = 0
        const val CH_INTERIOR = 1
        const val CH_REAR = 2
        const val CH_ALL = 5
        // Revert-to-rear timeout after the companion's last keepalive. The
        // companion refreshes well inside this while it's actually viewing.
        private const val COMPANION_LEASE_MS = 5_000L
    }
}
