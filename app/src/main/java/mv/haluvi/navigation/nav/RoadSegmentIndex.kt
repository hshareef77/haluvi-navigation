package mv.haluvi.navigation.nav

import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.DownloadedRoad
import kotlin.math.floor

/** A local grid over existing road geometry. Cell coordinates are about 220 metres apart in Maldives. */
internal class RoadSegmentIndex(roads: List<DownloadedRoad>) {
    data class Segment(val roadIndex: Int, val road: DownloadedRoad, val start: DoubleArray, val end: DoubleArray) {
        val bearing = Geo.bearing(start[0], start[1], end[0], end[1])
        fun distance(lat: Double, lon: Double) = Geo.distanceToSegment(lat, lon, start[0], start[1], end[0], end[1])
    }

    private val cells = HashMap<Pair<Int, Int>, MutableList<Segment>>()
    private val longSegments = ArrayList<Segment>()

    init {
        roads.forEachIndexed { i, road ->
            road.points.zipWithNext().forEach { (start, end) ->
                val segment = Segment(i, road, start, end)
                val latRange = cell(minOf(start[0], end[0]))..cell(maxOf(start[0], end[0]))
                val lonRange = cell(minOf(start[1], end[1]))..cell(maxOf(start[1], end[1]))
                if (latRange.count().toLong() * lonRange.count() > 128) longSegments.add(segment)
                else for (lat in latRange) for (lon in lonRange) cells.getOrPut(lat to lon) { ArrayList() }.add(segment)
            }
        }
    }

    fun nearby(lat: Double, lon: Double): Set<Segment> = buildSet {
        val latCell = cell(lat)
        val lonCell = cell(lon)
        for (a in latCell - 1..latCell + 1) for (b in lonCell - 1..lonCell + 1) cells[a to b]?.let(::addAll)
        addAll(longSegments)
    }

    private fun cell(value: Double) = floor(value / 0.002).toInt()
}
