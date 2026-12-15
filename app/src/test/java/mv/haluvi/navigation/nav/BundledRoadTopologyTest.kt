package mv.haluvi.navigation.nav

import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.data.DownloadedRoad
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.net.OpenStreetMap
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

class BundledRoadTopologyTest {
    private fun roads(atoll: String): List<DownloadedRoad> {
        val asset = File("src/main/assets/osm/$atoll.json.gz")
        val text = GZIPInputStream(asset.inputStream()).bufferedReader().use { it.readText() }
        return OpenStreetMap().parseRoads(JSONObject(text).getJSONArray("roads"))
    }

    private fun connected(roads: List<DownloadedRoad>, a: LatLon, b: LatLon, mode: TravelMode) {
        assertNotNull("$mode $a to $b", OfflineRouter.pathDistances(roads, a, listOf(b), mode).single())
        assertNotNull("$mode $b to $a", OfflineRouter.pathDistances(roads, b, listOf(a), mode).single())
    }

    @Test fun sinamaleAndHulhumaleAreConnectedBothWaysOnTheBundledRoadGraph() {
        val kaafu = roads("K")
        val bridge = kaafu.filter { it.osmWayId in setOf(1157988101L, 1157988102L) }
        assertTrue(bridge.size == 2 && bridge.all { it.nodeIdsVerified && it.tags["layer"] == "1" })
        connected(kaafu, LatLon(4.1703523, 73.5171489), LatLon(4.2007992, 73.5404225), TravelMode.DRIVING)
        connected(kaafu, LatLon(4.2007992, 73.5404225), LatLon(4.231865, 73.546356), TravelMode.DRIVING)
    }

    @Test fun adduAndLaamuCausewaysConnectTheirBundledApproaches() {
        connected(roads("S"), LatLon(-0.6604118, 73.1120557), LatLon(-0.6854462, 73.1419759), TravelMode.DRIVING)
        connected(roads("L"), LatLon(1.871081, 73.526256), LatLon(1.8482362, 73.5103558), TravelMode.DRIVING)
    }

    @Test fun guraidhooLhosfushiBridgeIsAPedestrianConnection() {
        val walkBridge = roads("K").filter { it.osmWayId in setOf(683059715L, 683059716L, 683059717L) }
        val from = LatLon(3.8979275, 73.4688525)
        val to = LatLon(3.8973695, 73.4690791)
        connected(walkBridge, from, to, TravelMode.WALKING)
        assertNull(OfflineRouter.pathDistances(walkBridge, from, listOf(to), TravelMode.DRIVING).single())
    }

    @Test fun projectionsOnTheSameReverseOneWayEnforceDirection() {
        val reversed = DownloadedRoad("Reverse", listOf(doubleArrayOf(4.0, 73.5), doubleArrayOf(4.0, 73.51)),
            "residential", tags = mapOf("oneway" to "-1"))
        val from = LatLon(4.0, 73.503)
        val to = LatLon(4.0, 73.507)
        assertNull(OfflineRouter.pathDistances(listOf(reversed), from, listOf(to), TravelMode.DRIVING).single())
        assertNotNull(OfflineRouter.pathDistances(listOf(reversed), to, listOf(from), TravelMode.DRIVING).single())
        connected(listOf(reversed), from, to, TravelMode.WALKING)
    }

    @Test fun coincidentLayerSeparatedNodesDoNotCreateAConnection() {
        val coast = DownloadedRoad("Coast", listOf(doubleArrayOf(4.0, 73.5), doubleArrayOf(4.0, 73.51)),
            "residential", osmWayId = 1, nodeIds = listOf(11, 12), nodeIdsVerified = true)
        val bridge = DownloadedRoad("Bridge", listOf(doubleArrayOf(4.0, 73.51), doubleArrayOf(4.01, 73.51)),
            "residential", osmWayId = 2, nodeIds = listOf(21, 22), nodeIdsVerified = true, tags = mapOf("bridge" to "yes", "layer" to "1"))
        val from = LatLon(4.0, 73.505)
        val to = LatLon(4.005, 73.51)
        assertNull(OfflineRouter.pathDistances(listOf(coast, bridge), from, listOf(to), TravelMode.DRIVING).single())
        val legacy = bridge.copy(nodeIdsVerified = false, nodeIds = emptyList())
        assertNull(OfflineRouter.pathDistances(listOf(coast, legacy), from, listOf(to), TravelMode.DRIVING).single())
        connected(listOf(coast, bridge.copy(nodeIds = listOf(12, 22))), from, to, TravelMode.DRIVING)
    }

    @Test fun bridgeConfirmationReplaysCrossingAndRejectsMarineAndWeakFixes() {
        val bridge = roads("K").first { it.osmWayId == 1157988102L }
        val classifier = BridgeConfirmation()
        assertNull(classifier.observe(1000, bridge, 7.0, connectedFromLand = true, marine = false))
        assertNull(classifier.observe(1000, bridge, 7.0, connectedFromLand = true, marine = false))
        assertNotNull(classifier.observe(3000, bridge, 8.0, connectedFromLand = true, marine = false))
        assertNotNull(classifier.observe(5000, null, 8.0, connectedFromLand = true, marine = false))
        assertNull(classifier.observe(7000, null, 8.0, connectedFromLand = true, marine = false))
        assertNull(classifier.observe(8000, bridge, 9.0, connectedFromLand = true, marine = true))
        assertNull(classifier.observe(9000, bridge, 9.0, connectedFromLand = false, marine = false))
        assertNull(classifier.observe(10000, bridge, 35.0, connectedFromLand = true, marine = false))
    }
}
