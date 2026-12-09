package mv.haluvi.navigation.ui

import android.os.SystemClock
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
private fun originalRtlBus(id: String): BusRoute? {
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
    var snapshot: LiveBusSnapshot? = null
    var failed = false
    var alerts = false
    var chosenStop: BusStop? = null
    var nextRefreshAt = 0L
    var failures = 0

    fun fresh(now: Long) = !failed && snapshot?.let { now - it.receivedAt in 0..45_000L } == true
    fun status(now: Long): String {
        val s = snapshot
        if (failed) return if (s == null) "Live buses unavailable. Try Refresh." else "Update unavailable. Previous positions shown."
        if (s == null) return "Checking buses…"
        if (!fresh(now)) return "Previous positions shown. Refreshing…"
        val count = if (s.buses.isEmpty()) "No buses currently reported." else
            "${s.buses.size} ${if (s.buses.size == 1) "bus" else "buses"}."
        return "$count Received just now." + if (s.arrivalsAvailable) "" else " Arrival times unavailable."
    }
    fun position(bus: LiveBus): String {
        val nearest = route.stops.minByOrNull { Geo.distance(bus.lat, bus.lon, it.lat, it.lon) }
            ?: return "Position available."
        val distance = Geo.distance(bus.lat, bus.lon, nearest.lat, nearest.lon)
        return if (distance <= 180) "Near ${nearest.name}." else {
            val d = if (distance < 1000) "${(distance / 50).toInt() * 50} metres" else
                String.format(java.util.Locale.US, "%.1f kilometres", distance / 1000)
            "About $d from ${nearest.name}."
        }
    }
    fun label(bus: LiveBus): String {
        val s = snapshot ?: return "Bus ${bus.number}."
        if (!fresh(SystemClock.elapsedRealtime())) return "Bus ${bus.number}. Previous position. ${position(bus)}"
        val next = BusArrivalText.next(s, bus.code)
        val direction = next?.destination?.takeIf { it.isNotBlank() }?.let { "Towards $it. " } ?: ""
        val arrival = chosenStop?.let { stop -> BusArrivalText.atStop(s, bus.code, stop.code)?.let {
            " ${BusArrivalText.time(it.minutes)} at ${stop.name}."
        } } ?: ""
        return "Bus ${bus.number}. $direction${position(bus)}" +
            (next?.let { " Next: ${it.stopName}." } ?: "") + arrival
    }
    fun receivedText(now: Long): String {
        val s = snapshot ?: return "Not received yet."
        val seconds = ((now - s.receivedAt).coerceAtLeast(0) / 1000)
        return when { seconds < 60 -> "Received less than a minute ago."
            seconds < 120 -> "Received 1 minute ago."
            else -> "Received ${seconds / 60} minutes ago." }
    }
}

/** Poll from the activity's visible-screen tick. No background tracking or GPS permission required.
 * Each response changes existing views in place; it never calls host.rebuild(). */
abstract class LiveBusScreen(protected val session: LiveBusSession) : Screen() {
    private var request: Job? = null
    private var pendingManual = false
    protected lateinit var status: TextView
    protected lateinit var refresh: Button
    protected lateinit var alertSwitch: Switch
    private var settingSwitch = false
    private var lastRenderFresh = false

    protected fun controls(ui: UiBuilder) {
        status = ui.info(session.status(SystemClock.elapsedRealtime())).apply { quiet() }
        refresh = ui.button("Refresh") { requestRefresh(manual = true) }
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
                        session.approach.reset()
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
                session.approach.reset()
                if (enableAlerts) session.alerts = true
                host.backTo(self)
            }
        }) }
    }

    override fun onSecond() {
        val now = SystemClock.elapsedRealtime()
        val fresh = session.fresh(now)
        if (fresh != lastRenderFresh) { render(); lastRenderFresh = fresh }
        if (request?.isActive != true && now >= session.nextRefreshAt) requestRefresh()
    }

    private fun requestRefresh(manual: Boolean = false) {
        if (request?.isActive == true || !AppGraph.uiVisible) return
        pendingManual = manual
        // Keep Refresh focusable, including while loading; rapid taps do not start more requests.
        refresh.setIfChanged("Refreshing…")
        request = host.scope.launch {
            try {
                val data = session.client.fetch(session.routeCode, SystemClock::elapsedRealtime)
                session.snapshot = data
                session.motion.update(data)
                session.failed = false
                session.failures = 0
                session.nextRefreshAt = SystemClock.elapsedRealtime() + 15_000L
                if (isCurrentVisible()) {
                    render()
                    val stop = session.chosenStop
                    if (session.alerts && stop != null && session.fresh(SystemClock.elapsedRealtime())) {
                        session.approach.next(data, stop.code, stop.name)?.let { host.speak(it) }
                    } else if (pendingManual) host.say(if (data.buses.isEmpty()) "No buses currently reported." else "Updated.")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                session.failed = true
                session.failures = (session.failures + 1).coerceAtMost(4)
                session.nextRefreshAt = SystemClock.elapsedRealtime() + (15_000L * session.failures)
                if (isCurrentVisible()) {
                    render()
                    if (pendingManual) host.say("Live buses unavailable. Try again.")
                }
            } finally {
                pendingManual = false
                if (isCurrentVisible()) refresh.setIfChanged("Refresh")
            }
        }
    }

    private fun isCurrentVisible() = AppGraph.uiVisible && host.currentScreen() === this
    protected abstract fun render()
    override fun onDispose() { request?.cancel(); request = null }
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
        } else view.post { if (host.currentScreen() === this) host.replace { RouteBusListScreen(LiveBusSession(route)) } }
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
