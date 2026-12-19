package mv.haluvi.navigation

import android.app.Application
import mv.haluvi.navigation.data.IslandRepository
import mv.haluvi.navigation.data.IslandShapes
import mv.haluvi.navigation.data.LocationStore
import mv.haluvi.navigation.data.Settings
import mv.haluvi.navigation.feedback.Haptics
import mv.haluvi.navigation.feedback.Speaker
import mv.haluvi.navigation.nav.ExploreEngine
import mv.haluvi.navigation.nav.IslandWatcher
import mv.haluvi.navigation.nav.NavigationEngine
import mv.haluvi.navigation.net.GoogleMaps
import mv.haluvi.navigation.net.OpenStreetMap
import mv.haluvi.navigation.sensors.CompassTracker
import mv.haluvi.navigation.sensors.LocationTracker

class HaluviApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
    }
}

/** Application-wide singletons. Navigation lives here so it survives screen changes and runs with the screen off. */
object AppGraph {
    lateinit var settings: Settings; private set
    lateinit var islands: IslandRepository; private set
    lateinit var shapes: IslandShapes; private set
    lateinit var store: LocationStore; private set
    lateinit var location: LocationTracker; private set
    lateinit var compass: CompassTracker; private set
    lateinit var speaker: Speaker; private set
    lateinit var haptics: Haptics; private set
    lateinit var google: GoogleMaps; private set
    lateinit var osm: OpenStreetMap; private set
    lateinit var nav: NavigationEngine; private set
    lateinit var explore: ExploreEngine; private set
    lateinit var islandWatcher: IslandWatcher; private set
    lateinit var seaFeatureWatcher: mv.haluvi.navigation.nav.SeaFeatureWatcher; private set
    lateinit var routes: mv.haluvi.navigation.data.TripRoutes; private set
    lateinit var busRoutes: mv.haluvi.navigation.data.BusRoutes; private set
    lateinit var routeTrip: mv.haluvi.navigation.nav.RouteTrip; private set
    lateinit var routeRecorder: mv.haluvi.navigation.nav.RouteRecorder; private set

    /** True while the app's screen is visible (notifications are then not needed). */
    @Volatile var uiVisible = false
    /**
     * You left Haluvi for another app or the home screen (not just locked the phone with Haluvi open).
     * Then voice and vibration are quiet, unless "Voice and vibration in the background" is on.
     */
    @Volatile var leftApp = false
    /** Explore was turned on from a navigation or ride screen (it then stops with the trip). */
    @Volatile var exploreByTrip = false
    /** True when Haluvi may speak or vibrate now (on screen, phone locked with Haluvi open, or allowed in the background). */
    val feedbackAllowed: Boolean get() = uiVisible || !leftApp || (::settings.isInitialized && settings.backgroundFeedback)

    lateinit var appContext: android.content.Context; private set

    fun init(app: Application) {
        appContext = app
        settings = Settings(app)
        islands = IslandRepository(app)
        mv.haluvi.navigation.data.IslandOverrides.init(app)
        shapes = IslandShapes(app, islands)
        store = LocationStore(app, islands)
        location = LocationTracker(app)
        compass = CompassTracker(app)
        speaker = Speaker(app, settings)
        haptics = Haptics(app, settings)
        google = GoogleMaps { settings.googleApiKey }
        osm = OpenStreetMap()
        nav = NavigationEngine(app, settings, islands, shapes, store, location, compass, speaker, haptics, google)
        explore = ExploreEngine(app, settings, islands, store, location, speaker, google, nav)
        islandWatcher = IslandWatcher(app, settings, shapes, location, speaker, haptics, nav) { explore.active }
        routes = mv.haluvi.navigation.data.TripRoutes(java.io.File(app.filesDir, "routes.json"))
        busRoutes = mv.haluvi.navigation.data.BusRoutes(java.io.File(app.filesDir, "bus_routes.json"))
        routeTrip = mv.haluvi.navigation.nav.RouteTrip(app)
        routeRecorder = mv.haluvi.navigation.nav.RouteRecorder(app)
        seaFeatureWatcher = mv.haluvi.navigation.nav.SeaFeatureWatcher(app, settings, location, speaker,
            { fix -> islandWatcher.atSea(fix) }) {
            settings.marineFeatureAnnouncementsOn && (nav.target?.kind == mv.haluvi.navigation.nav.NavKind.ISLAND ||
                routeTrip.active || settings.islandAlertsOn || (explore.active && settings.islandStopAnnouncementsOn))
        }
        location.addListener { f -> mv.haluvi.navigation.nav.RoadDetector.onFix(f) }
        location.addListener { f -> runCatching { mv.haluvi.navigation.nav.AirMode.onFix(f) } }
        location.addListener { f -> runCatching { mv.haluvi.navigation.nav.CrossingWatcher.onFix(f) } }
        location.addListener { f -> runCatching { explore.onNavigationFix(f) } }
        // Explore turned on from a trip screen stops by itself when that trip ends (stopped or arrived).
        val endExploreWithTrip: () -> Unit = {
            if (exploreByTrip && !nav.isActive && !routeTrip.active) {
                exploreByTrip = false
                if (explore.active) explore.stop()
            }
        }
        nav.addListener(endExploreWithTrip)
        routeTrip.addListener(endExploreWithTrip)
        // Joined islands (one outline for two islands): address first, then the learned dividing line.
        shapes.joinedResolver = { group, lat, lon -> mv.haluvi.navigation.nav.JoinedIslands.byLine(group, lat, lon) }
        store.knownIsland = { key -> islands.byKey(key) ?: shapes.extras.firstOrNull { it.key == key } }
        store.islandResolver = { loc -> mv.haluvi.navigation.nav.JoinedIslands.islandFor(loc.lat, loc.lon, loc.address) }
        // Once: put places already saved on joined islands on their own island.
        if (settings.joinedRecheckVersion < 3) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val moved = runCatching { mv.haluvi.navigation.nav.JoinedIslands.recheckAll() }.getOrDefault(0)
                settings.joinedRecheckVersion = 3
                settings.joinedRecheckMessage = "Places on joined islands checked: $moved moved to their own island."
            }
        }
        compass.onCalibrationNeeded = {
            if (nav.isActive || explore.active) speaker.speak("Compass needs calibration. Move the phone in a figure eight.", flush = false)
        }
    }
}
