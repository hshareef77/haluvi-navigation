package mv.haluvi.navigation.ui

import android.content.Intent
import android.net.Uri
import android.view.View
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.data.BusRoute
import mv.haluvi.navigation.data.BusRouteTopology
import mv.haluvi.navigation.data.BusStopHit
import mv.haluvi.navigation.data.SavedLocation
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.nav.Destination
import mv.haluvi.navigation.nav.OfflineRouter
import mv.haluvi.navigation.nav.Phrases

internal fun findBus(host: MainActivity, destination: SavedLocation?, origin: LatLon? = null) {
    fun show(place: SavedLocation) {
        host.show { BusesToPlaceScreen(place.name, place.lat, place.lon, transportKind = BusRoute.KIND_BUS, destination = place, origin = origin) }
    }
    if (destination == null) host.show { ChoosePlaceScreen("Where do you want to go?", onPick = ::show) }
    else show(destination)
}

internal class TransportScreen(private val boat: Boolean) : Screen() {
    override fun create(): View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title(if (boat) "Ferry" else "Bus")
        ui.button(if (boat) "Nearby ferry terminals" else "Nearby bus stops") { host.show { NearbyTransportScreen(boat) } }
        if (boat) ui.button("Nearby live boats") { host.show { LiveBoatsScreen() } }
        else ui.button("Nearby live buses") { host.show { NearbyTransportScreen(boat = false, liveOnly = true) } }
        ui.button(if (boat) "Find a ferry to destination" else "Find a bus to destination") {
            if (boat) host.show { AtollPickerScreen { island ->
                host.show { BusesToPlaceScreen(island.name, island.lat, island.lon, island.key, BusRoute.KIND_FERRY) }
            } } else findBus(host, null)
        }
        ui.button(if (boat) "All ferry routes" else "All bus routes") {
            host.show { RoutesScreen(initialType = if (boat) "ferry" else "bus", allRoutes = true) }
        }
        ui.button("Back") { host.back() }
        return scroll
    }
}

internal class NearbyTransportScreen(private val boat: Boolean, private val liveOnly: Boolean = false) : Screen() {
    private data class Stop(val hits: List<BusStopHit>, val walk: Double?)
    private var job: Job? = null
    private var stops: List<Stop>? = null

    override fun create(): View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title(when { liveOnly -> "Nearby live buses"; boat -> "Nearby ferry terminals"; else -> "Nearby bus stops" })
        val f = AppGraph.location.freshFix()
        val current = stops
        when {
            f == null -> {
                ui.info("Waiting for GPS.")
                ui.button("Check again") { rebuild() }
            }
            current == null -> ui.info("Checking nearby stops…")
            current.isEmpty() -> ui.info(if (boat) "No listed ferry terminals near you." else "No listed bus stops near you.")
            else -> current.forEach { entry ->
                val hit = entry.hits.first()
                val walk = entry.walk?.let { "${Phrases.distance(it)} walking" }
                    ?: "${Phrases.distance(hit.distance)} away, straight line"
                val name = stopName(hit.route, hit.stop)
                val routes = entry.hits.map { it.route.ref.ifBlank { it.route.title } }.distinct().joinToString(", ")
                ui.button("$name, $walk. $routes.") { showStop(entry, name) }
            }
        }
        scroll.post {
            if (host.currentScreen() !== this) return@post
            if (!host.hasLocationPermission()) return@post
            if (current != null || f == null || job?.isActive == true) return@post
            job = host.scope.launch {
                stops = withContext(Dispatchers.IO) {
                    val kinds = if (boat) setOf(BusRoute.KIND_FERRY, BusRoute.KIND_VESSEL) else setOf(BusRoute.KIND_BUS)
                    val hits = AppGraph.busRoutes.all().asSequence().filter { it.kind in kinds && (!liveOnly || it.fromRtl) }
                        .flatMap { route ->
                            val topology = BusRouteTopology(route)
                            AppGraph.busRoutes.stopsNear(route, f.lat, f.lon, if (boat) 2500.0 else 1000.0)
                                .filter { topology.destinationsFrom(it.index).isNotEmpty() }
                        }.sortedBy { it.distance }.toList()
                    val groups = hits.groupBy { h ->
                        h.stop.code.takeIf { it.isNotBlank() } ?: "${h.stop.name}:${h.stop.lat}:${h.stop.lon}"
                    }.values.take(22)
                    val points = groups.map { LatLon(it.first().stop.lat, it.first().stop.lon) }
                    val distances = OfflineRouter.walkingDistances(LatLon(f.lat, f.lon), points)
                    groups.zip(distances) { group, distance -> Stop(group, distance) }
                        .sortedWith(compareBy({ it.walk == null }, { it.walk ?: it.hits.first().distance }))
                }
                if (host.currentScreen() === this@NearbyTransportScreen) rebuild()
            }
        }
        if (!host.hasLocationPermission()) ui.button("Enable location") { host.requestPermissionsIfNeeded() }
        ui.button("Back") { host.back() }
        return scroll
    }

    private fun showStop(entry: Stop, name: String) {
        val stop = entry.hits.first().stop
        val options = entry.hits.distinctBy { it.route.id to it.index }.map { hit ->
            val schedule = nextTimes(hit.stop).takeIf(String::isNotBlank)?.let { ". Scheduled $it" }.orEmpty()
            if (liveOnly) "Live buses on ${routeTitle(hit.route)}$schedule" to {
                host.show { LiveBusRouteScreen(hit.route.id, hit, entry.walk?.div(1.25)) }
            } else routeTitle(hit.route) + schedule to { host.show { BusRouteScreen(hit.route.id, hit.index) } }
        }
        val walk = "Walk to this stop" to {
            val place = SavedLocation(SavedLocation.newId(), name, stop.lat, stop.lon, 0.0)
            Selection.placeTo = place
            AppGraph.nav.start(Destination.of(place), TravelMode.WALKING)
            host.showNavigation()
        }
        host.show { ChoiceScreen(name, null, listOf(walk) + options) }
    }

    override fun onDispose() { job?.cancel(); job = null }
    override fun onSecond() { if (stops == null && job?.isActive != true && AppGraph.location.freshFix() != null) rebuild() }
}

internal class LiveBoatsScreen : Screen() {
    override fun create(): View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Live boats")
        ui.info("FollowMe live data needs an authorized API key. Ferry routes and schedules are available separately.")
        ui.button("Open FollowMe public tracking") {
            runCatching { host.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://m.followme.mv/public/"))) }
                .onFailure { host.speak("No browser is available.") }
        }
        ui.button("Back") { host.back() }
        return scroll
    }
}
