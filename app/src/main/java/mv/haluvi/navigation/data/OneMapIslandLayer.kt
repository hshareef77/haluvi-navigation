package mv.haluvi.navigation.data

import android.content.Context
import kotlinx.coroutines.ensureActive
import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.net.Http
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.atan
import kotlin.math.exp

/** Separate, additive cache of official island boundaries. Existing outlines and manual corrections stay untouched. */
internal object OneMapIslandLayer {
    private const val BASE = "https://services7.arcgis.com/yvCbn3q8PPtPLZIM/arcgis/rest/services/island_20240509/FeatureServer/0"
    private const val PAGE_SIZE = 1000
    private const val REFRESH_MS = 90L * 24 * 60 * 60 * 1000
    private const val RETRY_MS = 6L * 60 * 60 * 1000
    private const val MERCATOR_RADIUS = 6378137.0

    data class OfficialIsland(
        val objectId: Long, val name: String, val alternateName: String, val atoll: String,
        val center: LatLon, val rings: List<List<LatLon>>,
        val featureCode: String = "", val category: String = "", val sector: String = "",
        val usage: String = "", val primaryAgency: String = "", val capital: String = "",
        val areaHectares: Double? = null
    )

    @Volatile private var cache: List<OfficialIsland> = emptyList()
    @Volatile private var downloadedAt = 0L
    @Volatile private var cacheVersion = 0
    @Volatile private var lastAttemptAt = 0L
    @Volatile private var loaded = false
    private val lock = Any()

    private fun file(context: Context) = File(context.filesDir, "onemap_islands.json")
    private fun stageFile(context: Context) = File(context.filesDir, "onemap_islands.download.json")

    fun load(context: Context): Unit = synchronized(lock) {
        if (loaded) return
        loaded = true
        runCatching {
            val root = JSONObject(file(context).readText())
            downloadedAt = root.optLong("downloadedAt")
            cacheVersion = root.optInt("version", 0)
            val rows = root.optJSONArray("islands") ?: JSONArray()
            val expected = root.optString("sha256")
            require(expected.isBlank() || expected == sha256(rows.toString()))
            val parsed = (0 until rows.length()).mapNotNull { parseStored(rows.optJSONObject(it)) }
            require(parsed.isNotEmpty())
            cache = parsed
        }
        Unit
    }

    data class Status(val count: Int, val updatedAt: Long, val storageBytes: Long)

    fun status(context: Context): Status {
        load(context)
        return Status(cache.size, downloadedAt, file(context).length())
    }

    fun officialAt(context: Context, lat: Double, lon: Double): OfficialIsland? {
        load(context)
        return cache.asSequence()
            .filter { island -> island.rings.count { pointInRing(lat, lon, it) } % 2 == 1 }
            .minByOrNull { it.rings.sumOf(::ringAreaMeters) }
    }

    suspend fun ensureFresh(context: Context, forceRetry: Boolean = false, onProgress: (String) -> Unit = {}) {
        load(context)
        val now = System.currentTimeMillis()
        if (downloadedAt > 0 && cacheVersion >= 3 && now - downloadedAt < REFRESH_MS) return
        val updatePrefs = context.getSharedPreferences("geo_data_updates", Context.MODE_PRIVATE)
        synchronized(lock) {
            val lastAttempt = maxOf(lastAttemptAt, updatePrefs.getLong("onemap_islands_attempt", 0L))
            if (!forceRetry && lastAttempt > 0 && now - lastAttempt < RETRY_MS) return
            lastAttemptAt = now
            updatePrefs.edit().putLong("onemap_islands_attempt", now).apply()
        }
        val rows = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val expected = JSONObject(Http.get("$BASE/query?where=1%3D1&returnCountOnly=true&f=json", connectMs = 15000, readMs = 60000))
                .optInt("count", -1)
            require(expected > 0) { "OneMap returned an invalid island count." }
            val all = ArrayList<OfficialIsland>()
            var offset = readStage(context, all)
            while (all.size < expected) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                onProgress("OneMap island boundaries: ${all.size} received.")
                val url = "$BASE/query?where=1%3D1&outFields=OBJECTID,FCODE,atoll,islandName,islandNa_1,longitude,latitude,capital,Area_ha,category,Sector,Usage,PrimAgency&returnGeometry=true&outSR=4326&orderByFields=OBJECTID%20ASC&resultOffset=$offset&resultRecordCount=$PAGE_SIZE&returnZ=false&returnM=false&f=json"
                val root = JSONObject(Http.get(url, connectMs = 15000, readMs = 60000))
                root.optJSONObject("error")?.let { error("OneMap error: ${it.optString("message")}") }
                val features = root.optJSONArray("features") ?: error("OneMap returned no island records.")
                for (index in 0 until features.length()) parseFeature(features.optJSONObject(index))?.let { incoming ->
                    if (all.none { it.objectId == incoming.objectId }) all.add(incoming)
                }
                if (features.length() == 0) error("OneMap ended before all island boundaries were received.")
                offset += features.length()
                writeStage(context, offset, all)
                if (features.length() < PAGE_SIZE && !root.optBoolean("exceededTransferLimit") && all.size < expected)
                    error("OneMap returned fewer island boundaries than its advertised count.")
            }
            if (all.size != expected) error("OneMap returned ${all.size} of $expected island boundaries.")
            if (all.map { it.objectId }.distinct().size != all.size) error("OneMap returned duplicate island identifiers.")
            all
        }
        synchronized(lock) {
            val islandRows = JSONArray().apply { rows.forEach { put(toJson(it)) } }
            val root = JSONObject()
                .put("version", 3)
                .put("downloadedAt", now)
                .put("attribution", "Contains information licensed under Data Usage License – Geomatics Department of Ministry of Infrastructure, Housing and Urban Development.")
                .put("sha256", sha256(islandRows.toString()))
                .put("islands", islandRows)
            writeAtomic(file(context), root.toString())
            stageFile(context).delete()
            cache = rows
            downloadedAt = now
            cacheVersion = 3
        }
        onProgress("OneMap island names and boundaries saved.")
    }

    private fun parseFeature(feature: JSONObject?): OfficialIsland? {
        if (feature == null) return null
        val a = feature.optJSONObject("attributes") ?: return null
        val geometry = feature.optJSONObject("geometry") ?: return null
        val rawRings = geometry.optJSONArray("rings") ?: return null
        val rings = (0 until rawRings.length()).mapNotNull { ringIndex ->
            val raw = rawRings.optJSONArray(ringIndex) ?: return@mapNotNull null
            (0 until raw.length()).mapNotNull { pointIndex ->
                val pair = raw.optJSONArray(pointIndex) ?: return@mapNotNull null
                if (pair.length() < 2) return@mapNotNull null
                val x = pair.optDouble(0, Double.NaN); val y = pair.optDouble(1, Double.NaN)
                if (!x.isFinite() || !y.isFinite()) return@mapNotNull null
                val (lat, lon) = if (x in -180.0..180.0 && y in -90.0..90.0) y to x else mercatorToLatLon(x, y)
                LatLon(lat, lon)
            }.takeIf { it.size >= 4 }
        }
        if (rings.isEmpty()) return null
        val id = a.optLong("OBJECTID").takeIf { it > 0L } ?: return null
        val name = a.optString("islandName").trim().ifBlank { return null }
        val center = LatLon(
            a.optString("latitude").toDoubleOrNull() ?: rings.first().map { it.lat }.average(),
            a.optString("longitude").toDoubleOrNull() ?: rings.first().map { it.lon }.average()
        )
        return OfficialIsland(id, name, a.optString("islandNa_1"), a.optString("atoll"), center, rings,
            a.optString("FCODE"), a.optString("category"), a.optString("Sector"), a.optString("Usage"),
            a.optString("PrimAgency"), a.optString("capital"),
            a.optString("Area_ha").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 })
    }

    private fun parseStored(item: JSONObject?): OfficialIsland? {
        if (item == null) return null
        val ringsJson = item.optJSONArray("rings") ?: return null
        val rings = (0 until ringsJson.length()).mapNotNull { index ->
            val points = ringsJson.optJSONArray(index) ?: return@mapNotNull null
            (0 until points.length()).mapNotNull { pointIndex ->
                val p = points.optJSONArray(pointIndex) ?: return@mapNotNull null
                if (p.length() < 2) null else LatLon(p.optDouble(0), p.optDouble(1))
            }.takeIf { it.size >= 4 }
        }
        if (rings.isEmpty()) return null
        val center = item.optJSONArray("center")?.let { LatLon(it.optDouble(0), it.optDouble(1)) } ?: rings.first().first()
        return OfficialIsland(item.optLong("id"), item.optString("name"), item.optString("alternateName"),
            item.optString("atoll"), center, rings, item.optString("featureCode"), item.optString("category"),
            item.optString("sector"), item.optString("usage"), item.optString("primaryAgency"),
            item.optString("capital"), item.optString("areaHectares").toDoubleOrNull())
    }

    private fun toJson(island: OfficialIsland) = JSONObject().apply {
        put("id", island.objectId).put("name", island.name).put("alternateName", island.alternateName)
        put("atoll", island.atoll).put("center", JSONArray().put(island.center.lat).put(island.center.lon))
        put("featureCode", island.featureCode).put("category", island.category).put("sector", island.sector)
        put("usage", island.usage).put("primaryAgency", island.primaryAgency).put("capital", island.capital)
        island.areaHectares?.let { put("areaHectares", it) }
        put("rings", JSONArray().apply {
            island.rings.forEach { ring -> put(JSONArray().apply { ring.forEach { put(JSONArray().put(it.lat).put(it.lon)) } }) }
        })
    }

    /** Returns the last fully written page offset so a later attempt can resume safely. */
    private fun readStage(context: Context, output: MutableList<OfficialIsland>): Int {
        val stage = stageFile(context)
        if (!stage.isFile) return 0
        return runCatching {
            val root = JSONObject(stage.readText())
            val data = root.getJSONArray("islands")
            require(root.optString("source") == BASE)
            require(root.optInt("version", 0) >= 2)
            require(root.optString("sha256") == sha256(data.toString()))
            val parsed = (0 until data.length()).mapNotNull { parseStored(data.optJSONObject(it)) }
            require(parsed.isNotEmpty() && parsed.map { it.objectId }.distinct().size == parsed.size)
            val offset = root.optInt("offset", 0)
            require(offset >= parsed.size)
            output.addAll(parsed)
            offset
        }.getOrElse {
            stage.delete()
            output.clear()
            0
        }
    }

    private fun writeStage(context: Context, offset: Int, rows: List<OfficialIsland>) {
        val data = JSONArray().apply { rows.forEach { put(toJson(it)) } }
        val root = JSONObject().put("version", 2).put("source", BASE).put("offset", offset)
            .put("sha256", sha256(data.toString())).put("islands", data)
        writeAtomic(stageFile(context), root.toString())
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun mercatorToLatLon(x: Double, y: Double): Pair<Double, Double> {
        val lon = Math.toDegrees(x / MERCATOR_RADIUS)
        val lat = Math.toDegrees(2 * atan(exp(y / MERCATOR_RADIUS)) - Math.PI / 2)
        return lat.coerceIn(-90.0, 90.0) to lon.coerceIn(-180.0, 180.0)
    }

    private fun pointInRing(lat: Double, lon: Double, ring: List<LatLon>): Boolean {
        var inside = false
        var j = ring.lastIndex
        for (i in ring.indices) {
            val a = ring[i]; val b = ring[j]
            if ((a.lat > lat) != (b.lat > lat) && lon < (b.lon - a.lon) * (lat - a.lat) / (b.lat - a.lat) + a.lon) inside = !inside
            j = i
        }
        return inside
    }

    private fun ringAreaMeters(ring: List<LatLon>): Double {
        if (ring.size < 3) return 0.0
        val centerLat = ring.sumOf { it.lat } / ring.size
        val scaleX = 111320.0 * kotlin.math.cos(Math.toRadians(centerLat))
        var area = 0.0
        for (i in ring.indices) {
            val a = ring[i]; val b = ring[(i + 1) % ring.size]
            area += a.lon * scaleX * b.lat * 110540.0 - b.lon * scaleX * a.lat * 110540.0
        }
        return kotlin.math.abs(area) / 2
    }

    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { stream -> stream.write(text.toByteArray(Charsets.UTF_8)); stream.fd.sync() }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
