package com.xterra.helm.cameras

/**
 * Minimal SDP parse for what a vehicle camera actually sends: one video
 * m-section, its control URL, codec, and out-of-band parameter sets. The
 * Viofo A329S (Novatek/LIVE555) advertises exactly:
 *   m=video 0 RTP/AVP 96
 *   a=rtpmap:96 H264/90000
 *   a=fmtp:96 packetization-mode=1;...;sprop-parameter-sets=<SPS>,<PPS>
 *   a=control:track1
 * H.265 (drone FPV via mediamtx etc.) carries sprop-vps/-sps/-pps instead.
 * Pure string work — unit-tested against the real camera's SDP.
 */
data class SdpVideo(
    val mime: String,            // MediaFormat mime: video/avc or video/hevc
    val control: String,         // control URL, may be relative ("track1")
    val payloadType: Int,
    val csd: List<ByteArray>,    // Annex-B parameter sets for codec csd buffers
)

object Sdp {

    fun parseVideo(sdp: String): SdpVideo? {
        // Isolate the video m-section: from its m= line to the next m= or EOF.
        val lines = sdp.lines().map { it.trim() }
        val mIdx = lines.indexOfFirst { it.startsWith("m=video") }
        if (mIdx < 0) return null
        val section = lines.drop(mIdx + 1).takeWhile { !it.startsWith("m=") }
        val pt = lines[mIdx].split(" ").lastOrNull()?.toIntOrNull() ?: return null

        val rtpmap = section.firstOrNull { it.startsWith("a=rtpmap:$pt ") } ?: return null
        val codec = rtpmap.substringAfter(' ').substringBefore('/').uppercase()
        val mime = when (codec) {
            "H264" -> "video/avc"
            "H265", "HEVC" -> "video/hevc"
            else -> return null
        }
        val control = section.firstOrNull { it.startsWith("a=control:") }
            ?.substringAfter("a=control:") ?: ""
        val fmtp = section.firstOrNull { it.startsWith("a=fmtp:$pt ") }
            ?.substringAfter(' ') ?: ""

        val csd = if (mime == "video/avc") {
            fmtpParam(fmtp, "sprop-parameter-sets")
                ?.split(',')?.mapNotNull { b64ToAnnexB(it) } ?: emptyList()
        } else {
            listOf("sprop-vps", "sprop-sps", "sprop-pps")
                .mapNotNull { fmtpParam(fmtp, it) }
                .mapNotNull { b64ToAnnexB(it) }
        }
        return SdpVideo(mime, control, pt, csd)
    }

    /** Resolve a possibly-relative control URL against the DESCRIBE base. */
    fun resolveControl(base: String, control: String): String = when {
        control.isEmpty() || control == "*" -> base
        control.startsWith("rtsp://") -> control
        base.endsWith("/") -> base + control
        else -> "$base/$control"
    }

    private fun fmtpParam(fmtp: String, name: String): String? =
        fmtp.split(';').map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')?.takeIf { it.isNotEmpty() }

    private fun b64ToAnnexB(b64: String): ByteArray? = runCatching {
        // java.util (not android.util): keeps this parsable in plain-JVM
        // unit tests. MIME decoder tolerates missing padding.
        val raw = java.util.Base64.getMimeDecoder().decode(b64)
        byteArrayOf(0, 0, 0, 1) + raw
    }.getOrNull()
}
