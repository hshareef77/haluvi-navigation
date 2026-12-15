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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.BusRoute
import mv.haluvi.navigation.data.BusRouteTopology
import mv.haluvi.navigation.data.BusStopOccurrence
import mv.haluvi.navigation.data.BusStopHit
import mv.haluvi.navigation.nav.BuiltinMaps
import mv.haluvi.navigation.nav.OfflineRouter
import mv.haluvi.navigation.nav.RoadDetector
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
    val state = LiveBusState()
    val positionSchedule = BusPollSchedule()
    val arrivalSchedule = BusPollSchedule(BusPollSchedule.ARRIVAL_INTERVAL)
    val snapshot: LiveBusSnapshot? get() = state.snapshot(SystemClock.elapsedRealtime())
    val failed get() = state.positionFailed
    var lastApproachAlertAt: Long? = null
    var alerts = false
    private val topology = BusRouteTopology(route)
    val stops: List<BusStopOccurrence> get() = topology.stops
    private var progress: BusProgressTracker? = null
    private var geometryRequest: Job? = null
    private var geometryVersion = -1
    var chosenStop: BusStopOccurrence? = null
    var walkSeconds: Double? = null
    private val alerted = HashMap<String, Pair<Int, Int>>()

    fun prepareGeometry(scope: CoroutineScope) {
        val version = RoadDetector.version
        if (geometryVersion == version || geometryRequest?.isActive == true) return
        geometryRequest = scope.launch {
            val geometry = withContext(Dispatchers.IO) {
                runCatching { OfflineRouter.busGeometry(topology) }.getOrNull()
            }
            if (version == RoadDetector.version) {
                geometryVersion = version
                progress = geometry?.takeUnless { it.isEmpty }?.let(::BusProgressTracker)
                snapshot?.let { progress?.update(it) }
            }
        }
    }

    fun acceptPositions(buses: List<LiveBus>, time: Long) {
        state.acceptPositions(buses, time)
        snapshot?.let {
            motion.update(it)
            progress?.update(it)
        }
        placeLabels.keys.retainAll(buses.mapTo(HashSet()) { it.code })
    }

    internal fun estimate(busCode: String, stop: BusStopOccurrence): BusProgressTracker.Estimate? {
        if (!fresh(SystemClock.elapsedRealtime())) return null
        return snapshot?.let { progress?.estimate(it, busCode, stop) }
    }

    internal fun officialStop(stop: BusStopOccurrence): BusStopOccurrence? {
        val code = stop.stop.code.takeIf(String::isNotBlank) ?: return null
        val order = stop.stop.providerOrder
        val sameCode = stops.filter { it.stop.code == code }
        return if (order != null) sameCode.singleOrNull { it.stop.providerOrder == order } else sameCode.singleOrNull()
    }

    internal fun matchesUpcoming(busCode: String, stop: BusStopOccurrence): Boolean =
        progress?.next(busCode)?.index == officialStop(stop)?.index && officialStop(stop) != null

    private val rideRequests = HashMap<BusPollSchedule, Job>()

    fun refreshForRide(scope: CoroutineScope) {
        prepareGeometry(scope)
        val now = SystemClock.elapsedRealtime()
        fun refresh(schedule: BusPollSchedule, onFailure: () -> Unit, onSuccess: suspend () -> Unit) {
            if (!schedule.due(now, rideRequests[schedule]?.isActive == true)) return
            schedule.started(now)
            rideRequests[schedule] = scope.launch {
                try {
                    onSuccess()
                    schedule.succeeded()
                } catch (e: CancellationException) {
                    schedule.cancelled()
                    throw e
                } catch (_: Exception) {
                    onFailure()
                    schedule.failed(SystemClock.elapsedRealtime())
                }
            }
        }
        refresh(positionSchedule, state::failPositions) { acceptPositions(client.positions(routeCode), SystemClock.elapsedRealtime()) }
        refresh(arrivalSchedule, state::failArrivals) { state.acceptArrivals(client.arrivals(routeCode), SystemClock.elapsedRealtime()) }
    }

    fun resetApproach() { alerted.clear(); lastApproachAlertAt = null }

    fun approachText(): String? {
        val stop = chosenStop ?: return null
        val tracker = progress ?: return null
        val buses = snapshot?.buses.orEmpty()
        alerted.keys.retainAll(buses.mapTo(HashSet()) { it.code })
        val candidate = buses.mapNotNull { bus ->
            val match = tracker.progress(bus.code) ?: return@mapNotNull null
            val arrival = estimate(bus.code, stop) ?: return@mapNotNull null
            if (!arrival.fromRtl) return@mapNotNull null
            val approach = stop.index to match.lap
            if (arrival.minutes > 3) alerted.remove(bus.code)
            if (arrival.minutes > 2 || alerted[bus.code] == approach) return@mapNotNull null
            Triple(bus, arrival, approach)
        }.minWithOrNull(compareBy({ it.second.minutes }, { it.first.code })) ?: return null
        alerted[candidate.first.code] = candidate.third
        return "Bus ${candidate.first.number}. ${candidate.second.text()} at ${stop.stop.name}."
    }

    fun orderedBuses(): List<LiveBus> {
        val buses = snapshot?.buses.orEmpty()
        val tracker = progress ?: return buses.sortedBy { it.code }
        if (!fresh(SystemClock.elapsedRealtime())) return buses.sortedBy { it.code }
        val stop = chosenStop
        val arrivalTimes = if (stop == null) emptyMap() else buses.associate { it.code to estimate(it.code, stop)?.minutes }
        val walking = walkSeconds
        return if (stop != null) buses.sortedWith(compareBy({ bus ->
            val minutes = arrivalTimes[bus.code]
            when {
                minutes == null -> 2
                walking != null && minutes * 60 < walking + 20 -> 1
                else -> 0
            }
        }, { arrivalTimes[it.code] ?: Int.MAX_VALUE }, { it.code }))
        else buses.sortedWith(compareBy({ tracker.progress(it.code)?.let { p -> tracker.geometry.order(p.match) } ?: Double.MAX_VALUE },
            { it.code }))
    }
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
        progress?.progress(bus.code)?.match?.bridgeName?.let { return "On $it." }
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
    fun label(bus: LiveBus): String {
        val s = snapshot ?: return "Bus ${bus.number}."
        if (!fresh(SystemClock.elapsedRealtime())) return "Bus ${bus.number}. Previous position. ${position(bus)}"
        val next = progress?.next(bus.code)
        val nextStatus = if (next == null) "Next stop unavailable." else {
            val eta = progress?.estimate(s, bus.code, next)
            val time = eta?.let { ", " + it.text().replaceFirstChar(Char::lowercase) } ?: ", arrival estimate unavailable"
            "Next stop: ${next.stop.name}, stop ${next.index + 1} of ${stops.size}$time."
        }
        val arrival = chosenStop?.let { stop ->
            estimate(bus.code, stop)?.let {
                val feasibility = if (walkSeconds?.let { seconds -> it.minutes * 60 < seconds + 20 } == true)
                    " This bus may arrive before you can walk to the stop." else ""
                " Arriving at ${stop.stop.name} ${it.forArrival()}.$feasibility"
            }
                ?: " Arrival estimate for ${stop.stop.name} unavailable."
        }.orEmpty()
        return "Bus ${bus.number}. ${position(bus)} $nextStatus$arrival"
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
    private val sessions = object : LinkedHashMap<String, LiveBusSession>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LiveBusSession>?) = size > 64
    }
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
                        session.resetApproach()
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
        val stops = session.stops.filter { it.stop.code.isNotBlank() }
        val options = stops.map { stop ->
            "${stop.stop.name}, stop ${stop.index + 1}" to {
                session.chosenStop = stop
                session.walkSeconds = null
                session.resetApproach()
                if (enableAlerts) session.alerts = true
                host.backTo(self)
            }
        }
        val clear = if (session.chosenStop != null && !enableAlerts) listOf("Clear arrival stop" to {
            session.chosenStop = null
            session.walkSeconds = null
            session.alerts = false
            session.resetApproach()
            host.backTo(self)
        }) else emptyList()
        host.show { ChoiceScreen("Choose a stop", null, options + clear) }
    }

    /** Starts the first check as soon as the view is attached; no extra one-second tick wait. */
    protected fun ready(view: View) { view.post { if (isCurrentVisible()) onSecond() } }

    override fun onSecond() {
        if (!isCurrentVisible()) return
        val now = SystemClock.elapsedRealtime()
        session.prepareGeometry(host.scope)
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
                session.acceptPositions(buses, now)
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
        session.approachText()?.let {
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

class LiveBusRouteScreen(private val routeId: String, private val boarding: BusStopHit? = null,
                         private val walkSeconds: Double? = null) : Screen() {
    override fun create(): View {
        // Resolve the original route before opening the live session. This wrapper is
        // replaced, so Back goes straight to the user's existing route screen.
        val route = originalRtlBus(routeId)
        val (view, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Live buses")
        if (route == null || !route.key.removePrefix("rtl:bus:").matches(Regex("[0-9]{1,12}"))) {
            ui.info("Live tracking is unavailable for this route.")
            ui.button("Back") { host.back() }
        } else view.post {
            if (host.currentScreen() === this) {
                val session = LiveBusSessions.get(route)
                if (boarding != null) {
                    session.chosenStop = session.officialStop(BusStopOccurrence(route.id, boarding.index, boarding.stop))
                    session.walkSeconds = walkSeconds
                    session.resetApproach()
                } else session.walkSeconds = null
                host.replace { RouteBusListScreen(session) }
            }
        }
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
        chosen = ui.button(session.chosenStop?.let { "Arrival stop: ${it.stop.name}" } ?: "Choose arrival stop") { chooseStop() }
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
        chosen.setIfChanged(session.chosenStop?.let { "Arrival stop: ${it.stop.name}" } ?: "Choose arrival stop")
        val buses = session.orderedBuses()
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
        // Reuse each row and defer moves until navigation focus leaves the fleet.
        if (buttons.values.none { it.isAccessibilityFocused || it.hasFocus() }) {
            for ((index, bus) in buses.withIndex()) {
                val button = buttons.getValue(bus.code)
                if (rows.root.indexOfChild(button) != index) {
                    rows.root.removeView(button)
                    rows.root.addView(button, index)
                }
            }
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
        detail.setIfChanged(if (bus == null) "This bus is no longer reported." else session.label(bus) +
            if (session.fresh(now) && session.motion.moving(code)) " Position changing." else "")
        val stop = session.chosenStop
        choose.setIfChanged(stop?.let { "Change arrival stop: ${it.stop.name}" } ?: "Choose a stop")
        arrival.setIfChanged(when {
            stop == null -> "Choose a stop to check arrival."
            snapshot == null || !session.fresh(now) || bus == null -> "Arrival estimate unavailable."
            else -> session.estimate(code, stop)?.let {
                "Arriving at ${stop.stop.name} ${it.forArrival()}."
            } ?: "No arrival estimate for ${stop.stop.name}."
        })
        received.setIfChanged(session.receivedText(now))
    }
}

internal fun BusProgressTracker.Estimate.text(): String =
    (if (fromRtl) "" else "Local estimate, ") + BusArrivalText.time(minutes)

private fun BusProgressTracker.Estimate.forArrival(): String = when {
    minutes == 0 -> "now"
    fromRtl -> "in about $minutes ${if (minutes == 1) "minute" else "minutes"}"
    else -> "in about $minutes ${if (minutes == 1) "minute" else "minutes"} (local estimate)"
}

private fun TextView.setIfChanged(value: String) { if (text.toString() != value) text = value }
private fun View.quiet() { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE }
