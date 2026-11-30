package mv.haluvi.navigation.nav

import android.os.SystemClock
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.sensors.Fix

/**
 * Walking with navigation or Explore: says a pedestrian crossing on the map just ahead, once.
 * "Marked crossing ahead, 15 meters." / "Crossing with traffic lights ahead, 10 meters."
 */
object CrossingWatcher {
    private val spoken = HashMap<String, Long>()
    private var lastCheckMs = 0L

    fun onFix(f: Fix) {
        val g = AppGraph
        val walkingNav = g.nav.isActive && g.nav.target?.kind == NavKind.PLACE && g.settings.travelMode == TravelMode.WALKING
        if (!walkingNav && !g.explore.active) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCheckMs < 2000) return
        lastCheckMs = now
        val heading = f.bearing ?: return
        if (f.accuracy > 25 || (f.speedMps ?: 0.0) < 0.4 || (f.speedMps ?: 0.0) > 3.0) return
        if (g.nav.imminentManeuver() || g.routeTrip.quietForExplore()) return
        val isl = g.islands.nearest(f.lat, f.lon)?.island ?: return
        val atoll = g.islands.atolls.getOrNull(isl.atollIndex)?.code ?: return
        val best = (BuiltinMaps.crossingsReady(atoll) ?: return).asSequence()
            .map { it to Geo.distance(f.lat, f.lon, it.lat, it.lon) }
            .filter { (c, d) -> d in 4.0..20.0 && Geo.angleBetween(heading, Geo.bearing(f.lat, f.lon, c.lat, c.lon)) <= 30 }
            .minByOrNull { it.second } ?: return
        val (c, d) = best
        val key = "${c.lat},${c.lon}"
        if ((spoken[key] ?: 0L) > now - 120_000) return
        spoken[key] = now
        val what = when (c.type) {
            "signals" -> "Crossing with traffic lights"
            "marked" -> "Marked crossing"
            "unmarked" -> "Unmarked crossing"
            else -> "Crossing"
        }
        g.speaker.speak("$what ahead, ${Phrases.distance(d)}.", flush = false)
    }
}
