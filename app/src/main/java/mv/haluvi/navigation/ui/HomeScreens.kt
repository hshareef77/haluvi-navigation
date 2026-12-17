package mv.haluvi.navigation.ui

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.nav.Phrases
import mv.haluvi.navigation.nav.Destination
import mv.haluvi.navigation.nav.NearbyItem
import mv.haluvi.navigation.nav.Surroundings
import mv.haluvi.navigation.nav.WhereAmI

/** Home: one simple list. */
class HomeScreen : Screen() {
    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Haluvi Navigation")
        PlacePick.handler = null
        addPermissionWarning(host, ui)
        g.nav.target?.let { t ->
            ui.button("Going to ${t.name}. Open", color = UiColors.BUTTON_ON) { host.show { NavigationScreen() } }
        }
        ui.button("Where am I") { whereAmI(host) }
        ui.button("Places") { host.show { PlacesScreen() } }
        ui.button("Islands") { host.show { IslandsScreen() } }
        ui.button("Routes" + (g.routeTrip.activeRouteName?.let { ", travelling: $it" } ?: "")) {
            // While riding, Routes opens the ride; Back from it shows the routes list.
            host.show { RoutesScreen() }
            if (g.routeTrip.active) host.show { RouteTripScreen() }
        }
        ui.button(if (g.explore.active) "Explore, running" else "Explore") { host.show { ExploreScreen() } }
        ui.button("Find Qibla") { host.show { QiblaScreen() } }
        ui.button("Settings") { host.show { SettingsScreen() } }
        return scroll
    }

    override fun onLive() {
        // Navigation or Explore started/stopped elsewhere (arrival, notification): refresh labels.
        val navOn = AppGraph.nav.isActive
        if (navOn != lastNav || AppGraph.explore.active != lastExplore) { lastNav = navOn; lastExplore = AppGraph.explore.active; rebuild() }
    }

    override fun onSecond() {
        if (AppGraph.routeTrip.active != lastRoute) { lastRoute = AppGraph.routeTrip.active; rebuild() }
    }

    private var lastRoute = AppGraph.routeTrip.active

    private var lastNav = AppGraph.nav.isActive
    private var lastExplore = AppGraph.explore.active
}

fun addPermissionWarning(host: MainActivity, ui: UiBuilder) {
    if (!host.hasLocationPermission()) {
        ui.info("Location permission is needed.")
        ui.row("Allow location" to { host.requestPermissionsIfNeeded() }, "App settings" to { host.openAppSettings() })
    } else if (!AppGraph.location.isGpsEnabled()) {
        ui.info("Location is turned off.")
        ui.button("Turn on location") { host.openLocationSettings() }
    }
}

fun whereAmI(host: MainActivity) {
    host.speak("Checking.")
    host.scope.launch { host.speak(WhereAmI.describe()) }
}

/** Islands near the straight line from here to the destination, in order, nearest first (for island trips). */
fun islandsOnTheWay(lat: Double, lon: Double, destKey: String?, dLat: Double, dLon: Double): List<mv.haluvi.navigation.data.Island> {
    val g = AppGraph
    val total = Geo.distance(lat, lon, dLat, dLon)
    if (total < 500) return emptyList()
    val here = g.shapes.islandAt(lat, lon)?.key
    return (g.islands.allIslands + g.shapes.extras).asSequence()
        .filter { it.key != destKey && it.key != here }
        .filter { Geo.distanceToSegment(it.lat, it.lon, lat, lon, dLat, dLon) <= 1500 }
        .map { it to Geo.distance(lat, lon, it.lat, it.lon) }
        .filter { (isl, d) -> d < total && Geo.distance(isl.lat, isl.lon, dLat, dLon) < total }
        .sortedBy { it.second }
        .map { it.first }.distinctBy { it.key }.toList()
}

/**
 * While navigating, the same layout for places and islands: title, a large Next card, a progress line,
 * Repeat and Where is it?, Route steps (places) or Islands on the way (islands), and a bar fixed at the bottom
 * with More and Stop.
 */
class NavigationScreen(private val returnToRide: Boolean = false) : Screen() {
    private var next: TextView? = null
    private var progress: TextView? = null
    private var wasActive = false

    override fun create(): View {
        val g = AppGraph
        val nav = g.nav
        val t = nav.target
        wasActive = t != null
        if (t == null) {
            // Stopped or arrived: back to the Places or Islands screen with the same destination.
            val (scroll, ui) = UiBuilder.scrolling(host)
            titleView = ui.title(nav.lastArrivalText.ifBlank { "Navigation stopped" })
            next = null; progress = null
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (host.currentScreen() === this && !AppGraph.nav.isActive) {
                    if (returnToRide) host.back() else openTripAfterNavigation(host)
                }
            }
            return scroll
        }
        val (root, ui, bar) = UiBuilder.withBottomBar(host)
        val isIsland = t.kind == mv.haluvi.navigation.nav.NavKind.ISLAND
        titleView = ui.title("Going to ${t.name}")
        // Double tap the Next card to hear it again (instead of a Repeat button).
        next = ui.card(nextText()).also { c ->
            c.isClickable = true
            c.setOnClickListener { host.speak(listOf(nextText(), progressText()).joinToString(" ")) }
            androidx.core.view.ViewCompat.replaceAccessibilityAction(c, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK, "hear again", null)
        }
        progress = ui.info(progressText())
        if (!isIsland && !returnToRide) {
            val dest = t.placeId?.let(g.store::byId) ?: Selection.placeTo?.takeIf { it.name == t.name && it.lat == t.lat && it.lon == t.lon }
                ?: mv.haluvi.navigation.data.SavedLocation(mv.haluvi.navigation.data.SavedLocation.newId(), t.name, t.lat, t.lon, 0.0)
            if (nav.travelMode == mv.haluvi.navigation.data.TravelMode.WALKING) ui.button("Find a bus") { findBus(host, dest) }
            else ui.button("More options") {
                host.show { ChoiceScreen("More options", null, listOf(
                    "Nearby buses" to { host.show { NearbyTransportScreen(boat = false, liveOnly = true) } },
                    "Navigation details" to { host.show { DetailsScreen() } }
                )) }
            }
        }
        fun routeSteps() {
            if (isIsland) {
                val f = g.location.fix
                if (f == null) { host.speak("Waiting for GPS."); return }
                val list = islandsOnTheWay(f.lat, f.lon, t.islandKey, t.lat, t.lon)
                host.show { TextScreen("Islands on the way to ${t.name}",
                    if (list.isEmpty()) listOf("No other islands near the way.")
                    else list.mapIndexed { i, isl -> "${i + 1}. ${isl.spokenName}, ${Phrases.distance(Geo.distance(f.lat, f.lon, isl.lat, isl.lon))}" }) }
            } else {
                val loc = t.placeId?.let { g.store.byId(it) }
                    ?: mv.haluvi.navigation.data.SavedLocation(mv.haluvi.navigation.data.SavedLocation.newId(), t.name, t.lat, t.lon, 0.0)
                host.show { RouteStepsScreen(loc, null, null, forNavigation = true) }
            }
        }
        // Two rows at the bottom. Upper: What's around me, Where is it?, Background. Lower: Route steps
        // (islands: Islands on the way), Where am I, Explore on or off, Stop.
        // "Where is Council Office?": the destination's name on the button (long names shortened on screen only).
        val shortName = if (t.name.length > 25) t.name.take(24).trimEnd() + "…" else t.name
        bar.row(
            "What's around me" to { host.show { AroundMeScreen() } },
            "Where is $shortName?" to { host.speak(nav.whereIsItText()) },
            "Background: ${if (g.settings.backgroundFeedback) "On" else "Off"}" to {
                g.settings.backgroundFeedback = !g.settings.backgroundFeedback
                host.say(if (g.settings.backgroundFeedback) "Background on: voice and alerts in other apps" else "Background off"); rebuild()
            }
        ).getOrNull(1)?.contentDescription = "Where is ${t.name}?"
        bar.row(
            (if (isIsland) "Islands on the way" else "Route steps") to { routeSteps() },
            "Where am I" to { whereAmI(host) },
            "Explore: ${if (g.explore.active) "On" else "Off"}" to {
                if (!host.hasLocationPermission()) host.requestPermissionsIfNeeded()
                else {
                    g.explore.toggle(); g.exploreByTrip = g.explore.active
                    host.say(if (g.explore.active) "Explore on" else "Explore off"); rebuild()
                }
            },
            "Stop" to { nav.stop(); rebuild() }
        )
        return root
    }

    private var islandCacheMs = 0L
    private var islandCache: mv.haluvi.navigation.data.Island? = null

    /** Places: the next turn. Islands: the next island on the way, else the direction. */
    private fun nextText(): String {
        val g = AppGraph
        val nav = g.nav
        val t = nav.target ?: return ""
        if (t.kind == mv.haluvi.navigation.nav.NavKind.ISLAND) {
            val f = g.location.fix
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (f != null && nowMs - islandCacheMs > 3000) {
                islandCacheMs = nowMs
                islandCache = islandsOnTheWay(f.lat, f.lon, t.islandKey, t.lat, t.lon).firstOrNull()
            }
            val nextIsl = islandCache
            if (f != null && nextIsl != null) return "Next island: ${nextIsl.name}, ${Phrases.distance(Geo.distance(f.lat, f.lon, nextIsl.lat, nextIsl.lon))}, " +
                Phrases.where(g.compass.heading, Geo.bearing(f.lat, f.lon, nextIsl.lat, nextIsl.lon)) + "."
        }
        return nav.instructionText.ifBlank { "Starting." }
    }

    /** "73 meters, 1 minute, 4 km/h": distance left, time left, your speed. */
    private fun progressText(): String {
        val nav = AppGraph.nav
        val m = nav.remainingMeters ?: return nav.distanceText.ifBlank { "Waiting for GPS." }
        val parts = arrayListOf(Phrases.distance(m))
        nav.etaSeconds?.let { parts.add(mv.haluvi.navigation.core.Fmt.duration(it)) }
        val v = nav.speedNow
        parts.add(if (v == null || v < 0.3) "standing" else "${(v * 3.6).let { if (it < 10) String.format(java.util.Locale.US, "%.1f", it).removeSuffix(".0") else it.toInt().toString() }} km/h")
        return parts.joinToString(", ")
    }

    override fun onLive() {
        val nav = AppGraph.nav
        if (nav.isActive != wasActive) { rebuild(); return }
        next?.text = nextText()
        progress?.text = progressText()
    }
}

class DetailsScreen : Screen() {
    private val views = ArrayList<TextView>()
    override fun create(): View {
        val nav = AppGraph.nav
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("More details")
        views.clear()
        lines().forEach { views.add(ui.info(it)) }
        if (nav.route != null) {
            ui.heading("Route steps")
            nav.routeStepLines().forEach { ui.info(it) }
        }
        ui.button("Back") { host.back() }
        return scroll
    }

    private fun lines(): List<String> {
        val nav = AppGraph.nav
        return listOf(nav.guidanceText, nav.directionText, nav.speedText, nav.altitudeText, nav.gpsText, nav.routeMessage).map { it.ifBlank { " " } }
    }

    override fun onLive() { lines().forEachIndexed { i, s -> views.getOrNull(i)?.text = s } }
}

class ExploreScreen : Screen() {
    private var status: TextView? = null
    private var road: TextView? = null
    private var last: TextView? = null

    override fun create(): View {
        val ex = AppGraph.explore
        if (ex.active) {
            // Running: the same layout as navigation, with More and Stop fixed at the bottom.
            val (root, ui, bar) = UiBuilder.withBottomBar(host)
            titleView = ui.title("Exploring")
            road = ui.card(ex.roadText.ifBlank { "Road: not known yet." })
            status = ui.info(ex.statusText)
            last = ui.info(if (ex.lastSpoken.isBlank()) "Last: nothing yet." else "Last: ${ex.lastSpoken}")
            roadsNote = ui.info(roadsNoteText()).also { it.visibility = if (roadsNoteText().isEmpty()) View.GONE else View.VISIBLE }
            ui.button("What's around me") { host.show { AroundMeScreen() } }
            bar.row(
                "More" to { host.show { ChoiceScreen("More", "Explore", listOf(
                    "Background: ${if (AppGraph.settings.backgroundFeedback) "On" else "Off"}. Switch" to {
                        val st = AppGraph.settings
                        st.backgroundFeedback = !st.backgroundFeedback
                        host.say(if (st.backgroundFeedback) "Background on" else "Background off"); host.back()
                    },
                    "What's in this direction" to { host.speak(Surroundings.inDirection()) },
                    "Places to announce" to { host.show { ExplorePlacesScreen() } },
                    "My roads" to { host.show { MyRoadsScreen() } }
                )) } },
                "Stop Explore" to { ex.toggle(); rebuild() }
            )
            return root
        }
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Explore")
        ui.button("Start Explore", color = UiColors.BUTTON_ON) {
            if (!host.hasLocationPermission()) { host.requestPermissionsIfNeeded(); return@button }
            ex.toggle(); rebuild()
        }
        status = null; road = null; last = null
        ui.info("Speaks your road, intersections and places as you pass them.")
        roadsNote = ui.info(roadsNoteText()).also { it.visibility = if (roadsNoteText().isEmpty()) View.GONE else View.VISIBLE }
        ui.button("What's around me") { host.show { AroundMeScreen() } }
        ui.button("Places to announce") { host.show { ExplorePlacesScreen() } }
        ui.button("My roads") { host.show { MyRoadsScreen() } }
        ui.button("Back") { host.back() }
        return scroll
    }

    private var roadsNote: TextView? = null

    /** Shown only while the island you are on really has no roads. */
    private fun roadsNoteText(): String {
        val ex = AppGraph.explore
        return if (ex.active && ex.roadsChecked && !ex.hasMapRoads) "No roads on this island yet, so intersections are not announced." else ""
    }

    override fun onLive() {
        val ex = AppGraph.explore
        roadsNote?.let { v -> val t = roadsNoteText(); v.text = t; v.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE }
        if ((status == null) == ex.active) { rebuild(); return }
        status?.text = ex.statusText
        road?.text = ex.roadText.ifBlank { "Road: not known yet." }
        last?.text = if (ex.lastSpoken.isBlank()) "Last: nothing yet." else "Last: ${ex.lastSpoken}"
    }
}

/** Speaks the nearest places with clock positions; tap one to go there. */
class AroundMeScreen : Screen() {
    private var items: List<NearbyItem> = emptyList()
    private var note: String? = null
    private var loading = false
    private var loaded = false
    private var job: Job? = null
    private var listBox: LinearLayout? = null

    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("What's around me")
        ui.row(
            "Search again" to { load() },
            "What's in this direction" to { host.speak(Surroundings.inDirection()) }
        )
        ui.button("Category: ${Surroundings.categoryLabel(g.settings.aroundCategory)}") {
            host.show {
                ChoiceScreen("Category", null, Surroundings.categories.map { (id, label) ->
                    (label + if (g.settings.aroundCategory == id) " - selected" else "") to { g.settings.aroundCategory = id; loaded = false; host.back() }
                })
            }
        }
        listBox = UiBuilder.vertical(host, 0)
        ui.root.addView(listBox)
        fillList()
        ui.button("Back") { host.back() }
        if (!loaded && !loading) load()
        return scroll
    }

    private fun fillList() {
        val box = listBox ?: return
        box.removeAllViews()
        val ui = UiBuilder(host, box)
        when {
            loading -> ui.info("Searching.")
            items.isEmpty() && loaded -> ui.info(listOfNotNull("Nothing found nearby.", note).joinToString(" "))
            else -> {
                val heading = AppGraph.compass.heading
                items.forEach { it2 ->
                    ui.button(mv.haluvi.navigation.nav.Phrases.place(it2.name, heading, it2.bearing, it2.distance)) {
                        goToPlace(host, it2.toSavedLocation())
                    }
                }
                note?.let { ui.info(it) }
            }
        }
    }

    private fun load() {
        job?.cancel()
        loading = true
        fillList()
        job = host.scope.launch {
            val (list, n) = Surroundings.aroundMe(AppGraph.settings.aroundCategory)
            items = list; note = n; loading = false; loaded = true
            if (host.currentScreen() === this@AroundMeScreen) fillList()
            host.speak(Surroundings.speakList(list, AppGraph.compass.heading, n))
        }
    }

    override fun onDispose() { job?.cancel(); loading = false }
}


/** Explore: which kinds of places are announced as you pass them (also used during navigation). */
class ExplorePlacesScreen : Screen() {
    override fun create(): View {
        val s = AppGraph.settings
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Places to announce")
        ui.info("Explore says these places as you pass them. Roads and intersections are always said. When driving, only important places and your own places.")
        fun item(label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            ui.button("$label: ${if (get()) "On" else "Off"}", color = if (get()) UiColors.BUTTON_ON else UiColors.BUTTON) {
                set(!get()); host.say(if (get()) "On" else "Off"); rebuild()
            }
        }
        item("Important: mosques, health, bus stops, ferry, banks, police, schools", { s.exploreImportant }) { s.exploreImportant = it }
        item("My own places", { s.exploreMine }) { s.exploreMine = it }
        item("Food: cafes and restaurants", { s.exploreFood }) { s.exploreFood = it }
        item("Shops", { s.exploreShops }) { s.exploreShops = it }
        item("Hotels and guest houses", { s.exploreHotels }) { s.exploreHotels = it }
        item("Other places: offices, parks, sports and more", { s.exploreOther }) { s.exploreOther = it }
        item("Houses: house names like Moonimaage or Daisy Villa", { s.exploreHouses }) { s.exploreHouses = it }
        ui.button("Back") { host.back() }
        return scroll
    }
}
