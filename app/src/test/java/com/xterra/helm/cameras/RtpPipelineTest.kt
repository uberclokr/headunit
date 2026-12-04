package com.xterra.helm.cameras

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The real SDP captured from the truck's A329S (DESCRIBE, 2026-12-04). */
private val VIOFO_SDP = """
v=0
o=- 1796379093241858 1 IN IP4 192.168.220.208
s=Nvt RTSP, streamed by the LIVE555 Media Server
i=000002D5
t=0 0
a=tool:LIVE555 Streaming Media v2013.07.03
a=type:broadcast
a=control:*
a=range:npt=0-
m=video 0 RTP/AVP 96
c=IN IP4 0.0.0.0
b=AS:2000
a=rtpmap:96 H264/90000
a=fmtp:96 packetization-mode=1;profile-level-id=640033;sprop-parameter-sets=Z2QAM6wTEqCgL/lQ,aO48sA==
a=control:track1
""".trim()

class SdpTest {
    @Test fun parsesViofoSdp() {
        val v = Sdp.parseVideo(VIOFO_SDP)!!
        assertEquals("video/avc", v.mime)
        assertEquals("track1", v.control)
        assertEquals(96, v.payloadType)
        assertEquals(2, v.csd.size)
        // SPS decodes to 0x67 0x64 ... behind a 4-byte start code.
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), v.csd[0].copyOfRange(0, 4))
        assertEquals(0x67, v.csd[0][4].toInt() and 0xFF)   // SPS NAL
        assertEquals(0x68, v.csd[1][4].toInt() and 0xFF)   // PPS NAL
    }

    @Test fun resolvesRelativeControl() {
        assertEquals("rtsp://1.2.3.4/000002D5/track1",
            Sdp.resolveControl("rtsp://1.2.3.4/000002D5/", "track1"))
        assertEquals("rtsp://x/a/track1", Sdp.resolveControl("rtsp://x/a", "track1"))
        assertEquals("rtsp://x/a", Sdp.resolveControl("rtsp://x/a", "*"))
    }
}

class RtpDepacketizerTest {

    /** Build an RTP packet: v2 header + payload. */
    private fun rtp(seq: Int, ts: Long, marker: Boolean, payload: ByteArray): ByteArray {
        val h = ByteArray(12)
        h[0] = 0x80.toByte()
        h[1] = ((if (marker) 0x80 else 0) or 96).toByte()
        h[2] = (seq shr 8).toByte(); h[3] = seq.toByte()
        h[4] = (ts shr 24).toByte(); h[5] = (ts shr 16).toByte()
        h[6] = (ts shr 8).toByte(); h[7] = ts.toByte()
        return h + payload
    }

    @Test fun singleNalUnits() {
        val out = mutableListOf<Pair<ByteArray, Long>>()
        val d = RtpDepacketizer(h265 = false) { au, ts -> out += au to ts }
        val sps = byteArrayOf(0x67, 1, 2)
        val idr = byteArrayOf(0x65, 9, 9, 9)
        d.feed(rtp(10, 9000, false, sps), 12 + sps.size)
        d.feed(rtp(11, 9000, true, idr), 12 + idr.size)
        assertEquals(1, out.size)
        assertEquals(9000L, out[0].second)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 0, 1, 0x65, 9, 9, 9),
            out[0].first)
    }

    @Test fun fuaReassembly() {
        val out = mutableListOf<ByteArray>()
        val d = RtpDepacketizer(h265 = false) { au, _ -> out += au }
        // NAL 0x65 (IDR, NRI 3) split into 3 fragments of payload 1,2,3.
        val ind = 0x7C.toByte()                       // F=0 NRI=3 type=28
        d.feed(rtp(1, 0, false, byteArrayOf(ind, 0x85.toByte(), 1)), 15)  // S, type 5
        d.feed(rtp(2, 0, false, byteArrayOf(ind, 0x05, 2)), 15)
        d.feed(rtp(3, 0, true, byteArrayOf(ind, 0x45, 3)), 15)            // E
        assertEquals(1, out.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3), out[0])
        assertTrue(RtpDepacketizer.isKeyframe(out[0], h265 = false))
    }

    @Test fun stapAUnpacks() {
        val out = mutableListOf<ByteArray>()
        val d = RtpDepacketizer(h265 = false) { au, _ -> out += au }
        // STAP-A carrying SPS(2 bytes) + PPS(1 byte).
        val stap = byteArrayOf(24, 0, 2, 0x67, 7, 0, 1, 0x68)
        d.feed(rtp(1, 0, true, stap), 12 + stap.size)
        assertEquals(1, out.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 7, 0, 0, 0, 1, 0x68), out[0])
        assertFalse(RtpDepacketizer.isKeyframe(out[0], h265 = false))
    }

    @Test fun seqGapPoisonsOnlyThatUnit() {
        val out = mutableListOf<ByteArray>()
        val d = RtpDepacketizer(h265 = false) { au, _ -> out += au }
        d.feed(rtp(1, 100, true, byteArrayOf(0x61, 1)), 14)   // good AU
        d.feed(rtp(5, 200, true, byteArrayOf(0x61, 2)), 14)   // gap → dropped
        d.feed(rtp(6, 300, true, byteArrayOf(0x61, 3)), 14)   // clean again
        assertEquals(2, out.size)
        assertEquals(1, out[0][5].toInt())
        assertEquals(3, out[1][5].toInt())
    }

    @Test fun timestampChangeFlushesWithoutMarker() {
        val out = mutableListOf<ByteArray>()
        val d = RtpDepacketizer(h265 = false) { au, _ -> out += au }
        d.feed(rtp(1, 100, false, byteArrayOf(0x61, 1)), 14)
        d.feed(rtp(2, 200, false, byteArrayOf(0x61, 2)), 14)  // new ts, no marker
        assertEquals(1, out.size)   // first AU flushed by the ts change
    }

    @Test fun h265FuReassembly() {
        val out = mutableListOf<ByteArray>()
        val d = RtpDepacketizer(h265 = true) { au, _ -> out += au }
        // IDR_W_RADL (type 19) fragmented. FU payload hdr: type 49 → 49<<1=98.
        val h0 = 98.toByte(); val h1 = 1.toByte()
        d.feed(rtp(1, 0, false, byteArrayOf(h0, h1, (0x80 or 19).toByte(), 5)), 16)
        d.feed(rtp(2, 0, true, byteArrayOf(h0, h1, (0x40 or 19).toByte(), 6)), 16)
        assertEquals(1, out.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, (19 shl 1).toByte(), 1, 5, 6), out[0])
        assertTrue(RtpDepacketizer.isKeyframe(out[0], h265 = true))
    }
}
