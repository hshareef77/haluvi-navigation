package mv.haluvi.navigation.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BusRouteTopologyTest {
    private val stops = (1..15).map { BusStop("Stop $it", 4.0, 73.5 + it * 0.001, code = "$it") }

    private fun route(pattern: BusServicePattern, list: List<BusStop> = stops) =
        BusRoute("test", "T1", "Test service", "", "", "", list.toMutableList(), servicePattern = pattern)

    @Test fun continuousTripIncludesSevenStopsFromThirteenToFive() {
        val trip = BusRouteTopology(route(BusServicePattern.CONTINUOUS_LOOP)).journey(12, 4)!!
        assertEquals(listOf("13", "14", "15", "1", "2", "3", "4", "5"), trip.occurrences.map { it.stop.code })
        assertEquals(7, trip.stopsAfterBoarding)
    }

    @Test fun finalStopCanBoardForFirstOnAConfirmedLoop() {
        val topology = BusRouteTopology(route(BusServicePattern.CONTINUOUS_LOOP))
        assertEquals(1, topology.journey(14, 0)!!.stopsAfterBoarding)
        assertEquals(0, topology.destinationsFrom(14).first().index)
        assertTrue(topology.boardingFor(0).any { it.index == 14 })
    }

    @Test fun loopClosingCopyIsAnAliasButInteriorRepeatedCodesRemainSeparate() {
        val repeated = stops.toMutableList().apply { set(7, first().copy()); add(first().copy()) }
        val topology = BusRouteTopology(route(BusServicePattern.CONTINUOUS_LOOP, repeated))
        assertEquals(15, topology.stops.size)
        assertEquals(listOf(0, 7), topology.stops.filter { it.stop.code == "1" }.map { it.index })
        assertEquals(listOf(14, 0), topology.journey(14, 15)!!.occurrences.map { it.index })
        assertNull(topology.journey(0, 15))
    }

    @Test fun terminalsDoNotImplicitlyContinueAndReverseServiceHasItsOwnOrder() {
        val outbound = BusRouteTopology(route(BusServicePattern.DIRECTIONAL))
        val inbound = BusRouteTopology(route(BusServicePattern.DIRECTIONAL, stops.reversed()))
        assertNull(outbound.journey(12, 4))
        assertEquals(listOf("13", "12", "11", "10", "9", "8", "7", "6", "5"),
            inbound.journey(2, 10)!!.occurrences.map { it.stop.code })
        val linear = BusRouteTopology(route(BusServicePattern.LINEAR, stops + stops.first()))
        assertNull(linear.journey(14, 0))
        assertEquals(16, linear.stops.size)
    }

    @Test fun originalStopOrderSurvivesRoundTripAndEditsCannotAssumeContinuity() {
        val input = route(BusServicePattern.CONTINUOUS_LOOP, stops.mapIndexed { i, stop -> stop.copy(providerOrder = i + 20) })
        val restored = BusRoute.fromJson(input.toJson())!!
        assertEquals(20, restored.stops.first().providerOrder)
        assertTrue(BusRouteTopology(restored).continuous)
        restored.edited = true
        assertNull(BusRouteTopology(restored).journey(14, 0))
    }
}
