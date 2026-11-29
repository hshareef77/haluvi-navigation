package mv.haluvi.navigation.nav

import android.os.SystemClock
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.sensors.Fix

/**
 * Switches island travel to "by air" by itself when the speed stays above 50 m/s (180 km/h) for 10 seconds,
 * and back to "by sea" after landing (below 15 m/s for 2 minutes), only when it switched it on itself.
 */
object AirMode {
    private var fastSinceMs = 0L
    private var slowSinceMs = 0L
    private var autoOn = false

    fun onFix(f: Fix) {
        if (f.accuracy > 100) return
        val now = SystemClock.elapsedRealtime()
        val v = f.speedMps ?: return
        val s = AppGraph.settings
        if (v >= 50) {
            slowSinceMs = 0L
            if (fastSinceMs == 0L) fastSinceMs = now
            if (!s.islandTravelAir && now - fastSinceMs >= 10_000) {
                s.islandTravelAir = true; autoOn = true
                AppGraph.speaker.speak("Flying. Island announcements for air travel.", flush = false)
            }
        } else {
            fastSinceMs = 0L
            if (autoOn && v < 15) {
                if (slowSinceMs == 0L) slowSinceMs = now
                if (now - slowSinceMs >= 120_000) { s.islandTravelAir = false; autoOn = false; slowSinceMs = 0L }
            } else slowSinceMs = 0L
        }
    }
}
