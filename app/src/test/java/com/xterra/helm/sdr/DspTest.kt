package com.xterra.helm.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class FftTest {

    @Test fun `impulse gives flat spectrum`() {
        val n = 64
        val re = FloatArray(n); val im = FloatArray(n)
        re[0] = 1f
        Fft.transform(re, im)
        for (i in 0 until n) {
            assertEquals("re[$i]", 1f, re[i], 1e-4f)
            assertEquals("im[$i]", 0f, im[i], 1e-4f)
        }
    }

    @Test fun `dc gives energy only in bin zero`() {
        val n = 64
        val re = FloatArray(n) { 1f }; val im = FloatArray(n)
        Fft.transform(re, im)
        assertEquals(n.toFloat(), re[0], 1e-3f)
        for (i in 1 until n) assertEquals(0f, sqrt(re[i] * re[i] + im[i] * im[i]), 1e-3f)
    }

    @Test fun `real tone peaks at plus and minus bin`() {
        val n = 64; val k = 5
        val re = FloatArray(n) { cos(2.0 * PI * k * it / n).toFloat() }
        val im = FloatArray(n)
        Fft.transform(re, im)
        for (i in 0 until n) {
            val mag = sqrt(re[i] * re[i] + im[i] * im[i])
            if (i == k || i == n - k) assertEquals("bin $i", n / 2f, mag, 1e-2f)
            else assertEquals("bin $i", 0f, mag, 1e-2f)
        }
    }

    @Test fun `powerDb peak lands at shifted tone bin`() {
        val n = 256; val k = 32
        // complex exponential e^{j2πki/n} as unsigned rtl-sdr IQ bytes
        val iq = ByteArray(2 * n)
        for (i in 0 until n) {
            iq[2 * i] = (127.5 + 100.0 * cos(2.0 * PI * k * i / n)).roundToInt().toByte()
            iq[2 * i + 1] = (127.5 + 100.0 * sin(2.0 * PI * k * i / n)).roundToInt().toByte()
        }
        val out = FloatArray(n)
        Fft.powerDb(iq, n, out)
        var best = 0
        for (i in 1 until n) if (out[i] > out[best]) best = i
        assertEquals(n / 2 + k, best) // DC-centered: +k lands right of center
        // tone should stand well above bins far from the peak
        assertTrue(out[best] - out[n / 2 + k + 40] > 20f)
    }
}

class WbfmDemodulatorTest {

    private val rate = 1_024_000 // decim1 = 4, audioDecim = 8 → 32 in per audio out

    private fun toneIq(freqHz: Double, samples: Int): ByteArray {
        val iq = ByteArray(2 * samples)
        for (i in 0 until samples) {
            val ph = 2.0 * PI * freqHz * i / rate
            iq[2 * i] = (127.5 + 100.0 * cos(ph)).roundToInt().toByte()
            iq[2 * i + 1] = (127.5 + 100.0 * sin(ph)).roundToInt().toByte()
        }
        return iq
    }

    @Test fun `unmodulated carrier at dc is silence`() {
        val samples = 3200
        val audio = WbfmDemodulator(rate).process(toneIq(0.0, samples), samples)
        assertEquals(100, audio.size)
        // skip the FIR fill-in transient (channel + audio filters ~12 samples)
        for (i in 40 until audio.size) assertTrue("|${audio[i]}| too loud", abs(audio[i].toInt()) < 100)
    }

    @Test fun `frequency offset maps to dc audio level`() {
        // +32 kHz offset → per-256k-sample phase step π/4 → s = 0.25 → 5000 counts
        val samples = 6400
        val audio = WbfmDemodulator(rate).process(toneIq(32_000.0, samples), samples)
        assertEquals(200, audio.size)
        for (i in 50 until audio.size) { // skip de-emphasis settling
            assertTrue("sample $i = ${audio[i]}", audio[i] in 4500..5500)
        }
    }

    @Test fun `negative offset gives negative audio`() {
        val samples = 6400
        val audio = WbfmDemodulator(rate).process(toneIq(-32_000.0, samples), samples)
        for (i in 50 until audio.size) {
            assertTrue("sample $i = ${audio[i]}", audio[i] in -5500..-4500)
        }
    }

    @Test fun `rssi separates strong from quiet`() {
        val samples = 4096
        val strong = toneIq(10_000.0, samples)
        val quiet = ByteArray(2 * samples) { (if (it % 2 == 0) 127 else 128).toByte() }
        val d = WbfmDemodulator(rate)
        val hi = d.rssiDb(strong, samples)
        val lo = d.rssiDb(quiet, samples)
        assertTrue("hi=$hi lo=$lo", hi > lo + 20f)
    }
}

class ChannelTest {
    private val n = 1024
    private val binHz = 1000f

    /**
     * Complex tone at [offsetBins] from centre over gaussian noise, averaged
     * over [frames] FFTs the way the run loop publishes rows (16 per row).
     */
    private fun toneRow(offsetBins: Int, amp: Double = 1.0, noiseAmp: Double = 0.01,
                        frames: Int = 16): FloatArray {
        val rnd = java.util.Random(42)
        val acc = FloatArray(n); val out = FloatArray(n)
        repeat(frames) {
            val iq = ByteArray(2 * n)
            for (i in 0 until n) {
                val ph = 2.0 * PI * offsetBins * i / n
                val re = amp * cos(ph) + noiseAmp * rnd.nextGaussian()
                val im = amp * sin(ph) + noiseAmp * rnd.nextGaussian()
                iq[2 * i] = (127.5 + 127.5 * re).roundToInt().coerceIn(0, 255).toByte()
                iq[2 * i + 1] = (127.5 + 127.5 * im).roundToInt().coerceIn(0, 255).toByte()
            }
            Fft.powerDb(iq, n, out)
            Fft.accumulate(out, acc)
        }
        Fft.finishAvg(acc, frames, out)
        return out
    }

    @Test fun `full-scale tone reads about 0 dBFS after normalisation`() {
        val row = toneRow(100)
        val peak = row.max()
        assertTrue("peak=$peak", peak > -1.5f && peak < 1.5f)
    }

    @Test fun `noise floor is well below a tone and display range fits`() {
        val row = toneRow(100)
        val floor = Channel.floorDb(row)
        assertTrue("floor=$floor", floor < -30f)       // the old unnormalised rows sat at +17
        assertTrue(row.max() - floor > 30f)
    }

    @Test fun `carrier offset recovers a tone's position`() {
        val row = toneRow(37)
        val off = Channel.carrierOffsetHz(row, binHz, searchHz = 100_000f, chanHz = 12_500f)
        assertEquals(37_000f, off!!, 600f)
        val neg = Channel.carrierOffsetHz(toneRow(-62), binHz, 100_000f, 12_500f)
        assertEquals(-62_000f, neg!!, 600f)
    }

    @Test fun `carrier offset is null on noise alone`() {
        // Averaged like production (16 FFTs); a single FFT's noise bins can
        // scatter >6 dB above the median, which is why the threshold is 8 dB
        // and rows are averaged before anyone acts on them.
        val row = toneRow(0, amp = 0.0, noiseAmp = 0.05)
        Channel.notchDc(row, 2)
        assertEquals(null, Channel.carrierOffsetHz(row, binHz, 100_000f, 200_000f))
        val single = toneRow(0, amp = 0.0, noiseAmp = 0.05, frames = 1)
        assertTrue("single-frame noise spread should exceed the averaged",
            single.max() - Channel.floorDb(single) > row.max() - Channel.floorDb(row))
    }

    @Test fun `centroid finds the centre of a wide flat-topped signal`() {
        // Synthetic FM-like spectrum: flat plateau 160 bins wide centred at +23 bins,
        // 30 dB above a -50 dB floor. Peak bin is ambiguous; centroid must not be.
        val row = FloatArray(n) { -50f }
        for (i in n / 2 + 23 - 80..n / 2 + 23 + 80) row[i] = -20f
        val off = Channel.carrierOffsetHz(row, binHz, 100_000f, 200_000f)
        assertEquals(23_000f, off!!, 500f)
    }

    @Test fun `a lone spur does not qualify as a wideband carrier`() {
        // +12 dB single-bin birdie on a flat floor: fine as an NBFM "carrier"
        // (12.5 kHz channel), rejected for WBFM (200 kHz must be occupied).
        val row = FloatArray(n) { -50f }
        row[n / 2 + 59] = -35f
        assertEquals(null, Channel.carrierOffsetHz(row, binHz, 100_000f, 200_000f))
        val nb = Channel.carrierOffsetHz(row, binHz, 100_000f, 12_500f)
        assertEquals(59_000f, nb!!, 100f)
    }

    @Test fun `weak wideband signal beats a stronger narrow spur`() {
        // Real-world case from the truck: 96.1 at ~+10 dB spread over 200 bins
        // sitting 3 kHz off, plus a +14 dB single-bin RTL birdie 80 kHz out.
        val row = FloatArray(n) { -50f }
        for (i in n / 2 + 3 - 90..n / 2 + 3 + 90) row[i] = -40f
        row[n / 2 - 80] = -36f
        val off = Channel.carrierOffsetHz(row, binHz, 100_000f, 200_000f)
        assertEquals(3_000f, off!!, 700f)
    }

    @Test fun `in-channel power ignores an out-of-channel station`() {
        val row = toneRow(300)                    // strong tone 300 kHz away
        val floor = Channel.floorDb(row)
        val inChan = Channel.powerDb(row, n / 2, 100)   // ±100 kHz at centre
        assertTrue("snr=${inChan - floor}", inChan - floor < 6f)
        val there = Channel.powerDb(row, n / 2 + 300, 6)
        assertTrue(there - floor > 20f)
    }

    @Test fun `dc notch flattens the centre bins`() {
        val row = FloatArray(n) { -50f }
        row[n / 2] = -5f; row[n / 2 + 1] = -20f
        Channel.notchDc(row, 2)
        for (i in n / 2 - 2..n / 2 + 2) assertEquals(-50f, row[i], 1e-4f)
    }
}

class FilterTest {
    private val rate = 1_024_000

    /** FM-modulate a composite signal into unsigned IQ bytes. */
    private fun fmIq(samples: Int, devHz: Double, comp: (Double) -> Double): ByteArray {
        val iq = ByteArray(2 * samples); var ph = 0.0
        for (i in 0 until samples) {
            val t = i.toDouble() / rate
            ph += 2 * PI * devHz * comp(t) / rate
            iq[2 * i] = (127.5 + 100.0 * cos(ph)).roundToInt().toByte()
            iq[2 * i + 1] = (127.5 + 100.0 * sin(ph)).roundToInt().toByte()
        }
        return iq
    }

    private fun rms(a: ShortArray, from: Int): Double {
        var s = 0.0; for (i in from until a.size) s += a[i].toDouble() * a[i]; return sqrt(s / (a.size - from))
    }

    @Test fun `wbfm passes 1 kHz audio but rejects the 19 kHz pilot`() {
        val n = 65_536
        val d = WbfmDemodulator(rate)
        val audio = d.process(fmIq(n, 75_000.0) { t -> 0.4 * sin(2 * PI * 1000 * t) }, n)
        val pilot = WbfmDemodulator(rate).process(fmIq(n, 75_000.0) { t -> 0.4 * sin(2 * PI * 19_000 * t) }, n)
        val a = rms(audio, 200); val p = rms(pilot, 200)
        assertTrue("audio=$a pilot=$p", a > 1000 && p < a / 30)   // >30 dB rejection (old boxcar: ~6 dB)
    }

    @Test fun `wbfm rejects the 38 kHz stereo subcarrier region`() {
        val n = 65_536
        val sub = WbfmDemodulator(rate).process(fmIq(n, 75_000.0) { t -> 0.4 * sin(2 * PI * 38_000 * t) }, n)
        val ref = WbfmDemodulator(rate).process(fmIq(n, 75_000.0) { t -> 0.4 * sin(2 * PI * 1000 * t) }, n)
        assertTrue(rms(sub, 200) < rms(ref, 200) / 30)
    }

    @Test fun `channel filter attenuates an adjacent station`() {
        // A tone at +200 kHz (next FM channel) must be far weaker after the
        // 200 kHz channel filter than one at +20 kHz.
        val n = 32_768
        fun toneIq(f: Double) = ByteArray(2 * n).also { iq ->
            for (i in 0 until n) {
                val ph = 2 * PI * f * i / rate
                iq[2 * i] = (127.5 + 100 * cos(ph)).roundToInt().toByte()
                iq[2 * i + 1] = (127.5 + 100 * sin(ph)).roundToInt().toByte()
            }
        }
        // Discriminator output for a CW offset is DC ∝ offset, so compare the
        // composite power instead (filtered amplitude²).
        val d1 = WbfmDemodulator(rate); d1.process(toneIq(20_000.0), n)
        val d2 = WbfmDemodulator(rate); d2.process(toneIq(200_000.0), n)
        // Composite is phase; use the FIR directly on magnitude via a probe:
        val h = FirDesign.lowpass(WbfmDemodulator.CH_TAPS, 100_000f, rate.toFloat())
        fun gain(f: Double): Double {
            var re = 0.0; var im = 0.0
            for (k in h.indices) { re += h[k] * cos(2 * PI * f * k / rate); im -= h[k] * sin(2 * PI * f * k / rate) }
            return sqrt(re * re + im * im)
        }
        assertTrue("g20=${gain(20_000.0)} g200=${gain(200_000.0)}", gain(20_000.0) > 0.9 && gain(200_000.0) < 0.3)
    }

    @Test fun `occupied bandwidth walks out to the signal edges`() {
        val n = 1024
        val row = FloatArray(n) { -50f }
        for (i in n / 2 - 75..n / 2 + 75) row[i] = -30f
        assertEquals(150_000f, Channel.occupiedBandwidthHz(row, 1000f)!!, 4000f)
        assertEquals(null, Channel.occupiedBandwidthHz(FloatArray(n) { -50f }, 1000f))
    }
}
