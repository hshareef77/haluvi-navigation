package mv.haluvi.navigation.data

import org.junit.Assert.*
import org.junit.Test

class BusLandmarkTest {
    private fun place(id: String, lat: Double, category: String = "none", source: String = SavedLocation.SOURCE_OSM_MAP) =
        SavedLocation(id, id, lat, 73.51, source = source, categoryId = category)
    @Test fun choosesNearbyMapPlaceRatherThanTheCloserPastBusStop() {
        val stop = place("Past stop", 4.17001, "bus")
        val landmark = place("Mosque", 4.1704)
        assertEquals("Mosque", nearbyBusLandmark(listOf(stop, landmark), 4.17, 73.51)?.loc?.name)
    }
    @Test fun considersGoogleOsmAndPersonalPlacesWithoutChangingThem() {
        val osm = place("OSM", 4.1708)
        val google = place("Google", 4.1705, source = SavedLocation.SOURCE_GOOGLE)
        val personal = place("My place", 4.1702, source = SavedLocation.SOURCE_MANUAL)
        val input = listOf(osm, google, personal)
        assertSame(personal, nearbyBusLandmark(input, 4.17, 73.51)?.loc)
        assertEquals(listOf("OSM", "Google", "My place"), input.map { it.name })
    }
    @Test fun neverCallsADistantPlaceNearTheBus() {
        assertNull(nearbyBusLandmark(listOf(place("Too far", 4.172)), 4.17, 73.51))
        assertNull(nearbyBusLandmark(emptyList(), 4.17, 73.51))
    }
    @Test fun excludesUnnamedPlacesAndRoadAndStopRecords() {
        assertNull(nearbyBusLandmark(listOf(place("", 4.17), place("Road", 4.17, "road"),
            place("Ferry", 4.17, "ferry")), 4.17, 73.51))
    }
}
