package mv.haluvi.navigation.nav

import org.junit.Assert.assertTrue
import org.junit.Test

class GpsRoadMatchTest {
    @Test fun graphContinuityKeepsMatchOnRouteAcrossParallelRoads() {
        val continuing = gpsRoadMatchScore(8.0, 6.0, 5.0, sameRoad = false, connectionConfidence = 2)
        val closerParallel = gpsRoadMatchScore(3.0, 6.0, 5.0, sameRoad = false, connectionConfidence = 0)
        assertTrue(continuing < closerParallel)
    }

    @Test fun weakAccuracyReducesHeadingInfluence() {
        val accurate = gpsRoadMatchScore(5.0, 5.0, 30.0, sameRoad = false, connectionConfidence = 2)
        val weak = gpsRoadMatchScore(5.0, 45.0, 30.0, sameRoad = false, connectionConfidence = 2)
        assertTrue(accurate > weak)
    }
}
