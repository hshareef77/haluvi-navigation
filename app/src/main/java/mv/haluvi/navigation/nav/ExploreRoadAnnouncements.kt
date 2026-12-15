package mv.haluvi.navigation.nav

/** Retain a suppressed road announcement only while that road is still being matched. */
internal class ExploreRoadAnnouncements {
    private var candidate = ""
    private var candidateFix = Long.MIN_VALUE
    private var confirmations = 0
    private var announced = ""
    private var inSpeech: Any? = null
    var confirmed = ""; private set

    fun observe(road: String, fixTime: Long, strong: Boolean): Boolean {
        if (!candidate.equals(road, true)) {
            candidate = road
            candidateFix = Long.MIN_VALUE
            confirmations = 0
        }
        if (candidateFix != fixTime) {
            candidateFix = fixTime
            confirmations = (confirmations + 1).coerceAtMost(2)
        }
        if (confirmations < if (strong) 1 else 2) return false
        if (!confirmed.equals(road, true)) {
            confirmed = road
            announced = ""
        }
        return true
    }

    fun announce(road: String, speak: ((Boolean) -> Unit) -> Boolean): Boolean {
        if (inSpeech != null || !candidate.equals(road, true) || !confirmed.equals(road, true) || announced.equals(road, true)) return false
        val request = Any()
        inSpeech = request
        val queued = speak { played ->
            if (inSpeech === request) {
                inSpeech = null
                if (played && confirmed.equals(road, true)) announced = road
            }
        }
        if (!queued && inSpeech === request) inSpeech = null
        return queued
    }

    fun reset() {
        candidate = ""
        confirmed = ""
        announced = ""
        inSpeech = null
        candidateFix = Long.MIN_VALUE
        confirmations = 0
    }
}
