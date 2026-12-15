package mv.haluvi.navigation.ui

import android.view.View
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.data.BusRoute
import mv.haluvi.navigation.data.BusRouteTopology
import mv.haluvi.navigation.data.BusStop
import mv.haluvi.navigation.data.Island
import mv.haluvi.navigation.data.RouteStop
import mv.haluvi.navigation.data.SavedLocation
import mv.haluvi.navigation.data.TripRoute
import mv.haluvi.navigation.nav.BuiltinMaps
import mv.haluvi.navigation.nav.OfflineRouter
import mv.haluvi.navigation.nav.Phrases
import mv.haluvi.navigation.transport.BusRouteText
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

const val RTL_CREDIT = "Bus and ferry data: RTL (Raajje Transport Link). Times can change."

fun distText(lat: Double, lon: Double): String {
    val f = AppGraph.location.fix ?: return ""
    return ", " + Phrases.distance(Geo.distance(f.lat, f.lon, lat, lon)) +
        ", " + Phrases.where(AppGraph.compass.heading, Geo.bearing(f.lat, f.lon, lat, lon))
}

private fun simple(s: String) = s.lowercase().replace(Regex("[^a-z]"), "")

/** The island of a ferry stop: by its key, else by name among the other islands (airports, industrial islands). */
fun stopIsland(s: BusStop): Island? {
    val g = AppGraph
    g.islands.byKey(s.island)?.let { return it }
    g.shapes.extras.firstOrNull { it.key == s.island }?.let { return it }
    val n = simple(s.name.substringAfter('.'))
    return g.shapes.extras.firstOrNull { simple(it.name) == n }
}

/** Spoken stop name: the island for ferry stops ("Dhidhoo" for "Ha.Dhihdhoo"). */
fun stopName(r: BusRoute, s: BusStop): String =
    if (r.isFerry) stopIsland(s)?.name ?: s.name.substringAfter('.').trim() else s.name

/** "R10 Orchid", "Ferry S1C1: Thuraakunu to Dhidhoo", "Vilimale Ferry". */
fun routeTitle(r: BusRoute): String =
    if (r.isFerry && r.stops.size >= 2) "Ferry ${r.ref}: ${stopName(r, r.stops.first())} to ${stopName(r, r.stops.last())}" else r.title

private fun kindWord(r: BusRoute) = if (r.isBoat) "ferry" else "bus"

/** The next times at a stop: "next at 14:15, 14:30 and 14:45", or "" when RTL gives no times. */
fun nextTimes(s: BusStop, count: Int = 3): String {
    if (s.times.isEmpty()) return ""
    val c = Calendar.getInstance(TimeZone.getTimeZone("Indian/Maldives"))
    val now = String.format(Locale.US, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
    val times = s.times.distinct().sorted()
    val next = times.filter { it >= now }.take(count)
    return if (next.isEmpty()) "no later published time today, first listed at ${times.first()}"
    else "next at " + if (next.size == 1) next[0] else next.dropLast(1).joinToString(", ") + " and " + next.last()
}

private fun stopLabel(r: BusRoute, i: Int, s: BusStop): String =
    "${i + 1}. ${stopName(r, s)}" + (s.details.takeIf { it.isNotBlank() }?.let { ", $it" } ?: "")

/** Walking to a stop: the saved bus stop place there, or the stop itself. */
fun goToBusStop(host: MainActivity, r: BusRoute, s: BusStop) {
    val near = AppGraph.store.nearest(s.lat, s.lon, category = "bus").firstOrNull()?.takeIf { it.distance <= 30 }?.loc
    goToPlace(host, near ?: SavedLocation(SavedLocation.newId(), stopName(r, s), s.lat, s.lon, 0.0, categoryId = if (r.isBoat) "ferry" else "bus"))
}

/** Start the selected ordered journey. Boarding always needs the rider's confirmation. */
fun startBusRide(host: MainActivity, r: BusRoute, on: Int, off: Int, alreadyAboard: Boolean = false,
                 destination: SavedLocation? = null) {
    if (!host.hasLocationPermission()) { host.requestPermissionsIfNeeded(); return }
    val journey = BusRouteTopology(r).journey(on, off)
    if (journey == null) {
        host.speak("This service does not go from that boarding stop to your destination.")
        return
    }
    val stops = journey.occurrences.mapTo(ArrayList()) { occurrence ->
        val s = occurrence.stop
        if (r.isFerry) {
            val island = stopIsland(s)
            if (island != null) RouteStop(island.name, island.lat, island.lon, RouteStop.KIND_ISLAND, island.key)
            else RouteStop(stopName(r, s), s.lat, s.lon, RouteStop.KIND_ISLAND)
        } else RouteStop(s.name, s.lat, s.lon, RouteStop.KIND_PLACE)
    }
    val trip = TripRoute("bus:${r.id}:$on", routeTitle(r), stops)
    confirmSwitchRide(host, trip.name) {
        AppGraph.routeTrip.start(trip, journey.stopsAfterBoarding, announceAll = true, transport = journey,
            alreadyAboard = alreadyAboard, destination = destination)
        AppGraph.nav.stop(silent = true)
        host.show { RouteTripScreen() }
    }
}

fun chooseGetOn(host: MainActivity, r: BusRoute, off: Int, alreadyAboard: Boolean = false,
                destination: SavedLocation? = null) {
    val choices = BusRouteTopology(r).boardingFor(off)
    if (choices.isEmpty()) { host.speak("There are no boarding stops on this service for that destination."); return }
    val title = if (alreadyAboard) "Which stop did you last leave?" else "Where do you get on?"
    host.show { ChoiceScreen(title, "${routeTitle(r)}. Your stop: ${stopName(r, r.stops[off])}.",
        choices.map { occurrence ->
            val (_, i, stop) = occurrence
            val timing = if (alreadyAboard) "" else nextTimes(stop).takeIf(String::isNotBlank)?.let { ", scheduled $it" }.orEmpty()
            stopLabel(r, i, stop) + distText(stop.lat, stop.lon) + timing to
                { startBusRide(host, r, i, off, alreadyAboard, destination) }
        }) }
}

private fun chooseGetOff(host: MainActivity, r: BusRoute, on: Int) {
    val topology = BusRouteTopology(r)
    host.show { ChoiceScreen("Where do you get off?", "Getting on at ${stopName(r, r.stops[on])}.",
        topology.destinationsFrom(on).map { occurrence ->
            val i = occurrence.index
            val count = topology.journey(on, i)!!.stopsAfterBoarding
            "${stopLabel(r, i, occurrence.stop)}, $count ${if (count == 1) "stop" else "stops"}" to
                { startBusRide(host, r, on, i) }
        }) }
}

/** Destination first, with an explicit already-aboard path and a changeable boarding stop. */
fun rideBus(host: MainActivity, r: BusRoute, off: Int? = null, destination: SavedLocation? = null) {
    val topology = BusRouteTopology(r)
    if (off == null) {
        val destinations = topology.stops.filter { topology.boardingFor(it.index).isNotEmpty() }
        if (destinations.isEmpty()) { host.speak("This route has too few stops."); return }
        host.show { ChoiceScreen("Where do you get off?", routeTitle(r) + ".", destinations.map {
            stopLabel(r, it.index, it.stop) + distText(it.stop.lat, it.stop.lon) to
                { host.back(); rideBus(host, r, it.index, destination) }
        }) }
        return
    }
    val already = (if (r.isBoat) "I'm already on the ferry" else "I'm already on the bus") to
        { chooseGetOn(host, r, off, alreadyAboard = true, destination = destination) }
    val manual = "Choose where I get on" to { chooseGetOn(host, r, off, destination = destination) }
    val f = AppGraph.location.freshFix(20_000)
    val candidates = topology.boardingFor(off)
    if (candidates.isEmpty()) { host.speak("There are no boarding stops on this service for that destination."); return }
    if (f == null) {
        host.show { ChoiceScreen(routeTitle(r), "Waiting for GPS.", listOf(manual, already)) }
        return
    }
    val near = candidates.map { it to Geo.distance(f.lat, f.lon, it.stop.lat, it.stop.lon) }
    val best = near.minOf { it.second }
    val (occurrence, distance) = near.filter { it.second <= best + if (r.isBoat) 300.0 else 40.0 }
        .minWith(compareBy({ topology.journey(it.first.index, off)!!.stopsAfterBoarding }, { it.second }, { it.first.index }))
    val count = topology.journey(occurrence.index, off)!!.stopsAfterBoarding
    val stop = occurrence.stop
    val timing = nextTimes(stop).takeIf(String::isNotBlank)?.let { " Scheduled $it." }.orEmpty()
    val line = "Board at ${stopName(r, stop)}, ${Phrases.distance(distance)} away (straight line).$timing " +
        "Your stop: ${stopName(r, r.stops[off])}, $count ${if (count == 1) "stop" else "stops"} later."
    host.show { ChoiceScreen(routeTitle(r), line, listOf(
        "Use this boarding stop" to { startBusRide(host, r, occurrence.index, off, destination = destination) },
        manual, already
    )) }
}

/** "Greater Malé", "Kulhudhuffushi", "Addu City" for RTL area names. */
fun prettyArea(a: String): String = when {
    a.isBlank() -> "Other"
    a == "Greater Male" -> "Greater Malé"
    else -> a.substringAfter('.').trim().replace("Kulhudhufushi", "Kulhudhuffushi")
}

/** One bus or ferry route: Start or Stop, stops, times, more options. [nearIndex]: the stop near you (from Near me). */
class BusRouteScreen(private val id: String, private val nearIndex: Int? = null) : Screen() {
    private var wasActive = false
    private val liveCounts = RouteBusCounts(this)
    override fun create(): View {
        liveCounts.clear()
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        val r = g.busRoutes.byId(id)
        if (r == null) { titleView = ui.title("Route not found"); ui.button("Back") { host.back() }; return scroll }
        titleView = ui.title(routeTitle(r))
        val journey = if (r.fromRtl && r.kind == BusRoute.KIND_BUS) BusRouteText.journey(r)
            else "From ${stopName(r, r.stops.first())} to ${stopName(r, r.stops.last())}."
        val info = arrayListOf("$journey ${r.stops.size} stops.")
        if (r.area.isNotBlank() && !r.isFerry) info.add("${prettyArea(r.area)}.")
        if (r.fare.isNotBlank()) info.add("Fare ${r.fare.removeSuffix(".0")} rufiyaa.")
        info.add(when { !r.builtin -> "Made by you."; r.edited -> "Changed by you."; r.fromRtl -> "From RTL."; else -> "From OpenStreetMap." })
        ui.info(info.joinToString(" "))
        if (r.fromRtl && r.kind == BusRoute.KIND_BUS) {
            val live = ui.button("Live buses") { host.show { LiveBusRouteScreen(id) } }
            liveCounts.bind(live, r, "Live buses. ")
        }
        val near = nearIndex?.takeIf { it in r.stops.indices }
        val boarding = near?.takeIf { BusRouteTopology(r).destinationsFrom(it).isNotEmpty() }
        val active = g.routeTrip.busRouteId == r.id
        wasActive = active
        if (active) ui.button("Stop ride", color = UiColors.BUTTON_STOP) { g.routeTrip.stop(); rebuild() }
        else if (r.stops.size >= 2) ui.button("Start" + (boarding?.let { ", getting on at ${stopName(r, r.stops[it])}" } ?: ""), color = UiColors.BUTTON_ON) {
            if (!host.hasLocationPermission()) { host.requestPermissionsIfNeeded(); return@button }
            if (boarding != null) chooseGetOff(host, r, boarding) else rideBus(host, r)
        }
        if (near != null) ui.button("Go to the stop: ${stopName(r, r.stops[near])}" + distText(r.stops[near].lat, r.stops[near].lon)) { goToBusStop(host, r, r.stops[near]) }
        ui.button("Stops (${r.stops.size})") { host.show { BusStopsScreen(id) } }
        val ts = r.stops[near ?: 0]
        if (ts.times.isNotEmpty()) ui.button("Times at ${stopName(r, ts)}: ${nextTimes(ts)}") {
            host.show { TextScreen("Times at ${stopName(r, ts)}", listOf(ts.times.joinToString(", "), RTL_CREDIT)) }
        }
        val self = this
        ui.button("More options") {
            val opts = ArrayList<Pair<String, () -> Unit>>()
            opts.add("Rename route" to {
                host.show { TextInputScreen("Rename route", "Route name", r.title) { n -> r.name = n; r.ref = ""; g.busRoutes.changed(r); host.speak("Saved."); host.backTo(self) } }
            })
            if (!r.isFerry) opts.add("Add a stop at the end" to { host.backTo(self); addStopAt(host, r, r.stops.size) })
            if (r.builtin && r.edited) opts.add("Undo my changes" to {
                host.show { ConfirmScreen("Undo your changes to ${routeTitle(r)}?", "Undo changes") {
                    g.busRoutes.restore(r.id, BuiltinMaps.busRoutesJson(), BuiltinMaps.rtlJson()); host.speak("Restored."); host.backTo(self)
                } }
            })
            opts.add("Delete route" to {
                host.show { ConfirmScreen("Delete the route ${routeTitle(r)}?", "Delete") {
                    if (g.routeTrip.busRouteId == r.id) g.routeTrip.stop(silent = true)
                    g.busRoutes.delete(r.id); host.speak("Deleted."); host.backTo(self); host.back()
                } }
            })
            host.show { ChoiceScreen("More options", routeTitle(r), opts) }
        }
        if (r.fromRtl) ui.info(RTL_CREDIT)
        ui.button("Back") { host.back() }
        liveCounts.ready(scroll)
        return scroll
    }

    override fun onDispose() { liveCounts.dispose() }
    override fun onSecond() {
        liveCounts.tick()
        if ((AppGraph.routeTrip.busRouteId == id) != wasActive) rebuild()
    }
}

/** The stops of a bus or ferry route, with distance and next times. */
class BusStopsScreen(private val id: String) : Screen() {
    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        val r = g.busRoutes.byId(id)
        if (r == null) { titleView = ui.title("Route not found"); ui.button("Back") { host.back() }; return scroll }
        titleView = ui.title("Stops of ${routeTitle(r)}: ${r.stops.size}")
        r.stops.forEachIndexed { i, s ->
            val t = nextTimes(s, 2).takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""
            ui.button(stopLabel(r, i, s) + distText(s.lat, s.lon) + t) { host.show { BusStopScreen(id, i) } }
        }
        ui.button("Back") { host.back() }
        return scroll
    }
}

/** Adds a stop to [r] at position [index]: here, or a place. */
fun addStopAt(host: MainActivity, r: BusRoute, index: Int) {
    val g = AppGraph
    fun add(s: BusStop) {
        r.stops.add(index.coerceIn(0, r.stops.size), s); g.busRoutes.changed(r)
        host.speak("Added ${s.name}, stop ${index + 1}."); host.back()
    }
    host.show {
        ChoiceScreen("Add a stop", "It becomes stop ${index + 1}.", listOf(
            "Here, where I am" to {
                val f = g.location.fix
                if (f == null || f.accuracy > 40) host.speak("GPS is not accurate enough. Try again in an open area.")
                else {
                    val near = g.store.nearest(f.lat, f.lon, category = "bus").firstOrNull()?.takeIf { it.distance <= 40 }?.loc
                    if (near != null) add(BusStop(near.name, near.lat, near.lon))
                    else host.show { TextInputScreen("Stop name", "Stop name", "") { n -> host.back(); add(BusStop(n, f.lat, f.lon)) } }
                }
            },
            "Choose a bus stop or place" to {
                host.show { ChoosePlaceScreen("Choose the stop", startCategory = "bus") { loc -> host.back(); add(BusStop(loc.name, loc.lat, loc.lon)) } }
            }
        ))
    }
}

class BusStopScreen(private val routeId: String, private val index: Int) : Screen() {
    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        val r = g.busRoutes.byId(routeId)
        val s = r?.stops?.getOrNull(index)
        if (r == null || s == null) { titleView = ui.title("Stop not found"); ui.button("Back") { host.back() }; return scroll }
        titleView = ui.title(stopLabel(r, index, s))
        ui.info("${routeTitle(r)}, stop ${index + 1} of ${r.stops.size}" + distText(s.lat, s.lon) + "." +
            (nextTimes(s, 5).takeIf { it.isNotBlank() }?.let { " Times: $it." } ?: "") +
            (s.dv.takeIf { it.isNotBlank() }?.let { " Dhivehi name: $it." } ?: ""))
        fun done(msg: String) { g.busRoutes.changed(r); host.speak(msg); host.back() }
        ui.button("Go to this stop", color = UiColors.BUTTON_ON) { goToBusStop(host, r, s) }
        if (BusRouteTopology(r).destinationsFrom(index).isNotEmpty()) ui.button("Ride from here") { chooseGetOff(host, r, index) }
        if (s.times.isNotEmpty()) ui.button("All times at this stop: ${s.times.size}") {
            host.show { TextScreen("Times at ${stopName(r, s)}", listOf(s.times.joinToString(", "), RTL_CREDIT)) }
        }
        ui.button("Rename") {
            host.show { TextInputScreen("Rename stop", "Stop name", s.name) { n -> s.name = n; g.busRoutes.changed(r); host.speak("Saved."); host.back(); host.back() } }
        }
        if (!r.isFerry) {
            ui.button("Add a stop after this one") { addStopAt(host, r, index + 1) }
            ui.button("Move this stop to my location") {
                val f = g.location.fix
                if (f == null || f.accuracy > 30) host.speak("GPS is not accurate enough. Try again in an open area.")
                else { s.lat = f.lat; s.lon = f.lon; done("Stop moved to your location.") }
            }
        }
        ui.button("Remove this stop", color = UiColors.BUTTON_STOP) {
            host.show { ConfirmScreen("Remove ${stopName(r, s)} from ${routeTitle(r)}?", "Remove") { r.stops.removeAt(index); g.busRoutes.changed(r); host.speak("Removed."); host.back(); host.back() } }
        }
        ui.button("Back") { host.back() }
        return scroll
    }
}

/**
 * Which bus or ferry goes to a place (or to an island, [islandKey]): routes with a stop near it, and where to get on
 * near you.
 */
class BusesToPlaceScreen(private val name: String, private val lat: Double, private val lon: Double,
                         private val islandKey: String? = null, private val transportKind: String? = null,
                         private val destination: SavedLocation? = null, private val origin: LatLon? = null) : Screen() {
    private data class Option(val route: BusRoute, val on: Int?, val onD: Double, val off: Int, val offD: Double,
                              val stops: Int = 0, val startWalk: Double? = null, val endWalk: Double? = null) {
        val totalWalk get() = startWalk?.let { a -> endWalk?.let { b -> a + b } }
    }
    private var loadedAt: LatLon? = null
    private var loading: Job? = null
    private var options: List<Option>? = null

    override fun create(): View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        val transport = when {
            islandKey != null || transportKind == BusRoute.KIND_FERRY -> "Ferries"
            transportKind == BusRoute.KIND_BUS -> "Buses"
            else -> "Buses and ferries"
        }
        titleView = ui.title("$transport to $name")
        val found = options
        when {
            found == null -> ui.info("Finding direct services…")
            found.isEmpty() -> ui.info("No matching service stops near $name.")
            else -> {
                if (loadedAt == null) ui.info("Choose a boarding stop or wait for GPS.")
                val leastWalking = found.firstOrNull { it.totalWalk != null }?.takeIf { found.count { it.totalWalk != null } > 1 }
                found.forEach { option -> addOption(ui, option, option === leastWalking) }
            }
        }
        scroll.post { if (host.currentScreen() === this) loadIfNeeded() }
        ui.info(RTL_CREDIT)
        ui.button("Back") { host.back() }
        return scroll
    }

    private fun loadIfNeeded() {
        val from = origin ?: AppGraph.location.freshFix()?.let { LatLon(it.lat, it.lon) }
        if (loading?.isActive == true || (options != null && (loadedAt != null || from == null))) return
        loading = host.scope.launch {
            options = withContext(Dispatchers.IO) { findOptions(from) }
            loadedAt = from
            if (host.currentScreen() === this@BusesToPlaceScreen) rebuild()
        }
    }

    private fun findOptions(from: LatLon?): List<Option> {
        val g = AppGraph
        val plans = ArrayList<Option>()
        for (route in g.busRoutes.all()) {
            if (islandKey != null && !route.isFerry) continue
            if (transportKind == BusRoute.KIND_BUS && route.isBoat || transportKind == BusRoute.KIND_FERRY && !route.isBoat) continue
            val topology = BusRouteTopology(route)
            val nearbyDestinations = if (islandKey != null) {
                topology.stops.filter { stopIsland(it.stop)?.key == islandKey }.map {
                    mv.haluvi.navigation.data.BusStopHit(route, it.index, 0.0)
                }
            } else g.busRoutes.stopsNear(route, lat, lon, if (route.isBoat) 2500.0 else 500.0)
            val destinations = nearbyDestinations.filter { topology.boardingFor(it.index).isNotEmpty() }
            if (destinations.isEmpty()) continue
            val boarding = from?.let { g.busRoutes.stopsNear(route, it.lat, it.lon, if (route.isBoat) 3000.0 else 800.0) }.orEmpty()
            val choices = boarding.flatMap { a ->
                destinations.mapNotNull { b ->
                    topology.journey(a.index, b.index)?.let {
                        Option(route, a.index, a.distance, b.index, b.distance, it.stopsAfterBoarding)
                    }
                }
            }.sortedWith(compareBy({ it.onD + it.offD }, { it.stops }))
            if (choices.isEmpty()) plans.add(Option(route, null, 0.0, destinations.first().index, destinations.first().distance))
            else plans.addAll(choices.take(4))
        }

        val roadPlans = plans.filter { it.on != null && !it.route.isBoat }
        fun points(plans: List<Option>, index: (Option) -> Int) = plans.mapTo(LinkedHashSet()) { o ->
            o.route.stops[index(o)].let { LatLon(it.lat, it.lon) }
        }.take(24)
        fun walks(anchor: LatLon?, locations: List<LatLon>, reverse: Boolean): Map<LatLon, Double?> =
            if (anchor == null || locations.isEmpty()) emptyMap()
            else locations.zip(OfflineRouter.walkingDistances(anchor, locations, towardsOrigin = reverse)).toMap()
        val boardingWalks = walks(from, points(roadPlans) { it.on!! }, false)
        val alightingWalks = walks(LatLon(lat, lon), points(roadPlans) { it.off }, true)
        val choices = plans.map { p ->
            if (p.on == null || p.route.isBoat) p else {
                val on = p.route.stops[p.on]
                val off = p.route.stops[p.off]
                p.copy(startWalk = boardingWalks[LatLon(on.lat, on.lon)], endWalk = alightingWalks[LatLon(off.lat, off.lon)])
            }
        }
        val priority = compareBy<Option>({ it.on == null }, { it.totalWalk == null }, { it.totalWalk ?: it.onD + it.offD },
            { it.stops }, { it.route.id })
        return choices.sortedWith(priority).distinctBy { it.route.id }
    }

    private fun addOption(ui: UiBuilder, option: Option, leastWalking: Boolean) {
        val route = option.route
        val offStop = route.stops[option.off]
        val on = option.on
        val prefix = if (leastWalking) "Least walking. " else ""
        val label = if (on != null) {
            val onStop = route.stops[on]
            val t = nextTimes(onStop, 2).takeIf(String::isNotBlank)?.let { ". Scheduled $it" }.orEmpty()
            fun leg(distance: Double, walking: Double?) = walking?.let { "${Phrases.distance(it)} walking" }
                ?: "${Phrases.distance(distance)} straight line"
            "$prefix${routeTitle(route)}. Direct. Board at ${stopName(route, onStop)}, ${leg(option.onD, option.startWalk)}$t. " +
                "Get off at ${stopName(route, offStop)}, ${option.stops} ${if (option.stops == 1) "stop" else "stops"} later" +
                if (option.offD > 0) ", ${leg(option.offD, option.endWalk)} from $name." else "."
        } else "${routeTitle(route)}. Stops at ${stopName(route, offStop)}. Choose a boarding stop."
        ui.button(label) {
            if (on != null) host.show {
                ChoiceScreen(routeTitle(route), null, listOf(
                    "Board at ${stopName(route, route.stops[on])}" to { startBusRide(host, route, on, option.off, destination = destination) },
                    (if (route.isBoat) "I'm already on the ferry" else "I'm already on the bus") to
                        { chooseGetOn(host, route, option.off, alreadyAboard = true, destination = destination) },
                    "Choose another stop to get on" to { chooseGetOn(host, route, option.off, destination = destination) },
                    "Route details" to { host.show { BusRouteScreen(route.id) } }
                ))
            } else rideBus(host, route, option.off, destination)
        }
    }

    override fun onSecond() { loadIfNeeded() }
    override fun onDispose() { loading?.cancel(); loading = null }
}
