package com.xterra.helm.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class RdsTest {

    @Test fun `syndrome of an encoded block is its offset word`() {
        for (off in listOf(RdsDecoder.OFFSET_A, RdsDecoder.OFFSET_B, RdsDecoder.OFFSET_C,
            RdsDecoder.OFFSET_C2, RdsDecoder.OFFSET_D)) {
            for (info in listOf(0x0000, 0xFFFF, 0x54A8, 0x2E0F, 0xA5A5)) {
                val blk = RdsDecoder.encode(info, off)
                assertEquals("info=$info off=$off", off, RdsDecoder.syndrome(blk))
                assertEquals(info, blk ushr 10)
            }
        }
        // a flipped bit breaks the syndrome
        val blk = RdsDecoder.encode(0x1234, RdsDecoder.OFFSET_A)
        assertTrue(RdsDecoder.syndrome(blk xor (1 shl 13)) != RdsDecoder.OFFSET_A)
    }

    @Test fun `callsign from PI follows the RBDS K and W assignment`() {
        assertEquals("KAAA", RdsDecoder.callsignFromPi(0x1000))
        assertEquals("WAAA", RdsDecoder.callsignFromPi(0x54A8))
        assertNull(RdsDecoder.callsignFromPi(0x0123))
        // KEXP is 0x2C90? Spot-check the arithmetic instead: K + n
        val n = 3 * 676 + 7 * 26 + 12                     // D, H, M
        assertEquals("KDHM", RdsDecoder.callsignFromPi(0x1000 + n))
    }

    /**
     * End-to-end: synthesize an FM composite (pilot + RDS subcarrier carrying
     * real groups), run the decoder, and expect the PS name and RadioText.
     */
    @Test fun `decodes PS and RadioText from a synthetic composite`() {
        val fs = 256_000
        val pi = 0x54A8 + (2 * 676 + 0 * 26 + 17)            // "WCAR"
        val ps = "HELM FM "
        val rt = "XTERRA RECON RADIO TEST"
        // Build groups: 0A ×4 (PS), 2A ×6 (RT), repeat.
        val groups = ArrayList<IntArray>()
        for (seg in 0 until 4) {
            val b2 = (0 shl 12) or (0 shl 11) or (1 shl 10) or (9 shl 5) or seg
            val b4 = (ps[seg * 2].code shl 8) or ps[seg * 2 + 1].code
            groups += intArrayOf(pi, b2, 0xE0CD, b4)
        }
        val rtp = rt.padEnd(64, ' ')
        for (seg in 0 until 6) {
            val b2 = (2 shl 12) or (1 shl 10) or (9 shl 5) or seg
            val b3 = (rtp[seg * 4].code shl 8) or rtp[seg * 4 + 1].code
            val b4 = (rtp[seg * 4 + 2].code shl 8) or rtp[seg * 4 + 3].code
            groups += intArrayOf(pi, b2, b3, b4)
        }
        val offsets = intArrayOf(RdsDecoder.OFFSET_A, RdsDecoder.OFFSET_B, RdsDecoder.OFFSET_C, RdsDecoder.OFFSET_D)
        val bits = ArrayList<Int>()
        repeat(3) { for (g in groups) for (b in 0 until 4) {
            val blk = RdsDecoder.encode(g[b], offsets[b])
            for (i in 25 downTo 0) bits += (blk ushr i) and 1
        } }
        // Differential encode → biphase symbols at 1187.5 baud → BPSK on 57 kHz.
        val spb = 256_000.0 / 1187.5
        var prev = 0
        val syms = IntArray(bits.size) { k -> prev = prev xor bits[k]; prev }
        val total = (bits.size * spb).toInt() + fs / 10
        val comp = FloatArray(total)
        for (n in 0 until total) {
            val t = n.toDouble() / fs
            val k = (n / spb).toInt()
            var rdsBb = 0.0
            if (k < syms.size) {
                val frac = n / spb - k
                val pulse = if (frac < 0.5) 1.0 else -1.0             // biphase
                rdsBb = (if (syms[k] == 1) 1.0 else -1.0) * pulse
            }
            comp[n] = (0.17 * sin(2 * PI * 19_000 * t) +               // pilot
                0.05 * rdsBb * cos(2 * PI * 57_000 * t) +               // RDS subcarrier
                0.5 * sin(2 * PI * 1_000 * t)).toFloat()                // some "audio"
        }
        val dec = RdsDecoder(fs)
        var i = 0
        while (i < total) { val n = minOf(4096, total - i); dec.feed(comp.copyOfRange(i, i + n), n); i += n }
        val info = dec.info
        assertTrue("groups=${info.groups}", info.groups >= 10)
        assertTrue(info.stereo)
        assertEquals(pi, info.pi)
        assertEquals("WCAR", info.callsign)
        assertEquals(ps.trimEnd(), info.ps)
        assertEquals(rt, info.rt)
        assertEquals("Top 40", info.ptyLabel)
    }
}
