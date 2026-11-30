package mv.haluvi.navigation.nav

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OffRouteConfirmationTest {
    @Test fun oneGpsSpikeDoesNotTriggerRerouting() {
        val confirmation = OffRouteConfirmation()
        assertFalse(confirmation.observe(1_000, 8.0, true))
        assertFalse(confirmation.observe(2_000, 7.0, false))
        assertFalse(confirmation.observe(10_000, 8.0, true))
    }

    @Test fun sustainedAccurateDepartureTriggersAfterSeveralSeparatedFixes() {
        val confirmation = OffRouteConfirmation()
        assertFalse(confirmation.observe(1_000, 8.0, true))
        assertFalse(confirmation.observe(3_000, 8.0, true))
        assertFalse(confirmation.observe(5_000, 9.0, true))
        assertFalse(confirmation.observe(7_000, 10.0, true))
        assertTrue(confirmation.observe(9_000, 8.0, true))
    }

    @Test fun poorAccuracyDoesNotCountAsEvidenceOfLeavingTheRoute() {
        val confirmation = OffRouteConfirmation()
        assertFalse(confirmation.observe(1_000, 40.0, true))
        assertFalse(confirmation.observe(9_000, 8.0, true))
    }
}
