package com.xterra.helm.sdr

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.PI
import kotlin.math.roundToInt

/** Radix-2 in-place FFT. re/im length must be a power of two. */
object Fft {
    fun transform(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) { re.swap(i, j); im.swap(i, j) }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang).toFloat(); val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f; var ci = 0f
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val ncr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }
    private fun FloatArray.swap(a: Int, b: Int) { val t = this[a]; this[a] = this[b]; this[b] = t }

    /**
     * Power spectrum in dBFS, DC-centered, Hann windowed, starting at IQ pair
     * [offset]. Normalised by the window's coherent gain (Σw = N/2) so a
     * full-scale complex tone reads 0 dBFS wherever it lands; the RTL's noise
     * floor then sits around −40…−50 dBFS per 1 kHz bin. (Unnormalised, every
     * bin sat ~+17 dB above the display's ceiling and the waterfall saturated
     * solid — that was the "can't see the signal" bug.)
     */
    fun powerDb(iq: ByteArray, fftSize: Int, out: FloatArray, offset: Int = 0) {
        val re = FloatArray(fftSize); val im = FloatArray(fftSize)
        for (i in 0 until fftSize) {
            val w = 0.5f - 0.5f * cos(2.0 * PI * i / fftSize).toFloat()
            val k = 2 * (offset + i)
            re[i] = ((iq[k].toInt() and 0xFF) - 127.5f) / 127.5f * w
            im[i] = ((iq[k + 1].toInt() and 0xFF) - 127.5f) / 127.5f * w
        }
        transform(re, im)
        val norm = 1f / (fftSize * 0.5f * fftSize * 0.5f)
        for (i in 0 until fftSize) {
            val src = (i + fftSize / 2) % fftSize // fft-shift
            val p = (re[src] * re[src] + im[src] * im[src]) * norm
            out[i] = 10f * log10(p + 1e-12f)
        }
    }

    /** Accumulate [row] (dB) as linear power into [acc]. Pair with [finishAvg]. */
    fun accumulate(row: FloatArray, acc: FloatArray) {
        for (i in row.indices) acc[i] += pow10(row[i] * 0.1f)
    }

    /** Average [count] accumulated rows back to dB in [out]; clears [acc]. */
    fun finishAvg(acc: FloatArray, count: Int, out: FloatArray) {
        finishAvgKeep(acc, count, out); acc.fill(0f)
    }

    /** As [finishAvg] but leaves [acc] intact (running average, read mid-window). */
    fun finishAvgKeep(acc: FloatArray, count: Int, out: FloatArray) {
        val inv = 1f / count
        for (i in acc.indices) out[i] = 10f * log10(acc[i] * inv + 1e-12f)
    }

    private fun pow10(x: Float): Float = kotlin.math.exp(x * 2.302585f)
}

/**
 * Channel-aware measurements on a DC-centred dB spectrum row. Every receiver
 * decision (RSSI, squelch, scan detect, auto-tune) goes through here so it's
 * bandwidth-aware and relative to the noise floor. The old code summed |IQ|²
 * over the whole 1.024 MHz capture — that number barely moves when you retune
 * by 10 kHz (the station is still inside the window) and it's flattened by
 * AGC, which is why auto-tune landed anywhere within ±100 kHz and the FM scan
 * flagged five slots around every real station.
 */
object Channel {
    /** Noise floor: median bin power (dB). Robust to a station occupying <½ the span. */
    fun floorDb(row: FloatArray): Float {
        val s = row.copyOf(); s.sort()
        return s[s.size / 2]
    }

    /** Mean linear power (dB) of bins within ±[halfBins] of [centerBin]. */
    fun powerDb(row: FloatArray, centerBin: Int, halfBins: Int): Float {
        val lo = (centerBin - halfBins).coerceAtLeast(0)
        val hi = (centerBin + halfBins).coerceAtMost(row.size - 1)
        var acc = 0f
        for (i in lo..hi) acc += lin(row[i])
        return 10f * log10(acc / (hi - lo + 1) + 1e-12f)
    }

    /**
     * Flatten the RTL2832's DC spike in place: bins within ±[guardBins] of
     * centre are replaced by the mean of their nearest outside neighbours.
     * Done once per published row so display and measurements share it.
     */
    fun notchDc(row: FloatArray, guardBins: Int) {
        val c = row.size / 2
        val fill = (row[c - guardBins - 1] + row[c + guardBins + 1]) * 0.5f
        for (i in c - guardBins..c + guardBins) row[i] = fill
    }

    /**
     * Where is the signal, relative to centre? Slides a window of 80 % of the
     * channel bandwidth across ±[searchHz] and scores each position by its
     * *trimmed* mean power (top 10 % of bins dropped) — a matched detector for
     * a flat-topped signal that a narrow RTL spur cannot influence: a weak FM
     * station spreads over 200 bins and no single bin stands out, while a
     * +15 dB birdie is one of the bins that gets trimmed. Positions within
     * 0.1 dB of the best are treated as a tie and their midpoint taken (a
     * symmetric signal produces a symmetric plateau of scores). The window
     * then mean-shifts to the power centroid (3 passes) with bin weights
     * clipped 3 dB above the plateau so spurs can't drag it. Returns null
     * unless the best window is [minChanSnrDb] over the floor — never "locks"
     * on noise. (Noise-window means sit ~1.6 dB above the median floor by
     * construction, so the threshold has that baked in.) Feed it an
     * *averaged* row.
     */
    fun carrierOffsetHz(
        row: FloatArray, binHz: Float, searchHz: Float, chanHz: Float, minChanSnrDb: Float = 5f,
    ): Float? {
        val n = row.size; val c = n / 2
        val floor = floorDb(row)
        val half = (0.4f * chanHz / binHz).toInt().coerceAtLeast(1)
        val search = (searchHz / binHz).toInt().coerceIn(1, c - half - 1)
        val linRow = FloatArray(n) { lin(row[it]) }
        val win = FloatArray(2 * half + 1)
        // Trim only wide windows: in a 161-bin FM window a birdie is one of the
        // bins dropped; in an 11-bin NBFM window the carrier itself is only a
        // few bins and trimming would discard it.
        val keep = if (win.size >= 40) (win.size * 0.9f).toInt() else win.size
        val score = FloatArray(2 * search + 1)
        var bestScore = Float.NEGATIVE_INFINITY
        for (k in score.indices) {
            val ci = c - search + k
            System.arraycopy(linRow, ci - half, win, 0, win.size)
            win.sort()
            var acc = 0f
            for (i in 0 until keep) acc += win[i]
            score[k] = acc / keep
            if (score[k] > bestScore) bestScore = score[k]
        }
        if (10f * log10(bestScore + 1e-12f) < floor + minChanSnrDb) return null
        val tie = bestScore * 0.977f                 // within 0.1 dB of the best
        var first = -1; var last = -1
        for (k in score.indices) if (score[k] >= tie) { if (first < 0) first = k; last = k }
        var center = c - search + (first + last) / 2f
        val thresh = lin(floor + 3f)                 // ignore floor bins → no bias toward centre
        val cap = bestScore * 2f                     // clip spurs 3 dB above the plateau
        repeat(3) {
            val ci = center.roundToInt()
            val lo = (ci - half).coerceAtLeast(0); val hi = (ci + half).coerceAtMost(n - 1)
            var wsum = 0f; var msum = 0f
            for (i in lo..hi) {
                val w = minOf(linRow[i], cap) - thresh
                if (w > 0f) { wsum += w; msum += w * i }
            }
            if (wsum > 0f) center = msum / wsum
        }
        return (center - c) * binHz
    }

    /**
     * Occupied bandwidth of whatever is at centre: walk outward from centre
     * until [gapBins] consecutive bins fall below floor + [aboveDb]; twice the
     * nearer edge. Null when the centre itself is at the floor. Drives the
     * auto channel filter — narrowing on a weak/narrow signal buys SNR.
     */
    fun occupiedBandwidthHz(row: FloatArray, binHz: Float, aboveDb: Float = 6f, gapBins: Int = 5): Float? {
        val n = row.size; val c = n / 2
        val th = floorDb(row) + aboveDb
        if (row[c] < th && row[c - 3] < th && row[c + 3] < th) return null
        fun edge(dir: Int): Int {
            var i = c; var gap = 0; var last = c
            while (i in 1 until n - 1) {
                if (row[i] >= th) { gap = 0; last = i } else if (++gap >= gapBins) break
                i += dir
            }
            return abs(last - c)
        }
        return 2f * minOf(edge(-1), edge(1)) * binHz
    }

    private fun lin(db: Float): Float = kotlin.math.exp(db * 0.2302585f)
}

/** Windowed-sinc FIR design (Hamming). Odd [taps]; cutoff in Hz at rate [fs]. */
object FirDesign {
    fun lowpass(taps: Int, cutoffHz: Float, fs: Float): FloatArray {
        val h = FloatArray(taps)
        val fc = cutoffHz / fs
        val m = (taps - 1) / 2
        var sum = 0f
        for (i in 0 until taps) {
            val k = i - m
            val sinc = if (k == 0) 2f * fc else (sin(2.0 * PI * fc * k) / (PI * k)).toFloat()
            val w = 0.54f - 0.46f * cos(2.0 * PI * i / (taps - 1)).toFloat()
            h[i] = sinc * w; sum += h[i]
        }
        for (i in 0 until taps) h[i] /= sum          // unity DC gain
        return h
    }
}

/**
 * Wideband FM demodulator with a proper channel: 1.024 Msps in → FIR
 * channel filter + decimate ×4 → 256 kHz complex → quadrature discriminator
 * → composite baseband (mono 0–15 kHz, 19 kHz pilot, 23–53 kHz stereo
 * subcarrier, 57 kHz RDS) → 15 kHz FIR audio low-pass + decimate ×8 → 32 kHz
 * mono → 75 µs de-emphasis.
 *
 * The audio low-pass is the fix for "garbled on a strong station": the old
 * boxcar-8 decimator left the 19 kHz pilot at −6 dB (aliasing to a 13 kHz
 * whistle) and the stereo subcarrier at −16 dB (aliasing onto the music) —
 * worse the cleaner the signal. Mono only: the head unit output is mono and
 * mono is 20 dB better than stereo on weak signals. The composite is kept in
 * [composite] for the RDS decoder.
 */
class WbfmDemodulator(inputRate: Int) {
    private val decim1 = inputRate / 256_000          // → 256 kHz complex
    private val audioDecim = 256_000 / AUDIO_RATE     // → 32 kHz audio
    private val fs1 = inputRate.toFloat()

    // Stage-1 channel filter: designed for [bandwidthHz]; polyphase-evaluated
    // only at output instants.
    private var h1 = FirDesign.lowpass(CH_TAPS, 100_000f, fs1)
    private val hi = FloatArray(CH_TAPS); private val hq = FloatArray(CH_TAPS)   // history (ring)
    private var hPos = 0; private var d1 = 0
    // Audio LPF at 256 kHz, 15 kHz cutoff, evaluated every 8th sample.
    private val h2 = FirDesign.lowpass(AUDIO_TAPS, 15_000f, 256_000f)
    private val comp = FloatArray(AUDIO_TAPS); private var cPos = 0; private var d2 = 0
    private var lastI = 0f; private var lastQ = 0f
    private var deemph = 0f
    private val alpha = 1f - kotlin.math.exp(-1.0f / (AUDIO_RATE * 75e-6f))

    /** Composite baseband of the last [process] call (rad), [compositeLen] valid. */
    var composite = FloatArray(0); private set
    var compositeLen = 0; private set

    var bandwidthHz = 200_000f
        set(v) { if (kotlin.math.abs(v - field) > 1000f) { field = v; h1 = FirDesign.lowpass(CH_TAPS, v / 2f, fs1) } }

    fun process(iq: ByteArray, samples: Int): ShortArray {
        val outLen = samples / decim1 / audioDecim
        val audio = ShortArray(outLen)
        val compLen = samples / decim1
        if (composite.size < compLen) composite = FloatArray(compLen)
        var ai = 0; var ci = 0
        var i = 0
        while (i < samples) {
            hi[hPos] = ((iq[2 * i].toInt() and 0xFF) - 127.5f)
            hq[hPos] = ((iq[2 * i + 1].toInt() and 0xFF) - 127.5f)
            hPos = (hPos + 1) % CH_TAPS
            if (++d1 == decim1) {
                d1 = 0
                // FIR over the ring (most recent sample = h[0])
                var si = 0f; var sq = 0f; var p = hPos
                for (t in 0 until CH_TAPS) {
                    p = if (p == 0) CH_TAPS - 1 else p - 1
                    si += hi[p] * h1[t]; sq += hq[p] * h1[t]
                }
                // discriminator: angle of s * conj(last)
                val dr = si * lastI + sq * lastQ
                val di = sq * lastI - si * lastQ
                lastI = si; lastQ = sq
                val ph = atan2(di, dr)
                if (ci < compLen) composite[ci++] = ph
                comp[cPos] = ph; cPos = (cPos + 1) % AUDIO_TAPS
                if (++d2 == audioDecim) {
                    d2 = 0
                    var a = 0f; var q = cPos
                    for (t in 0 until AUDIO_TAPS) {
                        q = if (q == 0) AUDIO_TAPS - 1 else q - 1
                        a += comp[q] * h2[t]
                    }
                    var s = a / PI.toFloat()                      // normalize
                    deemph += alpha * (s - deemph)                // 75 µs de-emphasis
                    s = deemph
                    if (ai < outLen) audio[ai++] = (s * 20000f).coerceIn(-32767f, 32767f).toInt().toShort()
                }
            }
            i++
        }
        compositeLen = ci
        return if (ai == outLen) audio else audio.copyOf(ai)
    }

    /** Rough signal strength for the tuner bar (legacy; the pane uses [Channel]). */
    fun rssiDb(iq: ByteArray, samples: Int): Float {
        var acc = 0f
        var i = 0
        while (i < samples) {
            val re = ((iq[2 * i].toInt() and 0xFF) - 127.5f) / 127.5f
            val im = ((iq[2 * i + 1].toInt() and 0xFF) - 127.5f) / 127.5f
            acc += re * re + im * im; i += 16
        }
        return 10f * log10(acc / (samples / 16f) + 1e-12f)
    }

    companion object {
        const val AUDIO_RATE = 32_000
        const val CH_TAPS = 31
        const val AUDIO_TAPS = 63
    }
}

/**
 * Narrowband FM (±5 kHz deviation) for NOAA/FRS/GMRS/MURS/marine/ham: boxcar
 * decimation to 32 kHz complex, then a FIR channel filter at [bandwidthHz]
 * (12.5 kHz default → ±6.25 kHz) before the discriminator so the adjacent
 * 12.5 kHz channel and wideband noise don't reach the detector, then gain
 * to fill the audio range. No de-emphasis — NWR voice is flat.
 */
class NbfmDemodulator(inputRate: Int) {
    private val decim = inputRate / WbfmDemodulator.AUDIO_RATE   // 32 @ 1.024 Msps
    private var lastI = 0f; private var lastQ = 0f
    private var h = FirDesign.lowpass(TAPS, 6_250f, WbfmDemodulator.AUDIO_RATE.toFloat())
    private val ri = FloatArray(TAPS); private val rq = FloatArray(TAPS); private var pos = 0

    var bandwidthHz = 12_500f
        set(v) { if (kotlin.math.abs(v - field) > 200f) { field = v; h = FirDesign.lowpass(TAPS, v / 2f, WbfmDemodulator.AUDIO_RATE.toFloat()) } }

    fun process(iq: ByteArray, samples: Int): ShortArray {
        val outLen = samples / decim
        val audio = ShortArray(outLen)
        var ai = 0; var accI = 0f; var accQ = 0f; var d = 0
        var i = 0
        while (i < samples && ai < outLen) {
            accI += ((iq[2 * i].toInt() and 0xFF) - 127.5f)
            accQ += ((iq[2 * i + 1].toInt() and 0xFF) - 127.5f)
            if (++d == decim) {
                ri[pos] = accI / decim; rq[pos] = accQ / decim; pos = (pos + 1) % TAPS
                accI = 0f; accQ = 0f; d = 0
                var si = 0f; var sq = 0f; var p = pos
                for (t in 0 until TAPS) { p = if (p == 0) TAPS - 1 else p - 1; si += ri[p] * h[t]; sq += rq[p] * h[t] }
                val dr = si * lastI + sq * lastQ
                val di = sq * lastI - si * lastQ
                lastI = si; lastQ = sq
                // ±5 kHz dev on a ±16 kHz discriminator → ~0.3 FS; boost ×3.
                val s = atan2(di, dr) / PI.toFloat() * 3f
                audio[ai++] = (s * 20000f).coerceIn(-32767f, 32767f).toInt().toShort()
            }
            i++
        }
        return if (ai == outLen) audio else audio.copyOf(ai)
    }

    companion object { const val TAPS = 47 }
}

/**
 * AM envelope demodulator for aviation (118–137 MHz), CB (27 MHz), and AM
 * broadcast (direct-sampling MW). Magnitude of the IQ vector is the AM
 * envelope; compute it at full rate, boxcar-decimate to 32 kHz (that average
 * is the channel low-pass), then a slow one-pole DC estimate removes the
 * carrier so only the modulation remains. No discriminator — AM carries the
 * audio in amplitude, not phase.
 */
class AmDemodulator(inputRate: Int) {
    private val decim = inputRate / WbfmDemodulator.AUDIO_RATE
    private var dc = 20f      // running carrier level (envelope DC)

    fun process(iq: ByteArray, samples: Int): ShortArray {
        val outLen = samples / decim
        val audio = ShortArray(outLen)
        var ai = 0; var acc = 0f; var d = 0
        var i = 0
        while (i < samples && ai < outLen) {
            val si = (iq[2 * i].toInt() and 0xFF) - 127.5f
            val sq = (iq[2 * i + 1].toInt() and 0xFF) - 127.5f
            acc += kotlin.math.sqrt(si * si + sq * sq)      // envelope at full rate
            if (++d == decim) {
                val env = acc / decim
                acc = 0f; d = 0
                dc += 0.0006f * (env - dc)                  // track carrier DC
                val s = (env - dc) * 90f                    // strip carrier, scale
                audio[ai++] = s.coerceIn(-32767f, 32767f).toInt().toShort()
            }
            i++
        }
        return if (ai == outLen) audio else audio.copyOf(ai)
    }
}

/**
 * CTCSS (PL tone) detector for NBFM audio. Runs a bank of Goertzel resonators
 * at the 50 standard EIA tones (67.0–254.1 Hz) over ~0.2 s windows; if one bin
 * dominates the bank (well above the mean, above a noise floor) that tone is
 * reported. This is the sub-audible "privacy tone" a radio uses to open its
 * own squelch — decoding it tells you which tone a group is on. DCS (the
 * digital 134.4-baud variant) is NOT decoded here; a strong low-frequency
 * component that matches no CTCSS tone is flagged as "DCS?" instead.
 *
 * Thresholds want on-air tuning; they're set conservatively to avoid voice
 * harmonics false-triggering.
 */
class CtcssDetector(sampleRate: Int = WbfmDemodulator.AUDIO_RATE) {
    private val tones = floatArrayOf(
        67.0f, 69.3f, 71.9f, 74.4f, 77.0f, 79.7f, 82.5f, 85.4f, 88.5f, 91.5f,
        94.8f, 97.4f, 100.0f, 103.5f, 107.2f, 110.9f, 114.8f, 118.8f, 123.0f, 127.3f,
        131.8f, 136.5f, 141.3f, 146.2f, 151.4f, 156.7f, 159.8f, 162.2f, 165.5f, 167.9f,
        171.3f, 173.8f, 177.3f, 179.9f, 183.5f, 186.2f, 189.9f, 192.8f, 196.6f, 199.5f,
        203.5f, 206.5f, 210.7f, 218.1f, 225.7f, 229.1f, 233.6f, 241.8f, 250.3f, 254.1f,
    )
    private val coeff = FloatArray(tones.size) { 2f * cos(2.0 * PI * tones[it] / sampleRate).toFloat() }
    private val s1 = FloatArray(tones.size)
    private val s2 = FloatArray(tones.size)
    private val window = sampleRate / 5      // ~0.2 s
    private var n = 0
    private var last: String? = null

    /** Feed demodulated audio; returns the current tone label (e.g. "100.0") or null. */
    fun feed(audio: ShortArray): String? {
        for (x in audio) {
            val v = x / 32768f
            for (k in tones.indices) {
                val s0 = v + coeff[k] * s1[k] - s2[k]
                s2[k] = s1[k]; s1[k] = s0
            }
            if (++n >= window) {
                var maxP = 0f; var maxK = -1; var sum = 0f
                for (k in tones.indices) {
                    val p = s1[k] * s1[k] + s2[k] * s2[k] - coeff[k] * s1[k] * s2[k]
                    sum += p
                    if (p > maxP) { maxP = p; maxK = k }
                    s1[k] = 0f; s2[k] = 0f
                }
                n = 0
                val avg = sum / tones.size
                last = if (maxK >= 0 && maxP > avg * 10f && maxP > 5e-4f)
                    "%.1f".format(tones[maxK]) else null
            }
        }
        return last
    }
}

/**
 * SAME/EAS decoder for NOAA weather radio audio (32 kHz mono).
 *
 * Two detectors, because AFSK decode off a crude NBFM chain is fragile:
 *  1. SAME AFSK — 520.83 baud, mark 2083.3 Hz / space 1562.5 Hz. Non-coherent
 *     FSK: complex mixers at both tones, single-pole magnitude LPFs (~1 bit),
 *     transition-nudged bit clock, LSB-first bytes aligned on the 0xAB
 *     preamble. A decoded "ZCZC-..." header is returned verbatim.
 *  2. 1050 Hz Warning Alarm Tone — Goertzel-style resonator; ≥3 s of
 *     sustained tone returns a generic alert. NWS sends 8–10 s of WAT before
 *     every voice alert, so this catches events even when AFSK decode fails.
 *
 * Validation needs an on-air alert (weekly NWS test); until then treat this
 * as best-effort.
 */
class SameDecoder(private val sampleRate: Int = WbfmDemodulator.AUDIO_RATE) {
    private val baud = 520.83f
    private val spb = sampleRate / baud              // samples per bit (~61.44)

    // FSK mixers + envelope followers
    private var mPh = 0.0; private var sPh = 0.0
    private val mStep = 2.0 * PI * 2083.3 / sampleRate
    private val sStep = 2.0 * PI * 1562.5 / sampleRate
    private var mI = 0f; private var mQ = 0f; private var sI = 0f; private var sQ = 0f
    private val lpA = 1f / spb                        // ~1-bit LPF

    // bit clock + byte framing
    private var phase = 0f
    private var lastBit = false
    private var shreg = 0
    private var nbits = 0
    private var aligned = false
    private var msg = StringBuilder()

    // 1050 Hz WAT detector
    private var wPh = 0.0
    private val wStep = 2.0 * PI * 1050.0 / sampleRate
    private var wI = 0f; private var wQ = 0f; private var pwr = 0f
    private var watSamples = 0
    private var watFired = false

    /** Feed demodulated audio; returns a SAME header / WAT alert when found. */
    fun feed(audio: ShortArray): String? {
        var result: String? = null
        for (s16 in audio) {
            val x = s16 / 32768f

            // WAT: narrow resonator at 1050 Hz vs total power.
            wI += lpA * ((x * cos(wPh).toFloat()) - wI)
            wQ += lpA * ((x * sin(wPh).toFloat()) - wQ)
            wPh += wStep
            pwr += 0.0005f * (x * x - pwr)
            val watNow = (wI * wI + wQ * wQ) > 0.25f * pwr && pwr > 1e-5f
            if (watNow) {
                if (++watSamples == sampleRate * 3 && !watFired) {
                    watFired = true
                    result = "WARNING TONE (1050 Hz) — alert in progress"
                }
            } else { watSamples = 0; watFired = false }

            // FSK envelopes
            mI += lpA * ((x * cos(mPh).toFloat()) - mI)
            mQ += lpA * ((x * sin(mPh).toFloat()) - mQ)
            sI += lpA * ((x * cos(sPh).toFloat()) - sI)
            sQ += lpA * ((x * sin(sPh).toFloat()) - sQ)
            mPh += mStep; sPh += sStep
            val bit = (mI * mI + mQ * mQ) > (sI * sI + sQ * sQ)

            // transition-nudged bit clock, sample mid-bit
            if (bit != lastBit) {
                phase += 0.15f * (0.5f - phase)   // pull sampling point to center
                lastBit = bit
            }
            phase += 1f / spb
            if (phase >= 1f) {
                phase -= 1f
                pushBit(bit)?.let { result = it }
            }
        }
        return result
    }

    private fun pushBit(bit: Boolean): String? {
        shreg = (shreg shr 1) or (if (bit) 0x8000 else 0)  // LSB-first stream
        nbits++
        if (!aligned) {
            // Two consecutive preamble bytes anywhere in the shift register
            // locks byte phase. 0xAB LSB-first appears as 0xABAB in our reg.
            if ((shreg and 0xFFFF) == 0xABAB) { aligned = true; nbits = 0; msg.clear() }
            return null
        }
        if (nbits < 8) return null
        nbits = 0
        val ch = (shreg shr 8) and 0xFF
        when {
            ch == 0xAB -> return null                     // still preamble
            ch in 0x20..0x7E -> {
                msg.append(ch.toChar())
                if (msg.length > 268) { aligned = false; return null }
                val text = msg.toString()
                if (text.endsWith("NNNN")) { aligned = false; msg.clear(); return null }
                // Full header: ZCZC-ORG-EEE-PSSCCC…+TTTT-JJJHHMM-CALLSIGN-
                if (text.startsWith("ZCZC") && text.length > 30 &&
                    text.endsWith("-") && text.contains("+")) {
                    aligned = false
                    return text
                }
            }
            else -> aligned = false                       // garbage → resync
        }
        return null
    }
}
