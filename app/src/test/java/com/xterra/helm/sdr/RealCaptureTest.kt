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
            ?: "/tmp/claude-1000/-home-deck-Documents-projects-headunit/bffbf94b-c31f-42ce-a3af-8c3b988b72e9/scratchpad/helm-iq-987.bin"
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
