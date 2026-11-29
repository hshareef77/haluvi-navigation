package mv.haluvi.navigation.nav

/**
 * Requires several accurate, time-separated fixes before treating a GPS offset as a real route departure.
 * A single spike or short-lived position jump therefore cannot start an automatic reroute.
 */
internal class OffRouteConfirmation(
    private val minimumFixes: Int = 5,
    private val minimumSpanMs: Long = 8_000L,
    private val minimumFixGapMs: Long = 1_800L,
    private val maximumFixGapMs: Long = 5_000L,
    private val maximumAccuracyMeters: Double = 35.0
) {
    private var firstOffRouteMs: Long? = null
    private var lastCountedFixMs: Long? = null
    private var count = 0

    fun observe(elapsedMs: Long, accuracyMeters: Double, offRoute: Boolean): Boolean {
        if (!offRoute || !accuracyMeters.isFinite() || accuracyMeters > maximumAccuracyMeters) {
            reset()
            return false
        }
        val last = lastCountedFixMs
        if (last != null) {
            val gap = elapsedMs - last
            if (gap < minimumFixGapMs) return false
            if (gap > maximumFixGapMs) reset()
        }
        if (firstOffRouteMs == null) firstOffRouteMs = elapsedMs
        lastCountedFixMs = elapsedMs
        count++
        return count >= minimumFixes && elapsedMs - (firstOffRouteMs ?: elapsedMs) >= minimumSpanMs
    }

    fun reset() {
        firstOffRouteMs = null
        lastCountedFixMs = null
        count = 0
    }
}
