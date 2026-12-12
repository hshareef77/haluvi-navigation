package mv.haluvi.navigation.ui

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.data.BusRoute
import mv.haluvi.navigation.transport.BusCountText

/** Refresh only route rows the user can currently read; never poll every route in the country.
 * Updates the same view, without focus requests, speech or list reordering. */
internal class RouteBusCounts(private val owner: Screen) {
    private data class Row(val view: TextView, val session: LiveBusSession, val prefix: String, val suffix: String)
    private val rows = ArrayList<Row>()
    private val requests = HashMap<String, Job>()
    private val handler = Handler(Looper.getMainLooper())
    private val wake = Runnable { tick() }
    private val client = mv.haluvi.navigation.transport.RtlLiveBusClient()
    private var generation = 0
    private fun active() = AppGraph.uiVisible && owner.host.currentScreen() === owner

    fun bind(view: TextView, route: BusRoute, prefix: String = "", suffix: String = "") {
        if (!route.fromRtl || route.kind != BusRoute.KIND_BUS) return
        val original = originalRtlBus(route.id) ?: return
        if (!original.key.removePrefix("rtl:bus:").matches(Regex("[0-9]{1,12}"))) return
        val session = LiveBusSessions.get(original)
        rows.add(Row(view, session, prefix, suffix))
        view.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        update(rows.last())
    }
    fun ready(view: View) { view.post { tick() } }
    fun clear() { dispose(); rows.clear() }
    fun dispose() {
        generation++
        handler.removeCallbacks(wake)
        rows.filter { it.session.routeCode in requests }.forEach { it.session.positionSchedule.cancelled() }
        requests.values.toList().forEach { it.cancel() }
        requests.clear()
    }
    private fun update(row: Row) {
        val value = row.prefix + BusCountText.label(row.session.state, SystemClock.elapsedRealtime()) + row.suffix
        if (row.view.text.toString() != value) row.view.text = value
    }
    fun tick() {
        handler.removeCallbacks(wake)
        if (!active()) return
        rows.forEach { update(it) }
        val visible = rows.filter { it.view.isAccessibilityFocused || it.view.hasFocus() ||
            (it.view.isShown && it.view.getGlobalVisibleRect(Rect())) }
            .sortedWith(compareByDescending<Row> { it.view.isAccessibilityFocused }
                .thenBy { it.session.positionSchedule.nextAt })
            .distinctBy { it.session.routeCode }
        val now = SystemClock.elapsedRealtime()
        for (row in visible) {
            val session = row.session
            val code = session.routeCode
            if (requests.size >= 3) break
            if (requests.containsKey(code) || !session.positionSchedule.due(now, false)) continue
            session.positionSchedule.started(now)
            val epoch = generation
            requests[code] = owner.host.scope.launch {
                try {
                    val buses = client.positions(code)
                    if (generation == epoch) {
                        session.state.acceptPositions(buses, SystemClock.elapsedRealtime())
                        session.snapshot?.let { session.motion.update(it) }
                        session.positionSchedule.succeeded()
                    }
                } catch (e: CancellationException) {
                    if (generation == epoch) session.positionSchedule.cancelled()
                    throw e
                } catch (_: Exception) {
                    if (generation == epoch) {
                        session.state.failPositions()
                        session.positionSchedule.failed(SystemClock.elapsedRealtime())
                    }
                } finally {
                    if (generation == epoch) {
                        requests.remove(code)
                        if (active()) {
                            rows.filter { it.session === session }.forEach { update(it) }
                            handler.removeCallbacks(wake)
                            handler.post(wake)
                        }
                    }
                }
            }
        }
        // The activity's one-second tick discovers newly scrolled rows promptly.
        val next = visible.filter { it.session.routeCode !in requests }
            .minOfOrNull { it.session.positionSchedule.nextAt }
        if (next != null && requests.size < 3)
            handler.postDelayed(wake, (next - SystemClock.elapsedRealtime()).coerceAtLeast(50L))
    }
}
