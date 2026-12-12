package mv.haluvi.navigation.transport

import mv.haluvi.navigation.core.Geo
import org.json.JSONObject

data class LiveBus(val code: String, val number: String, val lat: Double, val lon: Double)
data class BusArrival(val busCode: String, val stopCode: String, val stopName: String,
    val minutes: Int, val destination: String, val stopOrder: Int = Int.MAX_VALUE)
data class LiveBusSnapshot(val buses: List<LiveBus>, val arrivals: List<BusArrival>,
    val receivedAt: Long, val arrivalsAvailable: Boolean, val arrivalsReceivedAt: Long = receivedAt)

/** Pure response parsing. Never turn malformed data into an empty successful fleet. */
object LiveBusParser {
    fun buses(text: String): List<LiveBus> {
        require(text.length <= 1_000_000)
        val arr = JSONObject(text).getJSONArray("busList")
        require(arr.length() <= 200)
        val result = LinkedHashMap<String, LiveBus>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val code = o.optString("busCode").trim().takeIf { it.isNotEmpty() && it != "null" && it.length <= 60 } ?: continue
            val lat = o.optDouble("latitude", Double.NaN)
            val lon = o.optDouble("longitude", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite() || lat !in -1.0..8.0 || lon !in 72.0..74.0) continue
            result[code] = LiveBus(code, o.optString("plateNumber").trim().takeIf {
                it.isNotBlank() && it.length <= 60 && it != "null"
            } ?: code, lat, lon)
        }
        require(arr.length() == 0 || result.isNotEmpty())
        return result.values.toList()
    }

    fun arrivals(text: String, routeCode: String): List<BusArrival> {
        require(text.length <= 1_000_000)
        val arr = JSONObject(text).getJSONArray("inboundStopsETAList")
        require(arr.length() <= 5000)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val route = o.optString("routeCode")
            if (route.isNotBlank() && route != "null" && route != routeCode) return@mapNotNull null
            val bus = o.optString("vehicleCode").trim()
            val stop = o.optString("stopCode").trim()
            val name = clean(o.optString("stopName"))
            val minutes = etaMinutes(o.optString("eta")) ?: return@mapNotNull null
            if (bus.isBlank() || bus == "null" || stop.isBlank() || stop == "null" || name.isBlank()) null
            else BusArrival(bus, stop, name, minutes, clean(o.optString("destination")),
                o.optInt("stopOrder", Int.MAX_VALUE).takeIf { it >= 0 } ?: Int.MAX_VALUE)
        }
    }

    fun etaMinutes(value: String): Int? {
        val text = value.trim()
        if (text.equals("Entering the station", true) || text.equals("Arriving", true) ||
            text.equals("Arriving ...", true)) return 0
        val match = Regex("^(\\d{1,3})\\s*(?:minutes?|mins?)$", RegexOption.IGNORE_CASE).matchEntire(text)
            ?: return null
        return match.groupValues[1].toInt().takeIf { it in 0..240 }
    }

    private fun clean(s: String) = s.trim().takeIf { it != "null" }?.take(160) ?: ""
}

/** Only a change between recent received coordinates confirms observed movement.
 * An unchanged coordinate does not establish that the bus stopped or that its GPS is fresh. */
class BusMotion {
    private var previous: LiveBusSnapshot? = null
    private var moving = emptySet<String>()
    fun update(snapshot: LiveBusSnapshot) {
        val old = previous
        moving = if (old != null && snapshot.receivedAt - old.receivedAt in 5_000L..60_000L) {
            val byCode = old.buses.associateBy { it.code }
            snapshot.buses.filter { b -> byCode[b.code]?.let {
                Geo.distance(it.lat, it.lon, b.lat, b.lon) in 25.0..((snapshot.receivedAt - old.receivedAt) / 1000.0 * 45.0)
            } == true }.map { it.code }.toSet()
        } else emptySet()
        previous = snapshot
    }
    fun moving(code: String) = code in moving
}

object BusArrivalText {
    fun atStop(snapshot: LiveBusSnapshot, busCode: String, stopCode: String): BusArrival? =
        snapshot.arrivals.filter { it.busCode == busCode && it.stopCode == stopCode }.minByOrNull { it.minutes }
    fun next(snapshot: LiveBusSnapshot, busCode: String): BusArrival? =
        snapshot.arrivals.filter { it.busCode == busCode }
            .minWithOrNull(compareBy<BusArrival> { it.minutes }.thenBy { it.stopOrder })
    fun nextSummary(snapshot: LiveBusSnapshot, busCode: String): String? = next(snapshot, busCode)?.let {
        "Next stop: ${it.stopName}, ${time(it.minutes).replaceFirstChar { c -> c.lowercase() }}."
    }
    fun time(minutes: Int) = when (minutes) { 0 -> "Arriving"; 1 -> "About 1 minute"; else -> "About $minutes minutes" }
}

/** Optional, one short approaching announcement per bus/stop approach. */
class BusApproachAlerts {
    private val announced = HashSet<String>()
    fun reset() { announced.clear() }
    fun next(snapshot: LiveBusSnapshot, stopCode: String, stopName: String): String? {
        val buses = snapshot.buses.associateBy { it.code }
        val candidates = snapshot.arrivals.filter { it.stopCode == stopCode && it.busCode in buses }
        // A later arrival resets a previous approach; a missing bus is not an arrival.
        candidates.filter { it.minutes > 3 }.forEach { announced.remove("$stopCode:${it.busCode}") }
        val a = candidates.filter { it.minutes <= 2 && "$stopCode:${it.busCode}" !in announced }
            .minByOrNull { it.minutes } ?: return null
        announced.add("$stopCode:${a.busCode}")
        return "Bus ${buses.getValue(a.busCode).number}. ${BusArrivalText.time(a.minutes)} at $stopName."
    }
}

/** Positions and arrival estimates are committed independently as soon as each response arrives.
 * Estimate reception never refreshes the age of a bus position, or vice versa. */
class LiveBusState {
    private var positionData: LiveBusSnapshot? = null
    private var arrivalRows = emptyList<BusArrival>()
    private var arrivalTime: Long? = null
    var positionFailed = false; private set
    private var arrivalFailed = false
    var revision = 0L; private set

    fun acceptPositions(buses: List<LiveBus>, now: Long) {
        positionData = LiveBusSnapshot(buses, emptyList(), now, false)
        positionFailed = false
        revision++
    }
    fun acceptArrivals(arrivals: List<BusArrival>, now: Long) {
        arrivalRows = arrivals
        arrivalTime = now
        arrivalFailed = false
        revision++
    }
    fun failPositions() { positionFailed = true; revision++ }
    fun failArrivals() { arrivalFailed = true; revision++ }
    fun positionsFresh(now: Long) = !positionFailed && positionData?.let {
        now - it.receivedAt in 0L..MAX_AGE
    } == true
    fun arrivalsFresh(now: Long) = !arrivalFailed && arrivalTime?.let { now - it in 0L..MAX_AGE } == true
    fun snapshot(now: Long): LiveBusSnapshot? {
        val p = positionData ?: return null
        val available = arrivalsFresh(now)
        return p.copy(arrivals = if (available) arrivalRows else emptyList(),
            arrivalsAvailable = available, arrivalsReceivedAt = arrivalTime ?: 0L)
    }
    companion object { const val MAX_AGE = 45_000L }
}

/** Start-to-start cadence. A slow request consumes part of the interval, not an extra interval.
 * The caller provides inFlight separately so there is never an overlapping request or catch-up burst. */
class BusPollSchedule(private val interval: Long = INTERVAL) {
    var nextAt = 0L; private set
    private var failures = 0
    fun due(now: Long, inFlight: Boolean) = !inFlight && now >= nextAt
    fun started(now: Long) { nextAt = now + interval }
    fun succeeded() { failures = 0 }
    fun cancelled() { nextAt = 0L }
    fun failed(now: Long) {
        failures = (failures + 1).coerceAtMost(4)
        nextAt = maxOf(nextAt, now + interval * failures)
    }
    companion object { const val INTERVAL = 7_000L
        const val ARRIVAL_INTERVAL = 15_000L }
}
