package mv.haluvi.navigation.nav

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExploreRoadAnnouncementsTest {
    @Test fun blockedAndInterruptedAnnouncementsRetryUntilPlayed() {
        val roads = ExploreRoadAnnouncements()
        assertTrue(roads.observe("Majeedhee Magu", 1000, strong = true))
        assertFalse(roads.announce("Majeedhee Magu") { false })
        assertTrue(roads.observe("Majeedhee Magu", 2000, strong = true))
        var complete: (Boolean) -> Unit = {}
        assertTrue(roads.announce("Majeedhee Magu") { complete = it; true })
        assertFalse(roads.announce("Majeedhee Magu") { error("one outstanding request at a time") })
        complete(false)
        assertTrue(roads.announce("Majeedhee Magu") { it(true); true })
        assertFalse(roads.announce("Majeedhee Magu") { error("already played") })
    }

    @Test fun repeatedFixCannotConfirmAndPendingRoadIsReplacedWhenMatchChanges() {
        val roads = ExploreRoadAnnouncements()
        assertFalse(roads.observe("First road", 1000, strong = false))
        assertFalse(roads.observe("First road", 1000, strong = false))
        assertTrue(roads.observe("First road", 4000, strong = false))
        assertFalse(roads.announce("First road") { false })
        assertTrue(roads.observe("Next road", 5000, strong = true))
        assertFalse(roads.announce("First road") { error("road is behind the traveller") })
        assertTrue(roads.announce("Next road") { it(true); true })
        assertTrue(roads.observe("First road", 6000, strong = true))
        assertTrue(roads.announce("First road") { it(true); true })
    }
}
