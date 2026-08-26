package com.xterra.helm.sdr

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Offline bring-up harness: runs the real WBFM + RDS chain over an IQ capture
 * pulled from the head unit (helm-iq.bin, 8-bit interleaved, one header line).
 * Skips when the capture isn't present so CI stays green. Point CAP at the
 * file; run with `-Dhelm.cap=<path>` or drop it at the default scratch path.
 */
class RealCaptureTest {
    private fun capFile(): File? {
        val p = System.getProperty("helm.cap")
            ?: "/tmp/claude-1000/-home-deck-Documents-projects-headunit/bffbf94b-c31f-42ce-a3af-8c3b988b72e9/scratchpad/helm-iq-current.bin"
        return File(p).takeIf { it.exists() }
    }

    @Test fun `decode RDS from the 98_7 capture`() {
        val f = capFile(); assumeTrue("no capture file", f != null)
        val raw = f!!.readBytes()
        val nl = raw.indexOf('\n'.code.toByte()) + 1
        val hdr = String(raw, 0, nl).trim()
        val iq = raw.copyOfRange(nl, raw.size)
        val rate = Regex("rate=(\\d+)").find(hdr)!!.groupValues[1].toInt()
        println("HARNESS: $hdr  iq=${iq.size} bytes (${iq.size / 2.0 / rate}s)")

        val wbfm = WbfmDemodulator(rate)
        wbfm.bandwidthHz = 200_000f
        val rds = RdsDecoder(256_000)
        val chunkPairs = 16384
        val chunkBytes = chunkPairs * 2
        var off = 0
        var compTotal = 0
        while (off + chunkBytes <= iq.size) {
            val chunk = iq.copyOfRange(off, off + chunkBytes)
            wbfm.process(chunk, chunkPairs)
            rds.feed(wbfm.composite, wbfm.compositeLen)
            compTotal += wbfm.compositeLen
            off += chunkBytes
        }
        // Goertzel power probe on the composite (collected here) at the key
        // subcarrier frequencies, vs a noise reference — is 57 kHz even there?
        val comp = FloatArray(compTotal); run {
            val w2 = WbfmDemodulator(rate); val r2 = RdsDecoder(256_000)
            var o = 0; var idx = 0
            while (o + chunkBytes <= iq.size) { w2.process(iq.copyOfRange(o, o + chunkBytes), chunkPairs)
                for (k in 0 until w2.compositeLen) comp[idx++] = w2.composite[k]; o += chunkBytes }
        }
        fun goertzel(fHz: Double): Double {
            val wq = 2 * Math.PI * fHz / 256_000.0; val c = 2 * Math.cos(wq)
            var s1 = 0.0; var s2 = 0.0
            for (x in comp) { val s0 = x + c * s1 - s2; s2 = s1; s1 = s0 }
            return (s1 * s1 + s2 * s2 - c * s1 * s2) / comp.size
        }
        // Full composite spectrum (16k FFT, averaged) — where is the energy?
        run {
            val N = 16384; val re = FloatArray(N); val im = FloatArray(N)
            val acc = DoubleArray(N / 2)
            var segs = 0; var o = 0
            while (o + N <= comp.size) {
                for (k in 0 until N) { val w = 0.5f - 0.5f * Math.cos(2 * Math.PI * k / N).toFloat(); re[k] = comp[o + k] * w; im[k] = 0f }
                Fft.transform(re, im)
                for (k in 0 until N / 2) acc[k] += (re[k] * re[k] + im[k] * im[k]).toDouble()
                segs++; o += N
            }
            val binHz = 256_000.0 / N
            val mx = acc.max()
            print("HARNESS: spectrum (dB rel peak) ")
            for (fh in 0..70 step 2) { val b = (fh * 1000 / binHz).toInt(); print("%dk=%.0f ".format(fh, 10 * Math.log10(acc[b] / mx + 1e-12))) }
            println()
        }
        val noise = goertzel(48_500.0)
        for (fh in listOf(19_000.0, 38_000.0, 57_000.0, 67_000.0)) {
            println("HARNESS: %.0f Hz  %6.1f dB over noise".format(fh, 10 * Math.log10(goertzel(fh) / noise)))
        }
        val i = rds.info
        println("HARNESS: composite=$compTotal samples, pilot=${"%.4f".format(rds.pilotLevel)}")
        println("HARNESS: bits=${rds.dbgBits} syncFound=${rds.dbgSyncFound} syncLost=${rds.dbgSyncLost} blocks=${rds.dbgBlocks} groups=${i.groups}")
        println("HARNESS: PI=${Integer.toHexString(i.pi)} call=${i.callsign} PS='${i.ps}' RT='${i.rt}' PTY=${i.ptyLabel} ST=${i.stereo}")
    }
}

class CaptureAudioExport {
    /** Demodulate the capture to a 32 kHz mono WAV for human identification. */
    @Test fun `export capture audio to wav`() {
        val p = System.getProperty("helm.cap")
            ?: "/tmp/claude-1000/-home-deck-Documents-projects-headunit/bffbf94b-c31f-42ce-a3af-8c3b988b72e9/scratchpad/helm-iq-current.bin"
        val f = File(p); org.junit.Assume.assumeTrue(f.exists())
        val raw = f.readBytes()
        val nl = raw.indexOf('\n'.code.toByte()) + 1
        val iq = raw.copyOfRange(nl, raw.size)
        val wbfm = WbfmDemodulator(1_024_000); wbfm.bandwidthHz = 200_000f
        val pcm = ArrayList<Short>()
        var o = 0; val cp = 16384
        while (o + cp * 2 <= iq.size) {
            for (s in wbfm.process(iq.copyOfRange(o, o + cp * 2), cp)) pcm.add(s)
            o += cp * 2
        }
        val out = File(f.parentFile, "capture-audio.wav")
        val data = pcm.size * 2
        java.io.DataOutputStream(out.outputStream().buffered()).use { d ->
            fun le32(v: Int) { d.write(v); d.write(v shr 8); d.write(v shr 16); d.write(v shr 24) }
            fun le16(v: Int) { d.write(v); d.write(v shr 8) }
            d.writeBytes("RIFF"); le32(36 + data); d.writeBytes("WAVE")
            d.writeBytes("fmt "); le32(16); le16(1); le16(1); le32(32000); le32(64000); le16(2); le16(16)
            d.writeBytes("data"); le32(data)
            for (s in pcm) le16(s.toInt() and 0xFFFF)
        }
        println("WAV: ${out.path} ${out.length()} bytes ${pcm.size / 32000.0}s")
    }
}

class ReferenceDemodExport {
    /**
     * Textbook WBFM demod in Double precision, structured nothing like the
     * production chain: 64-tap windowed-sinc channel FIR at full rate →
     * decimate ×4 → atan2 discriminator → 255-tap 15 kHz audio FIR →
     * decimate ×8 → de-emphasis. Exports reference-audio.wav from the same
     * capture the production chain reads, for an A/B that isolates whether
     * garble is in the IQ or in our demodulator.
     */
    @Test fun `export reference demod audio`() {
        val p = System.getProperty("helm.cap")
            ?: "/tmp/claude-1000/-home-deck-Documents-projects-headunit/bffbf94b-c31f-42ce-a3af-8c3b988b72e9/scratchpad/helm-iq-current.bin"
        val f = File(p); org.junit.Assume.assumeTrue(f.exists())
        val raw = f.readBytes()
        val nl = raw.indexOf('\n'.code.toByte()) + 1
        val iq = raw.copyOfRange(nl, raw.size)
        val n = iq.size / 2
        val fs = 1_024_000.0
        // channel FIR (cutoff 100 kHz), full rate, Double
        fun sinc(x: Double) = if (x == 0.0) 1.0 else Math.sin(Math.PI * x) / (Math.PI * x)
        fun lp(taps: Int, fc: Double, rate: Double): DoubleArray {
            val h = DoubleArray(taps); val m = (taps - 1) / 2.0; var sum = 0.0
            for (i in 0 until taps) {
                h[i] = sinc(2 * fc / rate * (i - m)) * (0.54 - 0.46 * Math.cos(2 * Math.PI * i / (taps - 1)))
                sum += h[i]
            }
            for (i in 0 until taps) h[i] /= sum; return h
        }
        val h1 = lp(64, 100_000.0, fs)
        val ii = DoubleArray(n); val qq = DoubleArray(n)
        for (k in 0 until n) { ii[k] = (iq[2 * k].toInt() and 0xFF) - 127.5; qq[k] = (iq[2 * k + 1].toInt() and 0xFF) - 127.5 }
        val dec = 4; val m1 = n / dec
        val ci = DoubleArray(m1); val cq = DoubleArray(m1)
        for (o in 0 until m1) {
            var a = 0.0; var b = 0.0
            val base = o * dec
            for (t in h1.indices) { val idx = base - t; if (idx >= 0) { a += ii[idx] * h1[t]; b += qq[idx] * h1[t] } }
            ci[o] = a; cq[o] = b
        }
        val comp = DoubleArray(m1)
        var li = 1.0; var lq = 0.0
        for (k in 0 until m1) {
            val dr = ci[k] * li + cq[k] * lq
            val di = cq[k] * li - ci[k] * lq
            li = ci[k]; lq = cq[k]
            comp[k] = Math.atan2(di, dr)
        }
        val h2 = lp(255, 15_000.0, 256_000.0)
        val dec2 = 8; val m2 = m1 / dec2
        val pcm = ShortArray(m2)
        var de = 0.0; val alpha = 1 - Math.exp(-1.0 / (32_000 * 75e-6))
        for (o in 0 until m2) {
            var a = 0.0
            val base = o * dec2
            for (t in h2.indices) { val idx = base - t; if (idx >= 0) a += comp[idx] * h2[t] }
            de += alpha * (a / Math.PI - de)
            pcm[o] = (de * 20000).coerceIn(-32767.0, 32767.0).toInt().toShort()
        }
        val out = File(f.parentFile, "reference-audio.wav")
        java.io.DataOutputStream(out.outputStream().buffered()).use { d ->
            fun le32(v: Int) { d.write(v); d.write(v shr 8); d.write(v shr 16); d.write(v shr 24) }
            fun le16(v: Int) { d.write(v); d.write(v shr 8) }
            d.writeBytes("RIFF"); le32(36 + pcm.size * 2); d.writeBytes("WAVE")
            d.writeBytes("fmt "); le32(16); le16(1); le16(1); le32(32000); le32(64000); le16(2); le16(16)
            d.writeBytes("data"); le32(pcm.size * 2)
            for (s in pcm) le16(s.toInt() and 0xFFFF)
        }
        println("REFWAV: ${out.path} ${out.length()} bytes")
    }
}
