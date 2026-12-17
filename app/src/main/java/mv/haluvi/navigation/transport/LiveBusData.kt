package mv.haluvi.navigation.transport

import mv.haluvi.navigation.core.Geo
import org.json.JSONObject

data class LiveBus(val code: String, val number: String, val lat: Double, val lon: Double)
data class BusArrival(val busCode: String, val stopCode: String, val stopName: String,
    val minutes: Int, val destination: String, val stopOrder: Int = Int.MAX_VALUE, val direction: String = "I", val dispatch: Boolean = false)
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
        val root = JSONObject(text)
        val keys = listOf("inboundStopsETAList" to "I", "outboundStopsETAList" to "O")
        require(keys.any { root.has(it.first) })
        return keys.flatMap { (key, direction) ->
            if (root.isNull(key)) return@flatMap emptyList()
            val arr = root.getJSONArray(key)
            require(arr.length() <= 5000)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val route = clean(o.optString("routeCode"))
                val rowDirection = clean(o.optString("direction"))
                if (route.isNotBlank() && route != routeCode || rowDirection.isNotBlank() && rowDirection != direction) return@mapNotNull null
                val bus = clean(o.optString("vehicleCode"))
                val stop = clean(o.optString("stopCode"))
                val name = clean(o.optString("stopName"))
                val rawEta = o.optString("eta")
                val dispatch = dispatchMinutes(rawEta)
                val minutes = etaMinutes(rawEta) ?: dispatch ?: return@mapNotNull null
                if (bus.isBlank() || stop.isBlank() || name.isBlank()) null
                else BusArrival(bus, stop, name, minutes, clean(o.optString("destination")),
                    o.optInt("stopOrder", Int.MAX_VALUE).takeIf { it >= 0 } ?: Int.MAX_VALUE, direction, dispatch != null)
            }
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

    fun dispatchMinutes(value: String): Int? = Regex("""^Send in ([0-9]{1,3}) +minutes?$""", RegexOption.IGNORE_CASE)
        .matchEntire(value.trim())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..240 }

    private fun clean(s: String) = s.trim().takeIf { it != "null" }?.take(160) ?: ""
}

/** Only a change between recent received coordinates confirms observed movement.
 * An unchanged coordinate does not establish that the bus stopped or that its GPS is fresh. */
class BusMotion {
    private data class Seen(val bus: LiveBus, val since: Long, val lastChange: Long?, val movedAt: Long?)
    private var seen = emptyMap<String, Seen>()
    private var now = 0L
    fun update(snapshot: LiveBusSnapshot) {
        now = snapshot.receivedAt
        seen = snapshot.buses.associate { b ->
            val old = seen[b.code]
            val d = old?.let { Geo.distance(it.bus.lat,it.bus.lon,b.lat,b.lon) }
            val dt = old?.let { now-it.since } ?: 0L
            val record = when {
                old == null || dt < 0 -> Seen(b,now,null,null)
                d != null && d >= 10 -> Seen(b,now,now,
                    if (dt in 1_000L..60_000L && d <= dt/1000.0*45.0) now else null)
                else -> old
            }
            b.code to record
        }
    }
    fun moving(code: String) = seen[code]?.movedAt?.let { now-it <= 25_000L } == true
    fun unchangedFor(code: String): Long? = seen[code]?.let { now-it.since }
    fun activity(code: String): String = when {
        moving(code) -> "Movement recently observed."
        (unchangedFor(code) ?: 0L) >= 60_000L -> "Position unchanged for ${unchangedFor(code)!! / 60_000L} minutes."
        else -> ""
    }
}

object BusArrivalText {
    fun time(minutes: Int) = when (minutes) { 0 -> "Arriving"; 1 -> "About 1 minute"; else -> "About $minutes minutes" }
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
    fun started(now: Long, requestedInterval: Long = interval) { nextAt = now + requestedInterval }
    fun succeeded() { failures = 0 }
    fun cancelled() { nextAt = 0L }
    fun failed(now: Long) {
        failures = (failures + 1).coerceAtMost(4)
        nextAt = maxOf(nextAt, now + interval * failures)
    }
    companion object { const val INTERVAL = 7_000L
        const val ARRIVAL_INTERVAL = 15_000L }
}
