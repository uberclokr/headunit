package com.xterra.helm.sdr

/**
 * A tuned source of unsigned 8-bit interleaved IQ. Two implementations:
 * [RtlUsbSource] (dongle on our own USB bus, in-app driver) and
 * [RtlTcpClient] (rtl_tcp anywhere on the LAN). SdrRepository prefers USB.
 */
interface IqSource {
    val sampleRate: Int
    val connected: Boolean

    /** Acquire the device/link and apply sample rate + AGC. Throws on failure. */
    suspend fun open()
    fun setFrequency(hz: Long)

    /**
     * Direct-sampling mode: 0 = off (normal, tuner ≥ 24 MHz), 2 = Q-branch
     * (HF/MW below the tuner's floor — AM broadcast, CB SSB). Bypasses the
     * R820T so the RTL2832 samples the antenna directly. No-op by default.
     */
    fun setDirectSampling(mode: Int) {}

    /**
     * Crystal ppm correction (librtlsdr convention, integer ppm). Applied to
     * the tuner's PLL math so every band lands on-frequency — this is what
     * AUTO measures and sets; it is NOT a per-station offset. No-op by default.
     */
    fun setFreqCorrection(ppm: Int) {}

    /**
     * Tuner gain: null = tuner AGC, else fixed gain in tenths of dB (R820T
     * steps: 0…496). A hardware diagnostic as much as a control — a weak
     * local station under "auto" that jumps 20 dB at a fixed 40 dB means
     * the AGC, not the antenna, was the problem.
     */
    fun setTunerGain(tenthsDb: Int?) {}

    /** Tuner IF filter width in Hz (0 = automatic from the sample rate). */
    fun setTunerBandwidth(hz: Int) {}

    /** Device-reported "freq=… rate=… gain=…" for diagnostics (null if unsupported). */
    fun reported(): String? = null

    /** Blocking read of exactly [n] bytes into [buf]; false on stream loss. */
    fun readFully(buf: ByteArray, n: Int): Boolean
    fun close()
}
