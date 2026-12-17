package mv.haluvi.navigation.ui

import org.junit.Assert.*
import org.junit.Test

class QiblaMathTest {
    @Test fun maleBearingAndDistance() {
        assertEquals(301.0, QiblaMath.bearing(4.175, 73.509), 2.0)
        assertEquals(4100.0, QiblaMath.distance(4.175,73.509)/1000, 200.0)
    }
    @Test fun shortestTurnAcrossNorth() {
        assertEquals(20.0,QiblaMath.turn(350.0,10.0),0.001)
        assertEquals(-20.0,QiblaMath.turn(10.0,350.0),0.001)
        assertEquals(0.0,QiblaMath.turn(270.0,270.0),0.001)
    }
}
