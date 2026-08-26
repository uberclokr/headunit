package com.xterra.helm.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** What an FM station says about itself (RDS / US RBDS). */
data class RdsInfo(
    val pi: Int = 0,                 // programme identification code
    val callsign: String? = null,    // derived from PI (US RBDS assignment)
    val ps: String = "",             // 8-char programme-service name
    val rt: String = "",             // RadioText, up to 64 chars
    val pty: Int = 0,                // programme type (RBDS table)
    val tp: Boolean = false,         // traffic programme
    val ta: Boolean = false,         // traffic announcement now
    val stereo: Boolean = false,     // 19 kHz pilot present
    val groups: Int = 0,             // good groups decoded (lock quality)
) {
    val ptyLabel: String get() = RdsDecoder.PTY_RBDS.getOrElse(pty) { "" }
}

/**
 * RDS/RBDS decoder fed with the FM composite baseband at 256 kHz.
 *
 * Chain: a PLL locks an NCO to the 19 kHz stereo pilot; the 57 kHz RDS
 * subcarrier is the pilot's third harmonic, so cos/sin(3φ) demodulate it
 * coherently (both branches — the spec allows the subcarrier in phase *or*
 * quadrature). The RDS bit clock is 57 kHz / 48 = 1187.5 Hz = 19 kHz / 16, so
 * sampling the demodulated baseband once per pilot cycle gives exactly 16
 * samples per bit with no separate clock recovery: the only unknown is which
 * of the 16 phases is the bit boundary, chosen by the biphase energy
 * |Σfirst-half − Σsecond-half| per phase. Symbols are biphase, data is
 * differentially coded (bit = sym ⊕ prev), then 26-bit blocks are found by
 * syndrome = r(x) mod g(x) == offset word (A/B/C/C'/D), assembled into
 * 4-block groups, and 0A/0B (PS), 2A/2B (RadioText) are parsed. Everything
 * is pure and runs at ~256 k samples/s of trivial arithmetic.
 */
class RdsDecoder(private val fs: Int = 256_000) {
    // --- pilot PLL -----------------------------------------------------
    private var phase = 0.0
    private val w0 = 2.0 * PI * 19_000.0 / fs
    private var freqErr = 0.0                     // integrator (rad/sample)
    private var pdLpf = 0f                        // low-passed phase detector
    private var pilotLvl = 0f                     // in-phase pilot amplitude estimate
    private val pdAlpha = 0.02f
    private val KP = 0.06; private val KI = KP * KP / 4

    // --- 57 kHz demod (I and Q branches), 2-pole ~2.4 kHz LPF each ------
    private val bbAlpha = 1f - exp(-2f * PI.toFloat() * 2400f / fs)
    private var i1 = 0f; private var i2 = 0f; private var q1 = 0f; private var q2 = 0f

    // --- 19 kHz-rate symbol processing ----------------------------------
    private val ring = FloatArray(2 * 16); private val ringQ = FloatArray(2 * 16)
    private var ringN = 0
    private val energyI = FloatArray(16); private val energyQ = FloatArray(16)
    private var sampleIdx = 0
    private var prevSym = false
    private var useQ = false

    // --- bit/block/group layer ---------------------------------------------
    private var shreg = 0                         // last 26 bits
    private var bitsSinceSync = 0
    private var expected = 0                      // next block index 0..3, or -1 unsynced
    private val blocks = IntArray(4)
    private var synced = false

    private var pi = 0
    private val psChars = CharArray(8) { ' ' }
    private val rtChars = CharArray(64) { ' ' }
    private var rtAb = -1
    private var goodGroups = 0
    private var stereoNow = false

    @Volatile var info = RdsInfo(); private set
    private var dirty = false

    // Diagnostics (offline harness): counts to localise a decode failure.
    var dbgBits = 0L; private set          // symbol-bits pushed
    var dbgSyncFound = 0L; private set     // times block A syndrome hit (gained sync)
    var dbgSyncLost = 0L; private set      // times sync dropped on a bad block
    var dbgBlocks = 0L; private set        // blocks that matched their expected offset
    var pilotLevel = 0f; private set       // last pilot in-phase estimate

    /** Feed [n] composite samples (radians of discriminator output, 256 kHz). */
    fun feed(x: FloatArray, n: Int) {
        for (k in 0 until n) {
            val s = x[k]
            val c = cos(phase).toFloat(); val sn = sin(phase).toFloat()
            // Phase detector: pilot(sinφp)·cosφ → ½sin(φp−φ) after LPF.
            pdLpf += pdAlpha * (s * c - pdLpf)
            pilotLvl += 0.0005f * (s * sn - pilotLvl)
            freqErr += KI * pdLpf
            phase += w0 + freqErr + KP * pdLpf
            // 57 kHz coherent demod, both branches.
            val c3 = cos(3 * phase).toFloat(); val s3 = sin(3 * phase).toFloat()
            i1 += bbAlpha * (s * c3 - i1); i2 += bbAlpha * (i1 - i2)
            q1 += bbAlpha * (s * s3 - q1); q2 += bbAlpha * (q1 - q2)
            if (phase >= 2 * PI) {                 // once per pilot cycle → 19 kHz
                phase -= 2 * PI
                onSymbolSample(i2, q2)
            }
        }
        stereoNow = pilotLvl > PILOT_MIN
        pilotLevel = pilotLvl
        if (dirty || info.stereo != stereoNow) { publish(); dirty = false }
    }

    private fun onSymbolSample(i: Float, q: Float) {
        ring[ringN % 32] = i; ringQ[ringN % 32] = q
        ringN++
        if (ringN < 32) return
        // Biphase statistic over the last 16 samples: first half − second half.
        var dI = 0f; var dQ = 0f
        for (j in 0 until 8) { dI += ring[(ringN - 1 - j) % 32]; dQ += ringQ[(ringN - 1 - j) % 32] }
        for (j in 8 until 16) { dI -= ring[(ringN - 1 - j) % 32]; dQ -= ringQ[(ringN - 1 - j) % 32] }
        val ph = sampleIdx % 16
        energyI[ph] += (abs(dI) - energyI[ph]) / 64f
        energyQ[ph] += (abs(dQ) - energyQ[ph]) / 64f
        sampleIdx++
        // Best (branch, phase) every 16 samples; hysteresis via the leaky average.
        if (ph == 15) {
            var bi = 0; var bq = 0
            for (j in 1 until 16) { if (energyI[j] > energyI[bi]) bi = j; if (energyQ[j] > energyQ[bq]) bq = j }
            useQ = energyQ[bq] > energyI[bi] * 1.1f || (useQ && energyQ[bq] > energyI[bi] * 0.9f)
            bestPhase = if (useQ) bq else bi
        }
        if (ph == bestPhase) {
            val sym = (if (useQ) dQ else dI) > 0f
            pushBit(sym xor prevSym)
            prevSym = sym
        }
    }
    private var bestPhase = 0

    private fun pushBit(bit: Boolean) {
        shreg = ((shreg shl 1) or (if (bit) 1 else 0)) and 0x3FFFFFF
        bitsSinceSync++; dbgBits++
        if (!synced) {
            if (syndrome(shreg) == OFFSET_A) { synced = true; expected = 1; blocks[0] = shreg ushr 10; bitsSinceSync = 0; dbgSyncFound++ }
            return
        }
        if (bitsSinceSync < 26) return
        bitsSinceSync = 0
        val syn = syndrome(shreg)
        val ok = when (expected) {
            1 -> syn == OFFSET_B
            2 -> syn == OFFSET_C || syn == OFFSET_C2
            3 -> syn == OFFSET_D
            else -> syn == OFFSET_A
        }
        if (!ok) { synced = false; expected = 0; dbgSyncLost++; return }
        blocks[expected] = shreg ushr 10; dbgBlocks++
        expected = (expected + 1) % 4
        if (expected == 0) { goodGroups++; parseGroup(); dirty = true }
    }

    private fun parseGroup() {
        val b1 = blocks[0]; val b2 = blocks[1]; val b3 = blocks[2]; val b4 = blocks[3]
        if (b1 != pi) { pi = b1; psChars.fill(' '); rtChars.fill(' '); rtAb = -1 }
        val group = (b2 ushr 12) and 0xF
        val versionB = (b2 ushr 11) and 1 == 1
        val tp = (b2 ushr 10) and 1 == 1
        val pty = (b2 ushr 5) and 0x1F
        when (group) {
            0 -> {                                   // PS name, 2 chars per group
                val ta = (b2 ushr 4) and 1 == 1
                val addr = b2 and 0x3
                psChars[addr * 2] = rdsChar(b4 ushr 8); psChars[addr * 2 + 1] = rdsChar(b4 and 0xFF)
                lastTa = ta
            }
            2 -> {                                   // RadioText
                val ab = (b2 ushr 4) and 1
                if (ab != rtAb) { rtChars.fill(' '); rtAb = ab }
                val addr = b2 and 0xF
                if (!versionB) {
                    rtChars[addr * 4] = rdsChar(b3 ushr 8); rtChars[addr * 4 + 1] = rdsChar(b3 and 0xFF)
                    rtChars[addr * 4 + 2] = rdsChar(b4 ushr 8); rtChars[addr * 4 + 3] = rdsChar(b4 and 0xFF)
                } else {
                    rtChars[addr * 2] = rdsChar(b4 ushr 8); rtChars[addr * 2 + 1] = rdsChar(b4 and 0xFF)
                }
            }
        }
        lastTp = tp; lastPty = pty
    }
    private var lastTp = false; private var lastTa = false; private var lastPty = 0

    private fun publish() {
        val rt = String(rtChars).let { t -> t.indexOf('\r').let { if (it >= 0) t.substring(0, it) else t } }.trim()
        info = RdsInfo(
            pi = pi, callsign = callsignFromPi(pi),
            ps = String(psChars).trimEnd(), rt = rt,
            pty = lastPty, tp = lastTp, ta = lastTa,
            stereo = stereoNow, groups = goodGroups,
        )
    }

    /** RDS char set is mostly ASCII in the printable range; map the rest to space. */
    private fun rdsChar(c: Int): Char = if (c in 0x20..0x7E) c.toChar() else if (c == 0x0D) '\r' else ' '

    companion object {
        // Pilot is ~9 % of ±75 kHz deviation ≈ 0.17 rad; noise-driven PLL
        // output on an empty/weak channel sits well under 0.05. (0.02 lit
        // "ST" on a 1 dB SNR signal in the truck.)
        const val PILOT_MIN = 0.06f
        // Offset words (RDS spec Annex A / IEC 62106).
        const val OFFSET_A = 0x0FC; const val OFFSET_B = 0x198; const val OFFSET_C = 0x168
        const val OFFSET_C2 = 0x350; const val OFFSET_D = 0x1B4
        private const val G = 0x5B9             // g(x) = x^10+x^8+x^7+x^5+x^4+x^3+1

        /** Syndrome of a 26-bit received block: r(x) mod g(x) (== offset word if error-free). */
        fun syndrome(block26: Int): Int {
            var rem = 0
            for (i in 25 downTo 0) {
                rem = (rem shl 1) or ((block26 ushr i) and 1)
                if (rem and 0x400 != 0) rem = rem xor G
            }
            return rem and 0x3FF
        }

        /** Encode a 16-bit info word with an offset word into a 26-bit block (for tests / TX). */
        fun encode(info16: Int, offset: Int): Int {
            var rem = 0
            val m = (info16 and 0xFFFF) shl 10
            for (i in 25 downTo 0) {
                rem = (rem shl 1) or ((m ushr i) and 1)
                if (rem and 0x400 != 0) rem = rem xor G
            }
            return m or ((rem and 0x3FF) xor offset)
        }

        /** US RBDS PI → callsign for the plain K/W assignment range. */
        fun callsignFromPi(pi: Int): String? {
            if (pi < 0x1000 || pi > 0x994F) return null
            val first: Char; var n: Int
            if (pi >= 0x54A8) { first = 'W'; n = pi - 0x54A8 } else { first = 'K'; n = pi - 0x1000 }
            val c1 = 'A' + n / 676; n %= 676
            val c2 = 'A' + n / 26; val c3 = 'A' + n % 26
            return "$first$c1$c2$c3"
        }

        /** RBDS (North America) programme-type table. */
        val PTY_RBDS = listOf(
            "", "News", "Information", "Sports", "Talk", "Rock", "Classic Rock", "Adult Hits",
            "Soft Rock", "Top 40", "Country", "Oldies", "Soft", "Nostalgia", "Jazz", "Classical",
            "R&B", "Soft R&B", "Foreign Lang", "Religious Music", "Religious Talk", "Personality",
            "Public", "College", "Spanish Talk", "Spanish Music", "Hip-Hop", "", "", "Weather",
            "Emergency Test", "EMERGENCY",
        )
    }
}
