package com.xterra.helm.nav.route

import android.content.Context
import android.util.Log
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.xterra.helm.HelmApp
import com.xterra.helm.system.RootShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

// androidx.sqlite's SQLiteStatement is not Closeable, and 2.7.1 ships no
// `use` extension — provide the obvious one.
private inline fun <R> SQLiteStatement.use(block: (SQLiteStatement) -> R): R =
    try { block(this) } finally { close() }

/**
 * Offline business/POI search: a SQLite FTS5 index built from the Overture
 * Maps places theme (CDLA-Permissive 2.0 — ~21M US + ~2M Canada places,
 * ~83 B/place, so US+CA ≈ 1.9 GB). OSM/Photon simply lacks most US small
 * businesses (the Reynolds Dog Resort lesson, 2026-12); Overture carries the
 * Meta/Microsoft POI corpus and had it. Local search also works with
 * Starlink down, which Photon never could.
 *
 * The index is built OFF-vehicle (tools/places/ on the workstation: DuckDB
 * bbox-pushdown against Overture's public S3 bucket, minutes per refresh,
 * monthly upstream releases) and staged to [STAGED] over the existing
 * chunk-push path. [ingestIfStaged] validates and swaps it in with root —
 * the staged file is shell-owned — atomically next to the live one, so a
 * mid-copy power cut can never half-replace a working index.
 */
class PlacesStore(context: Context) {
    private val dir = File(context.filesDir, "places")
    private val dbFile = File(dir, "places.db")
    private val stampFile = File(dir, "ingested.stamp")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Bundled SQLite (androidx.sqlite BundledSQLiteDriver), NOT the
    // framework android.database.sqlite: this RK3588 vendor image ships a
    // framework SQLite built WITHOUT the FTS5 module ("no such module:
    // fts5", found 2026-12-31). A driver connection is single-threaded, so
    // every touch goes through [lock].
    private val lock = Any()
    private var db: SQLiteConnection? = null

    data class Meta(
        val region: String, val release: String, val places: Int,
        val built: String, val sizeMb: Long)

    private val _meta = MutableStateFlow<Meta?>(null)
    val meta: StateFlow<Meta?> = _meta

    fun start() {
        scope.launch {
            ingestIfStaged()
            synchronized(lock) { if (db == null) open() }
        }
    }

    /**
     * Pull a freshly pushed index from [STAGED] if its size+mtime differ from
     * the last ingest. Copy → validate → rename, with the live DB closed only
     * for the rename moment. Returns true when a new index went live.
     */
    @Synchronized
    fun ingestIfStaged(): Boolean {
        val stat = RootShell.run("stat -c '%s %Y' $STAGED 2>/dev/null")?.trim()
        if (stat.isNullOrBlank() || !stat[0].isDigit()) return false
        if (stampFile.takeIf { it.exists() }?.readText() == stat) return false
        Log.i(TAG, "places: staged index found ($stat) — ingesting")
        dir.mkdirs()
        val tmp = File(dir, "places.db.new")
        val uid = android.os.Process.myUid()
        RootShell.run("cp $STAGED ${tmp.path} && chown $uid:$uid ${tmp.path} && chmod 600 ${tmp.path}")
        // Validate with a real FTS probe, not just the meta table — a torn
        // copy or an index built broken (the DuckDB rowid trap) must never
        // replace a working one.
        val m = runCatching { readMeta(tmp) }.getOrNull()
        if (m == null || m.places <= 0) {
            Log.w(TAG, "places: staged index invalid — keeping current")
            tmp.delete()
            return false
        }
        synchronized(lock) {
            db?.close(); db = null
            if (!tmp.renameTo(dbFile)) { Log.w(TAG, "places: rename failed"); return false }
            stampFile.writeText(stat)
            // Reclaim the staged copy — at US+CA size (~2 GB) leaving it would
            // pin /data near full. The stamp already prevents re-ingest.
            RootShell.run("rm -f $STAGED")
            open()
        }
        Log.i(TAG, "places: index live — ${m.region} ${m.places} places (${m.sizeMb} MB, ${m.release})")
        return true
    }

    private fun open() {
        if (!dbFile.exists()) return
        runCatching {
            db = BundledSQLiteDriver().open(dbFile.path)
            _meta.value = readMeta(dbFile, db)
        }.onFailure { Log.w(TAG, "places: open failed: ${it.message}") }
    }

    private fun readMeta(f: File, existing: SQLiteConnection? = null): Meta {
        val d = existing ?: BundledSQLiteDriver().open(f.path)
        try {
            val kv = HashMap<String, String>()
            d.prepare("SELECT k, v FROM meta").use { st ->
                while (st.step()) kv[st.getText(0)] = st.getText(1)
            }
            // FTS probe: fails loudly here (caught by the caller) when the
            // index is structurally bad or the FTS module is missing.
            d.prepare("SELECT count(*) FROM place_fts WHERE place_fts MATCH '\"a\"*'")
                .use { it.step() }
            return Meta(
                region = kv["region"] ?: "?",
                release = kv["release"] ?: "?",
                places = kv["places"]?.toIntOrNull() ?: 0,
                built = kv["built"] ?: "?",
                sizeMb = f.length() / 1_048_576)
        } finally {
            if (existing == null) d.close()
        }
    }

    /**
     * FTS5 prefix search, every token required ("reynolds dog resort" and
     * "... mcminnville" both work — city is in the index). Biased searches
     * widen through escalating lat/lon boxes (~50 mi, ~200 mi, everywhere)
     * until [limit] hits exist, then rank by true distance — a category
     * query ("fuel") stays local instead of returning Florida. Returns null
     * when no index is installed (callers fall back to Photon).
     */
    fun search(query: String, biasLat: Double?, biasLon: Double?, limit: Int = 8): List<Place>? {
        val tokens = Geocoder.tokens(query)
        if (tokens.isEmpty()) return if (db == null) null else emptyList()
        val match = tokens.joinToString(" AND ") { "\"$it\"*" }
        val biased = biasLat != null && biasLon != null
        val boxes = if (biased) listOf(0.7, 3.0, null) else listOf(null)
        synchronized(lock) {
            val d = db ?: return null
            for (box in boxes) {
                val sql = buildString {
                    append("SELECT p.name, p.cat, p.lat, p.lon, p.city, p.region ")
                    append("FROM place_fts f JOIN place p ON p.id = f.rowid ")
                    append("WHERE place_fts MATCH ?")
                    if (box != null) append(
                        " AND p.lat BETWEEN ? AND ? AND p.lon BETWEEN ? AND ?")
                    append(" LIMIT 400")
                }
                val hits = runCatching {
                    ArrayList<Place>().also { list ->
                        d.prepare(sql).use { st ->
                            st.bindText(1, match)
                            if (box != null) {
                                st.bindLong(2, ((biasLat!! - box) * 1e6).toLong())
                                st.bindLong(3, ((biasLat + box) * 1e6).toLong())
                                st.bindLong(4, ((biasLon!! - box) * 1e6).toLong())
                                st.bindLong(5, ((biasLon + box) * 1e6).toLong())
                            }
                            while (st.step()) {
                                val lat = st.getLong(2) / 1e6
                                val lon = st.getLong(3) / 1e6
                                val city = if (st.isNull(4)) "" else st.getText(4)
                                // "US-OR" → "OR"; the country prefix is noise here.
                                val region = (if (st.isNull(5)) "" else st.getText(5))
                                    .substringAfter("-")
                                list.add(Place(
                                    name = st.getText(0),
                                    label = listOf(city, region).filter { it.isNotBlank() }
                                        .joinToString(", "),
                                    lat = lat, lon = lon,
                                    kind = if (st.isNull(1)) "" else st.getText(1),
                                    distanceM = if (biased)
                                        Navigator.haversine(biasLat!!, biasLon!!, lat, lon)
                                    else null))
                            }
                        }
                    }
                }.getOrElse { Log.w(TAG, "places query failed: ${it.message}"); return null }
                val ranked = if (biased) hits.sortedBy { it.distanceM } else hits
                if (ranked.size >= limit || box == null) return ranked.take(limit)
            }
        }
        return emptyList()
    }

    companion object {
        private const val TAG = "Helm"
        const val STAGED = "/data/local/tmp/helm-places.db"
    }
}

/**
 * The one search entry point for the nav UI: the offline Overture index
 * first (instant, works without Starlink), Photon behind it — for street
 * addresses (the index holds businesses, not address points; digits in the
 * query are the tell), when the index has no hits, or when no index is
 * installed at all (null ⇒ exactly the pre-index behavior).
 */
object PlaceSearch {
    fun search(query: String, biasLat: Double?, biasLon: Double?, limit: Int = 8): List<Place> {
        val local = HelmApp.instance.places.search(query, biasLat, biasLon, limit)
        val addressy = query.any { it.isDigit() }
        if (local != null && local.isNotEmpty() && !addressy) return local
        val photon = Geocoder.search(query, biasLat, biasLon, limit)
        if (local.isNullOrEmpty()) return photon
        return (local + photon.filter { ph ->
            local.none { it.name.equals(ph.name, ignoreCase = true) }
        }).take(limit)
    }
}
