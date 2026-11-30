package mv.haluvi.navigation.nav

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.Categories
import mv.haluvi.navigation.data.DownloadedRoad
import mv.haluvi.navigation.data.IslandRepository
import mv.haluvi.navigation.data.LocationStore
import mv.haluvi.navigation.data.SavedLocation
import mv.haluvi.navigation.data.Settings
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.feedback.Speaker
import mv.haluvi.navigation.net.GoogleMaps
import mv.haluvi.navigation.sensors.Fix
import mv.haluvi.navigation.sensors.LocationTracker
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * Explore: speaks only three things, and only when it is sure.
 *  1. Your road ("On Majeedhee Magu.")
 *  2. Intersections on your road ("Intersection with Chandhanee Magu, 30 meters.")
 *  3. Important places as you pass ("Pharmacy, on your right, 20 meters.")
 *
 * Reliability rules:
 *  - Uses only fresh, accurate GPS. When GPS is weak it says once "Explore paused" and stays quiet.
 *  - Left/right comes from your walking direction (GPS movement), never from a phone in a pocket.
 *  - Road comes from downloaded map roads when available (matched to the road line and your direction),
 *    otherwise from Google, and must be confirmed twice before it is spoken.
 *  - Intersections only on the road you are on (needs downloaded island map data).
 *  - Each place is spoken once; important places first; it never talks over a navigation turn.
 */
class ExploreEngine(
    private val context: Context,
    private val settings: Settings,
    private val islands: IslandRepository,
    private val store: LocationStore,
    private val location: LocationTracker,
    private val speaker: Speaker,
    private val google: GoogleMaps,
    private val nav: NavigationEngine
) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val now: Long get() = SystemClock.elapsedRealtime()

    var active = false; private set
    var paused = false; private set
    var statusText = "Explore is off."; private set
    var roadText = ""; private set
    var lastSpoken = ""; private set
    var hasMapRoads = false; private set
    /** True once the roads of your island were looked up (so "no roads" is only said when it is true). */
    var roadsChecked = false; private set
    /** Set by AppGraph: true when the position is on the sea (island announcements take over). */
    var atSea: (Fix) -> Boolean = { false }

    // Recent good positions (for matching the track to a Google road)
    private val track = ArrayList<mv.haluvi.navigation.core.LatLon>()

    // GPS gate
    private var goodCount = 0
    private var badSinceMs = 0L

    // Road
    private var confirmedRoad = ""
    private var candidateRoad = ""
    private var candidateCount = 0
    private var roadBusy = false
    private var roadLastMs = 0L
    private var roadLat = 0.0
    private var roadLon = 0.0
    private var currentRoadIndex = -1

    // Roads / junctions cache for the current island
    private var roadsIslandKey = ""
    private var roads: List<DownloadedRoad> = emptyList()
    private var junctions: List<Junction> = emptyList()
    private val spokenJunctions = HashMap<String, Long>()

    // Places
    private var googlePlaces: List<PlaceCandidate> = emptyList()
    private var googleBusy = false
    private var googleLastMs = 0L
    private var googleLat = 0.0
    private var googleLon = 0.0
    private val spokenPlaces = HashMap<String, Long>()
    private var lastSpeakMs = 0L

    private data class Junction(val key: String, val lat: Double, val lon: Double, val roadIdx: Set<Int>)
    private data class PlaceCandidate(val name: String, val lat: Double, val lon: Double, val categoryId: String, val saved: Boolean) {
        val key: String get() = name.lowercase() + "@" + String.format(Locale.US, "%.4f,%.4f", lat, lon)
    }

    private val loop = object : Runnable {
        override fun run() {
            if (!active) return
            runCatching { step() }
            main.postDelayed(this, 1500)
        }
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyChanged() { listeners.forEach { runCatching { it() } } }

    fun start() {
        if (active) return
        active = true; paused = false
        goodCount = 0; badSinceMs = 0
        confirmedRoad = ""; candidateRoad = ""; candidateCount = 0; currentRoadIndex = -1; roadsChecked = false; roadsIslandKey = ""
        spokenPlaces.clear(); spokenJunctions.clear(); googlePlaces = emptyList(); googleLastMs = 0
        roadText = ""; lastSpoken = ""
        statusText = "Explore is on. Waiting for good GPS."
        NavigationService.ensureRunning(context)
        speaker.speak("Explore on.")
        main.removeCallbacks(loop)
        main.post(loop)
        notifyChanged()
    }

    fun stop(silent: Boolean = false) {
        if (!active) return
        active = false
        main.removeCallbacks(loop)
        statusText = "Explore is off."
        roadText = ""
        if (!silent) speaker.speak("Explore off.")
        NavigationService.updateOrStop(context)
        notifyChanged()
    }

    fun toggle() { if (active) stop() else start() }

    // ------------------------------------------------------------------

    private fun step() {
        val f = location.fix
        val driving = settings.travelMode == TravelMode.DRIVING
        val good = f != null && f.ageMs <= 6000 && f.accuracy <= (if (driving) 30.0 else 25.0)
        if (!good) {
            goodCount = 0
            if (badSinceMs == 0L) badSinceMs = now
            if (!paused && now - badSinceMs >= 8000) {
                paused = true
                statusText = "GPS is weak. Explore paused."
                say("GPS is weak. Explore paused.", force = true)
            } else if (!paused) {
                statusText = "Waiting for good GPS."
            }
            notifyChanged()
            return
        }
        badSinceMs = 0
        goodCount++
        f?.let { track.add(mv.haluvi.navigation.core.LatLon(it.lat, it.lon)); if (track.size > 5) track.removeAt(0) }
        if (paused) {
            if (goodCount < 2) return
            paused = false
            say("GPS good. Explore on.", force = true)
        }
        f!!
        if (atSea(f)) {
            // On a ferry or boat: roads and shop announcements make no sense; island announcements run instead.
            statusText = "At sea. Island announcements are on."
            roadText = ""
            notifyChanged()
            return
        }
        loadRoadsFor(f)
        val moving = (f.speedMps ?: 0.0) >= 0.5 && f.bearing != null
        statusText = if (moving) "Exploring." else "Exploring. Start walking to hear places on your left and right."

        // One announcement per step, in priority order: road > intersection > place.
        val spokeRoad = checkRoad(f, moving)
        if (!spokeRoad && moving) {
            val spokeJunction = checkJunction(f)
            if (!spokeJunction) checkPlaces(f)
        }
        if (moving) fetchGooglePlaces(f)
        notifyChanged()
    }

    private fun say(text: String, force: Boolean = false): Boolean {
        if (!force) {
            if (nav.imminentManeuver()) return false
            if (mv.haluvi.navigation.AppGraph.routeTrip.quietForExplore()) return false
            if (now - lastSpeakMs < 1800) return false
        }
        lastSpeakMs = now
        lastSpoken = text
        // Never cut off a navigation or ride announcement.
        speaker.speak(text, flush = false)
        return true
    }

    // ---------------- roads ----------------

    private var roadsVersion = -1

    private fun loadRoadsFor(f: Fix) {
        val key = islands.nearest(f.lat, f.lon)?.island?.key ?: return
        if (key == roadsIslandKey && roadsVersion == RoadDetector.version) return
        roadsIslandKey = key; roadsVersion = RoadDetector.version
        roads = store.loadRoads(key)
        hasMapRoads = roads.isNotEmpty()
        roadsChecked = true
        currentRoadIndex = -1
        spokenJunctions.clear()
        // Junctions: points shared by two or more roads (OpenStreetMap roads share a node at real intersections).
        val nodes = HashMap<String, Pair<DoubleArray, MutableSet<Int>>>()
        roads.forEachIndexed { ri, r ->
            r.points.forEach { p ->
                val k = String.format(Locale.US, "%.6f,%.6f", p[0], p[1])
                nodes.getOrPut(k) { p to HashSet() }.second.add(ri)
            }
        }
        junctions = nodes.filter { it.value.second.size >= 2 }.map { (k, v) -> Junction(k, v.first[0], v.first[1], v.second) }
    }

    /** Matches the position to a downloaded road: close to the line and, when moving, along your direction. */
    private fun snapToRoad(f: Fix, moving: Boolean): Pair<Int, Double>? {
        if (roads.isEmpty()) return null
        // Poor accuracy widens the search only to a practical ceiling. It must not make a
        // distant parallel road a more attractive match simply because the error radius grew.
        val maxD = maxOf(12.0, minOf(35.0, f.accuracy * 1.5))
        var best = -1
        var bestScore = Double.MAX_VALUE
        var bestD = 0.0
        roads.forEachIndexed { ri, r ->
            for (i in 0 until r.points.size - 1) {
                val a = r.points[i]; val b = r.points[i + 1]
                val d = Geo.distanceToSegment(f.lat, f.lon, a[0], a[1], b[0], b[1])
                if (d > maxD) continue
                var headingDifference = 0.0
                if (moving && f.bearing != null) {
                    val segB = Geo.bearing(a[0], a[1], b[0], b[1])
                    val diff = Geo.angleBetween(f.bearing, segB)
                    val along = minOf(diff, 180 - diff) // either direction along the road
                    if (along > 35 + minOf(f.accuracy, 50.0) * 0.5) continue
                    headingDifference = along
                }
                val connection = when {
                    currentRoadIndex !in roads.indices || ri == currentRoadIndex -> 2
                    else -> roadsConnectionConfidence(roads[currentRoadIndex], r)
                }
                val score = gpsRoadMatchScore(d, f.accuracy, headingDifference,
                    sameRoad = ri == currentRoadIndex, connectionConfidence = connection)
                if (score < bestScore) { bestScore = score; best = ri; bestD = d }
            }
        }
        return if (best >= 0) best to bestD else null
    }

    private fun roadsConnectionConfidence(a: DownloadedRoad, b: DownloadedRoad): Int {
        if (a.nodeIdsVerified && b.nodeIdsVerified) {
            val nodes = a.nodeIds.toHashSet()
            return if (b.nodeIds.any(nodes::contains)) 2 else 0
        }
        // Coordinate-only map/backup data is weaker evidence; require a shared stored vertex.
        val points = a.points.mapTo(HashSet()) { "${(it[0] * 1e7).toLong()},${(it[1] * 1e7).toLong()}" }
        return if (b.points.any { "${(it[0] * 1e7).toLong()},${(it[1] * 1e7).toLong()}" in points }) 1 else 0
    }

    private fun checkRoad(f: Fix, moving: Boolean): Boolean {
        roadSuffix = ""
        // 1) Active Google route knows the road.
        val routeRoad = nav.currentRouteRoadName()
        if (routeRoad.isNotBlank()) return acceptRoad(routeRoad, moving, strong = true)

        // 2) Downloaded map roads.
        val snap = snapToRoad(f, moving)
        if (snap != null) {
            currentRoadIndex = snap.first
            val name = roads[snap.first].name.ifBlank { "an unnamed road" }
            roadSuffix = onewayText(roads[snap.first], f)
            return acceptRoad(name, moving, strong = snap.second <= 8 && moving)
        }
        if (roads.isNotEmpty()) currentRoadIndex = -1

        // 3) Google reverse geocoding (only while moving; it is unreliable near corners when standing).
        if (!settings.googleReady || roadBusy || !moving) return false
        val driving = settings.travelMode == TravelMode.DRIVING
        val moved = Geo.distance(roadLat, roadLon, f.lat, f.lon)
        if (now - roadLastMs < (if (driving) 5000 else 8000) || moved < 10) return false
        roadBusy = true; roadLastMs = now; roadLat = f.lat; roadLon = f.lon
        val recent = track.toList()
        scope.launch {
            // Roads API matches the recent track to the road (reliable at corners); address lookup as fallback.
            val name = withContext(Dispatchers.IO) {
                runCatching { google.snappedRoadName(recent) }.getOrNull()
                    ?: runCatching { google.reverseGeocode(f.lat, f.lon).road }.getOrNull()
            }
            roadBusy = false
            if (!active) return@launch
            name?.takeIf { it.isNotBlank() }?.let { acceptRoad(it, true, strong = recent.size >= 3 && google.roadsApiWorks) }
            notifyChanged()
        }
        return false
    }

    /** A road is spoken only after it is confirmed (twice, or once when the match is very clear). */
    private fun acceptRoad(road: String, moving: Boolean, strong: Boolean): Boolean {
        if (candidateRoad.equals(road, true)) candidateCount++ else { candidateRoad = road; candidateCount = 1 }
        val needed = if (strong) 1 else 2
        if (candidateCount < needed) return false
        roadText = "Road: $road."
        if (confirmedRoad.equals(road, true)) return false
        confirmedRoad = road
        if (!moving && lastSpoken.isNotEmpty()) return false
        return say("On $road$roadSuffix.")
    }

    /** The way you walk along your road: the road's direction nearest to your movement. */
    private fun roadHeading(f: Fix): Double? {
        val mv = f.bearing ?: return null
        val rb = RoadDetector.roadDirectionAt(f) ?: return mv
        return if (Geo.angleBetween(mv, rb) <= 90) rb else Geo.normalize(rb + 180)
    }

    /**
     * Intersections on your road, said once about 25 m before (driving 80 m), with which way the roads go:
     * "Crossing with Sosun Magu, 25 meters." / "Road on your left, Sosun Magu, 25 meters." / "Road on your right, 25 meters."
     */
    private var roadSuffix = ""

    /** For a one-way road: which way its traffic goes compared with you. "" for two-way roads. */
    private fun onewayText(r: DownloadedRoad, f: Fix): String {
        val heading = f.bearing ?: return ""
        if (!r.oneway || r.points.size < 2) return ""
        var bi = 0; var bd = Double.MAX_VALUE
        for (i in 0 until r.points.size - 1) {
            val a = r.points[i]; val b = r.points[i + 1]
            val d = Geo.distanceToSegment(f.lat, f.lon, a[0], a[1], b[0], b[1])
            if (d < bd) { bd = d; bi = i }
        }
        val a = r.points[bi]; val b = r.points[bi + 1]
        val traffic = Geo.bearing(a[0], a[1], b[0], b[1]) // map order is the traffic direction of a one-way road
        return if (Geo.angleBetween(heading, traffic) <= 90) ", one-way, traffic going your way" else ", one-way, traffic coming towards you"
    }

    private fun hasSideRoad(j: Junction, ri: Int, heading: Double): Boolean {
        for (oi in j.roadIdx) {
            if (oi == ri) continue
            val r = roads[oi]
            val idx = r.points.indexOfFirst { String.format(Locale.US, "%.6f,%.6f", it[0], it[1]) == j.key }
            if (idx < 0) continue
            for (n in listOf(idx - 1, idx + 1)) {
                val p = r.points.getOrNull(n) ?: continue
                val rel = kotlin.math.abs(Geo.headingDifference(heading, Geo.bearing(j.lat, j.lon, p[0], p[1])))
                if (rel in 30.0..150.0) return true
            }
        }
        return false
    }

    private fun checkJunction(f: Fix): Boolean {
        val ri = currentRoadIndex
        val heading = roadHeading(f) ?: return false
        if (ri < 0) return false
        val driving = settings.travelMode == TravelMode.DRIVING || (f.speedMps ?: 0.0) >= 3.5
        val maxD = if (driving) 80.0 else 25.0
        var best: Junction? = null
        var bestD = Double.MAX_VALUE
        for (j in junctions) {
            if (ri !in j.roadIdx) continue
            val d = Geo.distance(f.lat, f.lon, j.lat, j.lon)
            if (d < 6 || d > maxD) continue
            if (Geo.angleBetween(heading, Geo.bearing(f.lat, f.lon, j.lat, j.lon)) > 35) continue
            // Only real intersections: another road leaves to the left or right (not just a point on a bend).
            if (d < bestD && hasSideRoad(j, ri, heading)) { bestD = d; best = j }
        }
        val j = best ?: return false
        if ((spokenJunctions[j.key] ?: 0L) > now - 180_000) return false
        // Which way each other road leaves the intersection, seen from your direction.
        val left = LinkedHashSet<String>(); val right = LinkedHashSet<String>()
        var anyLeft = false; var anyRight = false
        var trafficFrom: String? = null
        for (oi in j.roadIdx) {
            if (oi == ri) continue
            val r = roads[oi]
            val idx = r.points.indexOfFirst { String.format(Locale.US, "%.6f,%.6f", it[0], it[1]) == j.key }
            if (idx < 0) continue
            for (n in listOf(idx - 1, idx + 1)) {
                val p = r.points.getOrNull(n) ?: continue
                val rel = -Geo.headingDifference(heading, Geo.bearing(j.lat, j.lon, p[0], p[1])) // positive = right
                val name = r.name.takeIf { it.isNotBlank() && !it.equals(confirmedRoad, true) }
                // A one-way road you will cross: traffic moves along the map order, so it comes from the other side.
                if (r.oneway && trafficFrom == null) {
                    val move = if (n == idx + 1) Geo.bearing(j.lat, j.lon, p[0], p[1]) else Geo.bearing(p[0], p[1], j.lat, j.lon)
                    val mrel = -Geo.headingDifference(heading, move)
                    if (mrel in 30.0..150.0) trafficFrom = "left" else if (mrel in -150.0..-30.0) trafficFrom = "right"
                }
                if (rel in 30.0..150.0) { anyRight = true; name?.let { right.add(it) } }
                else if (rel in -150.0..-30.0) { anyLeft = true; name?.let { left.add(it) } }
            }
        }
        val dist = Phrases.distance(bestD)
        val text = when {
            anyLeft && anyRight && (left.isEmpty() || right.isEmpty() || left.first() == right.first()) ->
                "Crossing" + ((left + right).firstOrNull()?.let { " with $it" } ?: "") + ", $dist."
            anyLeft && anyRight -> "Crossing: ${left.first()} on your left, ${right.first()} on your right, $dist."
            anyLeft -> "Road on your left" + (left.firstOrNull()?.let { ", $it" } ?: "") + ", $dist."
            anyRight -> "Road on your right" + (right.firstOrNull()?.let { ", $it" } ?: "") + ", $dist."
            else -> return false // the road only continues (a bend), nothing to say
        }
        val full = trafficFrom?.let { text.removeSuffix(".") + ", one-way, traffic from your $it." } ?: text
        if (say(full)) { spokenJunctions[j.key] = now; return true }
        return false
    }

    // ---------------- places ----------------

    private val important = setOf("mosque", "health", "ferry", "bus", "bank", "police", "school", "airport")

    private fun priority(p: PlaceCandidate): Int = when {
        p.saved -> 0
        p.categoryId in important -> 1
        p.categoryId in setOf("food", "shop") -> 2
        else -> 3
    }

    /** The kinds of places you chose in the Explore screen (driving: only important and your own). */
    private fun wanted(p: PlaceCandidate, driving: Boolean): Boolean {
        if (p.saved) return settings.exploreMine
        if (p.categoryId in important) return settings.exploreImportant
        if (driving) return false
        return when (p.categoryId) {
            "food" -> settings.exploreFood
            "shop" -> settings.exploreShops
            "hotel" -> settings.exploreHotels
            else -> if (looksLikeHouse(p.name)) settings.exploreHouses else settings.exploreOther
        }
    }

    /** Maldivian house names: "...ge" (Moonimaage), villas, manzils, houses. */
    private val houseName = Regex("(?i)(ge|villa|manzil|house|hiyaa?)$")
    private fun looksLikeHouse(name: String): Boolean = houseName.containsMatchIn(name.trim())

    /**
     * Places are said when you pass them: beside you now (not ahead), with the side from the road direction.
     * "Pharmacy, on your right." Within a few meters of the road line the side is not certain: "Pharmacy, here."
     */
    private fun checkPlaces(f: Fix): Boolean {
        val heading = roadHeading(f) ?: return false
        val driving = settings.travelMode == TravelMode.DRIVING || (f.speedMps ?: 0.0) >= 3.5
        val maxSide = if (driving) 40.0 else 20.0
        val ahead = if (driving) 25.0 else 12.0
        val dest = nav.target
        val candidates = ArrayList<Triple<PlaceCandidate, Double, String>>()
        fun consider(p: PlaceCandidate) {
            if (p.name.startsWith("Unnamed") || !wanted(p, driving)) return
            // Navigation already announces its destination.
            if (dest != null && (p.name.equals(dest.name, true) || Geo.distance(p.lat, p.lon, dest.lat, dest.lon) < 5)) return
            if ((spokenPlaces[p.key] ?: 0L) > now - 600_000) return
            val d = Geo.distance(f.lat, f.lon, p.lat, p.lon)
            val rel = Math.toRadians(-Geo.headingDifference(heading, Geo.bearing(f.lat, f.lon, p.lat, p.lon)))
            val along = d * Math.cos(rel)
            val lateral = d * Math.sin(rel) // positive = right
            if (along < -3 || along > ahead || abs(lateral) > maxSide) return
            val side = when { abs(lateral) < 4 -> "here"; lateral > 0 -> "on your right"; else -> "on your left" }
            candidates.add(Triple(p, d, side))
        }
        store.nearest(f.lat, f.lon).asSequence().takeWhile { it.distance <= maxSide + ahead }.forEach {
            consider(PlaceCandidate(it.loc.name, it.loc.lat, it.loc.lon, it.loc.categoryId, it.loc.source == SavedLocation.SOURCE_MANUAL))
        }
        googlePlaces.forEach { consider(it) }
        val pick = candidates.minWithOrNull(compareBy({ priority(it.first) }, { it.second })) ?: return false
        val (p, _, side) = pick
        // Places at the same spot (shops in one building) are said together, so nothing is lost and it stays short.
        val together = candidates.filter { Geo.distance(it.first.lat, it.first.lon, p.lat, p.lon) <= 8 }
        val names = (listOf(p.name) + together.map { it.first.name }).distinctBy { it.lowercase() }.take(4)
        val more = together.map { it.first.name.lowercase() }.distinct().size + 1 - names.size
        val joined = (if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()) +
            if (more > 0) ", and $more more" else ""
        val text = "$joined, $side."
        if (say(text)) {
            spokenPlaces[p.key] = now
            together.forEach { spokenPlaces[it.first.key] = now }
            return true
        }
        return false
    }

    private fun fetchGooglePlaces(f: Fix) {
        if (!settings.googleReady || googleBusy) return
        val moved = Geo.distance(googleLat, googleLon, f.lat, f.lon)
        if (googleLastMs != 0L && moved < 80 && now - googleLastMs < 120_000) return
        googleBusy = true; googleLastMs = now; googleLat = f.lat; googleLon = f.lon
        val radius = if (settings.travelMode == TravelMode.DRIVING) 400 else 150
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { google.nearby(f.lat, f.lon, radius) } }
            googleBusy = false
            r.onSuccess { list ->
                googlePlaces = list.map { PlaceCandidate(it.name, it.lat, it.lon, Categories.guess(it.name + " " + it.typeText), false) }
            }
        }
    }
}

/** Lower score wins; accurate heading and graph continuity help resolve nearby parallel roads. */
internal fun gpsRoadMatchScore(
    lateralMeters: Double,
    accuracyMeters: Double,
    headingDifferenceDegrees: Double,
    sameRoad: Boolean,
    connectionConfidence: Int
): Double {
    val headingConfidence = (1.0 - accuracyMeters.coerceAtLeast(0.0) / 50.0).coerceIn(0.0, 1.0)
    val continuityPenalty = when { sameRoad -> -4.0; connectionConfidence >= 2 -> 0.0; connectionConfidence == 1 -> 5.0; else -> 12.0 }
    return lateralMeters + headingDifferenceDegrees * 0.5 * headingConfidence + continuityPenalty
}
