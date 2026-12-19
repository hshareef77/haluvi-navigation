package mv.haluvi.navigation.nav

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.DownloadedRoad
import mv.haluvi.navigation.data.Island
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.sensors.Fix

internal sealed interface LocationSurface {
    data class Bridge(val road: DownloadedRoad) : LocationSurface {
        val label get() = road.name.ifBlank { "a mapped bridge" }
    }
    data class Land(val island: Island) : LocationSurface
    data object Sea : LocationSurface
    data object Unknown : LocationSurface
}

/** Shared shoreline and bridge classification for the phone's location. */
internal object SurfaceClassifier {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private data class Dataset(val code: String, val version: Int, val bridges: RoadSegmentIndex, val approaches: RoadSegmentIndex)
    private var dataset: Dataset? = null
    private var loading: Pair<String, Int>? = null
    private var approachFix: Fix? = null
    private val confirmation = BridgeConfirmation()
    private var previousTime = Long.MIN_VALUE
    private var previousMode: Pair<Boolean, Boolean>? = null
    private var result: LocationSurface = LocationSurface.Unknown

    fun classify(f: Fix): LocationSurface {
        if (f.ageMs !in 0L..12_000L || f.accuracy > 45.0) return LocationSurface.Unknown
        val g = AppGraph
        val route = g.routeTrip.busRouteId?.let(g.busRoutes::byId)?.takeUnless { g.routeTrip.waitingToBoard }
        val marine = route?.isBoat == true || g.nav.target?.kind == NavKind.ISLAND
        val onRoadJourney = route?.isBoat == false || g.nav.target?.kind == NavKind.PLACE
        val context = marine to onRoadJourney
        if (f.elapsedMs == previousTime && previousMode == context) return result
        previousTime = f.elapsedMs
        previousMode = context
        val island = g.shapes.islandAt(f.lat, f.lon)
        val mode = if (route?.isBoat == false || g.nav.travelMode == TravelMode.DRIVING && g.nav.isActive || (f.speedMps ?: 0.0) >= 4.0)
            TravelMode.DRIVING else TravelMode.WALKING
        val code = g.islands.nearest(f.lat, f.lon)?.takeIf { it.distance <= 9000 }?.island?.let { g.islands.atolls.getOrNull(it.atollIndex)?.code }
        val maps = code?.let(::roads)
        val segment = maps?.bridges?.let { aligned(it, f, mode) }
        if (marine) approachFix = null
        if (!marine && island != null && f.accuracy <= 20.0 && (segment != null || maps?.approaches?.let { aligned(it, f, mode) } != null)) {
            approachFix = f
        }
        val recentApproach = approachFix?.let {
            f.elapsedMs - it.elapsedMs in 0L..180_000L && Geo.distance(f.lat, f.lon, it.lat, it.lon) <= 1800
        } == true
        val bridge = confirmation.observe(f.elapsedMs, segment?.road, f.accuracy, recentApproach || onRoadJourney, marine)
        result = when {
            bridge != null -> LocationSurface.Bridge(bridge)
            island != null -> LocationSurface.Land(island)
            segment != null && !marine -> LocationSurface.Unknown
            g.shapes.isEmpty -> LocationSurface.Unknown
            else -> {
                val near = g.shapes.nearby(f.lat, f.lon, 10_000.0).firstOrNull()
                val missingNearbyBoundary = g.islands.within(f.lat, f.lon, 1500.0).any { !g.shapes.has(it.island.key) }
                if (!missingNearbyBoundary && (near == null || (g.shapes.has(near.island.key) && near.shore > maxOf(55.0, f.accuracy * 2.0))))
                    LocationSurface.Sea else LocationSurface.Unknown
            }
        }
        return result
    }

    private fun aligned(index: RoadSegmentIndex, fix: Fix, mode: TravelMode): RoadSegmentIndex.Segment? {
        val heading = fix.bearing ?: return null
        if ((fix.speedMps ?: 0.0) < 0.5) return null
        return index.nearby(fix.lat, fix.lon).asSequence().filter {
            if (mode == TravelMode.DRIVING) isMotorAccessAllowed(it.road) else isPedestrianAccessAllowed(it.road)
        }.filter { segment ->
            val angle = Geo.angleBetween(heading, segment.bearing)
            when (roadDirection(segment.road, mode)) {
                1 -> angle <= 35.0
                -1 -> angle >= 145.0
                else -> minOf(angle, 180 - angle) <= 35.0
            }
        }.map { it to it.distance(fix.lat, fix.lon) }.filter { it.second <= 14.0 }.minByOrNull { it.second }?.first
    }

    private fun roads(code: String): Dataset? {
        val current = dataset
        val version = RoadDetector.version
        if (current?.code == code && current.version == version) return current
        val request = code to version
        if (loading == request) return current?.takeIf { it.code == code }
        loading = request
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val g = AppGraph
                val islands = g.islands.atolls.firstOrNull { it.code == code }?.islands.orEmpty()
                val extras = g.shapes.extras.filter { extra -> g.islands.nearest(extra.lat, extra.lon)?.island?.atollIndex == islands.firstOrNull()?.atollIndex }
                val installed = (islands + extras).flatMap { g.store.loadRoads(it.key) }
                val roads = (installed + BuiltinMaps.verifiedRoads(code)).filter { it.nodeIdsVerified }.distinctBy { it.osmWayId }
                val bridges = roads.filter(::isBridgeOrCauseway)
                val endpoints = bridges.flatMap { listOf(it.nodeIds.first(), it.nodeIds.last()) }.toHashSet()
                val approaches = roads.filter { !isBridgeOrCauseway(it) && it.nodeIds.any(endpoints::contains) }
                Dataset(code, version, RoadSegmentIndex(bridges), RoadSegmentIndex(approaches))
            }
            if (loading == request) {
                dataset = result
                loading = null
                previousTime = Long.MIN_VALUE
            }
        }
        return null
    }
}

internal fun isBridgeOrCauseway(road: DownloadedRoad): Boolean {
    val bridge = road.tags["bridge"]?.lowercase()
    return road.nodeIdsVerified && (bridge in setOf("yes", "viaduct", "boardwalk", "low_water_crossing", "movable") ||
        road.tags["man_made"] == "causeway" || road.name.contains("causeway", ignoreCase = true))
}

internal class BridgeConfirmation {
    private var candidate = ""
    private var candidateTime = Long.MIN_VALUE
    private var lastMatchTime = Long.MIN_VALUE
    private var lastMatch: DownloadedRoad? = null

    fun observe(time: Long, road: DownloadedRoad?, accuracy: Double, connectedFromLand: Boolean, marine: Boolean): DownloadedRoad? {
        if (marine || !connectedFromLand || accuracy > 24.0) {
            candidate = ""
            lastMatch = null
            return null
        }
        if (road == null) return lastMatch?.takeIf { time - lastMatchTime in 0L..3500L }
        val key = road.name.ifBlank { road.osmWayId.toString() }
        if (candidate != key || time - candidateTime !in 0L..12_000L) {
            candidate = key
            candidateTime = time
            return null
        }
        if (time == candidateTime) return null
        candidateTime = time
        lastMatchTime = time
        lastMatch = road
        return road
    }
}
