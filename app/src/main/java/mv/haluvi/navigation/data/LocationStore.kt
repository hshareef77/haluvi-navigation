package mv.haluvi.navigation.data

import android.content.Context
import mv.haluvi.navigation.core.Geo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class Category(val id: String, val name: String)

object Categories {
    val all = listOf(
        Category("none", "None"),
        Category("mosque", "Mosque"),
        Category("shop", "Shop"),
        Category("food", "Restaurant / Cafe"),
        Category("health", "Health"),
        Category("school", "School"),
        Category("ferry", "Ferry / Harbor"),
        Category("bus", "Bus stop"),
        Category("bank", "Bank / ATM"),
        Category("police", "Police"),
        Category("hotel", "Hotel / Guest house"),
        Category("airport", "Airport"),
        Category("other", "Other")
    )

    fun name(id: String?): String = when (id) {
        null, "" -> "None"
        "all" -> "All categories"
        else -> all.firstOrNull { it.id == id }?.name ?: "Other"
    }

    /** Guess a category from a place name / map tag text (used for online results). */
    fun guess(text: String): String {
        val t = text.lowercase()
        fun has(vararg w: String) = w.any { t.contains(it) }
        return when {
            has("airport", "aerodrome", "airfield", "aeroway") -> "airport"
            has("mosque", "masjid", "miskiy", "place_of_worship") -> "mosque"
            has("hospital", "clinic", "health", "pharmacy", "doctor", "dental") -> "health"
            has("school", "college", "kindergarten", "university", "academy") -> "school"
            has("shop", "store", "market", "supermarket", "grocery", "mart") -> "shop"
            has("restaurant", "cafe", "café", "coffee", "food", "bakery", "fast_food") -> "food"
            has("bus stop", "bus station", "bus terminal") -> "bus"
            has("ferry", "harbor", "harbour", "jetty", "pier", "terminal", "port") -> "ferry"
            has("bank", "atm") -> "bank"
            has("police") -> "police"
            has("hotel", "guest house", "guesthouse", "guest_house", "resort", "inn") -> "hotel"
            else -> "other"
        }
    }
}

data class SavedLocation(
    val id: String,
    var name: String,
    var lat: Double,
    var lon: Double,
    var accuracy: Double = 0.0,
    var savedTime: Long = System.currentTimeMillis() / 1000,
    var source: String = SOURCE_MANUAL,
    var categoryId: String = "none",
    var islandKey: String = "",
    var islandName: String = "",
    var address: String = "",
    /** Google place ID for places saved from Google (their position is refreshed every few weeks). */
    var placeId: String = "",
    /** Where you stood on the road in front of the place (saved with "on my left / right"); 0 when not known. */
    var accessLat: Double = 0.0,
    var accessLon: Double = 0.0,
    /** You moved it to this island yourself: automatic re-checks keep it there. */
    var islandFixed: Boolean = false,
    /** Original source metadata retained for imported map records; empty for older/user records. */
    var sourceData: String = ""
) {
    val hasAccess: Boolean get() = accessLat != 0.0 || accessLon != 0.0
    val isDownloadedMapPlace: Boolean get() = source == SOURCE_OSM_MAP
    val categoryName: String get() = Categories.name(categoryId)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("lat", lat).put("lon", lon)
        .put("accuracy", accuracy).put("savedTime", savedTime).put("source", source)
        .put("categoryId", categoryId).put("islandKey", islandKey).put("islandName", islandName)
        .put("address", address).put("placeId", placeId).put("accessLat", accessLat).put("accessLon", accessLon)
        .put("islandFixed", islandFixed).put("sourceData", sourceData)

    companion object {
        const val SOURCE_MANUAL = "manual"
        const val SOURCE_OSM_MAP = "osm_map"
        const val SOURCE_GOOGLE = "google"
        const val SOURCE_OSM_SEARCH = "osm_search"
        /** Bus stops from RTL (Raajje Transport Link), built into the app. */
        const val SOURCE_RTL = "rtl"

        fun newId(): String = "loc_" + UUID.randomUUID().toString().replace("-", "").take(16)

        fun fromJson(o: JSONObject): SavedLocation? {
            if (!o.has("lat") || !o.has("lon")) return null
            return SavedLocation(
                id = o.optString("id").ifBlank { newId() },
                name = o.optString("name", "Location").ifBlank { "Location" },
                lat = o.optDouble("lat"), lon = o.optDouble("lon"),
                accuracy = o.optDouble("accuracy", 0.0),
                savedTime = o.optLong("savedTime", System.currentTimeMillis() / 1000),
                source = o.optString("source", SOURCE_MANUAL),
                categoryId = o.optString("categoryId", "none"),
                islandKey = o.optString("islandKey", ""),
                islandName = o.optString("islandName", ""),
                address = o.optString("address", ""),
                placeId = o.optString("placeId", ""),
                accessLat = o.optDouble("accessLat", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                accessLon = o.optDouble("accessLon", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                islandFixed = o.optBoolean("islandFixed", false),
                sourceData = o.optString("sourceData", "")
            ).takeIf { !it.lat.isNaN() && !it.lon.isNaN() }
        }
    }
}

data class PlaceHit(val loc: SavedLocation, val distance: Double, val bearing: Double)

/** A road or path from the map. [kind] is the OpenStreetMap highway type (residential, footway, ...). */
data class DownloadedRoad(
    val name: String,
    val points: List<DoubleArray>,
    val kind: String = "",
    val oneway: Boolean = false,
    val userNamed: Boolean = false,
    /** A road the user recorded by walking (not on the downloaded map). */
    val recorded: Boolean = false,
    /** OpenStreetMap way ID; zero when the source did not provide one. */
    val osmWayId: Long = 0L,
    /** OSM node IDs in geometry order; verified only when received with this way from OSM. */
    val nodeIds: List<Long> = emptyList(),
    val nodeIdsVerified: Boolean = false,
    /** All source tags are retained so access and pedestrian rules can be applied without guessing. */
    val tags: Map<String, String> = emptyMap()
) {
    fun toJson(): JSONObject {
        val pts = JSONArray().apply { points.forEach { put(JSONArray().put(it[0]).put(it[1])) } }
        return JSONObject().put("name", name).put("points", pts).put("kind", kind).put("oneway", oneway)
            .put("userNamed", userNamed).put("recorded", recorded)
            .put("osmWayId", osmWayId).put("nodeIdsVerified", nodeIdsVerified)
            .put("nodeIds", JSONArray().apply { nodeIds.forEach { put(it) } })
            .put("tags", JSONObject().apply { tags.forEach { (key, value) -> put(key, value) } })
    }

    companion object {
        fun fromJson(o: JSONObject): DownloadedRoad? = runCatching {
            val pts = o.optJSONArray("points") ?: return null
            if (pts.length() !in 2..100_000) return null
            val points = (0 until pts.length()).map { index ->
                val p = pts.getJSONArray(index)
                val lat = p.getDouble(0)
                val lon = p.getDouble(1)
                if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
                doubleArrayOf(lat, lon)
            }
            val nodes = o.optJSONArray("nodeIds") ?: JSONArray()
            val nodeIds = (0 until nodes.length()).map { nodes.optLong(it) }
            val verified = o.optBoolean("nodeIdsVerified", false) && nodeIds.size == points.size && nodeIds.all { it > 0L }
            val tagsJson = o.optJSONObject("tags") ?: JSONObject()
            val tags = buildMap { tagsJson.keys().forEach { key -> put(key, tagsJson.optString(key)) } }
            DownloadedRoad(
                o.optString("name"), points, o.optString("kind"), o.optBoolean("oneway"),
                userNamed = o.optBoolean("userNamed", false), recorded = o.optBoolean("recorded", false),
                osmWayId = o.optLong("osmWayId").coerceAtLeast(0L),
                nodeIds = if (verified) nodeIds else emptyList(),
                nodeIdsVerified = verified,
                tags = tags
            )
        }.getOrNull()
    }
}

/**
 * Saved places (manual extra locations, downloaded OpenStreetMap places, saved online results)
 * and downloaded OpenStreetMap roads (for junction announcements in Explore).
 * Stored as JSON in the app's private files directory.
 */
class LocationStore(private val context: Context, private val islands: IslandRepository) {
    private val file = File(context.filesDir, "locations.json")
    private val roadsDir = File(context.filesDir, "roads").apply { mkdirs() }
    /** The user's own road names, put on top of the downloaded roads whenever they are loaded. */
    val roadNames = RoadNames(File(context.filesDir, "road_names.json"))
    private val _items = ArrayList<SavedLocation>()
    val items: List<SavedLocation> get() = _items

    init { load() }

    @Synchronized
    fun load() {
        _items.clear()
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            // A place keeps its island (also airport islands, resorts and other islands); only places
            // without an island get one here.
            for (i in 0 until arr.length()) SavedLocation.fromJson(arr.getJSONObject(i))?.let { if (it.islandKey.isBlank()) ensureIsland(it); _items.add(it) }
        }
        // Maps installed before and after 3.22 could hold the same map place twice: keep one.
        if (dedupeMapPlacesLocked() > 0) runCatching { save() }
    }

    /** Removes map places (OpenStreetMap) that are the same name at the same spot. Returns how many. */
    @Synchronized
    fun dedupeMapPlaces(): Int = dedupeMapPlacesLocked()

    private fun dedupeMapPlacesLocked(): Int {
        val keep = HashMap<String, SavedLocation>()
        val drop = HashSet<SavedLocation>()
        for (p in _items) {
            if (p.source != SavedLocation.SOURCE_OSM_MAP) continue
            val k = p.name.lowercase() + String.format(java.util.Locale.US, "@%.5f,%.5f", p.lat, p.lon)
            val other = keep[k]
            if (other == null) { keep[k] = p; continue }
            // Keep the one with the stable OpenStreetMap id.
            if (p.id.startsWith("osm:") && !other.id.startsWith("osm:")) { drop.add(other); keep[k] = p } else drop.add(p)
        }
        if (drop.isEmpty()) return 0
        _items.removeAll(drop)
        countsCache = null
        return drop.size
    }

    @Volatile private var countsCache: Map<String, Int>? = null

    /** Number of offline places (saved on the phone) per island key. */
    fun countsByIsland(): Map<String, Int> =
        countsCache ?: synchronized(this) { _items.groupingBy { it.islandKey }.eachCount() }.also { countsCache = it }

    fun offlineCount(islandKey: String): Int = countsByIsland()[islandKey] ?: 0

    @Synchronized
    fun save() {
        countsCache = null
        val arr = JSONArray()
        _items.forEach { arr.put(it.toJson()) }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) { file.writeText(arr.toString()); tmp.delete() }
    }

    /** Picks the island for a place on a landmass shared by joined islands (set by the app). */
    var islandResolver: ((SavedLocation) -> Island?)? = null

    /** Finds any island by key: inhabited, or airport, resort and other islands (set by the app). */
    var knownIsland: ((String) -> Island?)? = null

    fun ensureIsland(loc: SavedLocation) {
        val known = if (loc.islandKey.isBlank()) null else (islands.byKey(loc.islandKey) ?: knownIsland?.invoke(loc.islandKey))
        if (known != null) {
            if (loc.islandName.isBlank()) loc.islandName = known.fullName
            return
        }
        (runCatching { islandResolver?.invoke(loc) }.getOrNull() ?: islands.nearest(loc.lat, loc.lon)?.island)
            ?.let { loc.islandKey = it.key; loc.islandName = it.fullName }
    }

    fun byId(id: String?): SavedLocation? = if (id.isNullOrBlank()) null else _items.firstOrNull { it.id == id }

    /** Finds a stored place that is the same as a new one (same name within 30 m, or any place within 3 m). */
    /**
     * The same place already saved: the same Google place, or exactly the same name within 30 m.
     * Different places at the same spot (shops in one building, hotel room listings) are all kept,
     * because each can be a destination.
     */
    fun findDuplicate(name: String, lat: Double, lon: Double, placeId: String = ""): SavedLocation? = _items.firstOrNull {
        (placeId.isNotBlank() && it.placeId == placeId) ||
            (it.name.equals(name.trim(), ignoreCase = true) && Geo.distance(lat, lon, it.lat, it.lon) <= 30)
    }

    /** Adds a place unless it already exists. Returns true when added. */
    @Synchronized
    fun add(loc: SavedLocation, persist: Boolean = true): Boolean {
        if (findDuplicate(loc.name, loc.lat, loc.lon, loc.placeId) != null) return false
        ensureIsland(loc)
        _items.add(loc)
        if (persist) save()
        return true
    }

    /** Adds an OSM map record by stable element identity, without matching it against personal or Google places. */
    @Synchronized
    fun addDownloadedMapPlace(loc: SavedLocation, persist: Boolean = true): Boolean {
        if (loc.source != SavedLocation.SOURCE_OSM_MAP) return false
        ensureIsland(loc)
        val merged = appendMapPlacesPreservingSources(_items, listOf(loc))
        if (merged.size == _items.size) return false
        _items.add(loc)
        if (persist) save()
        return true
    }

    @Synchronized
    fun update(loc: SavedLocation) {
        ensureIsland(loc)
        save()
    }

    @Synchronized
    fun delete(id: String) {
        _items.removeAll { it.id == id }
        save()
    }

    @Synchronized
    fun deleteDownloadedForIsland(islandKey: String): Int {
        val before = _items.size
        _items.removeAll { it.isDownloadedMapPlace && it.islandKey == islandKey }
        save()
        File(roadsDir, safeName(islandKey) + ".json").delete()
        return before - _items.size
    }

    /** Replaces all places of one built-in source (for example RTL bus stops) with [list]. Returns how many were added. */
    @Synchronized
    fun replaceSource(source: String, list: List<SavedLocation>): Int {
        _items.removeAll { it.source == source }
        var n = 0
        list.forEach { if (findDuplicate(it.name, it.lat, it.lon) == null) { ensureIsland(it); _items.add(it); n++ } }
        save()
        return n
    }

    /** Deletes the places of one source (for example all Google places) on an island. Returns how many. */
    @Synchronized
    fun deleteForIsland(islandKey: String, source: String): Int {
        val before = _items.size
        _items.removeAll { it.islandKey == islandKey && it.source == source }
        save()
        return before - _items.size
    }

    fun countForIsland(islandKey: String, source: String? = null) = _items.count { it.islandKey == islandKey && (source == null || it.source == source) }

    fun countDownloadedForIsland(islandKey: String) = _items.count { it.isDownloadedMapPlace && it.islandKey == islandKey }

    fun nearest(lat: Double, lon: Double, query: String = "", category: String = "all", islandKey: String? = null): List<PlaceHit> {
        val q = query.trim().lowercase()
        return _items.asSequence()
            .filter { category == "all" || it.categoryId == category }
            .filter { islandKey == null || it.islandKey == islandKey }
            .filter { q.isEmpty() || it.name.lowercase().contains(q) || it.categoryName.lowercase().contains(q) || it.islandName.lowercase().contains(q) }
            .map { PlaceHit(it, Geo.distance(lat, lon, it.lat, it.lon), Geo.bearing(lat, lon, it.lat, it.lon)) }
            .sortedBy { it.distance }
            .toList()
    }

    /** Nearby named map/user places, without sorting the entire country for every bus.
     * Bus stops and road records stay separate from the landmark description. */
    @Synchronized
    fun nearestBusLandmark(lat: Double, lon: Double): PlaceHit? = nearbyBusLandmark(_items, lat, lon)

    fun filtered(query: String = "", category: String = "all"): List<SavedLocation> {
        val q = query.trim().lowercase()
        return _items.filter { (category == "all" || it.categoryId == category) && (q.isEmpty() || it.name.lowercase().contains(q) || it.islandName.lowercase().contains(q)) }
            .sortedBy { it.name.lowercase() }
    }

    // ---------------- Roads ----------------

    @Synchronized fun saveRoads(islandKey: String, roads: List<DownloadedRoad>) {
        val arr = JSONArray()
        roads.forEach { r -> arr.put(r.toJson()) }
        val target = File(roadsDir, safeName(islandKey) + ".json")
        val temporary = File.createTempFile("roads-", ".tmp", roadsDir)
        try {
            temporary.writeText(arr.toString())
            java.nio.file.Files.move(temporary.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    /** Add map roads without deleting existing downloaded roads; stable OSM way IDs prevent repeat-download copies. */
    @Synchronized
    fun addDownloadedRoads(islandKey: String, incoming: List<DownloadedRoad>) {
        val existingJson = roadsJson(islandKey)
        val existing = existingJson?.let { arr ->
            (0 until arr.length()).mapNotNull { DownloadedRoad.fromJson(arr.optJSONObject(it) ?: return@mapNotNull null) }
        }.orEmpty()
        saveRoads(islandKey, dedupeRoads(mergeDownloadedRoads(existing, incoming)))
    }

    /** Keys of islands with downloaded roads. */
    fun roadIslandKeys(): List<String> = roadsDir.listFiles()?.filter { it.extension == "json" }?.map { it.nameWithoutExtension }.orEmpty()

    /** The downloaded roads file of an island as stored (without your road names), for backups and sharing. */
    fun roadsJson(islandKey: String): JSONArray? {
        val f = File(roadsDir, safeName(islandKey) + ".json")
        return if (f.exists()) runCatching { JSONArray(f.readText()) }.getOrNull() else null
    }

    /** Restore valid missing ways and topology from older backups. Keep currently installed verified ways. */
    @Synchronized fun importRoadsJson(islandKey: String, arr: JSONArray): Boolean {
        if (islandKey.isBlank() || islandKey.length > 160 || arr.length() > 100_000) return false
        val existing = roadsJson(islandKey)?.let(::readRoads).orEmpty()
        val merged = addBackupRoads(existing, readRoads(arr))
        if (merged == existing) return false
        saveRoads(islandKey, merged)
        return true
    }

    private fun readRoads(arr: JSONArray): List<DownloadedRoad> = (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.let(DownloadedRoad::fromJson)
    }

    fun loadRoads(islandKey: String): List<DownloadedRoad> {
        val f = File(roadsDir, safeName(islandKey) + ".json")
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            dedupeRoads(readRoads(arr))
        }.getOrDefault(emptyList()).let { roadNames.apply(islandKey, it) }
    }

    fun roadCount(islandKey: String): Int = loadRoads(islandKey).size

    private fun safeName(key: String) = key.replace(Regex("[^A-Za-z0-9_-]"), "_")

    // ---------------- Import / export ----------------

    fun exportJson(): String {
        val arr = JSONArray()
        _items.forEach { arr.put(it.toJson()) }
        return JSONObject().put("app", "Haluvi Navigation").put("version", 2).put("locations", arr)
            .put("roadNames", roadNames.exportJson()).toString(2)
    }

    /**
     * Imports either a Haluvi JSON export or the old Lua app file "nav_assistant_locations.txt"
     * (pipe separated: id|name|lat|lon|accuracy|savedTime|road|island|atoll|dist|source|categoryId|...).
     * Returns (added, skipped).
     */
    /** Road names found in the last imported backup file. */
    var lastImportedRoadNames = 0; private set

    @Synchronized
    fun import(text: String): Pair<Int, Int> {
        lastImportedRoadNames = 0
        var added = 0
        var skipped = 0
        val parsed = ArrayList<SavedLocation>()
        val trimmed = text.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val root = if (trimmed.startsWith("{")) JSONObject(trimmed) else null
            val arr = root?.let { it.optJSONArray("locations") ?: JSONArray() } ?: JSONArray(trimmed)
            root?.optJSONArray("roadNames")?.let { lastImportedRoadNames = roadNames.importJson(it) }
            for (i in 0 until arr.length()) SavedLocation.fromJson(arr.getJSONObject(i))?.let { parsed.add(it) }
        } else {
            trimmed.lineSequence().forEach { line ->
                val p = line.split("|").map { unescLegacy(it) }
                if (p.size < 4) return@forEach
                val lat = p[2].toDoubleOrNull() ?: return@forEach
                val lon = p[3].toDoubleOrNull() ?: return@forEach
                val legacySource = p.getOrNull(10).orEmpty()
                val source = when {
                    legacySource == "osm_map" -> SavedLocation.SOURCE_OSM_MAP
                    legacySource.contains("google", true) -> SavedLocation.SOURCE_GOOGLE
                    legacySource.contains("osm", true) || legacySource.contains("openstreet", true) -> SavedLocation.SOURCE_OSM_SEARCH
                    else -> SavedLocation.SOURCE_MANUAL
                }
                val cat = p.getOrNull(11).orEmpty().ifBlank { "none" }
                parsed.add(SavedLocation(
                    id = p[0].ifBlank { SavedLocation.newId() },
                    name = p[1].ifBlank { "Location" },
                    lat = lat, lon = lon,
                    accuracy = p.getOrNull(4)?.toDoubleOrNull() ?: 0.0,
                    savedTime = p.getOrNull(5)?.toLongOrNull() ?: (System.currentTimeMillis() / 1000),
                    source = source,
                    categoryId = if (Categories.all.any { it.id == cat }) cat else "other"
                ))
            }
        }
        for (loc in parsed) {
            if (byId(loc.id) != null || findDuplicate(loc.name, loc.lat, loc.lon, loc.placeId) != null) { skipped++; continue }
            ensureIsland(loc)
            _items.add(loc)
            added++
        }
        if (added > 0) save()
        return added to skipped
    }

    private fun unescLegacy(s: String) = s.replace("%0A", "\n").replace("%7C", "|").replace("%25", "%").trim()
}

/** Keep every existing record intact; only avoid re-adding an OSM element with the same stable ID. */
internal fun appendMapPlacesPreservingSources(
    existing: List<SavedLocation>,
    incoming: List<SavedLocation>
): List<SavedLocation> {
    val result = existing.toMutableList()
    val ids = result.asSequence().filter { it.source == SavedLocation.SOURCE_OSM_MAP }.mapTo(HashSet()) { it.id }
    incoming.forEach { place ->
        if (place.source == SavedLocation.SOURCE_OSM_MAP && ids.add(place.id)) result += place
    }
    return result
}

/** Refresh changed OSM ways in place while retaining any user naming/recording flags. */
internal fun mergeDownloadedRoads(existing: List<DownloadedRoad>, incoming: List<DownloadedRoad>): List<DownloadedRoad> {
    val byId = incoming.filter { it.osmWayId > 0L }.associateBy { it.osmWayId }
    val result = existing.map { old ->
        byId[old.osmWayId]?.takeIf { old.osmWayId > 0L }?.copy(
            userNamed = old.userNamed || byId[old.osmWayId]!!.userNamed,
            recorded = old.recorded || byId[old.osmWayId]!!.recorded
        ) ?: old
    }.toMutableList()
    val existingIds = existing.mapNotNullTo(HashSet()) { it.osmWayId.takeIf { id -> id > 0L } }
    for (road in incoming) {
        if (road.osmWayId > 0L) {
            if (existingIds.add(road.osmWayId)) result += road
        } else if (existing.none { sameGeometry(it.points, road.points) } && result.none { sameGeometry(it.points, road.points) }) {
            result += road
        }
    }
    return result
}

internal fun addBackupRoads(existing: List<DownloadedRoad>, incoming: List<DownloadedRoad>): List<DownloadedRoad> {
    val byId = existing.filter { it.osmWayId > 0L }.associateBy { it.osmWayId }
    val additions = incoming.filter { next ->
        val old = byId[next.osmWayId]
        old == null || (!old.nodeIdsVerified && next.nodeIdsVerified)
    }
    return if (additions.isEmpty()) existing else dedupeRoads(mergeDownloadedRoads(existing, additions))
}

private fun sameGeometry(a: List<DoubleArray>, b: List<DoubleArray>): Boolean {
    fun encode(points: List<DoubleArray>) = points.joinToString(";") {
        (it[0] * 1e7).toLong().toString() + "," + (it[1] * 1e7).toLong().toString()
    }
    return encode(a) == encode(b) || encode(a) == encode(b.asReversed())
}


/**
 * The same road twice (an older copy without its OpenStreetMap id and a newer one with it, from installs before and
 * after 3.22): keep one. Two copies made every point of a road look like an intersection.
 */
internal fun dedupeRoads(list: List<DownloadedRoad>): List<DownloadedRoad> {
    fun key(r: DownloadedRoad): String {
        val f = r.points.joinToString(";") { String.format(java.util.Locale.US, "%.7f,%.7f", it[0], it[1]) }
        val b = r.points.asReversed().joinToString(";") { String.format(java.util.Locale.US, "%.7f,%.7f", it[0], it[1]) }
        return mv.haluvi.navigation.nav.roadLayer(r) + "@" + if (f < b) f else b
    }
    val geometryKeys = list.associateWith(::key)
    val idsByGeometry = list.filter { it.osmWayId > 0L }.groupBy { geometryKeys.getValue(it) }
        .mapValues { (_, roads) -> roads.map { it.osmWayId }.distinct() }
    val best = LinkedHashMap<String, DownloadedRoad>()
    for (r in list) {
        val geometry = geometryKeys.getValue(r)
        val osm = r.osmWayId.takeIf { it > 0L } ?: idsByGeometry[geometry]?.singleOrNull()
        val k = osm?.let { "osm:$it" } ?: geometry
        val old = best[k]
        best[k] = when {
            old == null -> r
            // Prefer the copy with the OpenStreetMap id; keep the user's flags from either copy.
            r.osmWayId > 0L && old.osmWayId <= 0L -> r.copy(userNamed = r.userNamed || old.userNamed, recorded = r.recorded || old.recorded)
            else -> old.copy(userNamed = old.userNamed || r.userNamed, recorded = old.recorded || r.recorded)
        }
    }
    return if (best.size == list.size) list else best.values.toList()
}


/** Closest named landmark within 150 m; route stop selection remains RTL's responsibility. */
internal fun nearbyBusLandmark(places: List<SavedLocation>, lat: Double, lon: Double): PlaceHit? {
    var nearest: SavedLocation? = null
    var distance = 150.0
    for (place in places) {
        if (place.name.isBlank() || place.categoryId == "bus" || place.categoryId == "ferry" || place.categoryId == "road") continue
        if (kotlin.math.abs(place.lat - lat) > 0.0014 || kotlin.math.abs(place.lon - lon) > 0.0014) continue
        val d = Geo.distance(lat, lon, place.lat, place.lon)
        if (d <= distance) { nearest = place; distance = d }
    }
    return nearest?.let { PlaceHit(it, distance, Geo.bearing(lat, lon, it.lat, it.lon)) }
}
