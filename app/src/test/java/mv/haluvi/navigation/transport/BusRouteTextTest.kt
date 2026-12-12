package mv.haluvi.navigation.transport

import mv.haluvi.navigation.data.BusRoute
import mv.haluvi.navigation.data.BusStop
import org.junit.Assert.*
import org.junit.Test

class BusRouteTextTest {
    private fun route(name: String, end: String = "Maafannu Bus Terminal OPP", endLat: Double = 4.17) =
        BusRoute("r1", "R1", name, "", "", "RTL", mutableListOf(
            BusStop("Maafannu Bus Terminal", 4.17, 73.50),
            BusStop("Amin Avenue", 4.21, 73.54), BusStop(end, endLat, 73.50)))
    @Test fun officialDestinationIsNotLostWhenFinalStopIsOnReturnLeg() {
        assertEquals("R1. West Park to Hulhumalé Phase 1, then back to West Park.",
            BusRouteText.journey(route("West Park to HM Phase 1")))
    }
    @Test fun aReturnToAnotherNearbyStopNamesThatStop() {
        assertEquals("R1. West Park to Hulhumalé Phase 1, then back to Harbour.",
            BusRouteText.journey(route("West Park to HM Phase 1", "Harbour", 4.171)))
    }
    @Test fun oneWayRouteDoesNotAcquireAReturnJourney() {
        assertEquals("R1. West Park to Velana International Airport.",
            BusRouteText.journey(route("West Park to VIA", "Airport", 4.20)))
    }
    @Test fun internalRouteStillExplainsItsEndpoints() {
        assertEquals("R1. Orchid. From Maafannu Bus Terminal to Hospital.",
            BusRouteText.journey(route("Orchid", "Hospital", 4.20)))
    }
}
