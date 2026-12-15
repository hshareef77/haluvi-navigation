package mv.haluvi.navigation.ui

import android.view.View
import android.widget.TextView
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.data.BusRoute
import mv.haluvi.navigation.data.Island
import mv.haluvi.navigation.data.SavedLocation
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.nav.Destination
import mv.haluvi.navigation.nav.IslandShapeDownloader
import mv.haluvi.navigation.nav.NavKind
import mv.haluvi.navigation.nav.OfflineRouter

/** The destinations chosen on the Places and Islands screens (kept while the app runs). */
object Selection {
    var placeTo: SavedLocation? = null
    var islandTo: Island? = null
    var placeByBus = false
    var islandByFerry = false
    /** Shown at the top of the trip screen after a trip: "Arrived at Canopus, on your right." */
    var message = ""
    /** While going back to the start: the real destinations to show again afterwards (not "your starting point"). */
    var backFromPlace: SavedLocation? = null
    var backFromIsland: Island? = null
    var goingBack = false
    /** On the trip screen right after coming back to the start: no second "Go back to start". */
    var hideGoBack = false
}

/** When set, the next place chosen in Search, What's around me or My places goes here (route stops). */
object PlacePick {
    var handler: ((SavedLocation) -> Unit)? = null
}

/** Sets the Places destination and opens the Places screen (used by every place picker). */
fun goToPlace(host: MainActivity, loc: SavedLocation) {
    // A route editor is choosing a stop: give it the place instead of going there.
    PlacePick.handler?.let { h -> PlacePick.handler = null; h(loc); return }
    Selection.placeTo = loc
    host.say("To: ${loc.name}")
    host.showTrip { PlacesScreen() }
}

/** Places: walking or driving in a city or on an island. From, To, Travel, Start. */
class PlacesScreen : Screen() {
    /** The "Arrived at …" line and Go back to start are shown once; leaving this screen clears them. */
    override fun onDispose() { Selection.message = ""; Selection.hideGoBack = false }

    private var fromButton: android.widget.Button? = null
    private var toButton: android.widget.Button? = null
    private var tick = 0

    private fun fromLabel(): String {
        val from = AppGraph.store.byId(AppGraph.settings.placeFromId)
        return "From: " + (from?.let { "${it.name}, chosen" } ?: "my location, ${mv.haluvi.navigation.nav.WhereAmI.placeParts()}") + ". Tap to change"
    }

    private fun toLabel(): String {
        val to = Selection.placeTo ?: return "To: not chosen. Tap to choose"
        val from = AppGraph.store.byId(AppGraph.settings.placeFromId)
        return "To: ${to.name}, " + AppGraph.nav.previewText(Destination.of(to), from?.lat, from?.lon).trimEnd('.') + ". Tap to change"
    }

    override fun create(): View {
        val g = AppGraph
        val s = g.settings
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Places")
        tripEndInfo(host, ui, island = false)
        addPermissionWarning(host, ui)
        val active = g.nav.target?.takeIf { it.kind == NavKind.PLACE }
        if (active != null) ui.button("Going to ${active.name}. Open", color = UiColors.BUTTON_ON) { host.showNavigation() }

        fromButton = ui.button(fromLabel()) {
            host.show { ChoosePlaceScreen("From", "My location" to { s.placeFromId = ""; host.say("From: my location"); host.backTo(this@PlacesScreen) }) { loc ->
                // A From place must be saved (it is remembered by its id).
                val saved = g.store.byId(loc.id) ?: g.store.findDuplicate(loc.name, loc.lat, loc.lon, loc.placeId) ?: loc.also { g.store.add(it) }
                s.placeFromId = saved.id; host.say("From: ${saved.name}"); host.backTo(this@PlacesScreen)
            } }
        }
        val to = Selection.placeTo
        toButton = ui.button(toLabel()) {
            host.show { ChoosePlaceScreen("To") { loc -> Selection.placeTo = loc; host.say("To: ${loc.name}"); host.backTo(this@PlacesScreen) } }
        }
        val fromPlace = g.store.byId(s.placeFromId)
        if (fromPlace != null && to != null) ui.button("Swap From and To") {
            val newFrom = g.store.byId(to.id) ?: g.store.findDuplicate(to.name, to.lat, to.lon, to.placeId) ?: to.also { g.store.add(it) }
            Selection.placeTo = fromPlace; s.placeFromId = newFrom.id
            host.say("From ${newFrom.name}, to ${fromPlace.name}"); rebuild()
        }
        val modeLabel = if (Selection.placeByBus) "Driving, bus" else s.travelMode.label
        ui.button("Travel: $modeLabel") {
            fun choose(mode: TravelMode, bus: Boolean) {
                Selection.placeByBus = bus
                if (!bus) { s.travelMode = mode; g.nav.refreshRoute() }
                host.backTo(this@PlacesScreen)
            }
            host.show { ChoiceScreen("Travel", null, listOf(
                "Walking" to { choose(TravelMode.WALKING, false) },
                "Driving" to {
                    host.show { ChoiceScreen("Driving", null, listOf(
                        "Private vehicle" to { choose(TravelMode.DRIVING, false) },
                        "Bus" to { choose(TravelMode.DRIVING, true) }
                    )) }
                }
            )) }
        }
        ui.button("Start", color = UiColors.BUTTON_ON) {
            val dest = Selection.placeTo
            when {
                !host.hasLocationPermission() -> host.requestPermissionsIfNeeded()
                dest == null -> { host.speak("Please choose where to go."); toButton?.performClick() }
                Selection.placeByBus -> findBus(host, dest, fromPlace?.let { LatLon(it.lat, it.lon) })
                else -> { Selection.message = ""; Selection.goingBack = false; g.nav.start(Destination.of(dest)); host.showNavigation() }
            }
        }
        ui.button("Route steps: hear the whole route first") {
            val dest = Selection.placeTo
            if (dest == null) { host.speak("Please choose where to go."); return@button }
            val from = g.store.byId(s.placeFromId)
            if (from == null && !host.hasLocationPermission()) { host.requestPermissionsIfNeeded(); return@button }
            host.show { RouteStepsScreen(dest, from?.lat, from?.lon, forNavigation = false) }
        }
        if (to != null && g.store.byId(to.id) == null && g.store.findDuplicate(to.name, to.lat, to.lon, to.placeId) == null) {
            ui.button("Save ${to.name} to my places") { g.store.add(to); host.speak("Saved."); rebuild() }
        }
        ui.button("Save this place, where I am") { host.show { SavePlaceScreen() } }
        ui.button("Back") { host.back() }
        return scroll
    }

    /** Labels follow you as you move (every 5 seconds, so screen readers are not interrupted all the time). */
    override fun onSecond() {
        if (tick++ % 5 != 0) return
        fromButton?.text = fromLabel()
        toButton?.text = toLabel()
    }
}


/** Islands: sea or air travel between islands. From, To, Travel, Start. */
class IslandsScreen : Screen() {
    /** The "Arrived at …" line and Go back to start are shown once; leaving this screen clears them. */
    override fun onDispose() { Selection.message = ""; Selection.hideGoBack = false }

    private var fromButton: android.widget.Button? = null
    private var toButton: android.widget.Button? = null
    private var tick = 0

    private fun fromIsland(): Island? = AppGraph.islands.byKey(AppGraph.settings.islandFromKey)

    private fun islandName(i: Island) = if (i.type == "inhabited") i.fullName else i.spokenName

    private fun fromLabel(): String {
        val manual = fromIsland()
        return "From: " + (manual?.let { "${islandName(it)}, chosen" } ?: mv.haluvi.navigation.nav.WhereAmI.islandFromText()) + ". Tap to change"
    }

    private fun toLabel(): String {
        val to = Selection.islandTo ?: return "To: not chosen. Tap to choose"
        val from = fromIsland()
        return "To: ${islandName(to)}, " + AppGraph.nav.previewText(Destination.of(to), from?.lat, from?.lon).trimEnd('.') + ". Tap to change"
    }

    override fun create(): View {
        val g = AppGraph
        val s = g.settings
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Islands")
        tripEndInfo(host, ui, island = true)
        addPermissionWarning(host, ui)
        val active = g.nav.target?.takeIf { it.kind == NavKind.ISLAND }
        if (active != null) ui.button("Going to ${active.name}. Open", color = UiColors.BUTTON_ON) { host.showNavigation() }

        fromButton = ui.button(fromLabel()) {
            host.show {
                ChoiceScreen("From", null, listOf(
                    "My island, by GPS" to { s.islandFromKey = ""; host.say("From: my island"); host.backTo(this@IslandsScreen) },
                    "Choose island" to { host.show { AtollPickerScreen { isl -> s.islandFromKey = isl.key; host.say("From: ${isl.name}"); host.backTo(this@IslandsScreen) } } }
                ))
            }
        }
        toButton = ui.button(toLabel()) {
            host.show { AtollPickerScreen { isl -> Selection.islandTo = isl; host.say("To: ${isl.name}"); host.backTo(this@IslandsScreen) } }
        }
        val travel = if (s.islandTravelAir) "Air travel" else if (Selection.islandByFerry) "Sea travel, RTL ferry" else "Sea travel, private boat"
        ui.button("Travel: $travel") {
            fun choose(air: Boolean, ferry: Boolean) {
                s.islandTravelAir = air
                Selection.islandByFerry = ferry
                host.backTo(this@IslandsScreen)
            }
            host.show { ChoiceScreen("Travel", null, listOf(
                "Sea travel" to {
                    host.show { ChoiceScreen("Sea travel", null, listOf(
                        "Private boat" to { choose(false, false) },
                        "RTL ferry" to { choose(false, true) }
                    )) }
                },
                "Air travel" to { choose(true, false) }
            )) }
        }
        ui.button("Start", color = UiColors.BUTTON_ON) {
            val dest = Selection.islandTo
            when {
                !host.hasLocationPermission() -> host.requestPermissionsIfNeeded()
                dest == null -> host.speak("Please choose the destination island.")
                Selection.islandByFerry && !s.islandTravelAir -> host.show {
                    BusesToPlaceScreen(dest.name, dest.lat, dest.lon, dest.key, BusRoute.KIND_FERRY,
                        origin = fromIsland()?.let { LatLon(it.lat, it.lon) })
                }
                else -> { Selection.message = ""; Selection.goingBack = false; g.nav.start(Destination.of(dest)); host.showNavigation() }
            }
        }
        Selection.islandTo?.let { island ->
            ui.button("Check walking and driving routes") {
                val f = g.location.freshFix()
                val from = fromIsland()?.let { LatLon(it.lat, it.lon) } ?: f?.let { LatLon(it.lat, it.lon) }
                if (from == null) { host.speak("Waiting for GPS."); return@button }
                val here = this
                host.scope.launch {
                    val modes = withContext(Dispatchers.IO) {
                        val to = LatLon(island.lat, island.lon)
                        TravelMode.entries.filter { OfflineRouter.route(from, to, it) != null }
                    }
                    if (host.currentScreen() !== here) return@launch
                    if (modes.isEmpty()) { host.speak("No connected road route is available."); return@launch }
                    host.show { ChoiceScreen("Road travel to ${island.name}", null, modes.map { mode ->
                        mode.label to {
                            if (!host.hasLocationPermission()) host.requestPermissionsIfNeeded() else {
                                val place = SavedLocation(SavedLocation.newId(), island.name, island.lat, island.lon, 0.0)
                                Selection.placeTo = place
                                g.nav.start(Destination.of(place), mode)
                                host.showNavigation()
                            }
                        }
                    }) }
                }
            }
        }
        islandAlertsToggle(this, ui)
        ui.button("Back") { host.back() }
        return scroll
    }

    override fun onSecond() {
        if (tick++ % 5 != 0) return
        fromButton?.text = fromLabel()
        toButton?.text = toLabel()
    }
}

/** Download of island outlines from OpenStreetMap, with a clear status, missing list and report. */
class IslandOutlinesScreen : Screen() {
    private var job: Job? = null
    private var downloading = false
    private var progressView: TextView? = null
    private var progress = ""

    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Island outlines")
        if (downloading) {
            progressView = ui.info(progress)
            ui.button("Cancel", color = UiColors.BUTTON_STOP) {
                job?.cancel(); mv.haluvi.navigation.net.Http.cancelAll()
                progress = "Stopping."; progressView?.text = progress; host.say("Stopping")
            }
            return scroll
        }
        progressView = null
        ui.info(if (g.shapes.isEmpty) "Outlines make island stop announcements exact. Download once; they then work offline."
            else IslandShapeDownloader.summary().message())
        // Show the last message only when it says something the summary above does not.
        if (progress.isNotBlank() && progress != IslandShapeDownloader.summary().message()) ui.info(progress)
        val missing = IslandShapeDownloader.missingNames()
        // Outlines are built into the app; downloading is only offered when some are missing.
        if (g.shapes.isEmpty || missing.isNotEmpty()) ui.button(if (g.shapes.isEmpty) "Download" else "Download missing", color = UiColors.BUTTON_ON) { download(full = false) }
        if (missing.isNotEmpty() && !g.shapes.isEmpty) {
            ui.heading("Islands without an outline: ${missing.size}")
            missing.take(50).forEach { ui.info(it) }
        }
        if (!g.shapes.isEmpty) {
            ui.button("Share island report") { share(IslandShapeDownloader.report()) }
        }
        ui.button("Back") { host.back() }
        return scroll
    }

    private fun share(text: String) {
        val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
            .putExtra(android.content.Intent.EXTRA_SUBJECT, "Haluvi island outline report")
            .putExtra(android.content.Intent.EXTRA_TEXT, text)
        host.leavingForExternal = true
        runCatching { host.startActivity(android.content.Intent.createChooser(i, "Share island report")) }
    }

    private fun download(full: Boolean) {
        downloading = true
        progress = "Starting."
        host.speak("Downloading island outlines.")
        job = host.scope.launch {
            val msg = try {
                IslandShapeDownloader.download(full) { p -> progress = p; progressView?.text = p }.message()
            } catch (e: kotlinx.coroutines.CancellationException) {
                "Stopped. What was downloaded is kept. Press Download missing to continue."
            }
            downloading = false
            progress = msg
            host.speak(msg)
            if (host.currentScreen() === this@IslandOutlinesScreen) rebuild()
        }
        rebuild()
    }
}


/** After a trip: what happened ("Arrived at Canopus, on your right."), and Go back to start. */
fun tripEndInfo(host: MainActivity, ui: UiBuilder, island: Boolean) {
    if (Selection.message.isBlank()) return
    val nav = AppGraph.nav
    ui.info(Selection.message)
    val start = nav.lastStart ?: return
    // Already back at the start after "Go back to start": no second Go back.
    if (Selection.hideGoBack) return
    ui.button("Go back to start") {
        if (!host.hasLocationPermission()) { host.requestPermissionsIfNeeded(); return@button }
        val back = if (island) AppGraph.islands.nearest(start.lat, start.lon)?.island?.let { mv.haluvi.navigation.nav.Destination.of(it) }
            else mv.haluvi.navigation.nav.Destination("your starting point", start.lat, start.lon, mv.haluvi.navigation.nav.NavKind.PLACE)
        if (back != null) {
            Selection.message = ""
            Selection.backFromPlace = Selection.placeTo; Selection.backFromIsland = Selection.islandTo
            nav.start(back); host.showNavigation()
            Selection.goingBack = true
        }
    }
}

/** After Stop or arrival: back to the Places (or Islands) screen with the same destination; Back goes Home. */
fun openTripAfterNavigation(host: MainActivity) {
    val g = AppGraph
    val t = g.nav.lastTarget ?: run { host.showHome(); return }
    // The normal trip screen, without an extra message or "Go back to start" (arrival is already spoken).
    Selection.message = ""
    // Back at the start: To shows your real destination again, never "your starting point".
    if (Selection.goingBack) {
        Selection.goingBack = false
        Selection.backFromPlace?.let { Selection.placeTo = it }
        Selection.backFromIsland?.let { Selection.islandTo = it }
        Selection.backFromPlace = null; Selection.backFromIsland = null
        g.settings.placeFromId = ""
        Selection.hideGoBack = true
        if (t.kind == mv.haluvi.navigation.nav.NavKind.ISLAND) host.showTrip { IslandsScreen() } else host.showTrip { PlacesScreen() }
        return
    }
    if (t.kind == mv.haluvi.navigation.nav.NavKind.ISLAND) {
        val isl = g.islands.byKey(t.islandKey) ?: g.shapes.extras.firstOrNull { it.key == t.islandKey }
        if (isl != null) Selection.islandTo = isl
        host.showTrip { IslandsScreen() }
    } else {
        Selection.placeTo = t.placeId?.let { g.store.byId(it) } ?: Selection.placeTo?.takeIf { it.name == t.name }
            ?: SavedLocation(SavedLocation.newId(), t.name, t.lat, t.lon, 0.0)
        g.settings.placeFromId = ""
        host.showTrip { PlacesScreen() }
    }
    // Arrived (not stopped): the arrival with its side on top, with only Home; Back shows the trip screen.
    val arrived = g.nav.lastArrivalText
    if (arrived.isNotBlank()) host.show { ArrivalScreen(arrived) }
}

/** "Arrived at Canopus, on your right." with one button, Home. Back goes to the Places or Islands screen. */
class ArrivalScreen(private val text: String) : Screen() {
    override fun create(): android.view.View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title(text)
        ui.button("Home", color = UiColors.BUTTON_ON) { host.showHome() }
        return scroll
    }
}
