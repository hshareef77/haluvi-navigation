package mv.haluvi.navigation.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mv.haluvi.navigation.core.LatLon
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.net.Http
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Separate administrative atoll polygons from HDX COD-AB; never used as natural-atoll boundaries. */
internal object AdministrativeAtollLayer {
    private const val CATALOG = "https://data.humdata.org/api/3/action/package_show?id=cod-ab-mdv"
    private const val REFRESH_MS = 30L * 24 * 60 * 60 * 1000
    private const val RETRY_MS = 6L * 60 * 60 * 1000
    private const val LICENSE = "CC BY 3.0 IGO"
    private val lock = Any()
    @Volatile private var loaded = false
    @Volatile private var updating = false
    @Volatile private var rows = emptyList<Boundary>()
    @Volatile private var updatedAt = 0L
    @Volatile private var checksum = ""

    data class Boundary(val sourceId: String, val name: String, val alternateName: String,
                        val polygons: List<List<List<LatLon>>>)
    data class Status(val count: Int, val updatedAt: Long, val sha256: String)

    fun status(context: Context): Status { load(context); return Status(rows.size, updatedAt, checksum) }

    fun atollAt(context: Context, lat: Double, lon: Double): Boundary? {
        load(context)
        return rows.firstOrNull { atoll -> atoll.polygons.any { polygon ->
            polygon.firstOrNull()?.let { insideRing(lat, lon, it) && polygon.drop(1).none { hole -> insideRing(lat, lon, hole) } } == true
        } }
    }

    suspend fun ensureFresh(context: Context, force: Boolean = false, onProgress: (String) -> Unit = {}): Status {
        load(context)
        val now = System.currentTimeMillis()
        if (!force && rows.size == 21 && updatedAt > 0 && now - updatedAt < REFRESH_MS) return status(context)
        val updatePrefs = context.getSharedPreferences("geo_data_updates", Context.MODE_PRIVATE)
        synchronized(lock) {
            if (updating) return status(context)
            val lastAttempt = updatePrefs.getLong("admin_atoll_attempt", 0L)
            if (!force && lastAttempt > 0L && now - lastAttempt < RETRY_MS) return status(context)
            updatePrefs.edit().putLong("admin_atoll_attempt", now).apply()
            updating = true
        }
        return try { withContext(Dispatchers.IO) {
            val root = JSONObject(Http.get(CATALOG, connectMs = 15000, readMs = 30000))
            require(root.optBoolean("success")) { "Boundary catalogue unavailable" }
            val dataset = root.getJSONObject("result")
            require(dataset.optString("license_title").contains("CC BY", true) &&
                dataset.optString("license_url").contains("creativecommons.org/licenses/by/3.0/igo")) { "Boundary licence could not be verified" }
            val resources = dataset.getJSONArray("resources")
            val resource = (0 until resources.length()).map { resources.getJSONObject(it) }
                .firstOrNull { it.optString("format").equals("GeoJSON", true) } ?: error("GeoJSON boundaries unavailable")
            val url = resource.optString("download_url").ifBlank { resource.optString("url") }
            require(url.startsWith("https://data.humdata.org/")) { "Unexpected boundary download address" }
            onProgress("Downloading administrative atoll boundaries.")
            val bytes = download(url)
            currentCoroutineContext().ensureActive()
            val geojson = ZipInputStream(bytes.inputStream()).use { zip ->
                var found: ByteArray? = null
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = zip.nextEntry ?: break
                    if (entry.name.substringAfterLast('/').equals("mdv_admin1.geojson", true)) {
                        val output = ByteArrayOutputStream()
                        val chunk = ByteArray(16 * 1024)
                        while (true) {
                            val n = zip.read(chunk)
                            if (n < 0) break
                            require(output.size() + n <= 25_000_000) { "Boundary file too large" }
                            output.write(chunk, 0, n)
                        }
                        found = output.toByteArray()
                        break
                    }
                }
                found ?: error("Administrative boundary layer missing")
            }
            val features = JSONObject(String(geojson, Charsets.UTF_8)).optJSONArray("features") ?: error("Invalid boundary file")
            val parsed = (0 until features.length()).mapNotNull { parseFeature(features.optJSONObject(it)) }
            require(parsed.size == 21 && parsed.map { it.sourceId }.distinct().size == parsed.size) { "Expected 21 verified administrative areas" }
            require(parsed.all { it.polygons.isNotEmpty() && it.name.isNotBlank() })
            val payload = JSONArray().apply { parsed.forEach { put(encode(it)) } }
            val digest = sha256(payload.toString())
            val savedAt = System.currentTimeMillis()
            val stored = JSONObject().put("version", 1).put("source", "HDX cod-ab-mdv admin1")
                .put("license", LICENSE).put("attribution", "Maldives administrative boundaries © Government of the Republic of Maldives, OCHA ROAP; CC BY 3.0 IGO.")
                .put("validFrom", resource.optString("last_modified")).put("updatedAt", savedAt)
                .put("sha256", digest).put("features", payload)
            synchronized(lock) { writeAtomic(File(context.filesDir, "admin_atoll_boundaries.json"), stored.toString()); rows = parsed; updatedAt = savedAt; checksum = digest }
            onProgress("Administrative atoll boundaries saved.")
            Status(parsed.size, savedAt, digest)
        } } finally { synchronized(lock) { updating = false } }
    }

    private fun load(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            runCatching {
                val root = JSONObject(File(context.filesDir, "admin_atoll_boundaries.json").readText())
                val array = root.getJSONArray("features")
                val digest = root.optString("sha256")
                require(root.optInt("version") == 1 && root.optString("source") == "HDX cod-ab-mdv admin1")
                require(root.optString("license") == LICENSE && sha256(array.toString()) == digest)
                val parsed = (0 until array.length()).mapNotNull { parseStored(array.optJSONObject(it)) }
                require(parsed.size == 21 && parsed.map { it.sourceId }.distinct().size == parsed.size)
                rows = parsed; updatedAt = root.optLong("updatedAt"); checksum = digest
            }
            loaded = true
        }
    }

    private fun parseFeature(feature: JSONObject?): Boundary? {
        val props = feature?.optJSONObject("properties") ?: return null
        if (props.optInt("level", -1) != 1) return null
        val code = props.optString("adm1_pcode").trim().takeIf(String::isNotBlank) ?: return null
        val name = props.optString("adm1_name").trim().takeIf(String::isNotBlank) ?: return null
        val geometry = feature.optJSONObject("geometry") ?: return null
        val coordinates = geometry.optJSONArray("coordinates") ?: return null
        val groups = when (geometry.optString("type")) {
            "Polygon" -> listOf(coordinates)
            "MultiPolygon" -> (0 until coordinates.length()).mapNotNull { coordinates.optJSONArray(it) }
            else -> return null
        }
        val polygons = groups.mapNotNull { rings ->
            (0 until rings.length()).mapNotNull { ri -> parseRing(rings.optJSONArray(ri)) }.takeIf { it.isNotEmpty() }
        }.takeIf { it.isNotEmpty() } ?: return null
        return Boundary(code, name, props.optString("adm1_name1").trim(), polygons)
    }

    private fun parseStored(value: JSONObject?): Boundary? {
        if (value == null) return null
        val polygonsJson = value.optJSONArray("polygons") ?: return null
        val polygons = (0 until polygonsJson.length()).mapNotNull { pi ->
            val rings = polygonsJson.optJSONArray(pi) ?: return@mapNotNull null
            (0 until rings.length()).mapNotNull { ri -> parseRing(rings.optJSONArray(ri)) }.takeIf { it.isNotEmpty() }
        }
        return Boundary(value.optString("id"), value.optString("name"), value.optString("alternateName"), polygons)
            .takeIf { it.sourceId.isNotBlank() && it.name.isNotBlank() && it.polygons.isNotEmpty() }
    }

    private fun parseRing(array: JSONArray?): List<LatLon>? {
        if (array == null) return null
        val points = (0 until array.length()).mapNotNull { i ->
            val pair = array.optJSONArray(i) ?: return@mapNotNull null
            if (pair.length() < 2) return@mapNotNull null
            val lon = pair.optDouble(0, Double.NaN); val lat = pair.optDouble(1, Double.NaN)
            if (lat !in -1.0..9.0 || lon !in 68.0..78.0) null else LatLon(lat, lon)
        }
        return points.takeIf { it.size >= 4 }
    }

    private fun encode(value: Boundary) = JSONObject().put("id", value.sourceId).put("name", value.name)
        .put("alternateName", value.alternateName).put("polygons", JSONArray().apply {
            value.polygons.forEach { polygon -> put(JSONArray().apply { polygon.forEach { ring -> put(JSONArray().apply {
                ring.forEach { put(JSONArray().put(it.lon).put(it.lat)) }
            }) } }) }
        })

    private fun insideRing(lat: Double, lon: Double, ring: List<LatLon>): Boolean {
        var inside = false
        var j = ring.lastIndex
        for (i in ring.indices) {
            val a = ring[i]; val b = ring[j]
            if ((a.lat > lat) != (b.lat > lat) && lon < (b.lon - a.lon) * (lat - a.lat) / (b.lat - a.lat) + a.lon) inside = !inside
            j = i
        }
        return inside
    }

    private fun download(url: String): ByteArray {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000; connection.readTimeout = 90000
        connection.setRequestProperty("User-Agent", "HaluviNavigation/3.23 (administrative boundary data)")
        try {
            val code = connection.responseCode
            require(code in 200..299) { "Boundary download returned HTTP $code" }
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val chunk = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(chunk); if (n < 0) break
                    require(out.size() + n <= 20_000_000) { "Boundary download too large" }
                    out.write(chunk, 0, n)
                }
            }
            require(out.size() > 1000) { "Boundary download was incomplete" }
            return out.toByteArray()
        } finally { connection.disconnect() }
    }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun writeAtomic(target: File, text: String) {
        val temp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        try { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }
}
