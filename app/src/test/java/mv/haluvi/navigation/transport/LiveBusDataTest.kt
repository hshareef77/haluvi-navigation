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
    @Test fun nextStopEstimateNeedsNoSelectedStop() {
        val s = snapshot(arrivals = listOf(arrival(4)))
        assertEquals("Next stop: Tow Yard, about 4 minutes.", BusArrivalText.nextSummary(s, "C1"))
        assertEquals("Next stop: Tow Yard, arriving.", BusArrivalText.nextSummary(snapshot(arrivals = listOf(arrival(0))), "C1"))
        assertNull(BusArrivalText.nextSummary(s, "OTHER"))
    }
    @Test fun positionsAreAvailableBeforeAnyEstimateResponse() {
        val state = LiveBusState()
        state.acceptPositions(listOf(bus), 1000)
        val s = state.snapshot(1000)!!
        assertEquals(listOf(bus), s.buses)
        assertFalse(s.arrivalsAvailable)
        assertTrue(state.positionsFresh(1000))
        state.acceptArrivals(listOf(arrival()), 11000)
        val updated = state.snapshot(11000)!!
        assertEquals(1000L, updated.receivedAt)
        assertEquals(11000L, updated.arrivalsReceivedAt)
        assertEquals(2, BusArrivalText.next(updated, "C1")?.minutes)
    }
    @Test fun estimatesCanArriveBeforePositionsWithoutLosingThem() {
        val state = LiveBusState()
        state.acceptArrivals(listOf(arrival()), 1000)
        assertNull(state.snapshot(1000))
        state.acceptPositions(listOf(bus), 2000)
        assertEquals(2, BusArrivalText.next(state.snapshot(2000)!!, "C1")?.minutes)
    }
    @Test fun positionResponseDoesNotRenewExpiredArrivalEstimates() {
        val state = LiveBusState()
        state.acceptArrivals(listOf(arrival()), 1000)
        state.acceptPositions(listOf(bus), 50000)
        val s = state.snapshot(50000)!!
        assertTrue(state.positionsFresh(50000))
        assertFalse(s.arrivalsAvailable)
        assertTrue(s.arrivals.isEmpty())
    }
    @Test fun arrivalResponseDoesNotRenewOldBusCoordinates() {
        val state = LiveBusState()
        state.acceptPositions(listOf(bus), 1000)
        state.acceptArrivals(listOf(arrival()), 50000)
        assertFalse(state.positionsFresh(50000))
        assertTrue(state.arrivalsFresh(50000))
        assertEquals(1000L, state.snapshot(50000)!!.receivedAt)
    }
    @Test fun failedEstimatesLeavePositionsAvailable() {
        val state = LiveBusState()
        state.acceptPositions(listOf(bus), 1000)
        state.acceptArrivals(listOf(arrival()), 1000)
        state.failArrivals()
        assertTrue(state.positionsFresh(2000))
        assertEquals(listOf(bus), state.snapshot(2000)!!.buses)
        assertFalse(state.snapshot(2000)!!.arrivalsAvailable)
    }
    @Test fun failedPositionsAreNotMadeFreshByArrivalSuccess() {
        val state = LiveBusState()
        state.acceptPositions(listOf(bus), 1000)
        state.failPositions()
        state.acceptArrivals(listOf(arrival()), 2000)
        assertFalse(state.positionsFresh(2000))
        state.acceptPositions(listOf(bus), 3000)
        assertTrue(state.positionsFresh(3000))
    }
    @Test fun tenSecondRequestDoesNotTurnFifteenSecondPollingIntoTwentyFive() {
        val schedule = BusPollSchedule(BusPollSchedule.ARRIVAL_INTERVAL)
        schedule.started(0)
        schedule.succeeded() // Response at 10 seconds does not move the deadline.
        assertFalse(schedule.due(10000, false))
        assertFalse(schedule.due(14999, false))
        assertTrue(schedule.due(15000, false))
        assertEquals(15000L, schedule.nextAt)
    }
    @Test fun overdueRequestNeverOverlapsOrAddsAnotherInterval() {
        val schedule = BusPollSchedule(BusPollSchedule.ARRIVAL_INTERVAL)
        schedule.started(0)
        assertFalse(schedule.due(20000, true))
        schedule.succeeded()
        assertTrue(schedule.due(20000, false))
        schedule.started(20000)
        assertEquals(35000L, schedule.nextAt)
        assertFalse(schedule.due(20000, false))
    }
    @Test fun eachFeedHasAnIndependentDeadlineAndBackoff() {
        val position = BusPollSchedule(); val arrival = BusPollSchedule(BusPollSchedule.ARRIVAL_INTERVAL)
        position.started(0); arrival.started(0)
        arrival.failed(10000)
        position.succeeded()
        assertTrue(position.due(15000, false))
        assertFalse(arrival.due(15000, false))
        assertTrue(arrival.due(25000, false))
        arrival.failed(26000)
        assertEquals(56000L, arrival.nextAt)
    }

    @Test fun sevenSecondPositionsDoNotWaitForArrivalRequests() {
        val positions = BusPollSchedule()
        val arrivals = BusPollSchedule(BusPollSchedule.ARRIVAL_INTERVAL)
        positions.started(1000); arrivals.started(1000)
        assertFalse(positions.due(7999, false))
        assertTrue(positions.due(8000, false))
        assertFalse(positions.due(8000, true))
        assertFalse(arrivals.due(8000, false))
        assertTrue(arrivals.due(16000, false))
        positions.cancelled()
        assertTrue(positions.due(1001, false))
    }
    @Test fun movementStillWorksWithSevenSecondPositions() {
        val motion = BusMotion()
        motion.update(snapshot(1000))
        motion.update(snapshot(8000, listOf(bus.copy(lat = 4.201))))
        assertTrue(motion.moving("C1"))
    }
    @Test fun routeCountsDistinguishEmptyStaleFailedAndUnknown() {
        val state = LiveBusState()
        assertEquals("Checking live buses…", BusCountText.label(state, 1000))
        state.acceptPositions(listOf(bus), 1000)
        assertEquals("1 bus currently on this route.", BusCountText.label(state, 2000))
        state.acceptPositions(listOf(bus, bus.copy(code = "C2")), 3000)
        assertEquals("2 buses currently on this route.", BusCountText.label(state, 3000))
        assertEquals("Live count out of date. Updating…", BusCountText.label(state, 50000))
        state.failPositions()
        assertEquals("Live information unavailable.", BusCountText.label(state, 50000))
        state.acceptPositions(emptyList(), 50000)
        assertEquals("No buses currently shown.", BusCountText.label(state, 50000))
    }
    @Test fun landmarkTextDoesNotCallADistantPlaceNearby() {
        assertEquals("Near Carnival.", BusPlaceText.nearby("Carnival", 60.0))
        assertNull(BusPlaceText.nearby("Carnival", 151.0))
        assertNull(BusPlaceText.nearby("", 10.0))
        assertNull(BusPlaceText.nearby("Carnival", Double.NaN))
    }

    @Test fun tiedNextStopEstimatesUseRtlsStopOrderNotNearestMapPlace() {
        val later = arrival(1, stop = "later").copy(stopOrder = 100)
        val next = arrival(1, stop = "next").copy(stopOrder = 65)
        assertEquals("next", BusArrivalText.next(snapshot(arrivals = listOf(later, next)), "C1")?.stopCode)
    }

}
