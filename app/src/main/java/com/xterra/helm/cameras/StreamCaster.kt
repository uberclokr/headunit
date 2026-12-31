package com.xterra.helm.cameras

import android.util.Log
import com.xterra.helm.system.RootShell
import com.xterra.helm.system.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Live broadcast: pushes a camera feed to an external RTMP (YouTube) or
 * RTSP ingest, with optional picture-in-picture of a second source —
 * e.g. dashcam main + thermal inset. Runs a static arm64 ffmpeg
 * (/data/local/tmp/ffmpeg, pushed from the workstation) as root so its
 * traffic rides the same /32 camera pin ViofoLocator maintains, while the
 * upstream leg follows the default route out Starlink.
 *
 * Source model mirrors the hardware: the Viofo serves ONE live RTSP stream
 * whose channel cmd 3028 selects (FRONT/INTERIOR/REAR, or COMPOSITE = the
 * camera's own 3-up layout), so main+PiP can't both be dashcam channels.
 * THERMAL is the USB UVC camera via v4l2. Without PiP and with castRes=0
 * the H.264 stream is remuxed verbatim (-c:v copy, near-zero CPU); any
 * PiP or scaling means a libx264 re-encode on the big cores.
 *
 * The ingest URL embeds the stream key — it is scrubbed from every log
 * line and error surfaced out of here.
 */
class StreamCaster(
    private val settings: SettingsRepository,
    private val viofo: ViofoLocator,
) {
    data class CastStatus(
        val running: Boolean = false,
        val sinceMs: Long = 0,
        val sentMB: Double = 0.0,
        val kbps: Int = 0,
        val restarts: Int = 0,
        val lastError: String? = null,
    )

    private val _status = MutableStateFlow(CastStatus())
    val status: StateFlow<CastStatus> = _status

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        scope.launch { supervise() }
    }

    private suspend fun supervise() {
        var backoff = 5_000L
        while (true) {
            val s = settings.state.value
            if (!s.castOn || s.castUrl.isBlank()) {
                if (_status.value.running)
                    _status.value = _status.value.copy(running = false, kbps = 0)
                delay(2_000); backoff = 5_000L; continue
            }
            val cmd = buildCommand(s)
            if (cmd == null) { delay(5_000); continue }
            if (RootShell.run("test -x $FFMPEG && echo ok")?.trim() != "ok") {
                fail("ffmpeg binary missing — push a static arm64 build to $FFMPEG")
                delay(30_000); continue
            }
            runFfmpeg(cmd, s.castUrl)
            if (settings.state.value.castOn) {
                _status.value = _status.value.copy(
                    running = false, kbps = 0,
                    restarts = _status.value.restarts + 1)
                delay(backoff); backoff = (backoff * 2).coerceAtMost(60_000)
            } else backoff = 5_000L
        }
    }

    /** null = can't start right now; reason is already in [status]. */
    private fun buildCommand(s: com.xterra.helm.system.HelmSettings): String? {
        val mainCh = VIOFO_CH[s.castMain]
        val pipCh = if (s.castPipOn) VIOFO_CH[s.castPip] else null
        if (s.castPipOn && mainCh != null && pipCh != null) {
            fail("dashcam serves one live stream — for two dashcam views use COMPOSITE as main"); return null
        }
        if (s.castPipOn && s.castMain == s.castPip) {
            fail("main and PiP are the same source"); return null
        }

        val inputs = StringBuilder()
        var nInputs = 0
        fun addSource(src: String): Boolean {
            val ch = VIOFO_CH[src]
            if (ch != null) {
                val link = viofo.state.value
                val ip = link.ip
                if (!link.reachable || ip == null) { fail("dashcam offline"); return false }
                ViofoApi.get(ip, 3028, par = ch)   // select live channel
                inputs.append(" -rtsp_transport tcp -i rtsp://$ip/live")
            } else { // THERMAL
                val dev = findUvcNode() ?: run { fail("no USB camera (thermal) found on v4l2"); return false }
                inputs.append(" -f v4l2 -i $dev")
            }
            nInputs++; return true
        }
        if (!addSource(s.castMain)) return null
        if (s.castPipOn && !addSource(s.castPip)) return null
        // YouTube rejects audio-less streams; the cameras have no audio
        // track on RTSP, so a silent AAC bed rides along.
        inputs.append(" -f lavfi -i anullsrc=channel_layout=stereo:sample_rate=44100")
        val audioIdx = nInputs

        val copyMode = s.castRes == 0 && !s.castPipOn && mainCh != null
        val res = if (s.castRes in listOf(480, 720, 1080)) s.castRes else 720
        val kbps = when (res) { 480 -> 1500; 1080 -> 4500; else -> 3000 }
        val video = if (copyMode) "-map 0:v -c:v copy" else buildString {
            if (s.castPipOn) {
                // PiP: inset at 1/3 output height, bottom-right, 24 px margin.
                append(" -filter_complex \"[0:v]scale=-2:$res[m];[1:v]scale=-2:${res / 3}[p];")
                append("[m][p]overlay=W-w-24:H-h-24[v]\" -map \"[v]\"")
            } else {
                append(" -map 0:v -vf scale=-2:$res")
            }
            append(" -c:v libx264 -preset veryfast -pix_fmt yuv420p")
            append(" -b:v ${kbps}k -maxrate ${kbps}k -bufsize ${kbps * 2}k -g 60")
        }
        // Mux by scheme; YouTube/RTMP wants FLV.
        val mux = if (s.castUrl.startsWith("rtsp")) "-f rtsp -rtsp_transport tcp" else "-f flv"

        return "$FFMPEG -hide_banner -nostats -loglevel warning$inputs" +
            " $video -map $audioIdx:a -c:a aac -b:a 128k" +
            " $mux -progress pipe:1 '${s.castUrl}'"
    }

    /** Blocks until ffmpeg exits; parses -progress on stdout for status. */
    private suspend fun runFfmpeg(cmd: String, secretUrl: String) {
        Log.i(TAG, "cast: starting ffmpeg (${scrub(cmd, secretUrl)})")
        val proc = runCatching {
            ProcessBuilder("su", "0", "sh", "-c", "exec $cmd").start()
        }.getOrElse { fail("su/ffmpeg exec failed: ${it.message}"); return }

        val errTail = ArrayDeque<String>(6)
        val errJob = scope.launch {
            runCatching {
                proc.errorStream.bufferedReader().forEachLine { l ->
                    if (errTail.size >= 6) errTail.removeFirst()
                    errTail.addLast(scrub(l, secretUrl))
                }
            }
        }
        // Kill switch: ffmpeg runs as root under su, so proc.destroy() alone
        // would orphan it mid-stream. pkill by the binary's unique path.
        // Also fires on any cast-config change, so edits in Settings apply
        // live — the supervise loop restarts with the new pipeline.
        val cfg = settings.state.value.let {
            listOf(it.castUrl, it.castMain, it.castPip, it.castPipOn, it.castRes) }
        val killJob = scope.launch {
            settings.state.collect {
                val now = listOf(it.castUrl, it.castMain, it.castPip, it.castPipOn, it.castRes)
                if (!it.castOn || now != cfg) {
                    RootShell.run("pkill -f $FFMPEG"); proc.destroy()
                }
            }
        }

        _status.value = _status.value.copy(
            running = true, sinceMs = System.currentTimeMillis(), lastError = null)
        runCatching {
            proc.inputStream.bufferedReader().forEachLine { l ->
                when {
                    l.startsWith("total_size=") ->
                        l.substringAfter('=').toLongOrNull()?.let {
                            _status.value = _status.value.copy(sentMB = it / 1e6) }
                    l.startsWith("bitrate=") ->
                        l.substringAfter('=').removeSuffix("kbits/s").trim()
                            .toDoubleOrNull()?.let {
                                _status.value = _status.value.copy(kbps = it.toInt()) }
                }
            }
        }
        val exit = runCatching { proc.waitFor() }.getOrDefault(-1)
        killJob.cancel(); errJob.cancel()
        if (settings.state.value.castOn)
            fail("ffmpeg exited ($exit): ${errTail.lastOrNull() ?: "no stderr"}")
        else Log.i(TAG, "cast: stopped")
    }

    /**
     * The thermal cam is whichever v4l2 node hangs off USB — the RK3588's
     * own ISP/codec nodes are platform devices, so a USB-parented node is
     * the UVC camera. First match wins (UVC's metadata node enumerates
     * after the capture node).
     */
    private fun findUvcNode(): String? =
        RootShell.run(
            "for f in /sys/class/video4linux/video*; do " +
                "readlink -f \$f/device | grep -q usb && echo /dev/\${f##*/}; done")
            ?.lineSequence()?.firstOrNull { it.startsWith("/dev/video") }?.trim()

    private fun fail(why: String) {
        Log.w(TAG, "cast: $why")
        _status.value = _status.value.copy(running = false, lastError = why)
    }

    private fun scrub(s: String, url: String) =
        if (url.isBlank()) s else s.replace(url, "«ingest-url»")

    companion object {
        private const val TAG = "Helm"
        const val FFMPEG = "/data/local/tmp/ffmpeg"
        // Settings source value -> Viofo live channel (cmd 3028 par).
        private val VIOFO_CH =
            mapOf("FRONT" to 0, "INTERIOR" to 1, "REAR" to 2, "COMPOSITE" to 5)
        val SOURCES = listOf("FRONT", "INTERIOR", "REAR", "COMPOSITE", "THERMAL")
    }
}
