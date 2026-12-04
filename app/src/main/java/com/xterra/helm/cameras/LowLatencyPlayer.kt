package com.xterra.helm.cameras

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * The "decode-and-slam" camera player: RTSP/TCP-interleaved → RTP
 * depacketize → MediaCodec → render immediately. No clock, no jitter
 * buffer, no A/V sync — every decoded frame is released to the surface the
 * moment it exists, which is what the Viofo's own app does and why it beats
 * LibVLC by ~200+ ms. The RK3588 decodes 1080p in well under a frame time,
 * so "as fast as possible" is also "in order and smooth".
 *
 * Self-healing like every Helm link: one thread runs connect → pump in an
 * infinite retry loop (6 s socket timeout doubles as the stall watchdog).
 * [framesRendered] and [lastFrameAtMs] let the UI show a reconnect banner.
 * [onUnsupported] fires when the pipeline can't handle the stream (codec
 * missing, SDP surprise) — the view falls back to LibVLC for that URL.
 */
class LowLatencyPlayer(
    private val url: String,
    private val surface: Surface,
    private val onUnsupported: (String) -> Unit = {},
) {
    val framesRendered = AtomicLong(0)
    val lastFrameAtMs = AtomicLong(0)

    @Volatile private var released = false
    @Volatile private var session: RtspSession? = null
    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null

    private val netThread = Thread({ runLoop() }, "helm-llcam-net")

    fun start() { netThread.start() }

    fun release() {
        released = true
        session?.close()
        netThread.interrupt()
    }

    // ── pipeline ────────────────────────────────────────────────
    private fun runLoop() {
        var failures = 0
        while (!released) {
            val s = RtspSession(url)
            session = s
            try {
                s.connect()
                Log.i(TAG, "llcam up: $url ${s.video.mime}")
                pump(s)
                failures = 0
            } catch (e: UnsupportedStream) {
                Log.w(TAG, "llcam unsupported (${e.message}) — falling back: $url")
                onUnsupported(e.message ?: "unsupported")
                return
            } catch (e: Exception) {
                if (!released) Log.i(TAG, "llcam drop (${e.message}), reconnecting: $url")
                // Never-connected-successfully is the fallback signal: a dead
                // camera shows the banner forever (normal), but a stream this
                // pipeline chokes on shouldn't strand the pane when LibVLC
                // might cope. 8 tries ≈ 20 s distinguishes the two poorly but
                // errs toward keeping the fast path for a merely-asleep cam.
                if (framesRendered.get() == 0L && ++failures >= 8) {
                    onUnsupported("no frames after $failures attempts")
                    return
                }
            } finally {
                s.close()
                stopCodec()
            }
            if (!released) runCatching { Thread.sleep(1500) }
        }
    }

    private class UnsupportedStream(msg: String) : Exception(msg)

    private fun pump(s: RtspSession) {
        val video = s.video
        val h265 = video.mime == MediaFormat.MIMETYPE_VIDEO_HEVC
        val c = startCodec(video) ?: throw UnsupportedStream("no ${video.mime} decoder")

        var sentKeyframe = false
        var baseTs = -1L
        val depack = RtpDepacketizer(h265) { au, rtpTs ->
            // Decoder starts clean at an IDR; anything earlier is undecodable.
            if (!sentKeyframe) {
                if (!RtpDepacketizer.isKeyframe(au, h265)) return@RtpDepacketizer
                sentKeyframe = true
            }
            if (baseTs < 0) baseTs = rtpTs
            // 90 kHz → µs. Monotonic-enough; the renderer ignores pts anyway.
            val pts = ((rtpTs - baseTs) and 0xFFFFFFFFL) * 100 / 9
            // Block briefly for an input buffer. On RK3588 decode is far
            // faster than real time, so this never backs up; if a buffer
            // truly isn't free the AU is dropped rather than queued — stale
            // frames are worse than a skip on a backup cam.
            val idx = c.dequeueInputBuffer(100_000)
            if (idx < 0) { Log.w(TAG, "llcam decoder busy, dropped AU"); return@RtpDepacketizer }
            val buf: ByteBuffer = c.getInputBuffer(idx) ?: return@RtpDepacketizer
            buf.clear(); buf.put(au)
            c.queueInputBuffer(idx, 0, au.size, pts, 0)
        }
        s.readLoop { buf, len -> depack.feed(buf, len) }
    }

    private fun startCodec(video: SdpVideo): MediaCodec? {
        if (video.csd.isEmpty()) throw UnsupportedStream("no parameter sets in SDP")
        val fmt = MediaFormat.createVideoFormat(video.mime, 1920, 1080).apply {
            // H.264: csd-0 = SPS, csd-1 = PPS. H.265: everything in csd-0.
            if (video.mime == MediaFormat.MIMETYPE_VIDEO_AVC && video.csd.size >= 2) {
                setByteBuffer("csd-0", ByteBuffer.wrap(video.csd[0]))
                setByteBuffer("csd-1", ByteBuffer.wrap(video.csd[1]))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(
                    video.csd.reduce { a, b -> a + b }))
            }
        }
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(fmt)
            ?: return null
        val c = MediaCodec.createByCodecName(name)
        // Decoder-level low latency (don't hold frames for reordering).
        // C2 rkvdec advertises it on this image; harmless to skip if not.
        runCatching {
            val caps = c.codecInfo.getCapabilitiesForType(video.mime)
            if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        c.configure(fmt, surface, null, 0)
        c.start()
        codec = c
        drainThread = Thread({ drain(c) }, "helm-llcam-out").also { it.start() }
        return c
    }

    /** Render every output frame the instant it's decoded. */
    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (!released) {
            val idx = try { c.dequeueOutputBuffer(info, 10_000) }
                catch (e: Exception) { break }   // codec stopped under us
            if (idx >= 0) {
                try { c.releaseOutputBuffer(idx, true) } catch (e: Exception) { break }
                framesRendered.incrementAndGet()
                lastFrameAtMs.set(System.currentTimeMillis())
            }
        }
    }

    private fun stopCodec() {
        val c = codec ?: return
        codec = null
        runCatching { c.stop() }
        drainThread?.let { runCatching { it.join(500) } }
        drainThread = null
        runCatching { c.release() }
    }

    private companion object { const val TAG = "Helm" }
}
