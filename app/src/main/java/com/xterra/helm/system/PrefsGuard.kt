package com.xterra.helm.system

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Torn-file insurance for DataStore preferences.
 *
 * House-battery power cuts tear whichever .preferences_pb was mid-write
 * (helm_usage on 2026-08-26; helm_settings sometime before 2026-12-14, which
 * silently dropped the Renogy MAC, SCP credentials, and tilt cal). DataStore's
 * ReplaceFileCorruptionHandler makes a tear non-fatal but replaces the file
 * with BLANK DEFAULTS — for settings that hold secrets with no in-repo
 * defaults, that's amnesia, not recovery.
 *
 * This guard keeps a shadow copy (<name>.preferences_pb.bak) refreshed after
 * every successful write, and [repair] swaps it in at process start — BEFORE
 * DataStore first opens the file — whenever the main file is torn or gone.
 * The corruption handler then only ever fires if both copies are torn, which
 * takes two power cuts landing inside two distinct ~1 ms rename windows.
 *
 * No androidx internals: the preferences wire format is walked structurally
 * (repeated field 1 = map entry; entry field 1 = UTF-8 key), which is enough
 * to tell a healthy file from a torn one and to count entries.
 */
object PrefsGuard {

    private fun main(ctx: Context, name: String) =
        File(ctx.filesDir, "datastore/$name.preferences_pb")

    private fun bak(ctx: Context, name: String) =
        File(ctx.filesDir, "datastore/$name.preferences_pb.bak")

    /**
     * Call once per process, before anything touches the DataStore. If the
     * main file is missing/torn and the shadow is healthy, the shadow is
     * restored. Synchronous by design: it must win the race against the
     * first ds.data read, and it moves ≤1 KB on eMMC.
     */
    fun repair(ctx: Context, name: String) {
        val m = main(ctx, name)
        val b = bak(ctx, name)
        val mN = entryCount(m)
        val bN = entryCount(b)
        if (mN >= 1 || bN < 1) return   // main healthy, or nothing to restore
        runCatching {
            val tmp = File(b.parentFile, "${m.name}.restore-tmp")
            b.copyTo(tmp, overwrite = true)
            FileOutputStream(tmp, true).use { it.fd.sync() }
            check(tmp.renameTo(m)) { "rename failed" }
            Log.w("Helm", "PrefsGuard: $name torn (entries=$mN, ${m.length()} B) — " +
                "restored $bN entries from shadow copy")
        }.onFailure {
            Log.w("Helm", "PrefsGuard: $name restore failed: ${it.message}")
        }
    }

    /**
     * Refresh the shadow copy from the (healthy) main file. Refuses to copy a
     * file that is torn or that holds fewer entries than the shadow — a
     * shrinking key set only happens after a reset slipped through, and the
     * shadow is the recovery path, so it must not be clobbered by one.
     */
    fun backup(ctx: Context, name: String) {
        val m = main(ctx, name)
        val b = bak(ctx, name)
        val mN = entryCount(m)
        if (mN < 1) return
        val bN = entryCount(b)
        if (bN > mN) {
            Log.w("Helm", "PrefsGuard: NOT backing up $name — main has $mN entries, " +
                "shadow has $bN (post-reset state?)")
            return
        }
        runCatching {
            val tmp = File(b.parentFile, "${b.name}.tmp")
            m.copyTo(tmp, overwrite = true)
            FileOutputStream(tmp, true).use { it.fd.sync() }
            check(tmp.renameTo(b)) { "rename failed" }
        }.onFailure {
            Log.w("Helm", "PrefsGuard: $name backup failed: ${it.message}")
        }
    }

    /**
     * Structural walk of androidx's PreferenceMap wire format. Returns the
     * number of map entries, or -1 when the file is missing, empty, or torn.
     * (A zero-length file "parses" as an empty map, but on this unit a real
     * settings file always has entries — empty means a reset or a tear.)
     */
    internal fun entryCount(f: File): Int {
        val bytes = runCatching { f.takeIf { it.isFile }?.readBytes() }
            .getOrNull() ?: return -1
        if (bytes.isEmpty()) return -1
        var i = 0
        var n = 0
        fun varint(): Long {
            var v = 0L; var s = 0
            while (true) {
                if (i >= bytes.size) throw IllegalStateException("eof")
                val x = bytes[i++].toLong()
                v = v or ((x and 0x7F) shl s)
                if (x and 0x80L == 0L) return v
                s += 7
                if (s > 63) throw IllegalStateException("varint")
            }
        }
        return runCatching {
            while (i < bytes.size) {
                check(varint() == 0x0AL)                 // field 1, len-delimited
                val len = varint().toInt()
                check(len >= 0 && i + len <= bytes.size)
                val end = i + len
                check(varint() == 0x0AL)                 // entry field 1: key
                val kl = varint().toInt()
                check(kl in 1..(end - i))
                i = end                                  // skip rest of entry
                n++
            }
            n
        }.getOrDefault(-1)
    }
}
