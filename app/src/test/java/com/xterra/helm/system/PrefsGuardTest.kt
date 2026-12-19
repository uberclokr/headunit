package com.xterra.helm.system

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Guards the torn-file detector: entryCount must count healthy
 * preferences_pb files exactly and return -1 for every flavor of tear a
 * power cut can leave behind (truncation anywhere, zero length, garbage).
 * A false "healthy" lets backup() snapshot a torn file over the shadow; a
 * false "torn" triggers a needless (harmless) restore.
 */
class PrefsGuardTest {

    private fun varint(v: Int): ByteArray {
        val o = ByteArrayOutputStream(); var x = v
        while (true) {
            val b = x and 0x7F; x = x ushr 7
            if (x != 0) o.write(b or 0x80) else { o.write(b); break }
        }
        return o.toByteArray()
    }

    /** One PreferenceMap entry: key (field 1) + a string Value (field 2). */
    private fun entry(key: String, value: String): ByteArray {
        val k = key.toByteArray()
        val v = value.toByteArray()
        // Value message { string = field 5 }
        val valueMsg = byteArrayOf(0x2A) + varint(v.size) + v
        val body = byteArrayOf(0x0A) + varint(k.size) + k +
            byteArrayOf(0x12) + varint(valueMsg.size) + valueMsg
        return byteArrayOf(0x0A) + varint(body.size) + body
    }

    private fun fileOf(bytes: ByteArray): File =
        File.createTempFile("prefs", ".pb").apply { writeBytes(bytes); deleteOnExit() }

    @Test fun countsHealthyFile() {
        val pb = entry("renogy_mac", "6C:00:00:00:00:00") +
            entry("scp_user", "helm") + entry("last_fix", "44.1,-121.3")
        assertEquals(3, PrefsGuard.entryCount(fileOf(pb)))
    }

    @Test fun missingFileIsTorn() {
        val f = File.createTempFile("prefs", ".pb"); f.delete()
        assertEquals(-1, PrefsGuard.entryCount(f))
    }

    @Test fun zeroLengthIsTorn() {
        assertEquals(-1, PrefsGuard.entryCount(fileOf(ByteArray(0))))
    }

    @Test fun truncationAnywhereIsTorn() {
        val pb = entry("renogy_mac", "6C:00:00:00:00:00") + entry("scp_user", "helm")
        // Chop at every byte boundary: no prefix may parse as healthy UNLESS
        // it ends exactly on an entry boundary (that tear is undetectable
        // structurally — the shadow's higher entry count still catches it).
        val entryBoundary = entry("renogy_mac", "6C:00:00:00:00:00").size
        for (cut in 1 until pb.size) {
            val n = PrefsGuard.entryCount(fileOf(pb.copyOfRange(0, cut)))
            if (cut == entryBoundary) assertEquals(1, n)
            else assertEquals("cut at $cut", -1, n)
        }
    }

    @Test fun garbageIsTorn() {
        assertEquals(-1, PrefsGuard.entryCount(fileOf(ByteArray(64) { 0x7F })))
    }
}
