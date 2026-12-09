package mv.haluvi.navigation.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.net.Http
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Independent, ODbL-attributed OpenStreetMap marine point records. Never writes user places or routes. */
internal object OsmMarineLayer {
    private const val URL = "https://atollcompass.com/api/v1/places/osm.geojson"
    private const val REFRESH_MS = 30L * 24 * 60 * 60 * 1000
    private const val RETRY_MS = 6L * 60 * 60 * 1000
    private const val LICENSE = "ODbL-1.0"
    data class Feature(val sourceId: String, val category: String, val name: String, val alternateName: String,
        val position: LatLon, val sourceData: String)
    data class Status(val count: Int, val updatedAt: Long, val sha256: String)
    data class Proximity(val feature: Feature, val distanceMeters: Double)
    private val lock = Any()
    @Volatile private var rows: List<Feature>? = null
    @Volatile private var currentStatus: Status? = null
    private var updating = false

    fun status(context: Context): Status? { load(context); return currentStatus }

    fun nearby(context: Context, lat: Double, lon: Double, radiusMeters: Double): List<Proximity> {
        load(context)
        return rows.orEmpty().mapNotNull { feature ->
            val d = Geo.distance(lat, lon, feature.position.lat, feature.position.lon)
            if (d <= radiusMeters) Proximity(feature, d) else null
        }.sortedBy { it.distanceMeters }
    }

    suspend fun ensureFresh(context: Context, force: Boolean = false, onProgress: (String) -> Unit = {}) {
        load(context)
        val previous = currentStatus
        val now = System.currentTimeMillis()
        if (!force && previous != null && now - previous.updatedAt < REFRESH_MS) return
        synchronized(lock) {
            if (updating) return
            val prefs = context.getSharedPreferences("geo_data_updates", Context.MODE_PRIVATE)
            val tried = prefs.getLong("osm_marine_attempt", 0L)
            if (!force && tried > 0 && now - tried < RETRY_MS) return
            prefs.edit().putLong("osm_marine_attempt", now).apply()
            updating = true
        }
        try {
            onProgress("OpenStreetMap marine features: checking for updates.")
            val rootText = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                Http.get(URL, connectMs = 15000, readMs = 90000)
            }
            val parsed = parse(rootText)
            require(parsed.isNotEmpty()) { "Marine data contains no usable records." }
            val digest = sha256(rootText)
            val savedAt = System.currentTimeMillis()
            val stored = JSONObject().put("version", 1).put("source", URL).put("license", LICENSE)
                .put("attribution", "© OpenStreetMap contributors").put("updatedAt", savedAt)
                .put("count", parsed.size).put("sha256", digest).put("data", rootText)
            writeAtomic(File(context.filesDir, "osm_marine_points.json"), stored.toString())
            rows = parsed
            currentStatus = Status(parsed.size, savedAt, digest)
            onProgress("OpenStreetMap marine features saved.")
        } finally { synchronized(lock) { updating = false } }
    }

    private fun load(context: Context) {
        if (rows != null) return
        synchronized(lock) {
            if (rows != null) return
            val file = File(context.filesDir, "osm_marine_points.json")
            if (!file.isFile) { rows = emptyList(); return }
            runCatching {
                val stored = JSONObject(file.readText())
                val raw = stored.getString("data")
                require(stored.optString("source") == URL && stored.optString("license") == LICENSE)
                require(stored.optString("sha256") == sha256(raw))
                val parsed = parse(raw)
                require(parsed.isNotEmpty() && parsed.map { it.sourceId }.distinct().size == parsed.size)
                rows = parsed
                currentStatus = Status(parsed.size, stored.optLong("updatedAt"), stored.optString("sha256"))
            }.onFailure { rows = emptyList() }
        }
    }

    private fun parse(raw: String): List<Feature> {
        val root = JSONObject(raw)
        require(root.optString("type") == "FeatureCollection")
        require(root.optString("license") == LICENSE)
        require(root.optString("attribution").contains("OpenStreetMap contributors"))
        val features = root.optJSONArray("features") ?: error("Missing marine features")
        val accepted = setOf("harbour", "jetty", "ferry_terminal", "terminal", "anchorage", "mooring",
            "navigation_mark", "navigation_light", "light", "beacon", "buoy", "wreck", "lighthouse", "marina")
        val result = LinkedHashMap<String, Feature>()
        for (i in 0 until features.length()) {
            val item = features.optJSONObject(i) ?: continue
            val properties = item.optJSONObject("properties") ?: continue
            if (properties.optString("license") != LICENSE) continue
            val kind = properties.optString("kind").trim().lowercase().replace(' ', '_').replace('-', '_')
            if (kind !in accepted) continue
            val osm = properties.optString("osm").trim()
            if (!osm.matches(Regex("(node|way|relation)/[0-9]+"))) continue
            val coordinates = item.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
            if (coordinates.length() < 2) continue
            val lon = coordinates.optDouble(0, Double.NaN); val lat = coordinates.optDouble(1, Double.NaN)
            // Maldives coverage envelope; reject service errors and foreign records.
            if (lat !in -1.5..8.5 || lon !in 71.5..75.5) continue
            val name = properties.optString("name").trim().takeUnless { it.equals("null", true) }.orEmpty()
            val alternate = properties.optString("name:dv").trim().takeUnless { it.equals("null", true) }.orEmpty()
            val category = kind.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
            result.putIfAbsent(osm, Feature(osm, category, name, alternate, LatLon(lat, lon), properties.toString()))
        }
        return result.values.toList()
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun writeAtomic(target: File, text: String) {
        val temp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        try { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }
}
