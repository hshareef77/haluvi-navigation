package mv.haluvi.navigation.transport

import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.data.BusRoute
import mv.haluvi.navigation.data.BusRouteTopology
import mv.haluvi.navigation.data.BusServicePattern
import mv.haluvi.navigation.data.BusStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BusProgressTest {
    private fun roadRoute(repeatCode: Boolean = false): Pair<BusRouteTopology, BusProgressTracker> {
        val stops = (0..3).map { i ->
            BusStop("Stop $i", 4.0, 73.5 + i * 0.002, code = if (repeatCode && i == 2) "1" else "$i", providerOrder = i + 12)
        }.toMutableList()
        val topology = BusRouteTopology(BusRoute("test", "T1", "Test", "", "", "", stops))
        val lines = stops.zipWithNext { a, b -> listOf(LatLon(a.lat, a.lon), LatLon(b.lat, b.lon)) }
        return topology to BusProgressTracker(BusRouteGeometry(topology, lines))
    }

    private fun bus(lon: Double, code: String = "101", lat: Double = 4.0) = LiveBus(code, code, lat, lon)
    private fun row(stop: Int, minutes: Int, code: String = "$stop", bus: String = "101") =
        BusArrival(bus, code, "Stop $stop", minutes, "", stop + 12)

    private fun snapshot(time: Long, vararg buses: LiveBus, rows: List<BusArrival> = emptyList()) =
        LiveBusSnapshot(buses.toList(), rows, time, arrivalsAvailable = rows.isNotEmpty())

    @Test fun physicalProgressDeterminesNextStopBeforeEstimatesAreConsidered() {
        val (topology, tracker) = roadRoute()
        tracker.update(snapshot(1_000, bus(73.501)))
        assertNull(tracker.next("101"))
        val data = snapshot(8_000, bus(73.50265), rows = listOf(row(0, 0), row(3, 25), row(2, 2)))
        tracker.update(data)
        val next = tracker.next("101")!!
        assertEquals(2, next.index)
        assertEquals(2, tracker.estimate(data, "101", next)?.minutes)
        assertNull(tracker.estimate(data, "101", topology.stops.first()))
    }

    @Test fun aLaterOccurrenceWithSameCodeCannotSupplyTheNextEta() {
        val (_, tracker) = roadRoute(repeatCode = true)
        tracker.update(snapshot(1_000, bus(73.5002)))
        val data = snapshot(8_000, bus(73.5007), rows = listOf(row(2, 25, code = "1")))
        tracker.update(data)
        val next = tracker.next("101")!!
        assertEquals(1, next.index)
        assertFalse(tracker.estimate(data, "101", next)!!.fromRtl)
        val ambiguous = data.copy(arrivals = listOf(row(1, 2), row(1, 25)))
        assertFalse(tracker.estimate(ambiguous, "101", next)!!.fromRtl)
    }

    @Test fun longProviderEtaCanBeCredibleWhenRecentMovementIsUnavailable() {
        val (_, tracker) = roadRoute()
        tracker.update(snapshot(1_000, bus(73.5002)))
        val moving = snapshot(8_000, bus(73.5007), rows = listOf(row(1, 25)))
        tracker.update(moving)
        assertFalse(tracker.estimate(moving, "101", tracker.next("101")!!)!!.fromRtl)
        val later = snapshot(26_000, bus(73.5007), rows = listOf(row(1, 25)))
        tracker.update(later)
        val next = tracker.next("101")!!
        assertEquals(BusProgressTracker.Estimate(25, fromRtl = true), tracker.estimate(later, "101", next))
        assertNull(tracker.estimate(later.copy(arrivalsAvailable = false), "101", next))
    }

    @Test fun differentVehiclesCanCrossTheLoopAnchorIndependently() {
        val points = listOf(LatLon(4.0, 73.5), LatLon(4.0, 73.502), LatLon(4.002, 73.502), LatLon(4.002, 73.5))
        val route = BusRoute("loop", "L1", "Loop", "", "", "", points.mapIndexed { i, p ->
            BusStop("Stop $i", p.lat, p.lon, code = "$i")
        }.toMutableList(), servicePattern = BusServicePattern.CONTINUOUS_LOOP)
        val tracker = BusProgressTracker(BusRouteGeometry(BusRouteTopology(route), (points + points.first()).zipWithNext { a, b -> listOf(a, b) }))
        tracker.update(snapshot(1_000, bus(73.5, lat = 4.001), bus(73.5015, "102")))
        tracker.update(snapshot(8_000, bus(73.5, lat = 4.00035), bus(73.50195, "102")))
        assertEquals(0, tracker.next("101")?.index)
        tracker.update(snapshot(15_000, bus(73.50035), bus(73.502, "102", lat = 4.0007)))
        assertEquals(1, tracker.progress("101")?.lap)
        assertEquals(0, tracker.progress("102")?.lap)
        assertEquals(1, tracker.next("101")?.index)
        assertEquals(2, tracker.next("102")?.index)
        tracker.update(snapshot(22_000, bus(73.5007), bus(73.501, "103")))
        assertNull(tracker.progress("102"))
        assertNull(tracker.progress("103"))
        assertNotNull(tracker.progress("101"))
        assertTrue(tracker.geometry.order(tracker.progress("101")!!.match) < 1.0)
    }
}
