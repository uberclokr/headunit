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
    val rds: RdsInfo? = null,               // FM station metadata (RDS/RBDS), WBFM only
    val bwAuto: Boolean = true,             // channel filter follows occupied bandwidth
    val ifBwHz: Float = 200_000f,           // channel filter width in effect
    val occupiedHz: Float? = null,          // measured occupied bandwidth at centre
    val gainTenthsDb: Int? = null,          // tuner gain: null = software AGC, else fixed (tenths of dB)
    val swGainTenths: Int = 280,            // gain the software AGC currently has applied
    val clipPct: Float = 0f,                // % of IQ samples pinned at 0/255 (ADC overload)
    val tunerIfHz: Int = 0,                 // R820T IF filter: 0 = auto from sample rate
    val forceTcp: Boolean = false,          // bypass the in-app USB driver, use rtl_tcp on localhost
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
            // Reconnect loop: rtl_tcp servers come and go (Android freezes
            // their process, USB re-enumerates) — never let a link loss end
            // the receiver while the user has it switched on.
            var attempt = 0
            while (isActive && _state.value.running) {
                try {
                    // Local dongle beats the network: in-app driver when present.
                    client = if (RtlUsbSource.donglePresent(context) && !_state.value.forceTcp)
                        RtlUsbSource(context) else RtlTcpClient(host)
                    android.util.Log.i(TAG, "sdr source: ${client.javaClass.simpleName} (attempt ${attempt + 1})")
                    client.open()
                    val ppm = settings.awaitLoaded().sdrPpm
                    client.setFreqCorrection(ppm)
                    client.setTunerGain(_state.value.gainTenthsDb ?: _state.value.swGainTenths)
                    client.setDirectSampling(if (_state.value.freqHz < 24_000_000) 2 else 0)
                    client.setFrequency(_state.value.freqHz)
                    _state.value = _state.value.copy(connected = true, ppm = ppm)
                    attempt = 0
                    if (java.io.File(SWEEP_TRIGGER).exists()) sweepDiagnostic()
                    runLoop()                                    // returns on stream loss
                    android.util.Log.w(TAG, "sdr stream ended; reconnecting")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "sdr start failed (attempt ${attempt + 1}): ${e.message}")
                }
                _state.value = _state.value.copy(connected = false)
                runCatching { client.close() }
                attempt++
                delay((2000L * attempt).coerceAtMost(10_000L))
            }
        }
    }

    /**
     * Frequency-truth diagnostic (adb: `touch /data/local/tmp/helm-sdr-sweep`
     * before START). Steps the tuner across [SWEEP_LO, SWEEP_HI] and logs the
     * strongest bin per capture. If the FM broadcast cluster (88–108) shows up
     * somewhere else on our dial, the driver's PLL/xtal math is off and every
     * "station" we ever saw was something at a different RF frequency.
     */
    private suspend fun sweepDiagnostic() {
        android.util.Log.i(TAG, "sweep: start ${SWEEP_LO / 1e6}–${SWEEP_HI / 1e6} MHz, ${SWEEP_STEP / 1e3} kHz steps")
        val buf = ByteArray(CHUNK_IQ * 2)
        val row = FloatArray(FFT_SIZE); val acc = FloatArray(FFT_SIZE); val avg = FloatArray(FFT_SIZE)
        var f = SWEEP_LO
        while (f <= SWEEP_HI && currentCoroutineContext().isActive) {
            client.setFrequency(f)
            repeat(3) { client.readFully(buf, buf.size) }         // flush pre-retune data
            var n = 0
            repeat(4) {
                if (client.readFully(buf, buf.size)) {
                    for (k in 0 until FFTS_PER_CHUNK) {
                        Fft.powerDb(buf, FFT_SIZE, row, offset = k * (CHUNK_IQ / FFTS_PER_CHUNK)); Fft.accumulate(row, acc); n++
                    }
                }
            }
            if (n > 0) {
                Fft.finishAvg(acc, n, avg); Channel.notchDc(avg, DC_GUARD_BINS)
                val floor = Channel.floorDb(avg)
                var best = 0; for (i in 1 until FFT_SIZE) if (avg[i] > avg[best]) best = i
                val chan = Channel.powerDb(avg, best, 80) - floor
                android.util.Log.i(TAG, "sweep: %.3f MHz floor=%.0f peak=%.0f (+%.0f dB @ %+d kHz) chan80=%.1f dB"
                    .format(f / 1e6, floor, avg[best], avg[best] - floor, (best - FFT_SIZE / 2), chan))
            }
            f += SWEEP_STEP
        }
        client.setFrequency(_state.value.freqHz)
        android.util.Log.i(TAG, "sweep: done")
    }

    /**
     * Raw-IQ capture for offline DSP work (adb: `touch /data/local/tmp/helm-iq`
     * before START). Dumps ~4 s of the exact 8-bit IQ the demod sees to
     * /data/local/tmp/helm-iq.bin, with a one-line header of the tuned freq /
     * rate / gain, so the RDS/demod chain can be iterated against real signal
     * without a device round-trip per attempt.
     */
    // App-writable capture dir (adb can read it):
    //   /storage/emulated/0/Android/data/com.xterra.helm/files/
    private fun captureDir() = context.getExternalFilesDir(null) ?: context.filesDir
    private fun captureTrigger() = java.io.File(captureDir(), "helm-iq").path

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
            val weak = _state.value.snrDb < 12f
            val off = measureOffset(averagedRow(AUTO_ROWS), band, search)
            if (off == null) {
                finishAuto("AUTO: no carrier within ±%.0f kHz (%d ppm) of the dial"
                    .format(search / 1000, MAX_PPM))
                return@launch
            }
            if (abs(off) < AUTO_MIN_HZ) {
                finishAuto("AUTO: Δ %+.0f Hz — already within a bin; nothing to correct".format(off))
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
            val residual = measureOffset(averagedRow(AUTO_ROWS), band, search) ?: 0f
            // Diverged = the residual grew by more than the measurement jitter
            // on a weak signal can explain. A wrong-sign correction doubles Δ.
            if (abs(residual) > abs(off) + (if (weak) 2000f else 800f)) {
                // Correction made it worse: sign/ppm assumption failed on this
                // hardware. Back it out and say so rather than leave it broken.
                client.setFreqCorrection(s0.ppm)
                settings.setSdrPpm(s0.ppm)
                _state.value = _state.value.copy(ppm = s0.ppm)
                finishAuto("AUTO: correction diverged (%+.1f→%+.1f kHz), reverted%s"
                    .format(off / 1000, residual / 1000, if (weak) " — weak signal, retry on a strong station" else ""))
                return@launch
            }
            finishAuto("AUTO: %+.1f kHz → %d ppm, residual %+.0f Hz%s"
                .format(off / 1000, newPpm, residual, if (weak) " (weak signal — confirm on a strong one)" else ""))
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
        var rds = RdsDecoder()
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
        var tunedHz = _state.value.freqHz
        var capOut: java.io.OutputStream? = null; var capLeft = 0
        // Loop-starvation watch: a chunk is ~16 ms of air time. If DSP+write
        // between reads exceeds that, the dongle FIFO overflows and samples
        // drop silently — audio garbles while the spectrum still looks fine.
        var busyNs = 0L; var readNs = 0L; var tookMaxMs = 0f
        // Software AGC state: librtlsdr's R820T "auto" regulates to the
        // tuner's DVB-T detectors with a fixed 26.5 dB VGA and happily slams
        // the 8-bit ADC into the rails (measured 33–54 % of samples pinned at
        // 0/255 → garbled FM, dead RDS, fake floors). We do it properly:
        // count clipped samples and peak per chunk, walk the R820T gain table
        // down fast on clipping, up slowly on headroom.
        var gi = GAIN_STEPS.indexOfFirst { it >= _state.value.swGainTenths }.coerceAtLeast(0)
        var agcHold = 0; var lowStreak = 0
        var clipCnt = 0L; var clipTot = 0L; var peakDev = 0
        while (currentCoroutineContext().isActive) {
            val t0 = System.nanoTime()
            if (!client.readFully(chunk, chunk.size)) break
            val t1 = System.nanoTime(); readNs += t1 - t0
            // Inline IQ capture (adb: `touch <extfiles>/helm-iq` while running):
            // diverts the raw chunks to a file at the CURRENT frequency, no
            // stop/start needed. Robust against the flaky link's tap timing.
            if (capOut == null && (n and 0x3) == 0 && java.io.File(captureTrigger()).exists()) {
                capOut = runCatching {
                    java.io.File(captureTrigger()).delete()
                    java.io.File(captureDir(), "helm-iq.bin").outputStream().buffered().also {
                        it.write("# freq=${_state.value.freqHz} rate=${client.sampleRate} ppm=${_state.value.ppm}\n".toByteArray())
                    }
                }.getOrNull()
                capLeft = client.sampleRate * 2 * CAP_SECS
                android.util.Log.i(TAG, "capture: start @ ${_state.value.freqHz} Hz")
            }
            // Clip/peak measurement (every 16th sample pair — plenty).
            run {
                var i = 0
                while (i < chunk.size) {
                    val b = chunk[i].toInt() and 0xFF
                    if (b <= 1 || b >= 254) clipCnt++
                    val d = kotlin.math.abs(b - 128); if (d > peakDev) peakDev = d
                    clipTot++; i += 32
                }
            }
            capOut?.let { os ->
                os.write(chunk); capLeft -= chunk.size
                if (capLeft <= 0) { runCatching { os.close() }; capOut = null
                    android.util.Log.i(TAG, "capture: done → ${java.io.File(captureDir(), "helm-iq.bin").length()} bytes") }
            }
            if (_state.value.bandId != bandId) {     // band switch: fresh demod state
                bandId = _state.value.bandId
                nbfm = NbfmDemodulator(client.sampleRate)
                am = AmDemodulator(client.sampleRate)
                same = SameDecoder()
                ctcss = CtcssDetector()
                rds = RdsDecoder()
                _state.value = _state.value.copy(toneLabel = null, rds = null,
                    ifBwHz = _state.value.band.bwHz, occupiedHz = null)
            }
            if (_state.value.freqHz != tunedHz) {         // retune: station metadata is stale
                tunedHz = _state.value.freqHz
                rds = RdsDecoder()
                if (_state.value.rds != null) _state.value = _state.value.copy(rds = null)
            }
            val band = _state.value.band
            wbfm.bandwidthHz = _state.value.ifBwHz
            nbfm.bandwidthHz = _state.value.ifBwHz
            val audio = when (band.demod) {
                Demod.WBFM -> wbfm.process(chunk, CHUNK_IQ).also {
                    rds.feed(wbfm.composite, wbfm.compositeLen)
                    val r = rds.info
                    if (r !== _state.value.rds && (r.groups > 0 || r.stereo != (_state.value.rds?.stereo ?: false)))
                        _state.value = _state.value.copy(rds = r)
                }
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

            busyNs += System.nanoTime() - t1
            if (++n % CHUNKS_PER_PUBLISH == 0) {
                val off = if (!_state.value.autoTuning && !_state.value.scanning)
                    measureOffset(pub, band, searchHz(_state.value.freqHz, band))
                else _state.value.offsetHz
                spectrum.value = pub.copyOf()
                acc.fill(0f); accN = 0
                // Auto bandwidth: track the occupied bandwidth (EMA) and set the
                // channel filter to it, clamped to 40–100 % of the band's nominal.
                val clipPct = if (clipTot > 0) 100f * clipCnt / clipTot else 0f
                val occ = Channel.occupiedBandwidthHz(pub, BIN_HZ)
                val st = _state.value
                var bw = st.ifBwHz
                if (st.bwAuto) {
                    // WBFM must stay wide enough to keep the 19 kHz pilot, the
                    // 23–53 kHz stereo subcarrier and the 57 kHz RDS subcarrier
                    // inside the channel filter — narrowing to the mono
                    // occupied bandwidth (~50–130 kHz) silently kills stereo and
                    // RDS. Only NBFM voice benefits from tracking occupancy.
                    val floor = if (band.demod == Demod.WBFM) WBFM_MIN_BW else band.bwHz * 0.4f
                    val target = (occ ?: band.bwHz).coerceIn(floor, band.bwHz)
                    bw = bw + 0.25f * (target - bw)
                }
                _state.value = st.copy(
                    rssiDb = rssi, noiseDb = noise, squelchOpen = sqOpen, offsetHz = off,
                    occupiedHz = occ, ifBwHz = bw, clipPct = clipPct,
                    swGainTenths = GAIN_STEPS[gi])
                frame.value = frame.value + 1
                if (_state.value.gainTenthsDb == null && client.connected) {
                    if (agcHold > 0) agcHold--
                    else if (clipPct > CLIP_MAX_PCT && gi > 0) {
                        gi--; client.setTunerGain(GAIN_STEPS[gi]); agcHold = 4; lowStreak = 0
                        android.util.Log.i(TAG, "agc: clip %.1f%% → gain %.1f dB".format(clipPct, GAIN_STEPS[gi] / 10f))
                    } else if (clipPct < CLIP_RISE_PCT && peakDev < PEAK_HEADROOM && gi < GAIN_STEPS.size - 1) {
                        // Ride gain up to just below clipping — that's where a
                        // weak channel gets its best SNR. Peaks near the rails
                        // or any measurable clipping stop the climb.
                        if (++lowStreak >= 8) {           // ~0.5 s of clean headroom per step
                            gi++; client.setTunerGain(GAIN_STEPS[gi]); agcHold = 4; lowStreak = 0
                            android.util.Log.i(TAG, "agc: headroom (peak %d) → gain %.1f dB".format(peakDev, GAIN_STEPS[gi] / 10f))
                        }
                    } else lowStreak = 0
                }
                clipCnt = 0; clipTot = 0; peakDev = 0
                val busyMs = busyNs / 1e6f / CHUNKS_PER_PUBLISH
                if (busyMs > tookMaxMs) tookMaxMs = busyMs
                busyNs = 0; readNs = 0
                // One-line status every ~2 s: remote diagnostics over a link
                // too thin for screenshots (`adb logcat -s Helm | grep sdr:`).
                if (frame.value % STATUS_EVERY == 0L) {
                    val r = st.rds
                    android.util.Log.i(TAG, "sdr: %.3f MHz %s rssi=%.0f floor=%.0f snr=%.1f Δ=%s ppm=%d gain=%s bw=%.0fk occ=%s sq=%s rds=%s | %s"
                        .format(st.freqHz / 1e6, band.id, rssi, noise, rssi - noise,
                            off?.let { "%+.1fk".format(it / 1000) } ?: "—", st.ppm,
                            (st.gainTenthsDb?.let { "%.1f".format(it / 10f) } ?: "sw%.1f".format(GAIN_STEPS[gi] / 10f)) +
                                "/clip%.1f%%".format(clipPct) + "/if" + (st.tunerIfHz / 1000), bw / 1000,
                            occ?.let { "%.0fk".format(it / 1000) } ?: "—", if (sqOpen) "open" else "muted",
                            r?.let { "${it.callsign ?: "?"}/${it.ps}/g${it.groups}${if (it.stereo) "/ST" else ""}" } ?: "—",
                            client.reported() ?: "dev: n/a") +
                        " loop=%.1f/16ms max=%.1f".format(busyMs, tookMaxMs))
                    tookMaxMs = 0f
                }
            }
        }
        _state.value = _state.value.copy(connected = false)
    }

    /**
     * BW chip: AUTO → nominal → 75 % → 50 % → AUTO. Manual widths are for when
     * the auto estimate is fooled (e.g. an adjacent strong station merging
     * into the occupied-bandwidth walk).
     */
    fun cycleBandwidth() = _state.value.let { s ->
        val nom = s.band.bwHz
        _state.value = when {
            s.bwAuto -> s.copy(bwAuto = false, ifBwHz = nom)
            s.ifBwHz > nom * 0.85f -> s.copy(ifBwHz = nom * 0.75f)
            s.ifBwHz > nom * 0.6f -> s.copy(ifBwHz = nom * 0.5f)
            else -> s.copy(bwAuto = true, ifBwHz = nom)
        }
    }

    /** Manual crystal correction (±ppm), persisted; the dial stays nominal. delta=0 resets. */
    fun adjustPpm(delta: Int) = _state.value.let { s ->
        val ppm = if (delta == 0) 0 else (s.ppm + delta).coerceIn(-300, 300)
        client.setFreqCorrection(ppm)
        settings.setSdrPpm(ppm)
        _state.value = s.copy(ppm = ppm)
    }

    /**
     * IF chip: tuner IF filter AUTO (from the sample rate: 1.2 MHz, IF 1.7 MHz)
     * → 2.5 MHz → 6 MHz (the DVB-T path, IF 3.57 MHz). Diagnostic for the
     * narrow-filter path of the vendored librtlsdr, which is the one state in
     * which the dongle has shown nothing at any gain.
     */
    fun cycleTunerIf() = _state.value.let { s ->
        val next = when (s.tunerIfHz) { 0 -> 2_500_000; 2_500_000 -> 6_000_000; else -> 0 }
        client.setTunerBandwidth(next)
        _state.value = s.copy(tunerIfHz = next)
    }

    /** SRC chip: in-app USB driver ↔ rtl_tcp on 127.0.0.1:1234 (takes effect on next START). */
    fun toggleSource() = _state.value.let { _state.value = it.copy(forceTcp = !it.forceTcp) }

    /** GAIN chip: AGC → 20 → 30 → 40 → 49.6 dB → AGC. */
    fun cycleGain() = _state.value.let { s ->
        val next = when (s.gainTenthsDb) { null -> 200; 200 -> 300; 300 -> 400; 400 -> 496; else -> null }
        client.setTunerGain(next)
        _state.value = s.copy(gainTenthsDb = next)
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
        _state.value = _state.value.copy(bandId = b.id, autoResult = null, ifBwHz = b.bwHz)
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
        const val AUTO_ROWS = 16           // ~1 s of averaging per AUTO measurement
        const val STATUS_EVERY = 32L       // status log cadence in rows (~2 s)
        const val SWEEP_TRIGGER = "/data/local/tmp/helm-sdr-sweep"
        const val SWEEP_LO = 50_000_000L; const val SWEEP_HI = 170_000_000L; const val SWEEP_STEP = 800_000L
        const val CAP_SECS = 4
        // R820T gain table (tenths of dB), from librtlsdr r82xx_set_gain.
        val GAIN_STEPS = intArrayOf(0, 9, 14, 27, 37, 77, 87, 125, 144, 157, 166, 197, 207,
            229, 254, 280, 297, 328, 338, 364, 372, 386, 402, 421, 434, 439, 445, 480, 496)
        const val CLIP_MAX_PCT = 0.5f      // step gain down above this
        const val CLIP_RISE_PCT = 0.05f    // step up only while clipping is essentially zero
        const val PEAK_HEADROOM = 116      // …and |sample-128| peaks stay off the rails (128)
        const val WBFM_MIN_BW = 180_000f   // keep pilot/stereo/RDS subcarriers in-channel
        const val AUTO_MIN_HZ = 600f       // below this Δ is within measurement resolution
        private const val TAG = "Helm"
    }
}
