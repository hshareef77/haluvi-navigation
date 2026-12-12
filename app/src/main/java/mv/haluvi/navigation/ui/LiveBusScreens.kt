package mv.haluvi.navigation.ui

import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.BusRoute
import mv.haluvi.navigation.data.BusStop
import mv.haluvi.navigation.nav.BuiltinMaps
import mv.haluvi.navigation.transport.*

/** The RTL key survives user edits; live position matching always uses original RTL stops. */
internal fun originalRtlBus(id: String): BusRoute? {
    val selected = AppGraph.busRoutes.byId(id) ?: return null
    if (!selected.fromRtl || selected.kind != BusRoute.KIND_BUS) return null
    val arr = BuiltinMaps.rtlJson()?.optJSONArray("routes") ?: return selected.takeUnless { it.edited }
    return (0 until arr.length()).asSequence().mapNotNull { BusRoute.fromRtl(arr.getJSONObject(it)) }
        .firstOrNull { it.key == selected.key }
}

/** Ephemeral data shared only between this route's list and bus detail screens. */
class LiveBusSession(val route: BusRoute) {
    val routeCode = route.key.removePrefix("rtl:bus:")
    val client = RtlLiveBusClient()
    val motion = BusMotion()
    val approach = BusApproachAlerts()
    val state = LiveBusState()
    val positionSchedule = BusPollSchedule()
    val arrivalSchedule = BusPollSchedule(BusPollSchedule.ARRIVAL_INTERVAL)
    val snapshot: LiveBusSnapshot? get() = state.snapshot(SystemClock.elapsedRealtime())
    val failed get() = state.positionFailed
    var lastApproachAlertAt: Long? = null
    var alerts = false
    var chosenStop: BusStop? = null
    fun fresh(now: Long) = state.positionsFresh(now)
    fun status(now: Long): String {
        val s = snapshot
        if (failed) return if (s == null) "Live buses unavailable. Try Refresh." else "Update unavailable. Previous positions shown."
        if (s == null) return "Checking buses…"
        if (!fresh(now)) return "Previous positions shown. Refreshing…"
        val count = BusCountText.current(s.buses.size)
        val positionSeconds = ((now - s.receivedAt).coerceAtLeast(0) / 1000)
        val positionAge = if (positionSeconds < 5) "just now" else "$positionSeconds seconds ago"
        val arrivalSeconds = ((now - s.arrivalsReceivedAt).coerceAtLeast(0) / 1000)
        val arrivalAge = when {
            arrivalSeconds < 5 -> "just now"
            arrivalSeconds < 60 -> "$arrivalSeconds seconds ago"
            else -> "${arrivalSeconds / 60} minutes ago"
        }
        val arrivalStatus = if (s.arrivalsAvailable) "RTL arrival estimates updated $arrivalAge."
            else "RTL arrival estimates are unavailable."
        return "$count Bus positions received $positionAge. $arrivalStatus"
    }
    private val placeLabels = HashMap<String, Pair<LiveBus, String>>()
    fun position(bus: LiveBus): String {
        placeLabels[bus.code]?.takeIf { it.first == bus }?.let { return it.second }
        val place = AppGraph.store.nearestBusLandmark(bus.lat, bus.lon)
        val label = BusPlaceText.nearby(place?.loc?.name, place?.distance) ?: run {
            val stop = route.stops.minByOrNull { Geo.distance(bus.lat, bus.lon, it.lat, it.lon) }
            if (stop == null) "Nearby mapped place unavailable."
            else {
                val distance = Geo.distance(bus.lat, bus.lon, stop.lat, stop.lon)
                if (distance <= 150) "Near ${stop.name} bus stop."
                else "Nearby mapped place unavailable."
            }
        }
        placeLabels[bus.code] = bus to label
        return label
    }
    fun label(bus: LiveBus, details: Boolean = false): String {
        val s = snapshot ?: return "Bus ${bus.number}."
        if (!fresh(SystemClock.elapsedRealtime())) return "Bus ${bus.number}. Previous position. ${position(bus)}"
        val next = BusArrivalText.next(s, bus.code)
        val direction = if (details) next?.destination?.takeIf { it.isNotBlank() }?.let { "Towards $it. " } ?: "" else ""
        val arrival = chosenStop?.takeUnless { it.code == next?.stopCode }?.let { stop -> BusArrivalText.atStop(s, bus.code, stop.code)?.let {
            " ${BusArrivalText.time(it.minutes)} at ${stop.name}."
        } } ?: ""
        val nextSummary = BusArrivalText.nextSummary(s, bus.code)
        val nextStatus = when {
            nextSummary != null -> " $nextSummary"
            !s.arrivalsAvailable -> " Next stop unavailable from RTL."
            else -> " Next stop unavailable from RTL."
        }
        return "Bus ${bus.number}. $direction${position(bus)}" + nextStatus + arrival
    }
    fun receivedText(now: Long): String {
        val s = snapshot ?: return "Not received yet."
        val seconds = ((now - s.receivedAt).coerceAtLeast(0) / 1000)
        return when { seconds < 60 -> "Received less than a minute ago."
            seconds < 120 -> "Received 1 minute ago."
            else -> "Received ${seconds / 60} minutes ago." }
    }
}

internal object LiveBusSessions {
    private val sessions = LinkedHashMap<String, LiveBusSession>()
    fun get(route: BusRoute): LiveBusSession = sessions.getOrPut(route.key) { LiveBusSession(route) }
}

/** Poll from the activity's visible-screen tick. No background tracking or GPS permission required.
 * Each response changes existing views in place; it never calls host.rebuild(). */
abstract class LiveBusScreen(protected val session: LiveBusSession) : Screen() {
    private var positionRequest: Job? = null
    private var arrivalRequest: Job? = null
    private var positionToken: Any? = null
    private var arrivalToken: Any? = null
    private val wakeHandler = Handler(Looper.getMainLooper())
    private val wake = Runnable { onSecond() }
    protected lateinit var status: TextView
    protected lateinit var refresh: Button
    protected lateinit var alertSwitch: Switch
    private var settingSwitch = false
    private var lastRenderFresh = false
    private var lastArrivalsFresh = false
    private var lastRevision = -1L
    private var lastAgeBucket = -1L

    protected fun controls(ui: UiBuilder) {
        status = ui.info(session.status(SystemClock.elapsedRealtime())).apply { quiet() }
        refresh = ui.button("Refresh") {
            if (isCurrentVisible()) {
                startPositions(manual = true)
                startArrivals()
                planNextWake()
            }
        }
        alertSwitch = Switch(host).apply {
            text = "Alerts"
            textSize = 18f
            setTextColor(UiColors.TEXT)
            minHeight = host.dp(56)
            setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(8))
            isChecked = session.alerts
            setOnCheckedChangeListener { _, checked ->
                if (!settingSwitch) {
                    if (checked && session.chosenStop == null) {
                        session.alerts = false
                        setAlertChecked(false)
                        chooseStop(enableAlerts = true)
                    } else {
                        session.alerts = checked
                        session.approach.reset(); session.lastApproachAlertAt = null
                    }
                }
            }
        }
        ui.root.addView(alertSwitch, LinearLayout.LayoutParams(-1, -2))
    }

    private fun setAlertChecked(checked: Boolean) {
        settingSwitch = true; alertSwitch.isChecked = checked; settingSwitch = false
    }

    protected fun chooseStop(enableAlerts: Boolean = false) {
        val self = this
        val stops = session.route.stops.filter { it.code.isNotBlank() }.distinctBy { it.code }
        host.show { ChoiceScreen("Choose a stop", null, stops.map { stop ->
            stop.name to {
                session.chosenStop = stop
                session.approach.reset(); session.lastApproachAlertAt = null
                if (enableAlerts) session.alerts = true
                host.backTo(self)
            }
        }) }
    }

    /** Starts the first check as soon as the view is attached; no extra one-second tick wait. */
    protected fun ready(view: View) { view.post { if (isCurrentVisible()) onSecond() } }

    override fun onSecond() {
        if (!isCurrentVisible()) return
        val now = SystemClock.elapsedRealtime()
        if (session.state.revision != lastRevision || session.fresh(now) != lastRenderFresh ||
            session.state.arrivalsFresh(now) != lastArrivalsFresh || now / 15_000L != lastAgeBucket) renderCurrent()
        if (session.positionSchedule.due(now, positionRequest?.isActive == true)) startPositions()
        if (session.arrivalSchedule.due(now, arrivalRequest?.isActive == true)) startArrivals()
        updateRefreshButton()
        planNextWake()
    }

    private fun renderCurrent() {
        if (!isCurrentVisible()) return
        render()
        val now = SystemClock.elapsedRealtime()
        lastRevision = session.state.revision
        lastRenderFresh = session.fresh(now)
        lastArrivalsFresh = session.state.arrivalsFresh(now)
        lastAgeBucket = now / 15_000L
    }

    private fun startPositions(manual: Boolean = false) {
        if (!isCurrentVisible() || positionRequest?.isActive == true) return
        val token = Any(); positionToken = token
        session.positionSchedule.started(SystemClock.elapsedRealtime())
        positionRequest = host.scope.launch {
            try {
                val buses = session.client.positions(session.routeCode)
                val now = SystemClock.elapsedRealtime()
                // Commit and render now. No wait for an estimate response.
                session.state.acceptPositions(buses, now)
                session.snapshot?.let { session.motion.update(it) }
                session.positionSchedule.succeeded()
                renderCurrent()
                announceApproach()
                if (manual && isCurrentVisible() && !session.alerts)
                    host.say(if (buses.isEmpty()) "No buses currently shown." else "Updated.")
            } catch (e: CancellationException) { if (positionToken === token) session.positionSchedule.cancelled(); throw e }
            catch (_: Exception) {
                session.state.failPositions()
                session.positionSchedule.failed(SystemClock.elapsedRealtime())
                renderCurrent()
                if (manual && isCurrentVisible()) host.say("Live buses unavailable. Try again.")
            } finally {
                if (positionToken === token) {
                    positionRequest = null
                    if (isCurrentVisible()) { updateRefreshButton(); planNextWake() }
                }
            }
        }
        updateRefreshButton()
    }

    private fun startArrivals() {
        if (!isCurrentVisible() || arrivalRequest?.isActive == true) return
        val token = Any(); arrivalToken = token
        session.arrivalSchedule.started(SystemClock.elapsedRealtime())
        arrivalRequest = host.scope.launch {
            try {
                val estimates = session.client.arrivals(session.routeCode)
                session.state.acceptArrivals(estimates, SystemClock.elapsedRealtime())
                session.arrivalSchedule.succeeded()
                renderCurrent()
                announceApproach()
            } catch (e: CancellationException) { if (arrivalToken === token) session.arrivalSchedule.cancelled(); throw e }
            catch (_: Exception) {
                session.state.failArrivals()
                session.arrivalSchedule.failed(SystemClock.elapsedRealtime())
                renderCurrent()
            } finally {
                if (arrivalToken === token) {
                    arrivalRequest = null
                    if (isCurrentVisible()) { updateRefreshButton(); planNextWake() }
                }
            }
        }
        updateRefreshButton()
    }

    private fun announceApproach() {
        if (!isCurrentVisible() || !session.alerts) return
        val now = SystemClock.elapsedRealtime()
        if (!session.fresh(now) || !session.state.arrivalsFresh(now)) return
        if (session.lastApproachAlertAt?.let { now - it < 15_000L } == true) return
        val stop = session.chosenStop ?: return
        val data = session.snapshot ?: return
        session.approach.next(data, stop.code, stop.name)?.let {
            session.lastApproachAlertAt = now
            host.speak(it)
        }
    }

    private fun updateRefreshButton() {
        refresh.setIfChanged(if (positionRequest?.isActive == true || arrivalRequest?.isActive == true)
            "Refreshing…" else "Refresh")
    }

    /** Wake at the actual deadline, not a full interval after a response or after the UI tick. */
    private fun planNextWake() {
        wakeHandler.removeCallbacks(wake)
        if (!isCurrentVisible()) return
        val due = listOfNotNull(
            session.positionSchedule.nextAt.takeUnless { positionRequest?.isActive == true },
            session.arrivalSchedule.nextAt.takeUnless { arrivalRequest?.isActive == true }
        ).minOrNull() ?: return
        wakeHandler.postDelayed(wake, (due - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
    }

    private fun isCurrentVisible() = AppGraph.uiVisible && host.currentScreen() === this
    protected abstract fun render()
    override fun onDispose() {
        wakeHandler.removeCallbacks(wake)
        positionToken = null; arrivalToken = null
        if (positionRequest?.isActive == true) session.positionSchedule.cancelled()
        if (arrivalRequest?.isActive == true) session.arrivalSchedule.cancelled()
        positionRequest?.cancel(); arrivalRequest?.cancel()
        positionRequest = null; arrivalRequest = null
    }
}

class LiveBusRouteScreen(private val routeId: String) : Screen() {
    override fun create(): View {
        // Resolve the original route before opening the live session. This wrapper is
        // replaced, so Back goes straight to the user's existing route screen.
        val route = originalRtlBus(routeId)
        val (view, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Live buses")
        if (route == null || !route.key.removePrefix("rtl:bus:").matches(Regex("[0-9]{1,12}"))) {
            ui.info("Live tracking is unavailable for this route.")
            ui.button("Back") { host.back() }
        } else view.post { if (host.currentScreen() === this) host.replace { RouteBusListScreen(LiveBusSessions.get(route)) } }
        return view
    }
}

class RouteBusListScreen(session: LiveBusSession) : LiveBusScreen(session) {
    private lateinit var rows: UiBuilder
    private lateinit var chosen: Button
    private val buttons = LinkedHashMap<String, Button>()

    override fun create(): View {
        buttons.clear()
        val (view, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Live buses: ${session.route.ref}")
        controls(ui)
        chosen = ui.button(session.chosenStop?.let { "Arrival stop: ${it.name}" } ?: "Choose arrival stop") { chooseStop() }
        val list = UiBuilder.vertical(host, 0)
        list.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        ui.root.addView(list, LinearLayout.LayoutParams(-1, -2))
        rows = UiBuilder(host, list)
        ui.info("Live data: RTL. Positions may be delayed.")
        ui.button("Back to route") { host.back() }
        render()
        ready(view)
        return view
    }

    override fun render() {
        val now = SystemClock.elapsedRealtime()
        status.setIfChanged(session.status(now))
        chosen.setIfChanged(session.chosenStop?.let { "Arrival stop: ${it.name}" } ?: "Choose arrival stop")
        val buses = session.snapshot?.buses.orEmpty()
        val codes = buses.map { it.code }.toSet()
        for (bus in buses) {
            val button = buttons[bus.code] ?: rows.button(session.label(bus)) {
                host.show { LiveBusDetailScreen(session, bus.code) }
            }.apply { quiet(); buttons[bus.code] = this }
            button.setIfChanged(session.label(bus))
        }
        for ((code, button) in buttons.toMap()) if (code !in codes) {
            // A departing bus must not remove the screen reader's focused item.
            if (button.isAccessibilityFocused || button.hasFocus()) button.setIfChanged("Bus $code. No longer reported.")
            else { rows.root.removeView(button); buttons.remove(code) }
        }
    }
}

class LiveBusDetailScreen(session: LiveBusSession, private val code: String) : LiveBusScreen(session) {
    private lateinit var detail: TextView
    private lateinit var arrival: TextView
    private lateinit var received: TextView
    private lateinit var choose: Button
    override fun create(): View {
        val (view, ui) = UiBuilder.scrolling(host)
        val number = session.snapshot?.buses?.firstOrNull { it.code == code }?.number ?: code
        titleView = ui.title("Bus $number")
        controls(ui)
        detail = ui.card("").apply { quiet() }
        choose = ui.button("Choose a stop") { chooseStop() }
        arrival = ui.info("").apply { quiet() }
        received = ui.info("").apply { quiet() }
        ui.info("Live data: RTL. Positions may be delayed.")
        ui.button("Back to live buses") { host.back() }
        render()
        ready(view)
        return view
    }
    override fun render() {
        val now = SystemClock.elapsedRealtime()
        val snapshot = session.snapshot
        val bus = snapshot?.buses?.firstOrNull { it.code == code }
        status.setIfChanged(session.status(now))
        detail.setIfChanged(if (bus == null) "This bus is no longer reported." else session.label(bus, details = true) +
            if (session.fresh(now) && session.motion.moving(code)) " Position changing." else "")
        val stop = session.chosenStop
        choose.setIfChanged(stop?.let { "Change arrival stop: ${it.name}" } ?: "Choose a stop")
        arrival.setIfChanged(when {
            stop == null -> "Choose a stop to check arrival."
            snapshot == null || !session.fresh(now) || bus == null -> "Arrival estimate unavailable."
            else -> BusArrivalText.atStop(snapshot, code, stop.code)?.let {
                "${BusArrivalText.time(it.minutes)} at ${stop.name}."
            } ?: "No arrival estimate for ${stop.name}."
        })
        received.setIfChanged(session.receivedText(now))
    }
}

private fun TextView.setIfChanged(value: String) { if (text.toString() != value) text = value }
private fun View.quiet() { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE }
