package mv.haluvi.navigation.data

import mv.haluvi.navigation.core.Geo

enum class BusServicePattern {
    LINEAR, CONTINUOUS_LOOP, DIRECTIONAL;

    companion object {
        fun from(value: String): BusServicePattern = entries.firstOrNull { it.name == value } ?: LINEAR
    }
}

/** The same stop code can occur more than once, with different directions or places in the sequence. */
data class BusStopOccurrence(val routeId: String, val index: Int, val stop: BusStop)

data class BusJourney(val occurrences: List<BusStopOccurrence>) {
    val stopsAfterBoarding: Int get() = occurrences.size - 1
}

/** Directed paths on one service pattern. Separate services always require their own boarding leg. */
class BusRouteTopology(route: BusRoute) {
    // Edits can change connectivity. Keep official loop semantics only on the unedited stop sequence.
    val continuous = !route.isBoat && !route.edited && route.servicePattern == BusServicePattern.CONTINUOUS_LOOP
    val rtlDirection = route.rtlDirection
    private val original = route.stops.mapIndexed { index, stop -> BusStopOccurrence(route.id, index, stop) }
    private val closingAlias = continuous && original.size > 2 && sameStop(original.first().stop, original.last().stop)
    val stops = if (closingAlias) original.dropLast(1) else original

    private fun canonical(index: Int): Int = if (closingAlias && index == original.lastIndex) 0 else index

    fun journey(boarding: Int, destination: Int): BusJourney? {
        val from = canonical(boarding)
        val to = canonical(destination)
        if (from !in stops.indices || to !in stops.indices || from == to) return null
        if (from > to && !continuous) return null
        val count = if (to > from) to - from else stops.size - from + to
        return BusJourney((0..count).map { stops[(from + it) % stops.size] })
    }

    fun boardingFor(destination: Int): List<BusStopOccurrence> = stops.filter { journey(it.index, destination) != null }

    fun destinationsFrom(boarding: Int): List<BusStopOccurrence> {
        val from = canonical(boarding)
        if (from !in stops.indices) return emptyList()
        return if (continuous) (1 until stops.size).map { stops[(from + it) % stops.size] } else stops.drop(from + 1)
    }

    private fun sameStop(first: BusStop, last: BusStop): Boolean {
        val sameCode = first.code.isNotBlank() && first.code == last.code
        val samePosition = Geo.distance(first.lat, first.lon, last.lat, last.lon) <= (if (sameCode) 25.0 else 8.0)
        return samePosition && (sameCode || (first.code.isBlank() && last.code.isBlank() && first.name.equals(last.name, true)))
    }
}
