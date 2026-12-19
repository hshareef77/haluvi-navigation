package mv.haluvi.navigation.nav

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.BuildConfig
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

    // Recent good positions (for matching the track to a Google road)
    private val track = ArrayList<mv.haluvi.navigation.core.LatLon>()

    // GPS gate
    private var goodCount = 0
    private var badSinceMs = 0L

    // Road
    private val roadAnnouncements = ExploreRoadAnnouncements()
    private var generation = 0L
    private var lastFixTime = Long.MIN_VALUE
    private var wasAtSea = false
    private var crossing = false
    private var islandCandidate: Pair<String, Long>? = null
    private var islandArrivalQueued = false
    private var onlineRoad: OnlineRoad? = null
    private var roadBusy = false
    private var roadLastMs = 0L
    private var roadLat = 0.0
    private var roadLon = 0.0
    private var currentRoadIndex = -1
    private var currentRoadBearing: Double? = null

    // Roads / junctions cache for the current island
    private var roadsIslandKey = ""
    private var roads: List<DownloadedRoad> = emptyList()
    private var roadIndex = RoadSegmentIndex(emptyList())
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
    private val debugTimes = HashMap<String, Long>()

    private data class Junction(val key: String, val lat: Double, val lon: Double, val vertices: Map<Int, Int>)
    private data class RoadMatch(val index: Int, val distance: Double, val bearing: Double)
    private data class OnlineRoad(val name: String, val fix: Fix, val strong: Boolean)
    private data class PlaceCandidate(val name: String, val lat: Double, val lon: Double, val categoryId: String, val saved: Boolean) {
        val key: String get() = name.lowercase() + "@" + String.format(Locale.US, "%.4f,%.4f", lat, lon)
    }

    private val fixListener: (Fix) -> Unit = { if (active) runCatching { step() } }
    private var navigationTarget: Destination? = null
    private val tracking: Boolean get() = active || (nav.target?.kind == NavKind.PLACE && settings.turnAnnouncementsOn)

    /** Reuse the same physical road matching during navigation, without enabling place exploration. */
    fun onNavigationFix(f: Fix) {
        val target = nav.target?.takeIf { it.kind == NavKind.PLACE && settings.turnAnnouncementsOn }
        if (target != navigationTarget) {
            navigationTarget = target
            if (!active) {
                generation++; roadAnnouncements.reset(); spokenJunctions.clear(); passedJunctions.clear()
                currentRoadIndex = -1; currentRoadBearing = null; lastFixTime = Long.MIN_VALUE
                pendingCrossing = null; track.clear(); onlineRoad = null; roadLastMs = 0L
            }
        }
        if (target != null && !active) step()
    }
    private data class PendingCrossing(val junction: Junction, val heading: Double, val names: String, val road: String)
    private var pendingCrossing: PendingCrossing? = null
    private val passedJunctions = HashMap<String, Long>()

    private val loop = object : Runnable {
        override fun run() {
            if (!active) return
            runCatching { step() }
            main.postDelayed(this, 1000)
        }
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyChanged() { listeners.forEach { runCatching { it() } } }

    fun start() {
        if (active) return
        active = true; paused = false
        goodCount = 0; badSinceMs = 0
        generation++
        roadAnnouncements.reset(); onlineRoad = null; currentRoadIndex = -1; currentRoadBearing = null
        lastFixTime = Long.MIN_VALUE; wasAtSea = false; track.clear(); roadsChecked = false; roadsIslandKey = ""
        crossing = false; islandCandidate = null; islandArrivalQueued = false
        spokenPlaces.clear(); spokenJunctions.clear(); passedJunctions.clear(); pendingCrossing = null; googlePlaces = emptyList(); googleLastMs = 0
        roadText = ""; lastSpoken = ""
        statusText = "Explore is on. Waiting for good GPS."
        NavigationService.ensureRunning(context)
        location.addListener(fixListener)
        speaker.speak("Explore on.")
        main.removeCallbacks(loop)
        main.post(loop)
        notifyChanged()
    }

    fun stop(silent: Boolean = false) {
        if (!active) return
        active = false
        location.removeListener(fixListener)
        generation++
        main.removeCallbacks(loop)
        statusText = "Explore is off."
        roadText = ""
        if (!silent) speaker.speak("Explore off.")
        NavigationService.updateOrStop(context)
        notifyChanged()
    }

    fun toggle() { if (active) stop() else start() }

    // ------------------------------------------------------------------

    private fun driving(f: Fix?): Boolean {
        val ride = AppGraph.routeTrip.busRouteId?.let(AppGraph.busRoutes::byId)
        if (ride != null && !AppGraph.routeTrip.waitingToBoard) return !ride.isBoat
        if (nav.isActive) return nav.target?.kind == NavKind.PLACE && nav.travelMode == TravelMode.DRIVING
        return (f?.speedMps ?: 0.0) >= 3.5
    }

    private fun debug(reason: String) {
        if (!BuildConfig.DEBUG) return
        val last = debugTimes[reason]
        if (last != null && now - last < 10_000) return
        debugTimes[reason] = now
        Log.d("HaluviExplore", reason)
    }

    private fun step() {
        val f = location.fix
        val driving = driving(f)
        if (f == null || f.ageMs !in 0..9000 || f.accuracy > (if (driving) 38.0 else 32.0)) {
            debug(if (f == null || f.ageMs !in 0..9000) "gps_age" else "gps_accuracy")
            goodCount = 0
            if (badSinceMs == 0L) badSinceMs = now
            pendingCrossing = null
            if (!paused && now - badSinceMs >= 8000) {
                paused = true
                statusText = "GPS is weak. Explore paused."
                if (active) say("GPS is weak. Explore paused.", force = true)
            } else if (!paused) {
                statusText = "Waiting for good GPS."
            }
            notifyChanged()
            return
        }
        badSinceMs = 0
        if (f.elapsedMs != lastFixTime) {
            lastFixTime = f.elapsedMs
            goodCount++
            track.add(mv.haluvi.navigation.core.LatLon(f.lat, f.lon))
            if (track.size > 5) track.removeAt(0)
        }
        if (paused) {
            if (goodCount < 2) return
            paused = false
            if (active) say("GPS good. Explore on.", force = true)
        }
        val surface = SurfaceClassifier.classify(f)
        if (surface == LocationSurface.Sea) {
            // On a ferry or boat: roads and shop announcements make no sense; island announcements run instead.
            statusText = "At sea. Island announcements are on."
            roadText = ""
            if (!wasAtSea) {
                generation++
                onlineRoad = null; googlePlaces = emptyList(); googleLastMs = 0
                roadAnnouncements.reset(); currentRoadIndex = -1; currentRoadBearing = null
                track.clear()
            }
            wasAtSea = true
            crossing = false; islandCandidate = null; pendingCrossing = null
            debug("sea_classification")
            notifyChanged()
            return
        }
        wasAtSea = false
        loadRoadsFor(f)
        val moving = (f.speedMps ?: 0.0) >= 0.3 && f.bearing != null
        if (!moving) debug("missing_movement_or_bearing")
        statusText = if (moving) "Exploring." else "Exploring. Move to hear places on your left and right."

        // One announcement per step, in priority order: road > intersection > place.
        val spokeTransition = active && announceIslandEntry(surface, f)
        val spokeRoad = checkRoad(f, moving, surface as? LocationSurface.Bridge, allowSpeech = !spokeTransition)
        if (!spokeRoad && moving) {
            val spokeJunction = checkPassedJunction(f) || checkJunction(f)
            if (!spokeJunction && active) checkPlaces(f)
        }
        if (active && moving && !hasMapRoads) fetchGooglePlaces(f)
        notifyChanged()
    }

    private fun announceIslandEntry(surface: LocationSurface, fix: Fix): Boolean {
        if (surface is LocationSurface.Bridge) {
            crossing = true
            islandCandidate = null
            return false
        }
        if (!crossing || surface !is LocationSurface.Land || islandArrivalQueued) return false
        val previous = islandCandidate
        if (previous?.first != surface.island.key) {
            islandCandidate = surface.island.key to fix.elapsedMs
            return false
        }
        if (previous.second == fix.elapsedMs) return false
        if (fix.elapsedMs - previous.second > 15_000L) {
            crossing = false
            return false
        }
        islandArrivalQueued = say("Now on ${surface.island.spokenName}.") { played ->
            islandArrivalQueued = false
            if (played && islandCandidate?.first == surface.island.key) crossing = false
        }
        return islandArrivalQueued
    }

    private fun say(text: String, force: Boolean = false, priority: Int = 0, complete: (Boolean) -> Unit = {}): Boolean {
        if (!force) {
            if (nav.imminentManeuver()) { debug("turn_priority"); return false }
            if (AppGraph.routeTrip.quietForExplore()) { debug("trip_priority"); return false }
            if (priority == 0 && now - lastSpeakMs < 750) { debug("speech_cooldown"); return false }
        }
        val speechGeneration = generation
        if (!speaker.speakExplore(text, priority) { played ->
                val current = speechGeneration == generation && tracking
                if (current && played) lastSpoken = text
                if (current && !played) debug("speech_interrupted")
                complete(current && played)
            }) { debug("speech_unavailable_or_busy"); return false }
        lastSpeakMs = now
        return true
    }

    // ---------------- roads ----------------

    private var roadsVersion = -1

    private fun loadRoadsFor(f: Fix) {
        val key = islands.nearest(f.lat, f.lon)?.island?.key ?: return
        if (key == roadsIslandKey && roadsVersion == RoadDetector.version) return
        roadsIslandKey = key; roadsVersion = RoadDetector.version
        roads = store.loadRoads(key)
        roadIndex = RoadSegmentIndex(roads)
        hasMapRoads = roads.isNotEmpty()
        roadsChecked = true
        currentRoadIndex = -1
        spokenJunctions.clear()
        // Verified nodes identify grade-separated roads and real intersections independently of coordinates.
        val nodes = HashMap<String, Pair<DoubleArray, MutableMap<Int, Int>>>()
        roads.forEachIndexed { ri, road ->
            road.points.forEachIndexed { i, point ->
                val osmNode = road.nodeIds.getOrNull(i)?.takeIf { road.nodeIdsVerified }
                val keyAtPoint = osmNode?.let { "osm:$it" }
                    ?: String.format(Locale.US, "%.7f,%.7f,%s", point[0], point[1], roadLayer(road))
                nodes.getOrPut(keyAtPoint) { point to HashMap() }.second[ri] = i
            }
        }
        junctions = nodes.filterValues { it.second.size >= 2 }.map { (id, value) ->
            Junction(id, value.first[0], value.first[1], value.second)
        }
    }

    /** Match the physical road using geometric distance, movement and continuity. */
    private fun snapToRoad(f: Fix, moving: Boolean, allowBridge: Boolean): RoadMatch? {
        if (roads.isEmpty()) { debug("map_roads_unavailable"); return null }
        val maxD = maxOf(12.0, minOf(35.0, f.accuracy * 1.5))
        var best: RoadMatch? = null
        var bestScore = Double.MAX_VALUE
        val connections = HashMap<Int, Int>()
        for (segment in roadIndex.nearby(f.lat, f.lon)) {
            if (!allowBridge && isBridgeOrCauseway(segment.road)) continue
            val ri = segment.roadIndex
            val d = segment.distance(f.lat, f.lon)
            if (d > maxD) continue
            val headingDifference = if (moving && f.bearing != null) {
                val diff = Geo.angleBetween(f.bearing, segment.bearing)
                minOf(diff, 180 - diff)
            } else 0.0
            if (headingDifference > 35 + minOf(f.accuracy, 50.0) * 0.5) continue
            val connection = if (currentRoadIndex !in roads.indices || ri == currentRoadIndex) 2
                else connections.getOrPut(ri) { roadsConnectionConfidence(roads[currentRoadIndex], segment.road) }
            val score = gpsRoadMatchScore(d, f.accuracy, headingDifference,
                sameRoad = ri == currentRoadIndex, connectionConfidence = connection)
            if (score < bestScore) {
                bestScore = score
                best = RoadMatch(ri, d, segment.bearing)
            }
        }
        return best
    }

    private fun roadsConnectionConfidence(a: DownloadedRoad, b: DownloadedRoad): Int {
        if (a.nodeIdsVerified && b.nodeIdsVerified) {
            val nodes = a.nodeIds.toHashSet()
            return if (b.nodeIds.any(nodes::contains)) 2 else 0
        }
        // Coordinate-only map/backup data is weaker evidence; require a shared vertex on the same level.
        if (roadLayer(a) != roadLayer(b)) return 0
        val points = a.points.mapTo(HashSet()) { "${(it[0] * 1e7).toLong()},${(it[1] * 1e7).toLong()}" }
        return if (b.points.any { "${(it[0] * 1e7).toLong()},${(it[1] * 1e7).toLong()}" in points }) 1 else 0
    }

    private fun checkRoad(f: Fix, moving: Boolean, bridge: LocationSurface.Bridge?, allowSpeech: Boolean): Boolean {
        // A route instruction can name a road ahead. Match the current physical road first.
        val snap = snapToRoad(f, moving, allowBridge = bridge != null)
        if (bridge != null) {
            val bridgeSnap = snap?.takeIf { roads[it.index].osmWayId == bridge.road.osmWayId }
            currentRoadIndex = bridgeSnap?.index ?: -1
            currentRoadBearing = bridgeSnap?.bearing
            onlineRoad = null
            val suffix = bridgeSnap?.let { onewayText(bridge.road, f, it.bearing) }.orEmpty()
            return acceptRoad(bridge.label, f.elapsedMs, moving, strong = true, suffix = suffix)
        }
        if (snap != null) {
            onlineRoad = null
            currentRoadIndex = snap.index
            currentRoadBearing = snap.bearing
            val road = roads[snap.index]
            val name = road.name.ifBlank { "an unnamed road" }
            return acceptRoad(name, f.elapsedMs, moving, snap.distance <= 8 && f.accuracy <= 20 && moving,
                onewayText(road, f, snap.bearing), allowSpeech)
        }
        currentRoadIndex = -1
        currentRoadBearing = null
        val recentOnline = onlineRoad?.takeIf { it.fix.ageMs in 0..12_000 && Geo.distance(it.fix.lat, it.fix.lon, f.lat, f.lon) <= 30 }
        if (recentOnline != null && acceptRoad(recentOnline.name, recentOnline.fix.elapsedMs, moving, recentOnline.strong)) return true

        // Google matching is optional and is used when no physical offline match is available.
        if (!settings.googleReady || roadBusy || !moving) return false
        val driving = driving(f)
        val moved = Geo.distance(roadLat, roadLon, f.lat, f.lon)
        if (roadLastMs != 0L && (now - roadLastMs < (if (driving) 5000 else 8000) || moved < 10)) return false
        roadBusy = true; roadLastMs = now; roadLat = f.lat; roadLon = f.lon
        val recent = track.toList()
        val requestGeneration = generation
        scope.launch {
            // Roads API matches the recent track to the road (reliable at corners); address lookup as fallback.
            val name = withContext(Dispatchers.IO) {
                runCatching { google.snappedRoadName(recent) }.getOrNull()
                    ?: runCatching { google.reverseGeocode(f.lat, f.lon).road }.getOrNull()
            }
            roadBusy = false
            val latest = location.fix
            if (!tracking || generation != requestGeneration || currentRoadIndex >= 0 || latest == null ||
                driving(latest) != driving || f.ageMs !in 0..12_000 || Geo.distance(f.lat, f.lon, latest.lat, latest.lon) > 30) {
                debug("stale_road_result")
                return@launch
            }
            onlineRoad = name?.takeIf { it.isNotBlank() }?.let { OnlineRoad(it, f, recent.size >= 3 && google.roadsApiWorks) }
        }
        return false
    }

    /** A road is spoken only after it is confirmed (twice, or once when the match is very clear). */
    private fun acceptRoad(road: String, fixTime: Long, moving: Boolean, strong: Boolean, suffix: String = "",
                           allowSpeech: Boolean = true): Boolean {
        if (!roadAnnouncements.observe(road, fixTime, strong)) return false
        roadText = "Road: $road."
        if (!allowSpeech) return false
        return roadAnnouncements.announce(road) { complete -> say("On $road$suffix.", priority = 2, complete = complete) }
    }

    /** The way you walk along your road: the road's direction nearest to your movement. */
    private fun roadHeading(f: Fix): Double? {
        val mv = f.bearing ?: return null
        val rb = currentRoadBearing ?: return mv
        return if (Geo.angleBetween(mv, rb) <= 90) rb else Geo.normalize(rb + 180)
    }

    /**
     * Intersections on your road, said once about 25 m before (driving 80 m), with which way the roads go:
     * "Crossing with Sosun Magu, 25 meters." / "Road on your left, Sosun Magu, 25 meters." / "Road on your right, 25 meters."
     */
    private fun onewayText(r: DownloadedRoad, f: Fix, traffic: Double): String {
        val direction = roadDirection(r, TravelMode.DRIVING)
        if (direction == 0) return if (r.tags["oneway"] == "no") ", two-way road" else ""
        val heading = f.bearing ?: return ", one-way road"
        val towards = if (direction < 0) Geo.normalize(traffic + 180) else traffic
        return if (Geo.angleBetween(heading, towards) <= 90) ", one-way, traffic going your way" else ", one-way, traffic coming towards you"
    }

    private fun hasSideRoad(j: Junction, ri: Int, heading: Double): Boolean {
        for (oi in j.vertices.keys) {
            if (oi == ri) continue
            val r = roads[oi]
            val idx = j.vertices[oi] ?: continue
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
        val driving = driving(f)
        val maxD = if (driving) 80.0 else 25.0
        var best: Junction? = null
        var bestD = Double.MAX_VALUE
        for (j in junctions) {
            if (ri !in j.vertices.keys) continue
            val d = Geo.distance(f.lat, f.lon, j.lat, j.lon)
            if (d < 2 || d > maxD) continue
            if (Geo.angleBetween(heading, Geo.bearing(f.lat, f.lon, j.lat, j.lon)) > 35) continue
            // Only real intersections: another road leaves to the left or right (not just a point on a bend).
            if (d < bestD && hasSideRoad(j, ri, heading)) { bestD = d; best = j }
        }
        val j = best ?: return false
        val directionKey = ((heading + 22.5).toInt() / 45) % 8
        val eventKey = "${j.key}:$directionKey"
        
        // Which way each other road leaves the intersection, seen from your direction.
        val left = LinkedHashSet<String>(); val right = LinkedHashSet<String>()
        var anyLeft = false; var anyRight = false
        var trafficFrom: String? = null
        for (oi in j.vertices.keys) {
            if (oi == ri) continue
            val r = roads[oi]
            val idx = j.vertices[oi] ?: continue
            for (n in listOf(idx - 1, idx + 1)) {
                val p = r.points.getOrNull(n) ?: continue
                val rel = -Geo.headingDifference(heading, Geo.bearing(j.lat, j.lon, p[0], p[1])) // positive = right
                val name = r.name.takeIf { it.isNotBlank() && !it.equals(roadAnnouncements.confirmed, true) }
                // A one-way road you will cross: traffic moves along the map order, so it comes from the other side.
                val direction = roadDirection(r, TravelMode.DRIVING)
                if (direction != 0 && trafficFrom == null) {
                    val onward = if (n == idx + 1) Geo.bearing(j.lat, j.lon, p[0], p[1]) else Geo.bearing(p[0], p[1], j.lat, j.lon)
                    val move = if (direction < 0) Geo.normalize(onward + 180) else onward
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
        val names = (left + right).joinToString(" and ")
        if (anyLeft && anyRight && names.isNotBlank() && pendingCrossing?.junction?.key != j.key && passedJunctions[j.key]?.let { now - it < 60_000 } != true) {
            pendingCrossing = PendingCrossing(j, heading, names, roadAnnouncements.confirmed)
        }
        if (spokenJunctions[eventKey]?.let { now - it < 60_000 } == true) return false
        return say(full, priority = 1) { played -> if (played) spokenJunctions[eventKey] = now }
    }

    private fun checkPassedJunction(f: Fix): Boolean {
        val p = pendingCrossing ?: return false
        val d = Geo.distance(f.lat, f.lon, p.junction.lat, p.junction.lon)
        if (d > (if (driving(f)) 100 else 35) || !p.road.equals(roadAnnouncements.confirmed, true)) { pendingCrossing = null; return false }
        val bearing = Geo.bearing(f.lat, f.lon, p.junction.lat, p.junction.lon)
        if (f.accuracy > 15 || d < maxOf(4.0, f.accuracy * 0.6) || Geo.angleBetween(p.heading, bearing) < 120 || Geo.angleBetween(p.heading, f.bearing ?: return false) > 40) return false
        return say("Passed ${p.names}.", priority = 1) { played ->
            if (played && pendingCrossing === p) { passedJunctions[p.junction.key] = now; pendingCrossing = null }
        }
    }

    // ---------------- places ----------------

    private val important = setOf("mosque", "health", "ferry", "bus", "bank", "police", "school", "airport")

    private fun priority(p: PlaceCandidate): Int = when {
        p.saved -> 0
        p.categoryId in important -> 1
        p.categoryId in setOf("food", "shop") -> 2
        else -> 3
    }

    /** The switches on the Explore screen apply in each travel mode. */
    private fun wanted(p: PlaceCandidate): Boolean {
        if (p.saved) return settings.exploreMine
        if (p.categoryId in important) return settings.exploreImportant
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
        val driving = driving(f)
        val maxSide = if (driving) 40.0 else 20.0
        val ahead = if (driving) ((f.speedMps ?: 0.0) * 4).coerceIn(28.0, 85.0) else 12.0
        val dest = nav.target
        val directionKey = ((heading + 45.0).toInt() / 90) % 4
        val candidates = ArrayList<Triple<PlaceCandidate, Double, String>>()
        fun consider(p: PlaceCandidate) {
            if (p.name.startsWith("Unnamed") || !wanted(p)) { debug("place_category"); return }
            // Navigation already announces its destination.
            if (dest != null && Geo.distance(p.lat, p.lon, dest.lat, dest.lon) < 8 && p.name.equals(dest.name, true)) return
            if (spokenPlaces["${p.key}:$directionKey"]?.let { now - it < 600_000 } == true) { debug("duplicate_place"); return }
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
        return say(text) { played ->
            if (played) {
                spokenPlaces["${p.key}:$directionKey"] = now
                together.forEach { spokenPlaces["${it.first.key}:$directionKey"] = now }
            }
        }
    }

    private fun fetchGooglePlaces(f: Fix) {
        if (!settings.googleReady || googleBusy) return
        val moved = Geo.distance(googleLat, googleLon, f.lat, f.lon)
        if (googleLastMs != 0L && moved < 80 && now - googleLastMs < 120_000) return
        googleBusy = true; googleLastMs = now; googleLat = f.lat; googleLon = f.lon
        val driving = driving(f)
        val radius = if (driving) 400 else 150
        val requestGeneration = generation
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { google.nearby(f.lat, f.lon, radius) } }
            googleBusy = false
            val latest = location.fix
            if (!active || generation != requestGeneration || latest == null || driving(latest) != driving ||
                Geo.distance(f.lat, f.lon, latest.lat, latest.lon) > radius / 2) { debug("stale_place_result"); return@launch }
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
