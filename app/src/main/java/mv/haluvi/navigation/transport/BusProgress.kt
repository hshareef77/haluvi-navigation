package mv.haluvi.navigation.transport

import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.data.BusRouteTopology
import mv.haluvi.navigation.data.BusStopOccurrence
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

internal class BusRouteGeometry(val topology: BusRouteTopology, lines: List<List<LatLon>?>,
                                bridgeNames: List<List<String?>> = emptyList()) {
    private data class Segment(val leg: Int, val start: LatLon, val end: LatLon, val offset: Double, val length: Double, val bridgeName: String?) {
        val bearing = Geo.bearing(start.lat, start.lon, end.lat, end.lon)
    }
    private val lengths = DoubleArray(lines.size)
    private val segments = buildList {
        lines.forEachIndexed { leg, line ->
            line?.zipWithNext()?.forEachIndexed { index, (start, end) ->
                val length = Geo.distance(start.lat, start.lon, end.lat, end.lon)
                if (length >= 1.0) {
                    add(Segment(leg, start, end, lengths[leg], length, bridgeNames.getOrNull(leg)?.getOrNull(index)))
                    lengths[leg] += length
                }
            }
        }
    }

    data class Match(val leg: Int, val along: Double, val distance: Double, val headingDifference: Double, val bridgeName: String?) {
        fun order(length: Double) = leg + along / length
    }

    fun order(match: Match): Double = match.order(lengths[match.leg])
    fun next(match: Match): BusStopOccurrence = topology.stops[(match.leg + 1) % topology.stops.size]

    fun matches(bus: LiveBus, heading: Double): List<Match> {
        val scale = cos(Math.toRadians(bus.lat))
        return segments.mapNotNull { segment ->
            val (leg, start, end, offset, length) = segment
            val angle = Geo.angleBetween(heading, segment.bearing)
            if (angle > 55.0) return@mapNotNull null
            val d = Geo.distanceToSegment(bus.lat, bus.lon, start.lat, start.lon, end.lat, end.lon)
            if (d > 30.0) return@mapNotNull null
            val dx = (end.lon - start.lon) * scale
            val dy = end.lat - start.lat
            val fraction = (((bus.lon - start.lon) * scale * dx + (bus.lat - start.lat) * dy) / (dx * dx + dy * dy))
                .coerceIn(0.0, 1.0)
            Match(leg, offset + length * fraction, d, angle, segment.bridgeName)
        }
    }

    /** Distance along a single service pattern; a missing leg or terminal prevents an estimate. */
    fun toStop(match: Match, stop: BusStopOccurrence): Pair<Double, Int>? {
        val size = topology.stops.size
        var steps = stop.index - match.leg
        if (steps <= 0 && topology.continuous) steps += size
        if (steps <= 0 || steps >= size) return null
        var distance = -match.along
        for (i in 0 until steps) {
            val length = lengths.getOrNull((match.leg + i) % size)?.takeIf { it > 0.0 } ?: return null
            distance += length
        }
        return distance.coerceAtLeast(0.0) to steps
    }

    fun advance(from: Match, to: Match): Double? {
        if (from.leg == to.leg) return to.along - from.along
        val end = topology.stops[to.leg]
        return toStop(from, end)?.let { it.first + to.along }
    }

    val isEmpty: Boolean get() = segments.isEmpty()
}

internal class BusProgressTracker(val geometry: BusRouteGeometry) {
    data class Progress(val match: BusRouteGeometry.Match, val lap: Int, val speed: Double?, val lastMovement: Long,
                        val anchorReceivedAt: Long?)
    data class Estimate(val minutes: Int, val fromRtl: Boolean)
    private data class Report(val bus: LiveBus, val time: Long, val progress: Progress?)
    private var reports = emptyMap<String, Report>()

    fun update(snapshot: LiveBusSnapshot) {
        reports = snapshot.buses.associate { bus ->
            val previous = reports[bus.code]
            bus.code to observe(bus, snapshot.receivedAt, previous)
        }
    }

    private fun observe(bus: LiveBus, now: Long, previous: Report?): Report {
        val unknown = Report(bus, now, null)
        if (previous == null || now - previous.time !in 0L..45_000L) return unknown
        val distance = Geo.distance(previous.bus.lat, previous.bus.lon, bus.lat, bus.lon)
        val prior = previous.progress
        if (distance < 10.0) {
            val saved = prior?.takeIf { now - it.lastMovement <= 40_000L || (now - it.lastMovement <= 120_000L && geometry.toStop(it.match, geometry.next(it.match))?.first?.let { d -> d > 35.0 } == true) }
            return if (now - previous.time < 22_000L) previous.copy(progress = saved) else unknown.copy(progress = saved)
        }
        val seconds = (now - previous.time) / 1000.0
        if (seconds < 3.0 || distance / seconds > 36.0) return unknown
        val heading = Geo.bearing(previous.bus.lat, previous.bus.lon, bus.lat, bus.lon)
        val candidates = geometry.matches(bus, heading).mapNotNull { match ->
            val advance = prior?.let { geometry.advance(it.match, match) }
            if (prior != null && (advance == null || advance !in -20.0..(seconds * 29.0 + 45.0))) return@mapNotNull null
            val score = match.distance + match.headingDifference * 0.35 + (advance?.let { abs(it - distance) * 0.2 } ?: 0.0)
            match to score
        }.sortedBy { it.second }
        val (best, score) = candidates.firstOrNull() ?: return unknown
        val ambiguous = candidates.drop(1).any { (other, otherScore) ->
            otherScore < score + 8.0 && (other.leg == best.leg && abs(other.along - best.along) > 50.0 ||
                other.leg != best.leg && abs(geometry.order(other) - geometry.order(best)) > 0.2)
        }
        if (ambiguous) return unknown
        val crossedAnchor = prior != null && best.leg < prior.match.leg
        val lap = (prior?.lap ?: 0) + if (crossedAnchor) 1 else 0
        val speed = (geometry.advance(prior?.match ?: best, best)?.takeIf { it > 0.0 } ?: distance) / seconds
        val smooth = prior?.speed?.let { it * 0.6 + speed * 0.4 } ?: speed
        return Report(bus, now, Progress(best, lap, smooth, now, if (crossedAnchor) now else prior?.anchorReceivedAt))
    }

    fun progress(code: String): Progress? = reports[code]?.progress
    fun next(code: String): BusStopOccurrence? = progress(code)?.let { geometry.next(it.match) }

    fun distanceTo(code: String, destination: BusStopOccurrence): Double? =
        progress(code)?.let { geometry.toStop(it.match, destination)?.first }

    fun estimate(snapshot: LiveBusSnapshot, code: String, destination: BusStopOccurrence): Estimate? {
        val progress = progress(code) ?: return null
        val (distance, stops) = geometry.toStop(progress.match, destination) ?: return null
        val movingSpeed = progress.speed?.takeIf { it in 1.5..30.0 && snapshot.receivedAt - progress.lastMovement <= 15_000 }
        if (snapshot.arrivalsAvailable && destination.stop.code.isNotBlank() &&
            progress.anchorReceivedAt?.let { snapshot.arrivalsReceivedAt >= it } != false) {
            val stop = destination.stop
            val repeatedCode = geometry.topology.stops.count { it.stop.code == stop.code } > 1
            val rows = snapshot.arrivals.filter { row ->
                !row.dispatch && row.busCode == code && row.stopCode == stop.code && row.direction == geometry.topology.rtlDirection && when {
                    stop.providerOrder != null -> row.stopOrder == stop.providerOrder || (!repeatedCode && row.stopOrder == Int.MAX_VALUE)
                    else -> !repeatedCode
                }
            }.distinctBy { it.minutes }
            val row = rows.singleOrNull()
            if (row != null) {
                val seconds = row.minutes * 60.0
                val lowerBound = distance / 29.0 + (stops - 1) * 6
                val upperBoundMoving = movingSpeed?.let { distance / it * 3 + 240 + (stops - 1) * 90 }
                if ((row.minutes != 0 || distance <= 75.0) && seconds + 60 >= lowerBound &&
                    (upperBoundMoving == null || seconds <= upperBoundMoving)) {
                    return Estimate(row.minutes, fromRtl = true)
                }
            }
        }
        if (movingSpeed == null || distance <= 10 || stops > 6) return null
        return Estimate(((distance / movingSpeed + (stops - 1) * 20) / 60).roundToInt().coerceAtLeast(1), fromRtl = false)
    }
}
