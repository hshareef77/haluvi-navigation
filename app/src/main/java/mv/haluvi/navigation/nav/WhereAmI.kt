package mv.haluvi.navigation.nav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Fmt
import mv.haluvi.navigation.core.Geo

/** "Where am I": nearest named place, road and island. Google first (Lua v101), offline fallback. */
object WhereAmI {
    private fun nearbyIsland(f: mv.haluvi.navigation.sensors.Fix): String? {
        val g = AppGraph
        val hit = g.shapes.nearby(f.lat, f.lon, 5000.0).firstOrNull() ?: return null
        val distance = if (g.shapes.has(hit.island.key)) hit.shore else hit.centre
        return hit.island.spokenName.takeIf { distance <= maxOf(80.0, f.accuracy.coerceAtMost(150.0)) }
    }

    private fun offlineParts(f: mv.haluvi.navigation.sensors.Fix, surface: LocationSurface): List<String> {
        val g = AppGraph
        val parts = ArrayList<String>()
        if (f.accuracy <= 150 && f.ageMs in 0L..30_000L) {
            g.store.nearest(f.lat, f.lon).firstOrNull()?.let { h ->
                if (h.distance <= 80) parts.add(if (h.distance <= 15 && f.accuracy <= 15 && surface is LocationSurface.Land) "at ${h.loc.name}" else "near ${h.loc.name}")
            }
            if (f.accuracy <= 45) RoadDetector.roadNameAt(f.lat, f.lon)?.let { parts.add(if (surface is LocationSurface.Land && f.accuracy <= 20) "on $it" else "near $it") }
        }
        if (surface is LocationSurface.Land) {
            val i = surface.island
            parts.add((if (i.type == "inhabited") i.fullName else i.spokenName) + Areas.suffix(i, f.lat, f.lon))
        } else if (f.ageMs in 0L..30_000L && f.accuracy <= 150) nearbyIsland(f)?.let { parts.add("near $it") }
        return parts.distinct()
    }
    /** Short offline description of where you are, for the Places screen: "near City Pharmacy, on Majeedhee Magu, Feeali". */
    /** "at Daily Print, on Ameenee Magu, Faafu Feeali" (offline), or "waiting for GPS". */
    fun placeParts(): String {
        val g = AppGraph
        val f = g.location.fix ?: return "waiting for GPS"
        val surface = SurfaceClassifier.classify(f)
        if (surface is LocationSurface.Bridge) return "on ${surface.label}"
        if (surface == LocationSurface.Sea) return "at sea"
        if (f.ageMs !in 0L..30_000L) return "waiting for current GPS"
        val parts = offlineParts(f, surface)
        return parts.joinToString(", ").ifBlank { "GPS position available, location name unavailable" } + if (f.accuracy > 30) ", GPS is weak" else ""
    }

    /** "my island, Faafu Feeali, by GPS" or "at sea, 2 kilometers from Faafu Feeali". */
    fun islandFromText(): String {
        val g = AppGraph
        val f = g.location.fix ?: return "my island, waiting for GPS"
        fun nm(i: mv.haluvi.navigation.data.Island) = if (i.type == "inhabited") i.fullName else i.spokenName
        when (val surface = SurfaceClassifier.classify(f)) {
            is LocationSurface.Bridge -> return "on ${surface.label}"
            is LocationSurface.Land -> return "my island, ${nm(surface.island)}${Areas.suffix(surface.island, f.lat, f.lon)}, by GPS"
            LocationSurface.Unknown -> return if (f.ageMs in 0L..30_000L && f.accuracy <= 150) nearbyIsland(f)?.let { "near $it, island not confirmed" } ?: "my island, waiting for a clearer GPS position" else "my island, waiting for a clearer GPS position"
            LocationSurface.Sea -> Unit
        }
        val hit = g.shapes.nearby(f.lat, f.lon, 30_000.0).firstOrNull()
        return hit?.let { "at sea, ${Phrases.distance(it.shore)} from ${nm(it.island)}" } ?: "at sea"
    }

    fun placeLine(): String {
        val g = AppGraph
        val f = g.location.fix ?: return "Waiting for GPS."
        val surface = SurfaceClassifier.classify(f)
        if (surface is LocationSurface.Bridge || surface == LocationSurface.Sea) return islandLine()
        return "You are " + placeParts() + "."
    }

    /** For the Islands screen: "You are on Feeali." or "At sea, 2 kilometers from Feeali." */
    fun islandLine(): String {
        val g = AppGraph
        val f = g.location.fix ?: return "Waiting for GPS."
        when (val surface = SurfaceClassifier.classify(f)) {
            is LocationSurface.Bridge -> return "You are on ${surface.label}."
            is LocationSurface.Land -> return "You are on ${surface.island.spokenName}${Areas.suffix(surface.island, f.lat, f.lon)}."
            LocationSurface.Unknown -> return if (f.ageMs in 0L..30_000L && f.accuracy <= 150) nearbyIsland(f)?.let { "Near $it. Island not confirmed." } ?: "Position known. Island not confirmed." else "Waiting for a clearer GPS position."
            LocationSurface.Sea -> Unit
        }
        val hit = g.shapes.nearby(f.lat, f.lon, 30_000.0).firstOrNull()
        return hit?.let { "At sea, ${Phrases.distance(it.shore)} from ${it.island.spokenName}." } ?: "At sea."
    }

    suspend fun describe(): String {
        val g = AppGraph
        val f = g.location.freshFix(60_000) ?: return if (!g.location.isGpsEnabled()) "Location is turned off. Please turn on location."
            else "GPS is not ready yet. Please wait a moment in an open area and try again."

        val surface = SurfaceClassifier.classify(f)
        val islandText = when (surface) {
            is LocationSurface.Bridge -> "On ${surface.label}."
            is LocationSurface.Land -> "On ${surface.island.spokenName}${Areas.suffix(surface.island, f.lat, f.lon)}."
            LocationSurface.Sea -> islandLine()
            LocationSurface.Unknown -> if (f.ageMs <= 30_000 && f.accuracy <= 150) nearbyIsland(f)?.let { "Near $it. Island not confirmed." } ?: "Island not confirmed." else "Waiting for a clearer GPS position."
        }
        val saved = g.store.nearest(f.lat, f.lon).firstOrNull()
        val parts = ArrayList<String>()

        if ((surface is LocationSurface.Land || surface == LocationSurface.Unknown) && f.ageMs <= 30_000 && f.accuracy <= 150 && g.settings.googleReady) {
            val (place, geo) = withContext(Dispatchers.IO) {
                runCatching { g.google.nearestPlace(f.lat, f.lon) }.getOrNull() to runCatching { g.google.reverseGeocode(f.lat, f.lon) }.getOrNull()
            }
            if (saved != null && saved.distance <= 25) {
                parts.add(if (surface is LocationSurface.Land && f.accuracy <= 15) "At ${saved.loc.name}." else "Near ${saved.loc.name}.")
            } else if (place != null && (place.distance ?: 9999.0) <= 300) {
                val where = Phrases.where(g.compass.heading, Geo.bearing(f.lat, f.lon, place.lat, place.lon))
                parts.add("Near ${place.name}, ${Phrases.distance(place.distance)} $where.")
            }
            val road = geo?.road?.takeIf { it.isNotBlank() } ?: RoadDetector.roadNameAt(f.lat, f.lon)
            if (road != null) parts.add(if (surface is LocationSurface.Land && f.accuracy <= 20) "On $road." else "Near $road.")
        }

        if ((surface is LocationSurface.Land || surface == LocationSurface.Unknown) && parts.isEmpty() && f.ageMs <= 30_000 && f.accuracy <= 150) {
            if (saved != null && saved.distance <= 150) {
                val where = Phrases.where(g.compass.heading, saved.bearing)
                parts.add(if (saved.distance <= 15 && f.accuracy <= 15 && surface is LocationSurface.Land) "At ${saved.loc.name}." else "Near ${saved.loc.name}, ${Phrases.distance(saved.distance)} $where.")
            }
            if (f.accuracy <= 45) RoadDetector.roadNameAt(f.lat, f.lon)?.let { parts.add(if (surface is LocationSurface.Land && f.accuracy <= 20) "On $it." else "Near $it.") }
        }
        parts.add(islandText)
        // On island trips, at sea or flying: speed and altitude too.
        val v = f.speedMps ?: 0.0
        val islandTrip = g.nav.target?.kind == NavKind.ISLAND
        if (islandTrip || v >= 5 || surface == LocationSurface.Sea) {
            if (v >= 1) parts.add("Speed ${(v * 3.6).toInt()} km/h.")
            f.altitude?.let { alt ->
                val a = kotlin.math.round(alt).toInt()
                parts.add(when {
                    !f.altitudeIsMsl -> "Altitude about $a meters, from GPS."
                    a in -15..15 -> "At sea level."
                    a >= 1000 -> "Altitude about ${(a / 100) * 100} meters above sea level."
                    else -> "Altitude about $a meters above sea level."
                })
            }
        }
        if (f.accuracy > 40) parts.add("GPS is weak, about ${Fmt.meters(f.accuracy)}.")
        return parts.joinToString(" ")
    }
}
