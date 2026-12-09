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

/** Additive official reef, lagoon and protected-area layers. Never writes OSM or user place files. */
internal object OneMapMarineLayer {
    private const val BASE = "https://services7.arcgis.com/yvCbn3q8PPtPLZIM/arcgis/rest/services"
    private const val PAGE_SIZE = 1000
    private const val REFRESH_MS = 90L * 24 * 60 * 60 * 1000
    private const val RETRY_MS = 6L * 60 * 60 * 1000
    private const val LICENSE = "Data Usage License – Geomatics Department of Ministry of Infrastructure, Housing and Urban Development"

    data class Feature(
        val sourceId: String,
        val category: String,
        val name: String,
        val alternateName: String,
        val atoll: String,
        val center: LatLon,
        val centerApproximate: Boolean,
        val areaHectares: Double?,
        val geometry: List<List<LatLon>>,
        val updatedAt: Long
    ) {
        val south: Double = geometry.minOf { it.minOf(LatLon::lat) }
        val north: Double = geometry.maxOf { it.maxOf(LatLon::lat) }
        val west: Double = geometry.minOf { it.minOf(LatLon::lon) }
        val east: Double = geometry.maxOf { it.maxOf(LatLon::lon) }
    }
    data class Proximity(val feature: Feature, val distanceMeters: Double, val nearestPoint: LatLon,
                         val containsPosition: Boolean)
    data class LayerStatus(val category: String, val count: Int, val updatedAt: Long, val sha256: String)

    private data class Source(val service: String, val category: String, val fields: String)
    private val sources = listOf(
        Source("reef", "Reef", "OBJECTID,name,Atoll,FCODE,Areaha,Latitude,Longitude"),
        Source("lagoon", "Lagoon", "OBJECTID,Atoll,FCODE,Area_Ha,Longitude,Latitude"),
        Source("ProtectedArea", "Protected area", "OBJECTID,Atoll,Name_Engli,Name_Dhive,About_PA,Category,Type,Area_Ha,Date_Decla")
    )
    private val lock = Any()
    private val loading = HashSet<String>()
    private val loadedServices = HashSet<String>()
    @Volatile private var cache = emptyMap<String, List<Feature>>()
    @Volatile private var allFeatures = emptyList<Feature>()
    @Volatile private var statuses = emptyMap<String, LayerStatus>()

    fun status(context: Context): List<LayerStatus> { load(context); return sources.mapNotNull { statuses[it.service] } }

    fun nearby(context: Context, lat: Double, lon: Double, radiusMeters: Double): List<Proximity> {
        load(context)
        val latSlack = radiusMeters / 110_540.0
        val lonSlack = radiusMeters / (111_320.0 * kotlin.math.cos(Math.toRadians(lat)).coerceAtLeast(0.1))
        return allFeatures.mapNotNull { feature ->
            if (lat < feature.south - latSlack || lat > feature.north + latSlack ||
                lon < feature.west - lonSlack || lon > feature.east + lonSlack) return@mapNotNull null
            featureProximity(feature, lat, lon).takeIf { it.distanceMeters <= radiusMeters }
        }.sortedBy { it.distanceMeters }
    }

    private fun featureProximity(feature: Feature, lat: Double, lon: Double): Proximity {
        val inside = feature.geometry.count { pointInRing(lat, lon, it) } % 2 == 1
        if (inside) return Proximity(feature, 0.0, LatLon(lat, lon), true)
        val xScale = 6_371_000.0 * Math.PI / 180.0 * kotlin.math.cos(Math.toRadians(lat))
        val yScale = 6_371_000.0 * Math.PI / 180.0
        var bestDistance = Double.MAX_VALUE
        var bestPoint = feature.center
        for (ring in feature.geometry) for (i in ring.indices) {
            val a = ring[i]; val b = ring[(i + 1) % ring.size]
            val ax = (a.lon - lon) * xScale; val ay = (a.lat - lat) * yScale
            val bx = (b.lon - lon) * xScale; val by = (b.lat - lat) * yScale
            val dx = bx - ax; val dy = by - ay
            val length2 = dx * dx + dy * dy
            val t = if (length2 == 0.0) 0.0 else ((-ax * dx - ay * dy) / length2).coerceIn(0.0, 1.0)
            val x = ax + t * dx; val y = ay + t * dy
            val distance = kotlin.math.hypot(x, y)
            if (distance < bestDistance) {
                bestDistance = distance
                bestPoint = LatLon(lat + y / yScale, lon + x / xScale)
            }
        }
        return Proximity(feature, bestDistance, bestPoint, false)
    }

    private fun pointInRing(lat: Double, lon: Double, ring: List<LatLon>): Boolean {
        var inside = false
        var j = ring.lastIndex
        for (i in ring.indices) {
            val a = ring[i]; val b = ring[j]
            if ((a.lat > lat) != (b.lat > lat) && lon < (b.lon - a.lon) * (lat - a.lat) / (b.lat - a.lat) + a.lon)
                inside = !inside
            j = i
        }
        return inside
    }

    suspend fun ensureFresh(context: Context, force: Boolean = false, onProgress: (String) -> Unit = {}) {
        for (source in sources) ensureFresh(context, source, force, onProgress)
    }

    private suspend fun ensureFresh(context: Context, source: Source, force: Boolean, onProgress: (String) -> Unit) {
        load(context)
        val previous = statuses[source.service]
        val now = System.currentTimeMillis()
        if (!force && previous != null && now - previous.updatedAt < REFRESH_MS) return
        val updatePrefs = context.getSharedPreferences("geo_data_updates", Context.MODE_PRIVATE)
        synchronized(lock) {
            if (source.service in loading) return
            val tried = updatePrefs.getLong("onemap_marine_${source.service}_attempt", 0L)
            if (!force && tried > 0 && now - tried < RETRY_MS) return
            updatePrefs.edit().putLong("onemap_marine_${source.service}_attempt", now).apply()
            loading.add(source.service)
        }
        try {
            val rows = withContext(Dispatchers.IO) { download(context, source, onProgress) }
            synchronized(lock) {
                val payload = JSONArray().apply { rows.forEach { put(encode(it)) } }
                val digest = sha256(payload.toString())
                val root = JSONObject().put("version", 1).put("source", "$BASE/${source.service}/FeatureServer/0")
                    .put("category", source.category).put("license", LICENSE)
                    .put("updatedAt", now).put("count", rows.size).put("sha256", digest).put("features", payload)
                writeAtomic(dataFile(context, source), root.toString())
                cache = cache + (source.service to rows)
                allFeatures = cache.values.flatten()
                loadedServices.add(source.service)
                statuses = statuses + (source.service to LayerStatus(source.category, rows.size, now, digest))
            }
            onProgress("${source.category} data saved.")
        } finally { synchronized(lock) { loading.remove(source.service) } }
    }

    private suspend fun download(context: Context, source: Source, onProgress: (String) -> Unit): List<Feature> {
        val endpoint = "$BASE/${source.service}/FeatureServer/0"
        val countRoot = JSONObject(Http.get("$endpoint/query?where=1%3D1&returnCountOnly=true&f=json", connectMs = 15000, readMs = 60000))
        val expected = countRoot.optInt("count", -1)
        require(expected > 0) { "OneMap returned an invalid ${source.category} count." }
        val all = ArrayList<Feature>()
        val stage = stageFile(context, source)
        var offset = readStage(stage, endpoint, all)
        if (offset >= expected && all.size != expected) { stage.delete(); all.clear(); offset = 0 }
        while (all.size < expected) {
            currentCoroutineContext().ensureActive()
            onProgress("${source.category}: ${all.size} of $expected received.")
            val url = "$endpoint/query?where=1%3D1&outFields=${source.fields}&returnGeometry=true&outSR=4326&orderByFields=OBJECTID%20ASC&resultOffset=$offset&resultRecordCount=$PAGE_SIZE&returnZ=false&returnM=false&f=json"
            val root = JSONObject(Http.get(url, connectMs = 15000, readMs = 90000))
            root.optJSONObject("error")?.let { error("OneMap ${source.category} error: ${it.optString("message")}") }
            val features = root.optJSONArray("features") ?: error("OneMap returned no ${source.category} records.")
            for (i in 0 until features.length()) parse(source, features.optJSONObject(i), System.currentTimeMillis())?.let { feature ->
                if (all.none { it.sourceId == feature.sourceId }) all.add(feature)
            }
            if (features.length() == 0) error("OneMap ended before all ${source.category} records were received.")
            offset += features.length()
            writeStage(stage, endpoint, offset, all)
            if (features.length() < PAGE_SIZE && !root.optBoolean("exceededTransferLimit") && all.size < expected)
                error("OneMap returned fewer ${source.category} records than its advertised count.")
        }
        require(all.size == expected) { "OneMap returned ${all.size} of $expected ${source.category} records." }
        require(all.map { it.sourceId }.distinct().size == all.size) { "OneMap returned duplicate ${source.category} identifiers." }
        stage.delete()
        return all
    }

    private fun load(context: Context) {
        sources.forEach { source ->
            if (source.service in cache || !synchronized(lock) {
                    if (source.service in loadedServices || "load:${source.service}" in loading) false
                    else { loading.add("load:${source.service}"); true }
                }) return@forEach
            try {
                val file = dataFile(context, source)
                if (!file.isFile) return@forEach
                val root = JSONObject(file.readText())
                val data = root.optJSONArray("features") ?: error("Missing marine features")
                val digest = root.optString("sha256")
                require(root.optString("source") == "$BASE/${source.service}/FeatureServer/0")
                require(digest == sha256(data.toString()))
                val values = (0 until data.length()).mapNotNull { parseStored(data.optJSONObject(it)) }
                require(values.isNotEmpty() && values.map { it.sourceId }.distinct().size == values.size)
                cache = cache + (source.service to values)
                allFeatures = cache.values.flatten()
                statuses = statuses + (source.service to LayerStatus(source.category, values.size, root.optLong("updatedAt"), digest))
            } catch (_: Exception) {
                // Leave a malformed source layer out of the in-memory index. A later successful update
                // atomically replaces this file; no island, OSM or personal database is touched.
            } finally { synchronized(lock) { loading.remove("load:${source.service}"); loadedServices.add(source.service) } }
        }
    }

    private fun parse(source: Source, item: JSONObject?, updatedAt: Long): Feature? {
        if (item == null) return null
        val attrs = item.optJSONObject("attributes") ?: return null
        val ringsJson = item.optJSONObject("geometry")?.optJSONArray("rings") ?: return null
        val rings = decodeRings(ringsJson)
        if (rings.isEmpty()) return null
        val id = attrs.optLong("OBJECTID", -1).takeIf { it > 0 } ?: return null
        val name = when (source.service) {
            "reef" -> attrs.optString("name").trim()
            "ProtectedArea" -> attrs.optString("Name_Engli").trim()
            else -> ""
        }
        val alternate = if (source.service == "ProtectedArea") attrs.optString("Name_Dhive").trim() else ""
        val atoll = attrs.optString("Atoll").trim()
        val latitude = attrs.optString("Latitude").toDoubleOrNull()
        val longitude = attrs.optString("Longitude").toDoubleOrNull()
        val approximate = latitude == null || longitude == null || latitude !in -90.0..90.0 || longitude !in -180.0..180.0
        val center = if (!approximate) LatLon(latitude!!, longitude!!) else polygonCenter(rings)
        val area = when (source.service) { "reef" -> attrs.optDouble("Areaha", Double.NaN); "lagoon", "ProtectedArea" -> attrs.optDouble("Area_Ha", Double.NaN); else -> Double.NaN }
        val kind = when (source.service) {
            "ProtectedArea" -> listOf(attrs.optString("Category"), attrs.optString("Type")).filter(String::isNotBlank).joinToString(" ").ifBlank { source.category }
            else -> source.category
        }
        return Feature("${source.service}:$id", kind, name, alternate, atoll, center, approximate,
            area.takeIf { it.isFinite() && it > 0 }, rings, updatedAt)
    }

    private fun parseStored(item: JSONObject?): Feature? {
        if (item == null) return null
        val center = item.optJSONArray("center") ?: return null
        val rings = decodeRings(item.optJSONArray("rings") ?: return null)
        if (rings.isEmpty()) return null
        return Feature(item.optString("id"), item.optString("category"), item.optString("name"), item.optString("alternateName"),
            item.optString("atoll"), LatLon(center.optDouble(0), center.optDouble(1)), item.optBoolean("centerApproximate"),
            item.optDouble("areaHectares", Double.NaN).takeIf(Double::isFinite), rings, item.optLong("updatedAt"))
            .takeIf { it.sourceId.isNotBlank() }
    }

    private fun decodeRings(raw: JSONArray): List<List<LatLon>> = (0 until raw.length()).mapNotNull { ringIndex ->
        val ring = raw.optJSONArray(ringIndex) ?: return@mapNotNull null
        (0 until ring.length()).mapNotNull { pointIndex ->
            val pair = ring.optJSONArray(pointIndex) ?: return@mapNotNull null
            if (pair.length() < 2) return@mapNotNull null
            val lon = pair.optDouble(0, Double.NaN); val lat = pair.optDouble(1, Double.NaN)
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) null else LatLon(lat, lon)
        }.takeIf { it.size >= 4 }
    }

    private fun polygonCenter(rings: List<List<LatLon>>): LatLon = rings.maxBy { it.size }.let { ring ->
        LatLon(ring.map { it.lat }.average(), ring.map { it.lon }.average())
    }

    private fun encode(value: Feature) = JSONObject().put("id", value.sourceId).put("category", value.category)
        .put("name", value.name).put("alternateName", value.alternateName).put("atoll", value.atoll)
        .put("center", JSONArray().put(value.center.lat).put(value.center.lon)).put("centerApproximate", value.centerApproximate)
        .put("areaHectares", value.areaHectares ?: JSONObject.NULL).put("updatedAt", value.updatedAt)
        .put("rings", JSONArray().apply { value.geometry.forEach { ring -> put(JSONArray().apply {
            ring.forEach { put(JSONArray().put(it.lon).put(it.lat)) }
        }) } })

    private fun readStage(file: File, endpoint: String, output: MutableList<Feature>): Int {
        if (!file.isFile) return 0
        return runCatching {
            val root = JSONObject(file.readText()); val data = root.getJSONArray("features")
            require(root.optString("source") == endpoint && root.optString("sha256") == sha256(data.toString()))
            val parsed = (0 until data.length()).mapNotNull { parseStored(data.optJSONObject(it)) }
            require(parsed.isNotEmpty() && parsed.map { it.sourceId }.distinct().size == parsed.size)
            val offset = root.optInt("offset", 0); require(offset >= parsed.size)
            output.addAll(parsed); offset
        }.getOrElse { file.delete(); output.clear(); 0 }
    }

    private fun writeStage(file: File, endpoint: String, offset: Int, rows: List<Feature>) {
        val data = JSONArray().apply { rows.forEach { put(encode(it)) } }
        writeAtomic(file, JSONObject().put("version", 1).put("source", endpoint).put("offset", offset)
            .put("sha256", sha256(data.toString())).put("features", data).toString())
    }

    private fun dataFile(context: Context, source: Source) = File(context.filesDir, "onemap_${source.service.lowercase()}.json")
    private fun stageFile(context: Context, source: Source) = File(context.filesDir, "onemap_${source.service.lowercase()}.download.json")
    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun writeAtomic(target: File, text: String) {
        val temp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        try { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }
}
