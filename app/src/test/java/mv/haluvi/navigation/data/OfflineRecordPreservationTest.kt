package mv.haluvi.navigation.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import mv.haluvi.navigation.nav.isPedestrianAccessAllowed
import mv.haluvi.navigation.net.OpenStreetMap

class OfflineRecordPreservationTest {
    @Test fun officialLaamuNameCorrectionKeepsTheStoredIslandKey() {
        val key = "osm:Kaadedhdhoo@1.859,73.522"
        val other = "osm:Kaadedhdhoo@0.490,72.994"
        val asset = JSONObject(File("src/main/assets/island_outlines_builtin.json").readText())
        val rows = asset.getJSONArray("extras")
        val names = (0 until rows.length()).map { rows.getJSONObject(it) }.associate { it.getString("key") to it.getString("name") }
        assertEquals("Kadhdhoo", names[key])
        assertEquals("Kadhdhoo", correctedExtraIslandName(key, "Kaadedhdhoo"))
        assertEquals("Kaadedhdhoo", names[other])
        assertEquals("Kaadedhdhoo", correctedExtraIslandName(other, "Kaadedhdhoo"))
        assertEquals("My airport island", correctedExtraIslandName(key, "My airport island"))
    }

    @Test fun restoringRoadsPreservesVerifiedTopologyAndKeepsCoincidentDistinctWays() {
        val current = DownloadedRoad("Bridge", listOf(doubleArrayOf(4.17, 73.5), doubleArrayOf(4.171, 73.501)),
            "primary", osmWayId = 901, nodeIds = listOf(12, 13), nodeIdsVerified = true, tags = mapOf("layer" to "1"))
        val outdated = current.copy(name = "Older name", nodeIds = emptyList(), nodeIdsVerified = false)
        val coincident = current.copy(name = "Other way", osmWayId = 902, nodeIds = listOf(22, 23))
        val restored = addBackupRoads(listOf(current), listOf(outdated, coincident))
        assertEquals(listOf("Bridge", "Other way"), restored.map { it.name })
        assertEquals(listOf(12L, 13L), restored.first().nodeIds)
        assertEquals(restored, addBackupRoads(restored, listOf(outdated, coincident)))
    }

    @Test fun downloadedRoadJsonRetainsOsmWayNodesAndPedestrianTags() {
        val response = JSONObject("""{
            "id":901,"nodes":[1001,1002],
            "tags":{"highway":"path","foot":"designated","access":"private","surface":"paved"},
            "geometry":[{"lat":4.17,"lon":73.5},{"lat":4.1701,"lon":73.501}]
        }""")
        val geometry = response.getJSONArray("geometry")
        val points = (0 until geometry.length()).map { i ->
            val p = geometry.getJSONObject(i)
            doubleArrayOf(p.getDouble("lat"), p.getDouble("lon"))
        }
        val road = DownloadedRoad(
            "Mapped path", points, "path",
            osmWayId = response.getLong("id"),
            nodeIds = listOf(1001, 1002),
            nodeIdsVerified = true,
            tags = buildMap { response.getJSONObject("tags").keys().forEach { put(it, response.getJSONObject("tags").getString(it)) } }
        )

        val restored = DownloadedRoad.fromJson(road.toJson())!!
        assertEquals(901L, restored.osmWayId)
        assertEquals(listOf(1001L, 1002L), restored.nodeIds)
        assertTrue(restored.nodeIdsVerified)
        assertEquals("designated", restored.tags["foot"])
        assertEquals("private", restored.tags["access"])
        assertEquals("paved", restored.tags["surface"])
    }

    @Test fun oldRoadBackupsRemainReadableAndAreMarkedAsUnverified() {
        val legacy = JSONObject("""{"name":"Old Lane","kind":"residential","oneway":false,
            "points":[[4.17,73.5],[4.171,73.501]]}""")
        val restored = DownloadedRoad.fromJson(legacy)!!
        assertEquals("Old Lane", restored.name)
        assertEquals(2, restored.points.size)
        assertTrue(restored.nodeIds.isEmpty())
        assertTrue(!restored.nodeIdsVerified)
    }

    @Test fun mapRefreshUpdatesOsmTopologyWithoutDroppingUserRoadFlagsOrLegacyRoads() {
        val old = DownloadedRoad("Old name", listOf(doubleArrayOf(4.17, 73.5), doubleArrayOf(4.1701, 73.501)),
            "path", userNamed = true, recorded = true, osmWayId = 901L)
        val legacy = DownloadedRoad("My recorded lane", listOf(doubleArrayOf(4.2, 73.5), doubleArrayOf(4.2001, 73.501)), recorded = true)
        val refreshed = DownloadedRoad("Updated name", listOf(doubleArrayOf(4.17, 73.5), doubleArrayOf(4.1702, 73.501)),
            "path", osmWayId = 901L, nodeIds = listOf(1001, 1002), nodeIdsVerified = true,
            tags = mapOf("highway" to "path", "foot" to "designated"))
        val merged = mergeDownloadedRoads(listOf(old, legacy), listOf(refreshed))
        assertEquals(2, merged.size)
        assertEquals("Updated name", merged[0].name)
        assertEquals(listOf(1001L, 1002L), merged[0].nodeIds)
        assertTrue(merged[0].userNamed)
        assertTrue(merged[0].recorded)
        assertEquals("My recorded lane", merged[1].name)
        assertTrue(merged[1].recorded)
    }

    @Test fun overpassRoadParsingKeepsWayIdNodesAndAllPedestrianAccessTags() {
        val roads = OpenStreetMap().parseRoads(JSONArray("""[{
            "type":"way","id":901,"nodes":[1001,1002],
            "tags":{"highway":"path","name":"Harbour Path","foot":"designated","access":"private","surface":"paved"},
            "geometry":[{"lat":4.17,"lon":73.5},{"lat":4.1701,"lon":73.501}]
        }]"""))
        val road = roads.single()
        assertEquals(901L, road.osmWayId)
        assertEquals(listOf(1001L, 1002L), road.nodeIds)
        assertTrue(road.nodeIdsVerified)
        assertEquals("designated", road.tags["foot"])
        assertEquals("private", road.tags["access"])
        assertTrue(isPedestrianAccessAllowed(road))
        assertTrue(!isPedestrianAccessAllowed(DownloadedRoad("Private Lane", road.points, "residential", tags = mapOf("access" to "private"))))
        assertTrue(!isPedestrianAccessAllowed(DownloadedRoad("Motorway", road.points, "motorway")))
    }

    @Test fun savedGooglePlaceRoundTripKeepsIdentityProviderAddressIslandAndAccessPoint() {
        val original = SavedLocation(
            id = "saved-google-1", name = "Local Pharmacy", lat = 4.17, lon = 73.5,
            source = SavedLocation.SOURCE_GOOGLE, categoryId = "health", islandKey = "K:Malé",
            islandName = "Kaafu Malé", address = "East Road, Malé", placeId = "ChIJexample",
            accessLat = 4.1701, accessLon = 73.5001, islandFixed = true
        )

        val restored = SavedLocation.fromJson(original.toJson())!!
        assertEquals(original.id, restored.id)
        assertEquals(original.name, restored.name)
        assertEquals(original.lat, restored.lat, 0.0)
        assertEquals(original.lon, restored.lon, 0.0)
        assertEquals(original.source, restored.source)
        assertEquals(original.categoryId, restored.categoryId)
        assertEquals(original.islandKey, restored.islandKey)
        assertEquals(original.islandName, restored.islandName)
        assertEquals(original.address, restored.address)
        assertEquals(original.placeId, restored.placeId)
        assertEquals(original.accessLat, restored.accessLat, 0.0)
        assertEquals(original.accessLon, restored.accessLon, 0.0)
        assertTrue(restored.islandFixed)
    }

    @Test fun additiveMapRefreshLeavesGooglePersonalAndOlderOsmRecordsUntouched() {
        val google = SavedLocation("google-keep", "Same Building Shop", 4.17, 73.5,
            source = SavedLocation.SOURCE_GOOGLE, categoryId = "shop", islandKey = "K:Malé",
            islandName = "Kaafu Malé", address = "East Road", placeId = "ChIJkeep", sourceData = "raw-google")
        val personal = SavedLocation("manual-keep", "My Entrance", 4.1701, 73.5001,
            source = SavedLocation.SOURCE_MANUAL, islandKey = "K:Malé", islandName = "Kaafu Malé")
        val olderOsm = SavedLocation("old-osm", "Pharmacy", 4.171, 73.501,
            source = SavedLocation.SOURCE_OSM_MAP, islandKey = "K:Malé", islandName = "Kaafu Malé")
        val downloaded = SavedLocation("osm:node:77", "Same Building Shop", 4.17, 73.5,
            source = SavedLocation.SOURCE_OSM_MAP, islandKey = "K:Malé", islandName = "Kaafu Malé",
            sourceData = "original-osm-tags")
        val before = listOf(google, personal, olderOsm)

        val after = appendMapPlacesPreservingSources(before, listOf(downloaded))
        assertEquals(4, after.size)
        assertEquals(google.toJson().toString(), after[0].toJson().toString())
        assertEquals(personal.toJson().toString(), after[1].toJson().toString())
        assertEquals(olderOsm.toJson().toString(), after[2].toJson().toString())
        assertEquals(downloaded.toJson().toString(), after[3].toJson().toString())
        assertEquals(4, appendMapPlacesPreservingSources(after, listOf(downloaded)).size)
    }
}
