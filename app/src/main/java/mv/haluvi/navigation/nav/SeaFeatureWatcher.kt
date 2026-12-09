package mv.haluvi.navigation.nav

import android.content.Context
import android.os.SystemClock
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.data.OneMapMarineLayer
import mv.haluvi.navigation.data.Settings
import mv.haluvi.navigation.feedback.Speaker
import mv.haluvi.navigation.sensors.Fix
import mv.haluvi.navigation.sensors.LocationTracker

/** Proximity-only marine announcements. Point coordinates never create enter/exit boundary claims. */
class SeaFeatureWatcher(
    private val context: Context,
    private val settings: Settings,
    private val location: LocationTracker,
    private val speaker: Speaker,
    private val atSea: (Fix) -> Boolean,
    private val active: () -> Boolean
) {
    private class Visit(var lastDistance: Double = Double.MAX_VALUE, var announced: Boolean = false)
    private val visits = HashMap<String, Visit>()
    private var lastAnnouncementAt = 0L
    private val listener: (Fix) -> Unit = { fix -> runCatching { onFix(fix) } }

    init { location.addListener(listener) }

    private fun onFix(fix: Fix) {
        if (!settings.marineFeatureAnnouncementsOn || !active() || !atSea(fix)) {
            visits.clear()
            return
        }
        if (fix.ageMs > 7_000 || fix.accuracy > 35 || fix.speedMps.orZero() < 1.5 || fix.bearing == null) return
        val nearby = OneMapMarineLayer.nearby(context, fix.lat, fix.lon, 1_200.0)
        val keep = nearby.mapTo(hashSetOf()) { it.first.sourceId }
        visits.keys.retainAll(keep)
        for ((feature, distance) in nearby) {
            val bearing = Geo.bearing(fix.lat, fix.lon, feature.center.lat, feature.center.lon)
            if (Geo.angleBetween(fix.bearing, bearing) > 35.0) continue
            val visit = visits.getOrPut(feature.sourceId) { Visit() }
            val wasApproaching = visit.lastDistance != Double.MAX_VALUE && visit.lastDistance - distance >= 15.0
            visit.lastDistance = distance
            if (visit.announced || !(distance <= 450.0 || wasApproaching)) continue
            if (SystemClock.elapsedRealtime() - lastAnnouncementAt < 45_000) return
            val label = listOf(feature.category, feature.name).filter(String::isNotBlank).joinToString(" ")
            val relative = when {
                Geo.headingDifference(fix.bearing, bearing) > 20.0 -> "on your left"
                Geo.headingDifference(fix.bearing, bearing) < -20.0 -> "on your right"
                else -> "ahead"
            }
            val confidence = if (feature.centerApproximate) "Approximate location: " else ""
            speaker.speak("$confidence$label, $relative, about ${Phrases.distance(distance)}.", flush = false)
            visit.announced = true
            lastAnnouncementAt = SystemClock.elapsedRealtime()
            return
        }
    }

    private fun Double?.orZero(): Double = this ?: 0.0
}
