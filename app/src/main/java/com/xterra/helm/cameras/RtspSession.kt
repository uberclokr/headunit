package com.xterra.helm.cameras

import android.util.Log
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * Blocking RTSP client for the low-latency camera path: DESCRIBE → SETUP
 * (TCP-interleaved RTP, RFC 2326 §10.12) → PLAY, then [readLoop] demuxes
 * '$'-framed RTP from in-band RTSP replies and hands RTP packets to the
 * caller. TCP interleaved on purpose: the camera is one clean AP hop away,
 * so head-of-line blocking is academic, and in-order/no-loss delivery lets
 * the depacketizer stay trivial. The latency win over LibVLC comes from
 * having no jitter buffer and no clock — not from transport choice.
 *
 * Single-threaded apart from [keepalive], which writes an OPTIONS on the
 * socket every 25 s (LIVE555 scrubs idle sessions at ~60 s); replies are
 * consumed by the read loop. Call [close] from any thread to abort.
 */
class RtspSession(private val url: String) {

    lateinit var video: SdpVideo
        private set
    // Aggregate control URL. LIVE555 rewrites the stream under a session
    // name (DESCRIBE /live → Content-Base /000002D5/) and 404s a PLAY on
    // the original path — PLAY/TEARDOWN must use this, not [url].
    private var base = url
    private var socket: Socket? = null
    private lateinit var input: DataInputStream
    private var session = ""
    private var cseq = 1
    @Volatile private var closed = false
    private var lastKeepaliveMs = 0L

    /** Connect + handshake. Throws on any failure; caller owns retry. */
    fun connect(timeoutMs: Int = 4000) {
        val uri = URI(url)
        val s = Socket()
        socket = s
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(uri.host, uri.port.takeIf { it > 0 } ?: 554), timeoutMs)
        s.soTimeout = 6000   // a healthy live cam never goes 6 s silent
        input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))

        val desc = request("DESCRIBE", url, "Accept: application/sdp\r\n")
        base = desc.headers["content-base"] ?: url
        video = Sdp.parseVideo(desc.body)
            ?: throw IllegalStateException("no video track in SDP")
        val track = Sdp.resolveControl(base, video.control)

        val setup = request("SETUP", track,
            "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n")
        session = setup.headers["session"]?.substringBefore(';')?.trim()
            ?: throw IllegalStateException("no session id")

        request("PLAY", base, "Range: npt=0.000-\r\n")
        lastKeepaliveMs = System.currentTimeMillis()
    }

    /**
     * Pump until [close] or socket death. [onRtp] gets each channel-0 packet
     * as (buffer, length); the buffer is reused — consume synchronously.
     */
    fun readLoop(onRtp: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(65536)
        while (!closed) {
            keepalive()
            val first = input.read()
            if (first < 0) throw EOFException("rtsp closed")
            if (first == 0x24) {               // '$' interleaved frame
                val ch = input.read()
                val hi = input.read(); val lo = input.read()
                if (ch < 0 || hi < 0 || lo < 0) throw EOFException("rtsp closed")
                val len = (hi shl 8) or lo
                if (len > buf.size) throw EOFException("bad frame len $len")
                input.readFully(buf, 0, len)
                if (ch == 0) onRtp(buf, len)   // 1 = RTCP: nothing we need
            } else {
                drainTextReply(first)           // keepalive replies etc.
            }
        }
    }

    private fun keepalive() {
        val now = System.currentTimeMillis()
        if (now - lastKeepaliveMs < 25_000) return
        lastKeepaliveMs = now
        val s = socket ?: return
        val msg = "OPTIONS $url RTSP/1.0\r\nCSeq: ${cseq++}\r\n" +
            (if (session.isNotEmpty()) "Session: $session\r\n" else "") + "\r\n"
        synchronized(this) { s.getOutputStream().apply { write(msg.toByteArray()); flush() } }
    }

    fun close() {
        closed = true
        // Best-effort TEARDOWN so LIVE555 frees the session slot right away
        // (it otherwise holds it until the ~60 s timeout).
        runCatching {
            socket?.getOutputStream()?.apply {
                write(("TEARDOWN $base RTSP/1.0\r\nCSeq: ${cseq++}\r\n" +
                    "Session: $session\r\n\r\n").toByteArray()); flush()
            }
        }
        runCatching { socket?.close() }
    }

    // ── wire ────────────────────────────────────────────────────
    private class Reply(val headers: Map<String, String>, val body: String)

    private fun request(method: String, target: String, extra: String): Reply {
        val s = socket ?: throw IllegalStateException("not connected")
        val msg = "$method $target RTSP/1.0\r\nCSeq: ${cseq++}\r\n" +
            (if (session.isNotEmpty()) "Session: $session\r\n" else "") +
            extra + "User-Agent: Helm\r\n\r\n"
        synchronized(this) { s.getOutputStream().apply { write(msg.toByteArray()); flush() } }
        // Interleaved data can already be flowing before a reply (PLAY races
        // the first frames) — but not before PLAY, so plain line reads are
        // safe for the handshake. Replies to post-PLAY requests are consumed
        // by the read loop instead.
        val status = readLine()
        if (!status.contains(" 200 ")) throw IllegalStateException("$method → $status")
        val headers = HashMap<String, String>()
        while (true) {
            val l = readLine()
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val clen = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(clen).also { input.readFully(it) }.decodeToString()
        return Reply(headers, body)
    }

    /** Consume one in-band RTSP text reply whose first byte was already read. */
    private fun drainTextReply(first: Int) {
        val line0 = StringBuilder().append(first.toChar())
        var l = readLine(); line0.append(l)
        var clen = 0
        while (true) {
            l = readLine()
            if (l.isEmpty()) break
            if (l.startsWith("Content-Length:", ignoreCase = true))
                clen = l.substringAfter(':').trim().toIntOrNull() ?: 0
        }
        if (clen > 0) input.readFully(ByteArray(clen))
        Log.d(TAG, "rtsp in-band: $line0")
    }

    private fun readLine(): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw EOFException("rtsp closed")
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private companion object { const val TAG = "Helm" }
}
