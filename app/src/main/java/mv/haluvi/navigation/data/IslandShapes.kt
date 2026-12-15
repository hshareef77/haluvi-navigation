package mv.haluvi.navigation.data

import android.content.Context
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.core.LatLon
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Island outlines (coastlines) from OpenStreetMap, downloaded once in the app and kept offline.
 *  - Several inhabited islands can share one outline when they are joined (Addu, Hulhumeedhoo).
 *  - Wrong island positions in the built-in data are corrected from the matched outline.
 *  - Other named islands (resorts, airports, uninhabited) are kept as extra islands.
 */
class IslandShapes(private val context: Context, private val islands: IslandRepository) {
    private val file = File(context.filesDir, "island_shapes.json")

    @Volatile private var rings: Map<String, List<LatLon>> = emptyMap()
    @Volatile private var islandRing: Map<String, String> = emptyMap()
    @Volatile var extras: List<Island> = emptyList()
        private set(value) { field = withBuiltinExtras(value); IslandOverrides.apply(field) }

    /**
     * Islands the map joins to a neighbour but that are their own island: Hulhulé (Velana International
     * Airport) is joined to Hulhumalé by reclaimed land, so it shares Hulhumalé's outline and is split from it
     * like other joined islands.
     */
    private fun withBuiltinExtras(list: List<Island>): List<Island> {
        val ring = islandRing[HULHUMALE] ?: return list
        var out = list
        if (out.none { it.key == HULHULE }) {
            out = out + Island(-1, -1, "Hulhulé", 4.1918, 73.5291).also { it.key = HULHULE; it.type = "airport" }
        }
        if (islandRing[HULHULE] == null) islandRing = islandRing + (HULHULE to ring)
        out.forEach { i -> BUILTIN_AIRPORT_NAMES[i.key]?.let { if (i.airportName.isBlank()) i.airportName = it } }
        return out
    }
    @Volatile private var osmNames: Map<String, String> = emptyMap()
    /** How each inhabited island was matched: "name", "inside" or "position". */
    @Volatile private var methods: Map<String, String> = emptyMap()
    /** Corrected positions (middle of the matched outline) for islands whose built-in position was wrong. */
    @Volatile private var corrected: Map<String, LatLon> = emptyMap()
    @Volatile private var correctedBy: Map<String, Double> = emptyMap()
    @Volatile private var warnings: Map<String, String> = emptyMap()
    @Volatile var atollsDone: Set<String> = emptySet(); private set
    @Volatile var notOnMap: Set<String> = emptySet(); private set
    /** Inhabited islands that also have an airport (e.g. Hanimaadhoo). */
    @Volatile var airportIslands: Set<String> = emptySet(); private set
    /** File format: 4 = matched with the 2.5 rules. Older downloads are done again. */
    @Volatile var formatVersion: Int = 0; private set

    /** Built-in positions, kept so corrections can be re-applied or undone. */
    private val original: Map<String, LatLon> = islands.allIslands.associate { it.key to LatLon(it.lat, it.lon) }

    init { load(); mergeBuiltin(); extras = extras; applyCorrections() }

    val count: Int get() = islands.allIslands.count { has(it.key) }
    val isEmpty: Boolean get() = islandRing.isEmpty()
    fun has(key: String) = islandRing.containsKey(key)
    fun ringId(key: String): String? = islandRing[key]
    fun ring(key: String): List<LatLon>? = islandRing[key]?.let { rings[it] }
    fun osmName(key: String): String? = osmNames[key]
    fun method(key: String): String? = methods[key]
    fun correction(key: String): Double? = correctedBy[key]
    fun warning(key: String): String? = warnings[key]
    fun originalPosition(key: String): LatLon? = original[key]

    // ------------------------------------------------------------------ storage

    @Synchronized
    fun load() {
        if (!file.exists()) return
        runCatching {
            val o = JSONObject(file.readText())
            val r = HashMap<String, List<LatLon>>()
            val ir = HashMap<String, String>()
            if (!o.has("v")) {
                o.keys().forEach { k -> r[k] = readRing(o.getJSONArray(k)); ir[k] = k }
                rings = r; islandRing = ir; formatVersion = 1
                return@runCatching
            }
            formatVersion = o.optInt("v", 2)
            if (formatVersion >= 3) {
                val rj = o.getJSONObject("rings"); rj.keys().forEach { k -> r[k] = readRing(rj.getJSONArray(k)) }
                val ij = o.getJSONObject("islandRing"); ij.keys().forEach { k -> ir[k] = ij.getString(k) }
            } else {
                val sh = o.getJSONObject("shapes"); sh.keys().forEach { k -> r[k] = readRing(sh.getJSONArray(k)); ir[k] = k }
            }
            val ex = ArrayList<Island>()
            o.optJSONArray("extras")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    val key = e.getString("key")
                    // "Inhabited" comes only from the official list; older files could mark extras as inhabited.
                    val t = e.optString("type", "island").let { if (it == "inhabited") "island" else it }
                    ex.add(extraIsland(key, e.getString("name"), e.getDouble("lat"), e.getDouble("lon"), t))
                    if (!ir.containsKey(key) && r.containsKey(key)) ir[key] = key
                }
            }
            rings = r; islandRing = ir; extras = ex
            osmNames = readMap(o.optJSONObject("osmNames"))
            methods = readMap(o.optJSONObject("methods"))
            warnings = readMap(o.optJSONObject("warnings"))
            val c = HashMap<String, LatLon>(); val cb = HashMap<String, Double>()
            o.optJSONObject("corrected")?.let { cj -> cj.keys().forEach { k -> val a = cj.getJSONArray(k); c[k] = LatLon(a.getDouble(0), a.getDouble(1)); cb[k] = a.optDouble(2, 0.0) } }
            corrected = c; correctedBy = cb
            atollsDone = jsonSet(o.optJSONArray("atollsDone"))
            notOnMap = jsonSet(o.optJSONArray("notOnMap"))
            airportIslands = jsonSet(o.optJSONArray("airportIslands"))
        }
        // Outlines made with older rules keep working, but every atoll is marked for update.
        if (formatVersion in 1..4) atollsDone = emptySet()
        removeDuplicateExtras()
    }

    /**
     * Removes "other islands" that are really an inhabited island (same land). Downloads of one atoll
     * also see the neighbouring atoll, so this compares against ALL inhabited islands.
     */
    @Synchronized
    private fun removeDuplicateExtras() {
        if (extras.isEmpty()) return
        val inhabitedRings = islands.allIslands.mapNotNull { ring(it.key) }.distinct()
        val keep = extras.filter { e ->
            val r = rings[e.key] ?: return@filter true
            val c = centroid(r)
            val sameLand = inhabitedRings.any { u -> pointInRing(c.lat, c.lon, u) || centroid(u).let { cu -> pointInRing(cu.lat, cu.lon, r) } } ||
                islands.allIslands.any { pointInRing(it.lat, it.lon, r) }
            !sameLand
        }
        if (keep.size == extras.size) return
        val removed = extras.filter { e -> keep.none { it.key == e.key } }.map { it.key }.toSet()
        val r2 = HashMap(rings); val ir2 = HashMap(islandRing)
        removed.forEach { r2.remove(it); ir2.remove(it) }
        rings = r2; islandRing = ir2; extras = keep
        if (file.exists() && formatVersion >= 3) runCatching { save() }
    }

    /**
     * The app ships with outlines for all inhabited islands (from OpenStreetMap, checked with the island
     * reports). New users get them at once without downloading; missing islands are filled in for everyone.
     * Downloads made with older rules (before 2.6) are replaced by the built-in outlines.
     */
    @Synchronized
    private fun mergeBuiltin() {
        val o = runCatching { JSONObject(context.assets.open("island_outlines_builtin.json").bufferedReader().use { it.readText() }) }.getOrNull() ?: return
        val replaceAll = formatVersion in 0..4
        val bRings = HashMap<String, List<LatLon>>()
        o.getJSONObject("rings").let { rj -> rj.keys().forEach { k -> bRings["b:$k"] = readRing(rj.getJSONArray(k)) } }
        val bIsland = HashMap<String, String>()
        o.getJSONObject("islandRing").let { ij -> ij.keys().forEach { k -> bIsland[k] = "b:" + ij.getString(k) } }
        val bNames = readMap(o.optJSONObject("osmNames")); val bMethods = readMap(o.optJSONObject("methods")); val bWarn = readMap(o.optJSONObject("warnings"))

        val r = HashMap<String, List<LatLon>>(); if (!replaceAll) r.putAll(rings)
        val ir = HashMap<String, String>(); if (!replaceAll) ir.putAll(islandRing)
        val names = HashMap<String, String>(); if (!replaceAll) names.putAll(osmNames)
        val meth = HashMap<String, String>(); if (!replaceAll) meth.putAll(methods)
        val warn = HashMap<String, String>(); if (!replaceAll) warn.putAll(warnings)
        var added = 0
        for (isl in islands.allIslands) {
            if (ir.containsKey(isl.key)) continue
            val rid = bIsland[isl.key] ?: continue
            val ring = bRings[rid] ?: continue
            r[rid] = ring; ir[isl.key] = rid; added++
            bNames[isl.key]?.let { names[isl.key] = it }; bMethods[isl.key]?.let { meth[isl.key] = it }; bWarn[isl.key]?.let { warn[isl.key] = it }
        }
        val ex = ArrayList<Island>(); if (!replaceAll) ex.addAll(extras)
        o.optJSONArray("extras")?.let { arr ->
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                val key = e.getString("key")
                if (ex.any { it.key == key || (it.name.equals(e.getString("name"), true) && Geo.distance(it.lat, it.lon, e.getDouble("lat"), e.getDouble("lon")) < 3000) }) continue
                val ring = bRings["b:$key"] ?: continue
                r[key] = ring; ir[key] = key
                ex.add(extraIsland(key, e.getString("name"), e.getDouble("lat"), e.getDouble("lon"), e.optString("type", "island")))
                added++
            }
        }
        if (added == 0 && !replaceAll) return
        rings = r; islandRing = ir; osmNames = names; methods = meth; warnings = warn; extras = ex
        if (replaceAll) { corrected = emptyMap(); correctedBy = emptyMap() }
        // An atoll counts as done when all its islands have an outline.
        atollsDone = (if (replaceAll) emptySet() else atollsDone) + islands.atolls.filter { a -> a.islands.all { ir.containsKey(it.key) } }.map { it.code }
        airportIslands = airportIslands + jsonSet(o.optJSONArray("airportIslands"))
        formatVersion = 5
        removeDuplicateExtras()
        runCatching { save() }
    }

    /** All airport islands: other islands typed airport, and inhabited islands with an airport. */
    fun airports(): List<Island> = extras.filter { it.type == "airport" } + islands.allIslands.filter { it.hasAirport }

    private fun readRing(arr: JSONArray): List<LatLon> = (0 until arr.length()).map { i -> val p = arr.getJSONArray(i); LatLon(p.getDouble(0), p.getDouble(1)) }
    private fun readMap(o: JSONObject?): Map<String, String> { val m = HashMap<String, String>(); o?.keys()?.forEach { k -> m[k] = o.getString(k) }; return m }
    private fun jsonSet(a: JSONArray?): Set<String> = if (a == null) emptySet() else (0 until a.length()).map { a.getString(it) }.toSet()
    private fun toJson(m: Map<String, String>): JSONObject { val o = JSONObject(); m.forEach { (k, v) -> o.put(k, v) }; return o }

    private fun extraIsland(key: String, name: String, lat: Double, lon: Double, type: String): Island =
        Island(-1, -1, correctedExtraIslandName(key, name), lat, lon).also { it.key = key; it.type = type }

    /** Moves islands with a corrected position to the middle of their real outline. */
    private fun applyCorrections() {
        // An island joined to an airport island (Hulhumale to Hulhule) does not have the airport itself.
        val airportRings = extras.filter { it.type == "airport" }.mapNotNull { islandRing[it.key] }.toSet()
        for (isl in islands.allIslands) {
            isl.hasAirport = (isl.key in airportIslands || isl.key in KNOWN_AIRPORT_ISLANDS) && islandRing[isl.key] !in airportRings
            val c = corrected[isl.key] ?: original[isl.key] ?: continue
            isl.lat = c.lat; isl.lon = c.lon
        }
        IslandOverrides.apply(islands.allIslands)
    }

    /** Result of matching one atoll. */
    class AtollData(
        val code: String,
        val islandKeys: Set<String>,
        /** ringId -> ring, for rings used by the atoll's inhabited islands. */
        val rings: Map<String, List<LatLon>>,
        val islandRing: Map<String, String>,
        val osmNames: Map<String, String>,
        val methods: Map<String, String>,
        val corrected: Map<String, Pair<LatLon, Double>>,
        val warnings: Map<String, String>,
        val missing: Set<String>,
        /** Other named islands: name, type, ring. */
        val others: List<Triple<String, String, List<LatLon>>>,
        /** Inhabited islands of the atoll that have an airport. */
        val airportIslands: Set<String> = emptySet()
    )

    @Synchronized
    fun putAtoll(d: AtollData) {
        val r = HashMap(rings); val ir = HashMap(islandRing)
        val names = HashMap(osmNames); val meth = HashMap(methods); val warn = HashMap(warnings)
        val c = HashMap(corrected); val cb = HashMap(correctedBy)
        // Replace the atoll's old data.
        for (k in d.islandKeys) {
            ir.remove(k)?.let { old -> if (ir.values.none { it == old }) r.remove(old) }
            names.remove(k); meth.remove(k); warn.remove(k); c.remove(k); cb.remove(k)
        }
        r.putAll(d.rings); ir.putAll(d.islandRing); names.putAll(d.osmNames); meth.putAll(d.methods); warn.putAll(d.warnings)
        d.corrected.forEach { (k, v) -> c[k] = v.first; cb[k] = v.second }
        val ex = extras.toMutableList()
        for ((name, type, ring) in d.others) {
            val ct = centroid(ring)
            val key = "osm:" + name + "@" + String.format(Locale.US, "%.3f,%.3f", ct.lat, ct.lon)
            ex.removeAll { it.key == key }
            ex.add(extraIsland(key, name, ct.lat, ct.lon, type))
            r[key] = ring; ir[key] = key
        }
        rings = r; islandRing = ir; osmNames = names; methods = meth; warnings = warn; corrected = c; correctedBy = cb; extras = ex
        atollsDone = atollsDone + d.code
        notOnMap = (notOnMap - d.islandKeys) + d.missing
        airportIslands = (airportIslands - d.islandKeys) + d.airportIslands
        formatVersion = 5
        applyCorrections()
        removeDuplicateExtras()
        save()
    }

    /** Forgets everything so a full download starts clean. */
    @Synchronized
    fun clear() {
        rings = emptyMap(); islandRing = emptyMap(); extras = emptyList(); osmNames = emptyMap(); methods = emptyMap()
        corrected = emptyMap(); correctedBy = emptyMap(); warnings = emptyMap(); atollsDone = emptySet(); notOnMap = emptySet(); airportIslands = emptySet()
        formatVersion = 0
        applyCorrections()
        file.delete()
    }

    private fun save() {
        val o = JSONObject().put("v", 5)
        val rj = JSONObject()
        rings.forEach { (k, pts) -> val arr = JSONArray(); pts.forEach { arr.put(JSONArray().put(round6(it.lat)).put(round6(it.lon))) }; rj.put(k, arr) }
        o.put("rings", rj)
        o.put("islandRing", toJson(islandRing))
        val ex = JSONArray()
        extras.forEach { ex.put(JSONObject().put("key", it.key).put("name", it.name).put("lat", it.lat).put("lon", it.lon).put("type", it.type)) }
        o.put("extras", ex)
        o.put("osmNames", toJson(osmNames))
        o.put("methods", toJson(methods))
        o.put("warnings", toJson(warnings))
        val cj = JSONObject()
        corrected.forEach { (k, v) -> cj.put(k, JSONArray().put(round6(v.lat)).put(round6(v.lon)).put(correctedBy[k] ?: 0.0)) }
        o.put("corrected", cj)
        o.put("atollsDone", JSONArray(atollsDone.toList()))
        o.put("notOnMap", JSONArray(notOnMap.toList()))
        o.put("airportIslands", JSONArray(airportIslands.toList()))
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(file)) { file.writeText(o.toString()); tmp.delete() }
    }

    fun exportText(): String = if (file.exists()) file.readText() else "{}"

    private fun round6(v: Double) = Math.round(v * 1e6) / 1e6

    // ------------------------------------------------------------------ geometry queries

    fun inside(key: String, lat: Double, lon: Double): Boolean {
        val ring = ring(key) ?: return false
        return pointInRing(lat, lon, ring)
    }

    /** Metres from a point to an island's shore (0 on the island). Without an outline: centre distance minus 300 m. */
    fun shoreDistance(island: Island, lat: Double, lon: Double): Double {
        val ring = ring(island.key)
        if (ring == null || ring.size < 3) return maxOf(0.0, Geo.distance(lat, lon, island.lat, island.lon) - 300.0)
        if (pointInRing(lat, lon, ring)) return 0.0
        return Geo.distanceToPolyline(lat, lon, ring + ring.first())
    }

    data class ShoreHit(val island: Island, val shore: Double, val centre: Double)

    /**
     * Islands (inhabited and other named) whose centre is within [maxCentre] metres, nearest shore first.
     * Islands joined into one landmass are reported once: the one whose centre is nearest.
     */
    /**
     * Chooses among islands sharing one outline (joined by land) which one a position belongs to.
     * Set by the app (address and dividing-line logic); without it the nearest island centre decides.
     */
    var joinedResolver: ((group: List<Island>, lat: Double, lon: Double) -> Island)? = null

    fun nearby(lat: Double, lon: Double, maxCentre: Double = 20_000.0, resolve: Boolean = true): List<ShoreHit> {
        val all = ArrayList<ShoreHit>()
        islands.within(lat, lon, maxCentre).forEach { all.add(ShoreHit(it.island, shoreDistance(it.island, lat, lon), it.distance)) }
        for (e in extras) {
            val c = Geo.distance(lat, lon, e.lat, e.lon)
            if (c <= maxCentre) all.add(ShoreHit(e, shoreDistance(e, lat, lon), c))
        }
        val byGroup = LinkedHashMap<String, MutableList<ShoreHit>>()
        for (h in all) byGroup.getOrPut(ringId(h.island.key) ?: ("centre:" + h.island.key)) { ArrayList() }.add(h)
        val r = joinedResolver
        return byGroup.values.map { hits ->
            if (hits.size > 1 && resolve && r != null) {
                val chosen = runCatching { r(hits.map { it.island }, lat, lon) }.getOrNull()
                hits.firstOrNull { it.island.key == chosen?.key } ?: hits.minByOrNull { it.centre }!!
            } else hits.minByOrNull { it.centre }!!
        }.sortedBy { it.shore }
    }

    /** The island you are on (inside its outline), or null. */
    fun islandAt(lat: Double, lon: Double): Island? {
        // Official OneMap names and polygons are a separate identification signal. Resolve its
        // name against the app's current island list, then retain OSM/manual data as fallback.
        val official = OneMapIslandLayer.officialAt(context, lat, lon)
        if (official != null) {
            val officialName = normalizeName(official.name)
            (islands.allIslands + extras).asSequence().filter {
                normalizeName(it.name) == officialName || normalizeName(it.originalName) == officialName
            }.map { it to Geo.distance(it.lat, it.lon, official.center.lat, official.center.lon) }
                .filter { (_, distance) -> distance <= 5000 }
                .minByOrNull { it.second }?.let { return it.first }
        }
        return nearby(lat, lon, 15_000.0).filter { it.shore == 0.0 && has(it.island.key) }
            .minByOrNull { it.centre }?.island
    }

    /** Search inhabited and other named islands by name (understands Dhivehi spelling differences). */
    fun search(query: String): List<Island> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val nq = normalizeName(q)
        return (islands.allIslands + extras).filter {
            it.name.lowercase().contains(q) || it.originalName.lowercase().contains(q) || it.fullName.lowercase().contains(q) ||
                (nq.length >= 3 && (normalizeName(it.name).contains(nq) || normalizeName(it.originalName).contains(nq)))
        }
    }

    companion object {
        /** Inhabited islands with an airport (local knowledge; map data may miss some). */
        const val HULHUMALE = "K:Hulhumale'"
        const val HULHULE = "K:Hulhule'"
        /** Airport names for announcements ("Hulhulé, Velana International Airport"); can be changed per island. */
        val BUILTIN_AIRPORT_NAMES = mapOf(HULHULE to "Velana International Airport")
        val KNOWN_AIRPORT_ISLANDS = setOf("HDh:Hanimadhoo", "Dh:Kudahuvadhoo", "Th:Thimarafushi", "Gn:Fuvahmulah", "B:Dharavandhoo", "ADh:Maamigili")

        /**
         * Normalizes Dhivehi island-name spellings so variants match:
         * Dhidhoo / Dhidhdhoo, Kurinbee / Kurinbi, Kimbidhoo / Kinbidhoo, Hon'daidhoo, Male' / Malé.
         */
        private val NON_LETTERS = Regex("[^a-z]")
        private val normCache = java.util.concurrent.ConcurrentHashMap<String, String>()

        fun normalizeName(name: String): String {
            normCache[name]?.let { return it }
            val r = normalizeNow(name)
            if (normCache.size > 60_000) normCache.clear()
            normCache[name] = r
            return r
        }

        private fun normalizeNow(name: String): String {
            var s = java.text.Normalizer.normalize(name.lowercase(), java.text.Normalizer.Form.NFD).replace(NON_LETTERS, "")
            s = s.replace("ee", "i").replace("mb", "nb").replace("aa", "a").replace("oa", "o").replace("h", "")
            val sb = StringBuilder()
            for (ch in s) if (sb.isEmpty() || sb.last() != ch) sb.append(ch)
            return sb.toString()
        }

        /** Same island name allowing Dhivehi spelling variants (but "Dhidhoo" is not "Dhidhoo Finolhu"). */
        fun sameName(a: String, b: String): Boolean {
            if (a.isBlank() || b.isBlank()) return false
            val x = normalizeName(a); val y = normalizeName(b)
            if (x == y) return true
            if (x.length < 5 || y.length < 5) return false
            return editDistance(x, y) <= 1
        }

        private fun editDistance(a: String, b: String): Int {
            if (kotlin.math.abs(a.length - b.length) > 1) return 2
            val dp = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                var prev = dp[0]; dp[0] = i
                for (j in 1..b.length) {
                    val tmp = dp[j]
                    dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                    prev = tmp
                }
            }
            return dp[b.length]
        }

        fun pointInRing(lat: Double, lon: Double, ring: List<LatLon>): Boolean {
            var inside = false
            var j = ring.size - 1
            for (i in ring.indices) {
                val a = ring[i]; val b = ring[j]
                if ((a.lat > lat) != (b.lat > lat) && lon < (b.lon - a.lon) * (lat - a.lat) / (b.lat - a.lat) + a.lon) inside = !inside
                j = i
            }
            return inside
        }

        /** Douglas-Peucker simplification with a tolerance in metres. */
        fun simplify(points: List<LatLon>, toleranceM: Double): List<LatLon> {
            if (points.size < 4) return points
            val keep = BooleanArray(points.size)
            keep[0] = true; keep[points.size - 1] = true
            val stack = ArrayDeque<Pair<Int, Int>>()
            stack.addLast(0 to points.size - 1)
            while (stack.isNotEmpty()) {
                val (s, e) = stack.removeLast()
                var maxD = 0.0; var idx = -1
                for (i in s + 1 until e) {
                    val d = Geo.distanceToSegment(points[i].lat, points[i].lon, points[s].lat, points[s].lon, points[e].lat, points[e].lon)
                    if (d > maxD) { maxD = d; idx = i }
                }
                if (idx >= 0 && maxD > toleranceM) { keep[idx] = true; stack.addLast(s to idx); stack.addLast(idx to e) }
            }
            return points.filterIndexed { i, _ -> keep[i] }
        }

        fun area(ring: List<LatLon>): Double {
            if (ring.size < 3) return 0.0
            val k = cos(Math.toRadians(ring[0].lat)) * 111_320.0
            var s = 0.0
            for (i in ring.indices) {
                val a = ring[i]; val b = ring[(i + 1) % ring.size]
                s += (a.lon * k) * (b.lat * 110_540.0) - (b.lon * k) * (a.lat * 110_540.0)
            }
            return kotlin.math.abs(s) / 2
        }

        fun radius(ring: List<LatLon>): Double = sqrt(area(ring) / Math.PI)

        fun centroid(ring: List<LatLon>): LatLon = LatLon(ring.sumOf { it.lat } / ring.size, ring.sumOf { it.lon } / ring.size)
    }
}

/** OneMap Laamu feature 706 contains the legacy outline centre. Keep the key used by saved data. */
internal fun correctedExtraIslandName(key: String, name: String): String =
    if (key == "osm:Kaadedhdhoo@1.859,73.522" && name.equals("Kaadedhdhoo", ignoreCase = true)) "Kadhdhoo" else name
