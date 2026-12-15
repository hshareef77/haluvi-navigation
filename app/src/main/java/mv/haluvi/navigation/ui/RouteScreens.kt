package mv.haluvi.navigation.ui

import android.view.View
import android.widget.TextView
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.Island
import mv.haluvi.navigation.data.RouteStop
import mv.haluvi.navigation.data.TripRoute
import mv.haluvi.navigation.data.SavedLocation
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.nav.Destination
import mv.haluvi.navigation.nav.Phrases
import mv.haluvi.navigation.nav.stopDistance

/** A screen with one text field and Save. */
class TextInputScreen(private val title: String, private val label: String, private val initial: String,
                      private val onSave: (String) -> Unit) : Screen() {
    override fun create(): View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title(title)
        val e = ui.edit(label, initial)
        ui.button("Save", color = UiColors.BUTTON_ON) {
            val t = e.text.toString().trim()
            if (t.isEmpty()) host.speak("Type a name first.") else onSave(t)
        }
        ui.button("Back") { host.back() }
        return scroll
    }
}

private fun stopLabel(i: Int, s: RouteStop) = "${i + 1}. ${s.name}" + if (s.isIsland) ", island" else ""

class RouteSettingsScreen : Screen() {
    override fun create(): View {
        val s = AppGraph.settings
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Route settings")
        ui.button("Announce: ${if (s.routeAnnounceAll) "every stop" else "only my stop"}") {
            s.routeAnnounceAll = !s.routeAnnounceAll
            host.say(if (s.routeAnnounceAll) "Every stop" else "Only my stop"); rebuild()
        }
        ui.button("Warn before my stop: ${Phrases.distance(s.routeWarnMeters.toDouble())}") {
            host.show(Pickers.meters(host, "Warn before my stop", listOf(100, 200, 300, 400, 600, 800), s.routeWarnMeters) { s.routeWarnMeters = it })
        }
        ui.info("You also hear \"Your stop is next\" when the stop before yours is reached.")
        ui.button("Back") { host.back() }
        return scroll
    }
}

/** One of your routes (place and island stops): Start or Stop, its stops, more options. */
class RouteEditScreen(private val id: String) : Screen() {
    private var wasActive = false
    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        PlacePick.handler = null
        val r = g.routes.byId(id)
        if (r == null) { titleView = ui.title("Route not found"); ui.button("Back") { host.back() }; return scroll }
        titleView = ui.title(r.name)
        val islands = r.stops.count { it.isIsland }
        ui.info(if (r.stops.isEmpty()) "No stops yet. Add stops in Stops." else
            "From ${r.stops.first().name} to ${r.stops.last().name}, ${r.stops.size} stops" + (if (islands > 0) ", $islands islands" else "") + ". Made by you.")
        val active = g.routeTrip.route?.id == r.id
        wasActive = active
        if (active) ui.button("Stop ride", color = UiColors.BUTTON_STOP) { g.routeTrip.stop(); rebuild() }
        else if (r.stops.size >= 2) ui.button("Start", color = UiColors.BUTTON_ON) {
            if (!host.hasLocationPermission()) { host.requestPermissionsIfNeeded(); return@button }
            confirmSwitchRide(host, r.name) {
                host.show {
                    ChoiceScreen("Where do you get off?", null, r.stops.mapIndexed { i, s ->
                        stopLabel(i, s) to { g.routeTrip.start(r, i); host.backTo(this@RouteEditScreen); host.show { RouteTripScreen() } }
                    })
                }
            }
        } else ui.info("Add at least 2 stops to start.")
        ui.button("Stops (${r.stops.size})") { host.show { TripStopsScreen(id) } }
        val self = this
        ui.button("More options") {
            host.show {
                ChoiceScreen("More options", r.name, listOf(
                    "Rename route" to {
                        host.show { TextInputScreen("Rename route", "Route name", r.name) { n -> r.name = n; g.routes.save(); host.speak("Saved."); host.backTo(self) } }
                    },
                    "Delete route" to {
                        host.show { ConfirmScreen("Delete the route ${r.name}?", "Delete") {
                            if (g.routeTrip.route?.id == r.id) g.routeTrip.stop(silent = true)
                            g.routes.delete(r.id); host.speak("Deleted."); host.backTo(self); host.back()
                        } }
                    }
                ))
            }
        }
        ui.button("Back") { host.back() }
        return scroll
    }

    override fun onSecond() { if ((AppGraph.routeTrip.route?.id == id) != wasActive) rebuild() }
}

/** The stops of one of your routes: change them, add place or island stops. */
class TripStopsScreen(private val id: String) : Screen() {
    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        PlacePick.handler = null
        val r = g.routes.byId(id)
        if (r == null) { titleView = ui.title("Route not found"); ui.button("Back") { host.back() }; return scroll }
        titleView = ui.title("Stops of ${r.name}: ${r.stops.size}")
        r.stops.forEachIndexed { i, s -> ui.button(stopLabel(i, s)) { host.show { StopOptionsScreen(id, i) } } }
        ui.button("Add place stop") { addPlaceStop(r) }
        ui.button("Add island stop") {
            host.show { AtollPickerScreen { isl -> addStop(r, islandStop(isl)); host.backTo(this@TripStopsScreen) } }
        }
        ui.button("Back") { host.back() }
        return scroll
    }

    private fun addStop(r: TripRoute, s: RouteStop) {
        r.stops.add(s); AppGraph.routes.save()
        host.speak("Added ${s.name}, stop ${r.stops.size}.")
    }

    private fun addPlaceStop(r: TripRoute) {
        val pick: (mv.haluvi.navigation.data.SavedLocation) -> Unit = { loc ->
            addStop(r, RouteStop(loc.name, loc.lat, loc.lon, RouteStop.KIND_PLACE))
            host.backTo(this@TripStopsScreen)
        }
        host.show {
            ChoiceScreen("Add place stop", null, listOf(
                "Choose a place" to { host.show { ChoosePlaceScreen("Choose stop", onPick = pick) } },
                "What's around me" to { PlacePick.handler = pick; host.show { AroundMeScreen() } },
                "This location" to {
                    val f = AppGraph.location.fix
                    if (f == null || f.accuracy > 50) host.speak("GPS is not ready. Try again in an open area.")
                    else host.show { TextInputScreen("This location", "Stop name", "") { n ->
                        addStop(r, RouteStop(n, f.lat, f.lon, RouteStop.KIND_PLACE)); host.backTo(this@TripStopsScreen)
                    } }
                }
            ))
        }
    }
}

/** Before starting a ride while another one runs: asks to stop that one first. */
fun confirmSwitchRide(host: MainActivity, newName: String, start: () -> Unit) {
    val cur = AppGraph.routeTrip.route
    if (cur == null) { start(); return }
    host.show { ConfirmScreen("Stop the ride on ${cur.name} and start $newName?", "Stop and start") {
        AppGraph.routeTrip.stop(silent = true); host.back(); start()
    } }
}

fun islandStop(isl: Island) = RouteStop(isl.name, isl.lat, isl.lon, RouteStop.KIND_ISLAND, isl.key)

class StopOptionsScreen(private val routeId: String, private val index: Int) : Screen() {
    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        val r = g.routes.byId(routeId)
        val s = r?.stops?.getOrNull(index)
        if (r == null || s == null) { titleView = ui.title("Stop not found"); ui.button("Back") { host.back() }; return scroll }
        titleView = ui.title(stopLabel(index, s))
        g.location.fix?.let { f -> ui.info("${Phrases.distance(stopDistance(s, f.lat, f.lon))} from you.") }
        fun done(msg: String) { g.routes.save(); host.speak(msg); host.back() }
        if (index > 0) ui.button("Move up") { r.stops.add(index - 1, r.stops.removeAt(index)); done("Moved up.") }
        if (index < r.stops.size - 1) ui.button("Move down") { r.stops.add(index + 1, r.stops.removeAt(index)); done("Moved down.") }
        ui.button("Rename") {
            host.show { TextInputScreen("Rename stop", "Stop name", s.name) { n -> s.name = n; g.routes.save(); host.speak("Saved."); host.back(); host.back() } }
        }
        if (!s.isIsland) ui.button("Move this stop to my location") {
            val f = g.location.fix
            if (f == null || f.accuracy > 30) host.speak("GPS is not accurate enough. Try again in an open area.")
            else { s.lat = f.lat; s.lon = f.lon; done("Stop moved to your location.") }
        }
        ui.button("Delete stop", color = UiColors.BUTTON_STOP) { r.stops.removeAt(index); done("Stop deleted.") }
        ui.button("Back") { host.back() }
        return scroll
    }
}

/**
 * While riding a bus, ferry or your own route, in the same layout as navigation: title, a large Next card,
 * a progress line, Repeat and Where am I, and a bar fixed at the bottom with More and Stop ride.
 */
class RouteTripScreen : Screen() {
    private var next: TextView? = null
    private var progress: TextView? = null
    private var wasActive = false
    private var live: LiveBusSession? = null

    override fun create(): View {
        val trip = AppGraph.routeTrip
        val r = trip.route
        live = trip.busRouteId?.let(::originalRtlBus)?.let(LiveBusSessions::get)
        wasActive = r != null
        if (r == null) {
            val (scroll, ui) = UiBuilder.scrolling(host)
            titleView = ui.title(trip.lastMessage.ifBlank { "Ride stopped" })
            next = null; progress = null
            trip.onwardDestination?.let { destination ->
                ui.button("I'm off. Walk to ${destination.name}") {
                    if (!host.hasLocationPermission()) { host.requestPermissionsIfNeeded(); return@button }
                    trip.takeOnwardDestination()
                    Selection.placeTo = destination
                    AppGraph.nav.start(Destination.of(destination), TravelMode.WALKING)
                    host.showNavigation()
                }
            }
            ui.button("Back") { host.back() }
            ui.button("Home") { host.showHome() }
            return scroll
        }
        val (root, ui, bar) = UiBuilder.withBottomBar(host)
        val stage = if (trip.waitingToBoard) "Board" else "Riding"
        titleView = ui.title("$stage ${r.name}" + (trip.targetStop?.let { " to ${it.name}" } ?: ""))
        // Double tap the Next card to hear it again.
        next = ui.card(nextText()).also { c ->
            c.isClickable = true
            c.setOnClickListener { host.speak(listOf(nextText(), progressText()).joinToString(" ")) }
            androidx.core.view.ViewCompat.replaceAccessibilityAction(c, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK, "hear again", null)
        }
        progress = ui.info(progressText())
        if (trip.waitingToBoard) {
            val boarding = trip.journey?.occurrences?.firstOrNull()?.stop
            // Island-only ferry stops give the island position. A walking destination needs an actual terminal.
            if (boarding != null && !r.stops.first().isIsland) {
                ui.button("Walk to boarding stop") {
                    val stop = SavedLocation(SavedLocation.newId(), boarding.name, boarding.lat, boarding.lon, 0.0)
                    AppGraph.nav.start(Destination.of(stop), TravelMode.WALKING)
                    host.show { NavigationScreen(returnToRide = true) }
                }
            }
            ui.button("I'm on board", color = UiColors.BUTTON_ON) {
                AppGraph.nav.stop(silent = true)
                trip.confirmBoarded()
                rebuild()
            }
        }
        // The same two rows as place and island navigation.
        val g = AppGraph
        val target = trip.targetStop?.name ?: "my stop"
        val shortName = if (target.length > 25) target.take(24).trimEnd() + "…" else target
        bar.row(
            "What's around me" to { host.show { AroundMeScreen() } },
            "Where is $shortName?" to { host.speak(trip.whereIsTargetText()) },
            "Background: ${if (g.settings.backgroundFeedback) "On" else "Off"}" to {
                g.settings.backgroundFeedback = !g.settings.backgroundFeedback
                host.say(if (g.settings.backgroundFeedback) "Background on" else "Background off"); rebuild()
            }
        ).getOrNull(1)?.contentDescription = "Where is $target?"
        bar.row(
            "Stops" to { host.show { ChoiceScreen("Stops of ${r.name}", progressText(), stopsList() + moreOptions()) } },
            "Where am I" to { whereAmI(host) },
            "Explore: ${if (g.explore.active) "On" else "Off"}" to {
                if (!host.hasLocationPermission()) host.requestPermissionsIfNeeded()
                else {
                    g.explore.toggle(); g.exploreByTrip = g.explore.active
                    host.say(if (g.explore.active) "Explore on" else "Explore off"); rebuild()
                }
            },
            "Stop" to { if (trip.waitingToBoard) g.nav.stop(silent = true); trip.stop(); rebuild() }
        )
        return root
    }

    /** The stops still ahead, in order, with their distance (tap to hear it). */
    private fun stopsList(): List<Pair<String, () -> Unit>> {
        val trip = AppGraph.routeTrip
        val r = trip.route ?: return emptyList()
        val f = AppGraph.location.fix
        return (trip.nextIndex..trip.targetIndex).mapNotNull { i ->
            val s = r.stops.getOrNull(i) ?: return@mapNotNull null
            val d = f?.let { ", " + Phrases.distance(stopDistance(s, it.lat, it.lon)) } ?: ""
            val label = "${i - trip.nextIndex + 1}. ${s.name}$d" + if (i == trip.targetIndex) ", your stop" else ""
            label to { host.speak(label) }
        }
    }

    /** "Next stop: Jetty No. 5, 300 meters." */
    private fun nextText(): String {
        val trip = AppGraph.routeTrip
        val n = trip.nextStop ?: return trip.lastMessage.ifBlank { "Starting." }
        val f = AppGraph.location.fix
        val d = f?.let {
            ", " + Phrases.distance(stopDistance(n, it.lat, it.lon)) + if (n.isIsland) " to the island" else " away, straight line"
        } ?: ""
        val label = when {
            trip.waitingToBoard -> "Boarding stop: "
            trip.nextIndex == trip.targetIndex -> "Your stop is next: "
            else -> "Next stop: "
        }
        val arrival = nextEstimate()?.text()?.replaceFirstChar(Char::lowercase)?.let { ", $it" }.orEmpty()
        return label + n.name + d + arrival + "."
    }

    private fun nextEstimate(): mv.haluvi.navigation.transport.BusProgressTracker.Estimate? {
        val trip = AppGraph.routeTrip
        val session = live ?: return null
        val code = trip.matchedBusCode ?: return null
        val next = trip.nextOccurrence ?: return null
        if (!session.matchesUpcoming(code, next)) return null
        return session.officialStop(next)?.let { session.estimate(code, it) }
    }

    /** "4 stops left. Your stop: Maaveyo Magu." */
    private fun progressText(): String {
        val trip = AppGraph.routeTrip
        val t = trip.targetStop ?: return ""
        if (trip.waitingToBoard) return "Confirm when you are on board. Your stop: ${t.name}."
        val left = trip.stopsLeft
        val v = AppGraph.location.fix?.speedMps
        val speed = if (v == null || v < 0.5) "" else ", ${(v * 3.6).toInt()} km/h"
        val destinationEta = trip.matchedBusCode?.let { code ->
            val session = live ?: return@let null
            val next = trip.nextOccurrence ?: return@let null
            if (!session.matchesUpcoming(code, next)) return@let null
            trip.journey?.occurrences?.lastOrNull()?.let(session::officialStop)?.let { session.estimate(code, it) }
        }?.text()?.replaceFirstChar(Char::lowercase)?.let { ", destination $it" }.orEmpty()
        val bridge = AppGraph.location.fix?.let { mv.haluvi.navigation.nav.SurfaceClassifier.classify(it) as? mv.haluvi.navigation.nav.LocationSurface.Bridge }
        val place = bridge?.let { " On ${it.label}." }.orEmpty()
        return (if (left == 1) "1 stop left" else "$left stops left") + ", your stop: ${t.name}$destinationEta$speed.$place"
    }

    /** The last announcement, and fixing a bus route on a ride (saved for your next rides). */
    private fun moreOptions(): List<Pair<String, () -> Unit>> {
        val trip = AppGraph.routeTrip
        val opts = ArrayList<Pair<String, () -> Unit>>()
        opts.add("Last announcement" to { host.speak(trip.lastMessage.ifBlank { "Nothing yet." }) })
        live?.let { session ->
            opts.add((if (trip.matchedBusCode == null) "Choose my live bus" else "Change my live bus") to {
                val buses = session.orderedBuses().takeIf { session.fresh(android.os.SystemClock.elapsedRealtime()) }.orEmpty()
                if (buses.isEmpty()) host.speak("No current live buses are available. Stop alerts continue using your phone GPS.")
                else host.show { ChoiceScreen("Choose the bus you are riding", null,
                    buses.map { bus -> session.label(bus) to { trip.selectLiveBus(bus.code); host.back(); host.back() } } +
                        ("Use phone GPS only" to { trip.selectLiveBus(null); host.back(); host.back() })) }
            })
        }
        val bus = trip.busRouteId?.let { AppGraph.busRoutes.byId(it) }
        if (bus != null && !trip.waitingToBoard) {
            opts.add("Correct the next stop" to {
                val route = trip.route
                if (route != null) host.show { ChoiceScreen("Which stop is next?", null,
                    (1..trip.targetIndex).map { i ->
                        "${route.stops[i].name}, stop $i of this ride" to { trip.correctUpcomingStop(i); host.back(); host.back() }
                    }) }
            })
        }
        if (bus != null && !bus.isFerry) {
            opts.add("A stop is missing here: add it" to {
                val f = AppGraph.location.fix
                if (f == null || f.accuracy > 40) host.speak("GPS is not accurate enough. Try again in a moment.")
                else {
                    val near = AppGraph.store.nearest(f.lat, f.lon, category = "bus").firstOrNull()?.takeIf { it.distance <= 40 }?.loc
                    val occurrence = trip.nextOccurrence ?: return@to
                    val at = bus.stops.indexOfFirst { it === occurrence.stop }
                    if (at < 0) { host.speak("This route changed. Add the stop in the route's stops."); return@to }
                    fun add(n: String, lat: Double, lon: Double) {
                        bus.stops.add(at, mv.haluvi.navigation.data.BusStop(n, lat, lon)); AppGraph.busRoutes.changed(bus)
                        host.speak("Added $n to ${routeTitle(bus)}. It is used from your next ride.")
                    }
                    if (near != null) { add(near.name, near.lat, near.lon); host.back() }
                    else host.show { TextInputScreen("Stop name", "Stop name", "") { n -> add(n, f.lat, f.lon); host.back(); host.back() } }
                }
            })
            trip.nextOccurrence?.let { occurrence ->
                val ns = occurrence.stop
                opts.add("The next stop, ${ns.name}, is wrong: remove it" to {
                    host.show { ConfirmScreen("Remove ${ns.name} from ${routeTitle(bus)}? It is used from your next ride.", "Remove") {
                        val at = bus.stops.indexOfFirst { it === ns }
                        if (at >= 0) { bus.stops.removeAt(at); AppGraph.busRoutes.changed(bus); host.speak("Removed.") }
                        else host.speak("This route was changed. Remove the stop in the route's stops.")
                        host.back(); host.back()
                    } }
                })
            }
        }
        return opts
    }

    override fun onSecond() {
        val trip = AppGraph.routeTrip
        if (trip.active != wasActive) { rebuild(); return }
        if (trip.active) live?.refreshForRide(host.scope)
        next?.let { val text = nextText(); if (it.text != text) it.text = text }
        progress?.let { val text = progressText(); if (it.text != text) it.text = text }
    }
}

/** Recording a route while riding: save or skip each stop, then finish. */
class RecordRouteScreen : Screen() {
    private var status: TextView? = null
    private var hadCandidate = false

    override fun create(): View {
        val g = AppGraph
        val rec = g.routeRecorder
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Recording: ${rec.name}")
        if (rec.busMode) ui.info("Bus stops on the map are added by themselves as you pass them. When the bus stops somewhere else, you can save that stop too.")
        status = ui.info(rec.status)
        val c = rec.candidate
        hadCandidate = c != null
        val f = c ?: g.location.fix
        if (f != null) {
            val near = g.store.nearest(f.lat, f.lon).firstOrNull()?.takeIf { it.distance <= 60 }?.loc?.name
            val placeName = near ?: "Stop ${rec.stops.size + 1}"
            ui.button((if (c != null) "Save stop: " else "Add stop here: ") + placeName, color = if (c != null) UiColors.BUTTON_ON else UiColors.BUTTON) {
                rec.addStop(RouteStop(placeName, f.lat, f.lon, RouteStop.KIND_PLACE)); host.speak("Saved $placeName."); rebuild()
            }
            val isl = g.shapes.nearby(f.lat, f.lon, 5000.0).firstOrNull { it.shore <= 500 }?.island
            if (isl != null) ui.button("Save island stop: ${isl.name}") {
                rec.addStop(islandStop(isl)); host.speak("Saved ${isl.name}."); rebuild()
            }
            ui.button("Save with a name") {
                host.show { TextInputScreen("Stop name", "Stop name", near ?: "") { n ->
                    rec.addStop(RouteStop(n, f.lat, f.lon, RouteStop.KIND_PLACE)); host.speak("Saved $n."); host.back()
                } }
            }
            if (c != null) ui.button("Skip, not a stop") { rec.skip(); rebuild() }
        } else ui.info("Waiting for GPS.")
        if (rec.stops.isNotEmpty()) {
            ui.heading("Stops: ${rec.stops.size}")
            rec.stops.forEachIndexed { i, s -> ui.info(stopLabel(i, s)) }
        }
        ui.button("Finish and save route", color = UiColors.BUTTON_ON) {
            val bus = rec.busMode
            val r = rec.finish()
            if (r == null || (bus && r.stops.size < 2)) host.speak("Not enough stops saved. Nothing to keep.")
            else if (bus) {
                g.busRoutes.add(mv.haluvi.navigation.data.BusRoute(mv.haluvi.navigation.data.BusRoute.newId(), "", r.name, r.stops.first().name,
                    r.stops.last().name, "", r.stops.map { mv.haluvi.navigation.data.BusStop(it.name, it.lat, it.lon) }.toMutableList()))
                host.speak("Bus route ${r.name} saved with ${r.stops.size} stops.")
            } else { g.routes.add(r); host.speak("Route ${r.name} saved with ${r.stops.size} stops.") }
            host.back()
        }
        ui.button("Cancel recording", color = UiColors.BUTTON_STOP) {
            host.show { ConfirmScreen("Stop recording and throw away the stops?", "Cancel recording") { rec.finish(); host.back(); host.back() } }
        }
        ui.button("Back") { host.back() }
        return scroll
    }

    override fun onSecond() {
        val rec = AppGraph.routeRecorder
        if (!rec.active) return
        if ((rec.candidate != null) != hadCandidate) { rebuild(); return }
        status?.text = rec.status
    }
}
