package com.xterra.helm.cameras

import java.io.ByteArrayOutputStream

/**
 * RTP → Annex-B access units, the guts of the low-latency camera path.
 * Handles exactly what the sources emit:
 *  - H.264 packetization-mode=1 (Viofo/Novatek): single NAL, FU-A (28),
 *    STAP-A (24).
 *  - H.265 (drone FPV relays): single NAL, FU (49), AP (48).
 * An access unit is flushed on the RTP marker bit. A sequence-number gap
 * mid-unit poisons that unit (it would decode as smear); poisoning ends at
 * the next unit boundary. Pure byte work — unit-tested; no Android imports.
 */
class RtpDepacketizer(
    private val h265: Boolean,
    private val onAccessUnit: (data: ByteArray, rtpTs: Long) -> Unit,
) {
    private val au = ByteArrayOutputStream(64 * 1024)
    private val fu = ByteArrayOutputStream(16 * 1024)
    private var inFu = false
    private var poisoned = false
    private var expectedSeq = -1
    private var curTs = 0L

    /** Feed one RTP packet ([buf] offset 0, [len] bytes). */
    fun feed(buf: ByteArray, len: Int) {
        if (len < 12 || (buf[0].toInt() shr 6) and 0x3 != 2) return  // not RTPv2
        val cc = buf[0].toInt() and 0x0F
        val hasExt = buf[0].toInt() and 0x10 != 0
        val marker = buf[1].toInt() and 0x80 != 0
        val seq = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
        val ts = ((buf[4].toLong() and 0xFF) shl 24) or ((buf[5].toLong() and 0xFF) shl 16) or
                 ((buf[6].toLong() and 0xFF) shl 8) or (buf[7].toLong() and 0xFF)
        var off = 12 + cc * 4
        if (hasExt) {
            if (len < off + 4) return
            val words = ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)
            off += 4 + words * 4
        }
        if (off >= len) return

        if (expectedSeq != -1 && seq != (expectedSeq + 1) and 0xFFFF) {
            poisoned = true; inFu = false; fu.reset()
        }
        expectedSeq = seq

        // New timestamp without a marker (camera that doesn't set markers):
        // treat the timestamp change itself as the unit boundary.
        if (au.size() > 0 && ts != curTs) flush()
        curTs = ts

        if (h265) feedH265(buf, off, len) else feedH264(buf, off, len)
        if (marker) flush()
    }

    private fun flush() {
        if (au.size() > 0 && !poisoned) onAccessUnit(au.toByteArray(), curTs)
        au.reset()
        poisoned = false
    }

    // ── H.264 ───────────────────────────────────────────────────
    private fun feedH264(buf: ByteArray, off: Int, len: Int) {
        when (val type = buf[off].toInt() and 0x1F) {
            in 1..23 -> emitNal(buf, off, len - off)
            24 -> {  // STAP-A: [hdr][len16 NAL]...
                var p = off + 1
                while (p + 2 <= len) {
                    val sz = ((buf[p].toInt() and 0xFF) shl 8) or (buf[p + 1].toInt() and 0xFF)
                    p += 2
                    if (sz == 0 || p + sz > len) break
                    emitNal(buf, p, sz); p += sz
                }
            }
            28 -> {  // FU-A: [ind][S E R type][frag]
                if (len < off + 2) return
                val hdr = buf[off + 1].toInt()
                val start = hdr and 0x80 != 0
                val end = hdr and 0x40 != 0
                if (start) {
                    fu.reset(); inFu = true
                    fu.write((buf[off].toInt() and 0xE0) or (hdr and 0x1F))
                }
                if (!inFu) return   // lost the start fragment
                fu.write(buf, off + 2, len - off - 2)
                if (end) { emitNal(fu.toByteArray(), 0, fu.size()); inFu = false }
            }
            else -> { /* 29 FU-B / others: not produced by our sources */ }
        }
    }

    // ── H.265 (2-byte NAL header) ───────────────────────────────
    private fun feedH265(buf: ByteArray, off: Int, len: Int) {
        when (val type = (buf[off].toInt() shr 1) and 0x3F) {
            48 -> {  // AP: [hdr16][len16 NAL]...
                var p = off + 2
                while (p + 2 <= len) {
                    val sz = ((buf[p].toInt() and 0xFF) shl 8) or (buf[p + 1].toInt() and 0xFF)
                    p += 2
                    if (sz == 0 || p + sz > len) break
                    emitNal(buf, p, sz); p += sz
                }
            }
            49 -> {  // FU: [hdr16][S E FuType][frag]
                if (len < off + 3) return
                val fh = buf[off + 2].toInt()
                val start = fh and 0x80 != 0
                val end = fh and 0x40 != 0
                if (start) {
                    fu.reset(); inFu = true
                    fu.write((buf[off].toInt() and 0x81) or ((fh and 0x3F) shl 1))
                    fu.write(buf[off + 1].toInt())
                }
                if (!inFu) return
                fu.write(buf, off + 3, len - off - 3)
                if (end) { emitNal(fu.toByteArray(), 0, fu.size()); inFu = false }
            }
            in 0..47 -> emitNal(buf, off, len - off)
        }
    }

    private fun emitNal(buf: ByteArray, off: Int, sz: Int) {
        if (sz <= 0) return
        au.write(START); au.write(buf, off, sz)
    }

    companion object {
        private val START = byteArrayOf(0, 0, 0, 1)

        /** Does this Annex-B access unit contain a keyframe NAL? */
        fun isKeyframe(au: ByteArray, h265: Boolean): Boolean {
            var i = 0
            while (i + 4 < au.size) {
                // Find a start code (both 3- and 4-byte forms).
                if (au[i] != 0.toByte()) { i++; continue }
                val skip = when {
                    i + 3 < au.size && au[i + 1] == 0.toByte() && au[i + 2] == 0.toByte() &&
                        au[i + 3] == 1.toByte() -> 4
                    au[i + 1] == 0.toByte() && au[i + 2] == 1.toByte() -> 3
                    else -> { i++; continue }
                }
                val b = au[i + skip].toInt()
                if (h265) {
                    if ((b shr 1) and 0x3F in 16..21) return true   // IRAP
                } else {
                    if (b and 0x1F == 5) return true                 // IDR
                }
                i += skip + 1
            }
            return false
        }
    }
}
