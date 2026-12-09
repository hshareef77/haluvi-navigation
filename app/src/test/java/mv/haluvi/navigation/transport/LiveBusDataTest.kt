package mv.haluvi.navigation.transport

import org.junit.Assert.*
import org.junit.Test

class LiveBusDataTest {
    private val bus = LiveBus("C1", "C1", 4.20, 73.54)
    private fun snapshot(time: Long = 1000, buses: List<LiveBus> = listOf(bus),
        arrivals: List<BusArrival> = emptyList()) = LiveBusSnapshot(buses, arrivals, time, true)
    private fun arrival(minutes: Int = 2, code: String = "C1", stop: String = "304") =
        BusArrival(code, stop, "Tow Yard", minutes, "Terminal")

    @Test fun parsesPositionAndPreservesIdentity() {
        val buses = LiveBusParser.buses("""{"busList":[{"busCode":"C1","plateNumber":"C1175","latitude":4.207434,"longitude":73.540115}]}""")
        assertEquals("C1175", buses.single().number)
        assertEquals("C1", buses.single().code)
        assertEquals(73.540115, buses.single().lon, 0.0000001)
    }

    @Test fun emptyFleetIsNotAnError() { assertTrue(LiveBusParser.buses("""{"busList":[]}""").isEmpty()) }
    @Test(expected = Exception::class) fun missingFleetIsNotEmptySuccess() { LiveBusParser.buses("{}") }
    @Test(expected = Exception::class) fun allInvalidPositionsAreNotEmptySuccess() {
        LiveBusParser.buses("""{"busList":[{"busCode":"C1","latitude":null,"longitude":73.5}]}""")
    }
    @Test fun rejectsInvalidPointsAndDeduplicatesByBusCode() {
        val buses = LiveBusParser.buses("""{"busList":[
            {"busCode":"C1","latitude":4.2,"longitude":73.5},
            {"busCode":"C1","latitude":4.3,"longitude":73.6},
            {"busCode":"WRONG","latitude":40,"longitude":-74},
            {"busCode":null,"latitude":4.2,"longitude":73.5},
            {"busCode":"","latitude":4.2,"longitude":73.5}]}""")
        assertEquals(1, buses.size)
        assertEquals(4.3, buses.single().lat, 0.000001)
    }

    @Test fun etaIsValidatedRatherThanGuessed() {
        assertEquals(6, LiveBusParser.etaMinutes("6 Minutes "))
        assertEquals(1, LiveBusParser.etaMinutes("1 minute"))
        assertEquals(0, LiveBusParser.etaMinutes("Entering the station"))
        assertNull(LiveBusParser.etaMinutes("-5 Minutes"))
        assertNull(LiveBusParser.etaMinutes("Unknown"))
        assertNull(LiveBusParser.etaMinutes("500 Minutes"))
        assertNull(LiveBusParser.etaMinutes("3 hours"))
    }
    @Test fun excludesOtherRoutesAndUnknownEstimates() {
        val arrivals = LiveBusParser.arrivals("""{"inboundStopsETAList":[
          {"routeCode":"133","vehicleCode":"C1","stopCode":"304","stopName":"Tow Yard","eta":"2 Minutes","destination":"Terminal"},
          {"routeCode":"134","vehicleCode":"C2","stopCode":"304","stopName":"Tow Yard","eta":"1 Minutes"},
          {"routeCode":"133","vehicleCode":"C3","stopCode":"304","stopName":"Tow Yard","eta":"Unavailable"}]}""", "133")
        assertEquals(listOf(arrival()), arrivals)
    }
    @Test fun nextStopBelongsToTheSelectedBus() {
        val s = snapshot(arrivals = listOf(arrival(8), arrival(0, "OTHER"), arrival(3, stop = "105")))
        assertEquals("105", BusArrivalText.next(s, "C1")?.stopCode)
        assertEquals(8, BusArrivalText.atStop(s, "C1", "304")?.minutes)
        assertNull(BusArrivalText.atStop(s, "C1", "MISSING"))
    }
    @Test fun unchangedOrOldCoordinatesNeverConfirmMovement() {
        val motion = BusMotion()
        motion.update(snapshot()); assertFalse(motion.moving("C1"))
        motion.update(snapshot(16000)); assertFalse(motion.moving("C1"))
        motion.update(snapshot(31000, listOf(bus.copy(lat = 4.200001))))
        assertFalse(motion.moving("C1"))
        motion.update(snapshot(100000, listOf(bus.copy(lat = 4.21))))
        assertFalse(motion.moving("C1"))
    }
    @Test fun recentCoordinateChangeConfirmsObservedMovement() {
        val motion = BusMotion()
        motion.update(snapshot())
        motion.update(snapshot(16000, listOf(bus.copy(lat = 4.201))))
        assertTrue(motion.moving("C1"))
        assertFalse(motion.moving("OTHER"))
    }
    @Test fun teleportDoesNotConfirmBusMovement() {
        val motion = BusMotion()
        motion.update(snapshot())
        motion.update(snapshot(16000, listOf(bus.copy(lat = 6.2))))
        assertFalse(motion.moving("C1"))
    }
    @Test fun alertsOnlyForChosenStopAndReportedBusWithoutRepeating() {
        val alerts = BusApproachAlerts()
        assertNull(alerts.next(snapshot(arrivals = listOf(arrival(code = "ABSENT"))), "304", "Tow Yard"))
        assertNull(alerts.next(snapshot(arrivals = listOf(arrival())), "OTHER", "Other stop"))
        val s = snapshot(arrivals = listOf(arrival()))
        assertEquals("Bus C1. About 2 minutes at Tow Yard.", alerts.next(s, "304", "Tow Yard"))
        assertNull(alerts.next(s, "304", "Tow Yard"))
        assertNull(alerts.next(snapshot(arrivals = listOf(arrival(6))), "304", "Tow Yard"))
        assertNotNull(alerts.next(s, "304", "Tow Yard"))
    }
    @Test fun labelsDoNotConfuseArrivalWithScheduleTime() {
        assertEquals("Arriving", BusArrivalText.time(0))
        assertEquals("About 1 minute", BusArrivalText.time(1))
        assertEquals("About 3 minutes", BusArrivalText.time(3))
    }
}
