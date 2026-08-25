package com.xterra.helm.sdr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.xterra.helm.system.SettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.roundToInt

data class SdrState(
    val running: Boolean = false,           // driver on/off (user-controlled)
    val connected: Boolean = false,         // IQ link actually up
    val bandId: String = "fm",              // selected band (see SdrBands)
    val freqHz: Long = 98_100_000,
    val rssiDb: Float = -60f,               // in-channel power, dBFS
    val noiseDb: Float = -60f,              // spectrum noise floor, dBFS
    val offsetHz: Float? = null,            // where the carrier sits vs centre (null = no signal)
    val ppm: Int = 0,                       // crystal correction in effect
    val scanning: Boolean = false,
    val autoTuning: Boolean = false,
    val autoResult: String? = null,         // last AUTO outcome, for the header
    val stations: List<Long> = emptyList(), // found by FM band scan
    val wxAlert: String? = null,            // SAME header / WAT notice
    val wxAlertAtMs: Long = 0,
    val squelchOn: Boolean = true,          // gate audio on in-channel SNR
    val squelchDb: Float = 8f,              // open threshold, dB ABOVE the noise floor
    val squelchOpen: Boolean = true,        // live gate state (signal present)
    val toneLabel: String? = null,          // detected CTCSS/PL tone (NBFM)
) {
    val band: SdrBand get() = SdrBands.byId(bandId)
    /** In-channel signal-to-floor ratio — the number squelch and scan act on. */
    val snrDb: Float get() = rssiDb - noiseDb
}

/**
 * Radio browser + spectrum source. One coroutine owns the IQ stream and fans
 * out: audio (per-band demod), averaged spectrum rows for the waterfall, and
 * the channel measurements everything else keys off.
 *
 * Measurement model (all in [Channel]): the published spectrum row is the
 * linear average of 16 Hann FFTs (~64 ms) with the DC spike notched. From it:
 *  - noiseDb  = median bin (the floor, AGC-tracking),
 *  - rssiDb   = mean bin power over the band's occupied bandwidth at centre,
 *  - offsetHz = power centroid of the strongest signal near centre.
 * Squelch and scan compare rssi − noise (SNR), so they are independent of
 * tuner gain / AGC level, and only see what is inside the channel.
 */
class SdrRepository(
    private val context: android.content.Context,
    private val settings: SettingsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: IqSource = RtlTcpClient()

    private val _state = MutableStateFlow(SdrState())
    val state: StateFlow<SdrState> = _state

    /** Latest averaged FFT row (dBFS, fft-shifted, DC-notched). */
    val spectrum = MutableStateFlow(FloatArray(FFT_SIZE))
    /** Bumps on every [spectrum] publish; scan/AUTO wait on it for fresh data. */
    private val frame = MutableStateFlow(0L)

    private var job: Job? = null
    private var track: AudioTrack? = null

    fun start(host: String = "127.0.0.1") {
        if (job != null) return
        _state.value = _state.value.copy(running = true)
        job = scope.launch {
            try {
                // Local dongle beats the network: in-app driver when present.
                client = if (RtlUsbSource.donglePresent(context))
                    RtlUsbSource(context) else RtlTcpClient(host)
                client.open()
                val ppm = settings.awaitLoaded().sdrPpm
                client.setFreqCorrection(ppm)
                client.setDirectSampling(if (_state.value.freqHz < 24_000_000) 2 else 0)
                client.setFrequency(_state.value.freqHz)
                _state.value = _state.value.copy(connected = true, ppm = ppm)
                runLoop()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "sdr start failed", e)
                _state.value = _state.value.copy(connected = false)
                job = null
            }
        }
    }

    /** Suspend until [n] more spectrum rows have been published after now. */
    private suspend fun awaitFrames(n: Int) {
        val target = frame.value + n
        frame.first { it >= target }
    }

    /** Average the next [n] published rows (linear) into a fresh dB row. */
    private suspend fun averagedRow(n: Int): FloatArray {
        val acc = FloatArray(FFT_SIZE); val out = FloatArray(FFT_SIZE)
        repeat(n) { awaitFrames(1); Fft.accumulate(spectrum.value, acc) }
        Fft.finishAvg(acc, n, out)
        return out
    }

    /**
     * AUTO: measure where the carrier actually sits relative to centre and
     * correct the *dongle*, not the dial. Broadcast/channel carriers are exact;
     * the error is the RTL's crystal (tens of ppm → kHz at VHF, ~25 kHz at
     * UHF, i.e. a whole NBFM channel). So: offset → ppm → set_freq_correction,
     * then re-measure to confirm. The dial stays on the nominal frequency and
     * every band inherits the fix.
     *
     * The search window is bounded by what a crystal error can physically
     * produce (±MAX_PPM → ±14 kHz at 96 MHz), never the channel spacing: on a
     * weak station a narrow RTL spur 80 kHz out will otherwise out-score the
     * real carrier. AUTO never moves the dial — an off-grid signal is what
     * the FINE row is for. Calibrate on a strong FM broadcast; UHF inherits.
     */
    fun autoTune() = scope.launch {
        val s0 = _state.value
        if (!client.connected || s0.autoTuning || s0.scanning) return@launch
        _state.value = s0.copy(autoTuning = true, autoResult = null)
        val band = s0.band
        val f0 = s0.freqHz
        try {
            awaitFrames(2)                                   // flush anything pre-tune
            val search = searchHz(f0, band)
            val off = measureOffset(averagedRow(6), band, search)
            if (off == null) {
                finishAuto("AUTO: no carrier within ±%.0f kHz (%d ppm) of the dial"
                    .format(search / 1000, MAX_PPM))
                return@launch
            }
            // Station at +off means the LO is low by off → crystal runs slow
            // by off/f0. librtlsdr's ppm is "the crystal is this much fast",
            // hence the sign flip.
            val ppmDelta = (-off / f0 * 1e6).roundToInt()
            val newPpm = s0.ppm + ppmDelta
            if (abs(newPpm) > MAX_PPM) {
                finishAuto("AUTO: %+.1f kHz implies %d ppm — not a crystal error; use FINE"
                    .format(off / 1000, newPpm))
                return@launch
            }
            if (ppmDelta != 0) {
                client.setFreqCorrection(newPpm)
                settings.setSdrPpm(newPpm)
                _state.value = _state.value.copy(ppm = newPpm)
            }
            awaitFrames(2)
            val residual = measureOffset(averagedRow(6), band, search) ?: 0f
            if (abs(residual) > abs(off) + 500f) {
                // Correction made it worse: sign/ppm assumption failed on this
                // hardware. Back it out and say so rather than leave it broken.
                client.setFreqCorrection(s0.ppm)
                settings.setSdrPpm(s0.ppm)
                _state.value = _state.value.copy(ppm = s0.ppm)
                finishAuto("AUTO: correction diverged (%+.1f→%+.1f kHz), reverted"
                    .format(off / 1000, residual / 1000))
                return@launch
            }
            finishAuto("AUTO: %+.1f kHz → %d ppm, residual %+.0f Hz"
                .format(off / 1000, newPpm, residual))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "auto-tune failed", e)
            finishAuto("AUTO: failed (${e.message})")
        }
    }

    private fun finishAuto(msg: String) {
        android.util.Log.i(TAG, msg)
        _state.value = _state.value.copy(autoTuning = false, autoResult = msg)
    }

    private fun measureOffset(row: FloatArray, band: SdrBand, search: Float): Float? =
        Channel.carrierOffsetHz(row, BIN_HZ, search, band.bwHz)

    /** Carrier search window: the smaller of the band's spacing and the ppm bound. */
    private fun searchHz(f0: Long, band: SdrBand): Float =
        minOf(band.searchHz, f0 * MAX_PPM / 1e6f).coerceAtLeast(3_000f)

    private suspend fun runLoop() {
        val wbfm = WbfmDemodulator(client.sampleRate)
        var nbfm = NbfmDemodulator(client.sampleRate)
        var am = AmDemodulator(client.sampleRate)
        var same = SameDecoder()
        var ctcss = CtcssDetector()
        var bandId = _state.value.bandId
        val chunk = ByteArray(CHUNK_IQ * 2)
        val fftRow = FloatArray(FFT_SIZE)
        val acc = FloatArray(FFT_SIZE)       // linear-power accumulator
        val pub = FloatArray(FFT_SIZE)       // averaged row for publish
        val silence = ShortArray(CHUNK_IQ)   // written when squelched (keeps track fed)
        var sqOpen = true                    // squelch gate, with hysteresis
        openAudio()
        var n = 0; var accN = 0
        while (currentCoroutineContext().isActive) {
            if (!client.readFully(chunk, chunk.size)) break
            if (_state.value.bandId != bandId) {     // band switch: fresh demod state
                bandId = _state.value.bandId
                nbfm = NbfmDemodulator(client.sampleRate)
                am = AmDemodulator(client.sampleRate)
                same = SameDecoder()
                ctcss = CtcssDetector()
                if (_state.value.toneLabel != null) _state.value = _state.value.copy(toneLabel = null)
            }
            val band = _state.value.band
            val audio = when (band.demod) {
                Demod.WBFM -> wbfm.process(chunk, CHUNK_IQ)
                Demod.AM -> am.process(chunk, CHUNK_IQ)
                Demod.NBFM -> nbfm.process(chunk, CHUNK_IQ).also { a ->
                    if (bandId == "wx") same.feed(a)?.let { alert ->  // SAME only on NWR
                        android.util.Log.w(TAG, "WX ALERT: $alert")
                        _state.value = _state.value.copy(
                            wxAlert = alert, wxAlertAtMs = System.currentTimeMillis())
                    }
                    // CTCSS/PL tone decode (only meaningful when a signal is up).
                    val tone = if (sqOpen) ctcss.feed(a) else null
                    if (tone != _state.value.toneLabel) _state.value = _state.value.copy(toneLabel = tone)
                }
            }

            // Spectrum: 4 FFTs spread across this chunk, averaged in linear
            // power. Cheap (4×1024-pt per 16 ms) and it's what makes the
            // centroid/floor estimates stable enough to act on.
            for (k in 0 until FFTS_PER_CHUNK) {
                Fft.powerDb(chunk, FFT_SIZE, fftRow, offset = k * (CHUNK_IQ / FFTS_PER_CHUNK))
                Fft.accumulate(fftRow, acc)
            }
            accN += FFTS_PER_CHUNK

            // Carrier squelch on in-channel SNR, evaluated every chunk from the
            // running accumulator so the gate reacts within ~16 ms. 4 dB
            // hysteresis so a marginal signal doesn't chatter. SAME still
            // decodes above (fed pre-gate).
            Fft.finishAvgKeep(acc, accN, pub)
            Channel.notchDc(pub, DC_GUARD_BINS)
            val noise = Channel.floorDb(pub)
            val rssi = Channel.powerDb(pub, FFT_SIZE / 2, (band.bwHz / 2f / BIN_HZ).toInt())
            val snr = rssi - noise
            val th = _state.value.squelchDb
            sqOpen = if (sqOpen) snr > th - 4f else snr > th
            val pass = !_state.value.squelchOn || sqOpen
            if (pass) track?.write(audio, 0, audio.size)
            else track?.write(silence, 0, audio.size)

            if (++n % CHUNKS_PER_PUBLISH == 0) {
                val off = if (!_state.value.autoTuning && !_state.value.scanning)
                    measureOffset(pub, band, searchHz(_state.value.freqHz, band))
                else _state.value.offsetHz
                spectrum.value = pub.copyOf()
                acc.fill(0f); accN = 0
                _state.value = _state.value.copy(
                    rssiDb = rssi, noiseDb = noise, squelchOpen = sqOpen, offsetHz = off)
                frame.value = frame.value + 1
            }
        }
        _state.value = _state.value.copy(connected = false)
    }

    fun toggleSquelch() =
        _state.value.let { _state.value = it.copy(squelchOn = !it.squelchOn) }

    fun adjustSquelch(db: Float) = _state.value.let {
        _state.value = it.copy(squelchDb = (it.squelchDb + db).coerceIn(0f, 40f))
    }

    /** Switch band; remembers the last frequency used in each and lands there. */
    fun setBand(b: SdrBand) {
        if (b.id == _state.value.bandId) return
        lastFreq[_state.value.bandId] = _state.value.freqHz
        _state.value = _state.value.copy(bandId = b.id, autoResult = null)
        tune(lastFreq[b.id] ?: b.default)
    }

    fun clearWxAlert() { _state.value = _state.value.copy(wxAlert = null) }

    private val lastFreq = HashMap<String, Long>()

    fun tune(hz: Long) {
        // Below the R820T's ~24 MHz floor (AM broadcast) → direct-sample the
        // RTL2832 Q-branch; above it, normal tuner path.
        client.setDirectSampling(if (hz < 24_000_000) 2 else 0)
        client.setFrequency(hz)
        _state.value = _state.value.copy(freqHz = hz)
    }

    fun step(khz: Int) = tune(_state.value.freqHz + khz * 1000L)

    /**
     * FM band sweep. One capture covers ±512 kHz, so we park the tuner every
     * 800 kHz and judge four 200 kHz channels per capture (offsets ±100/±300
     * kHz — inside the RTL's flat passband). A channel counts as a station
     * when its in-channel power sits [SCAN_SNR_DB] above the floor of that
     * same capture; the ±80 kHz measurement window keeps a strong neighbour's
     * HD-Radio sidebands (±130–200 kHz) out of the verdict. 25 retunes for
     * 100 channels, ~4 s.
     */
    fun scanFmBand() = scope.launch {
        if (!client.connected || _state.value.autoTuning) return@launch
        _state.value = _state.value.copy(scanning = true, stations = emptyList())
        val found = LinkedHashMap<Long, Float>()               // hz → snr
        val offsets = longArrayOf(-300_000, -100_000, 100_000, 300_000)
        val halfBins = (80_000f / BIN_HZ).toInt()
        var center = 88_400_000L
        try {
            while (center <= 107_600_000L && currentCoroutineContext().isActive && _state.value.scanning) {
                client.setFrequency(center)
                awaitFrames(2)                                   // discard pre-retune rows
                val row = averagedRow(2)
                val floor = Channel.floorDb(row)
                for (off in offsets) {
                    val bin = FFT_SIZE / 2 + (off / BIN_HZ.toLong()).toInt()
                    val snr = Channel.powerDb(row, bin, halfBins) - floor
                    if (snr > SCAN_SNR_DB) found[center + off] = snr
                }
                _state.value = _state.value.copy(stations = found.keys.sorted())
                center += 800_000
            }
            // Adjacent-channel leak: a strong station's skirts can clear the
            // threshold 200 kHz away. Keep the stronger of any adjacent pair
            // when the weaker is >12 dB down.
            val keep = found.filter { (hz, snr) ->
                val l = found[hz - 200_000]; val r = found[hz + 200_000]
                (l == null || snr > l - 12f) && (r == null || snr > r - 12f)
            }
            _state.value = _state.value.copy(stations = keep.keys.sorted())
        } finally {
            client.setFrequency(_state.value.freqHz)
            _state.value = _state.value.copy(scanning = false)
        }
    }

    /** Start/stop scanning: FM does a full-band sweep; channel bands hunt their
     *  channel list, pausing on any active (above-squelch) channel. */
    fun scan() {
        if (_state.value.scanning) { stopScan(); return }
        if (_state.value.band.channels.isEmpty()) scanFmBand() else scanChannels()
    }

    fun stopScan() { _state.value = _state.value.copy(scanning = false) }

    /**
     * Channel-hunt scanner. Steps the band's channel plan; on a channel whose
     * in-channel SNR is above squelch it lingers (audio passes via the squelch)
     * until the traffic clears, then resumes. Each step waits for two fresh
     * post-retune spectrum rows rather than a fixed sleep, so the verdict is
     * never made on IQ captured before the PLL moved.
     */
    private fun scanChannels() = scope.launch {
        if (!client.connected || _state.value.autoTuning) return@launch
        val chans = _state.value.band.channels
        _state.value = _state.value.copy(scanning = true)
        var i = 0
        while (currentCoroutineContext().isActive && _state.value.scanning) {
            tune(chans[i % chans.size].hz)
            awaitFrames(3)
            if (_state.value.snrDb > _state.value.squelchDb) {
                while (currentCoroutineContext().isActive && _state.value.scanning &&
                    _state.value.snrDb > _state.value.squelchDb - 4f) awaitFrames(3)  // hold on traffic
            }
            i++
        }
        _state.value = _state.value.copy(scanning = false)
    }

    private fun openAudio() {
        if (track != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            WbfmDemodulator.AUDIO_RATE,
            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(WbfmDemodulator.AUDIO_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(minBuf * 4)
            .build().also { it.play() }
    }

    fun stop() {
        job?.cancel(); job = null
        track?.stop(); track?.release(); track = null
        client.close()
        // Releases the USB dongle / rtl_tcp socket so the driver draws nothing
        // when the user isn't listening.
        _state.value = _state.value.copy(running = false, connected = false,
            scanning = false, autoTuning = false)
    }

    companion object {
        const val FFT_SIZE = 1024
        const val CHUNK_IQ = 16384         // IQ pairs per read (~16 ms @1.024M)
        const val SAMPLE_RATE = 1_024_000
        const val BIN_HZ = SAMPLE_RATE.toFloat() / FFT_SIZE   // 1 kHz/bin
        const val FFTS_PER_CHUNK = 4
        const val CHUNKS_PER_PUBLISH = 4   // 16 FFTs / ~64 ms per row
        const val DC_GUARD_BINS = 2        // ±2 kHz around the RTL2832 DC spike
        const val SCAN_SNR_DB = 10f        // station = in-channel power this far above floor
        const val MAX_PPM = 150            // beyond this the "carrier" isn't a crystal error
        private const val TAG = "Helm"
    }
}
