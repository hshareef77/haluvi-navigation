package mv.haluvi.navigation.transport

import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.BusRoute

/** Keeps RTL's named destination; the final stop can be on the return leg. */
object BusRouteText {
    fun journey(route: BusRoute): String {
        val name = expand(route.name.trim())
        val area = route.area.substringAfter('.').trim()
        val areaLabel = area.takeIf { it.isNotBlank() && it != "Greater Male" && !name.contains(it, true) }
        val title = listOf(route.ref, name, areaLabel.orEmpty()).filter { it.isNotBlank() }.joinToString(". ")
        val first = route.stops.firstOrNull() ?: return title
        val last = route.stops.last()
        val namedJourney = name.split(Regex("\\s+to\\s+", RegexOption.IGNORE_CASE))
        val sameTerminal = terminal(first.name) == terminal(last.name)
        val returnsNearStart = Geo.distance(first.lat, first.lon, last.lat, last.lon) <= 1000 &&
            route.stops.any { Geo.distance(first.lat, first.lon, it.lat, it.lon) >= 2000 }
        return when {
            namedJourney.size == 2 && (sameTerminal || returnsNearStart) -> {
                val end = if (sameTerminal) namedJourney.first() else expand(last.name.trim())
                "$title, then back to $end."
            }
            namedJourney.size == 2 -> "$title."
            sameTerminal -> "$title. From ${first.name.trim()}, returning to ${first.name.trim()}."
            else -> "$title. From ${first.name.trim()} to ${last.name.trim()}."
        }
    }
    private fun terminal(name: String) = name.lowercase().trim().replace("termial", "terminal")
        .replace(Regex("\\s+(?:opp?|opposite)$"), "").replace(Regex("[^a-z0-9]"), "")
    private fun expand(name: String) = name
        .replace(Regex("\\bHM\\b", RegexOption.IGNORE_CASE), "Hulhumalé")
        .replace(Regex("\\bVIA\\b", RegexOption.IGNORE_CASE), "Velana International Airport")
}

object BusCountText {
    fun current(count: Int) = when (count) {
        0 -> "No buses currently shown."
        1 -> "1 bus currently on this route."
        else -> "$count buses currently on this route."
    }
    fun label(state: LiveBusState, now: Long): String = when {
        state.positionFailed -> "Live information unavailable."
        state.snapshot(now) == null -> "Checking live buses…"
        !state.positionsFresh(now) -> "Live count out of date. Updating…"
        else -> current(state.snapshot(now)!!.buses.size)
    }
}

/** Map reference only; never used to infer the next stop or an arrival time. */
object BusPlaceText {
    fun nearby(name: String?, distance: Double?): String? = name?.trim()?.takeIf {
        it.isNotBlank() && distance != null && distance.isFinite() && distance in 0.0..150.0
    }?.let { "Near $it." }
}
