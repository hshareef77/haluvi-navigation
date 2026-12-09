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
    private var hasAtollFix = false
    private var currentAtoll: mv.haluvi.navigation.data.AdministrativeAtollLayer.Boundary? = null
    private var pendingAtoll: mv.haluvi.navigation.data.AdministrativeAtollLayer.Boundary? = null
    private var pendingAtollSince = 0L
    private var pendingAtollCount = 0
    private var pendingAtollStart: Fix? = null
    private val listener: (Fix) -> Unit = { fix -> runCatching { onFix(fix) } }

    init { location.addListener(listener) }

    private fun onFix(fix: Fix) {
        if (!settings.marineFeatureAnnouncementsOn || !active() || !atSea(fix)) {
            visits.clear()
            return
        }
        updateAdministrativeAtoll(fix)
        if (fix.ageMs > 7_000 || fix.accuracy > 35 || fix.speedMps.orZero() < 1.5 || fix.bearing == null) return
        val nearby = OneMapMarineLayer.nearby(context, fix.lat, fix.lon, 1_200.0)
        val osmNearby = mv.haluvi.navigation.data.OsmMarineLayer.nearby(context, fix.lat, fix.lon, 1_200.0)
        val keep = nearby.mapTo(hashSetOf()) { it.feature.sourceId }.apply {
            addAll(osmNearby.map { "osm:${it.feature.sourceId}" })
        }
        visits.keys.retainAll(keep)
        for (hit in nearby) {
            val feature = hit.feature
            val bearing = Geo.bearing(fix.lat, fix.lon, hit.nearestPoint.lat, hit.nearestPoint.lon)
            if (!hit.containsPosition && Geo.angleBetween(fix.bearing, bearing) > 35.0) continue
            val visit = visits.getOrPut(feature.sourceId) { Visit() }
            val wasApproaching = visit.lastDistance != Double.MAX_VALUE && visit.lastDistance - hit.distanceMeters >= 15.0
            visit.lastDistance = hit.distanceMeters
            if (visit.announced || !(hit.distanceMeters <= 450.0 || wasApproaching)) continue
            if (SystemClock.elapsedRealtime() - lastAnnouncementAt < 45_000) return
            val label = listOf(feature.category, feature.name).filter(String::isNotBlank).joinToString(" ")
            val relative = when {
                Geo.headingDifference(fix.bearing, bearing) > 20.0 -> "on your left"
                Geo.headingDifference(fix.bearing, bearing) < -20.0 -> "on your right"
                else -> "ahead"
            }
            val message = if (hit.containsPosition) "$label area around you." else
                "$label, $relative, about ${Phrases.distance(hit.distanceMeters)}."
            speaker.speak(message, flush = false)
            visit.announced = true
            lastAnnouncementAt = SystemClock.elapsedRealtime()
            return
        }
        for (hit in osmNearby) {
            val feature = hit.feature
            val bearing = Geo.bearing(fix.lat, fix.lon, feature.position.lat, feature.position.lon)
            if (Geo.angleBetween(fix.bearing, bearing) > 35.0) continue
            val id = "osm:${feature.sourceId}"
            val visit = visits.getOrPut(id) { Visit() }
            val wasApproaching = visit.lastDistance != Double.MAX_VALUE && visit.lastDistance - hit.distanceMeters >= 15.0
            visit.lastDistance = hit.distanceMeters
            if (visit.announced || !(hit.distanceMeters <= 450.0 || wasApproaching)) continue
            if (SystemClock.elapsedRealtime() - lastAnnouncementAt < 45_000) return
            val label = listOf(feature.category, feature.name).filter(String::isNotBlank).joinToString(" ")
            val relative = when {
                Geo.headingDifference(fix.bearing, bearing) > 20.0 -> "on your left"
                Geo.headingDifference(fix.bearing, bearing) < -20.0 -> "on your right"
                else -> "ahead"
            }
            speaker.speak("$label, $relative, about ${Phrases.distance(hit.distanceMeters)}.", flush = false)
            visit.announced = true
            lastAnnouncementAt = SystemClock.elapsedRealtime()
            return
        }
    }


    /** Administrative boundaries are broad sea-area references, never described as natural atolls. */
    private fun updateAdministrativeAtoll(fix: Fix) {
        if (fix.ageMs > 7_000 || fix.accuracy > 35 || fix.speedMps.orZero() < 1.5) return
        val layer = mv.haluvi.navigation.data.AdministrativeAtollLayer
        if (runCatching { layer.status(context).count }.getOrDefault(0) != 21) return
        val candidate = runCatching { layer.atollAt(context, fix.lat, fix.lon) }.getOrNull()
        if (!hasAtollFix) {
            currentAtoll = candidate
            hasAtollFix = true
            candidate?.let {
                speaker.speak("You are in ${it.name} administrative atoll.", flush = false)
                lastAnnouncementAt = SystemClock.elapsedRealtime()
            }
            return
        }
        if (candidate?.sourceId == currentAtoll?.sourceId) {
            pendingAtoll = null; pendingAtollCount = 0; pendingAtollStart = null
            return
        }
        if (candidate?.sourceId != pendingAtoll?.sourceId) {
            pendingAtoll = candidate; pendingAtollCount = 1; pendingAtollSince = SystemClock.elapsedRealtime(); pendingAtollStart = fix
            return
        }
        pendingAtollCount++
        val start = pendingAtollStart ?: fix
        val moved = Geo.distance(start.lat, start.lon, fix.lat, fix.lon)
        if (pendingAtollCount < 3 || SystemClock.elapsedRealtime() - pendingAtollSince < 8_000 || moved < 100.0) return
        val previous = currentAtoll
        currentAtoll = candidate
        pendingAtoll = null; pendingAtollCount = 0; pendingAtollStart = null
        val message = when {
            candidate != null && previous != null -> "Entering ${candidate.name} administrative atoll."
            candidate != null -> "Entering ${candidate.name} administrative atoll."
            previous != null -> "Leaving ${previous.name} administrative atoll."
            else -> return
        }
        lastAnnouncementAt = SystemClock.elapsedRealtime()
        speaker.speak(message, flush = false)
    }

    private fun Double?.orZero(): Double = this ?: 0.0
}
