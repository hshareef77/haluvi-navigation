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

    @Test fun preservesOutboundRowsWithoutConfusingDirection() {
        val arrivals = LiveBusParser.arrivals("""{"inboundStopsETAList":null,"outboundStopsETAList":[
          {"routeCode":"133","vehicleCode":"C1","stopCode":"304","stopName":"Tow Yard","stopOrder":55,"eta":"2 Minutes","direction":"O"},
          {"routeCode":"133","vehicleCode":"C1","stopCode":"304","stopName":"Tow Yard","stopOrder":22,"eta":"1 Minute","direction":"I"}]}""", "133")
        assertEquals("O", arrivals.single().direction)
        assertEquals(55, arrivals.single().stopOrder)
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
    @Test fun labelsDoNotConfuseArrivalWithScheduleTime() {
        assertEquals("Arriving", BusArrivalText.time(0))
        assertEquals("About 1 minute", BusArrivalText.time(1))
        assertEquals("About 3 minutes", BusArrivalText.time(3))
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
        assertEquals(2, updated.arrivals.single().minutes)
    }
    @Test fun estimatesCanArriveBeforePositionsWithoutLosingThem() {
        val state = LiveBusState()
        state.acceptArrivals(listOf(arrival()), 1000)
        assertNull(state.snapshot(1000))
        state.acceptPositions(listOf(bus), 2000)
        assertEquals(2, state.snapshot(2000)!!.arrivals.single().minutes)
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



    @Test fun dispatchIsNotArrival() {
        assertNull(LiveBusParser.etaMinutes("Send in 5 minutes"))
        assertEquals(5, LiveBusParser.dispatchMinutes("Send in 5 minutes"))
        val rows = LiveBusParser.arrivals("""{"inboundStopsETAList":[{"vehicleCode":"C1","stopCode":"304","stopName":"Tow Yard","eta":"Send in 5 minutes"}]}""","133")
        assertTrue(rows.single().dispatch)
    }
    @Test fun motionSurvivesRepeatedCoordinatesButExpires() {
        val motion = BusMotion()
        val moved = bus.copy(lat=4.2005)
        motion.update(snapshot(1000))
        motion.update(snapshot(6000,listOf(moved)))
        motion.update(snapshot(11000,listOf(moved)))
        assertTrue(motion.moving("C1"))
        motion.update(snapshot(71000,listOf(moved)))
        assertFalse(motion.moving("C1"))
        assertTrue(motion.activity("C1").contains("unchanged"))
    }
    @Test fun fasterVisiblePollingUsesIndependentDeadline() {
        val schedule = BusPollSchedule()
        schedule.started(1000,5000)
        assertFalse(schedule.due(5999,false))
        assertTrue(schedule.due(6000,false))
        schedule.started(6000)
        assertEquals(13000L,schedule.nextAt)
    }
}
