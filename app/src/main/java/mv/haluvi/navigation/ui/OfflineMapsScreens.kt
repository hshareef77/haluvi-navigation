package mv.haluvi.navigation.ui

import android.content.Intent
import android.view.View
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.data.Atoll
import mv.haluvi.navigation.data.Island
import mv.haluvi.navigation.nav.OfflineMaps

/** The running download, kept outside screens so leaving the screen does not lose its progress. */
object OfflineDownload {
    var job: Job? = null
    var progress = ""
    var lastResult = ""
    /** True from start until the result is ready (cleared before the screen is rebuilt, so it never shows an empty progress). */
    @Volatile var running = false
    val active: Boolean get() = running

    /** Stops at once: closes the open server connection instead of waiting for its answer. */
    fun cancel(host: MainActivity) {
        job?.cancel()
        mv.haluvi.navigation.net.Http.cancelAll()
        progress = "Stopping."
        (host.currentScreen() as? OfflineProgressView)?.showProgress(progress)
        host.say("Stopping")
    }
}

fun shareText(host: MainActivity, subject: String, text: String) {
    val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, text)
    host.leavingForExternal = true
    runCatching { host.startActivity(Intent.createChooser(i, subject)) }
}

/** Starts a download of [islands] and shows progress on whatever Offline maps screen is open. */
fun startOfflineDownload(host: MainActivity, islands: List<Island>, label: String, builtin: Boolean = false,
                         quiet: Boolean = false, onFinished: ((ok: Boolean) -> Unit)? = null) {
    if (OfflineDownload.active) { host.speak("A download is already running."); return }
    OfflineDownload.progress = "Starting: $label."
    OfflineDownload.running = true
    if (!quiet) host.speak(if (builtin) "Installing the built-in map of $label." else "Downloading $label.")
    OfflineDownload.job = host.scope.launch {
        var stopped = false
        val msg = try {
            OfflineMaps.download(islands, builtin) { p -> if (p.isNotBlank()) { OfflineDownload.progress = p; (host.currentScreen() as? OfflineProgressView)?.showProgress(p) } }
        } catch (e: CancellationException) {
            stopped = true
            "What was downloaded is kept."
        } catch (e: Exception) {
            "Error: ${e.message ?: "unknown"}."
        }
        val failed = !stopped && (msg.contains("fail", true) || msg.startsWith("Error"))
        val what = if (builtin) "Built-in map" else "Download"
        val head = when { stopped -> "$what stopped"; failed -> "$what failed or partly failed"; else -> if (builtin) "Built-in map installed" else "Download completed" }
        val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())
        OfflineDownload.lastResult = "$head at $time, $label. $msg"
        OfflineDownload.progress = ""
        OfflineDownload.running = false
        if (!quiet || failed) host.speak("$head. $msg") else host.speak("$head.")
        onFinished?.invoke(!failed && !stopped)
        (host.currentScreen() as? OfflineProgressView)?.let { (it as Screen).rebuild() }
    }
    // Never left "running" by an unexpected error.
    OfflineDownload.job?.invokeOnCompletion { if (OfflineDownload.running) { OfflineDownload.running = false; host.runOnUiThread { host.rebuild() } } }
    host.rebuild()
}

interface OfflineProgressView { fun showProgress(text: String) }

/** Download places for many islands: OpenStreetMap (free, roads and places) or Google (API key, may cost). */
class OfflineMapsScreen : Screen(), OfflineProgressView {
    private var progressView: TextView? = null

    override fun showProgress(text: String) { progressView?.text = text }

    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Download places")
        if (OfflineDownload.active) {
            progressView = ui.info(OfflineDownload.progress.ifBlank { "Starting." })
            ui.button("Cancel", color = UiColors.BUTTON_STOP) { OfflineDownload.cancel(host) }
            ui.button("Back") { host.back() }
            return scroll
        }
        progressView = null
        if (OfflineDownload.lastResult.isNotBlank()) ui.info(OfflineDownload.lastResult)

        mv.haluvi.navigation.nav.BuiltinMaps.date()?.let { d ->
            ui.heading("Built-in maps: installed automatically")
            val st = mv.haluvi.navigation.nav.BuiltinMaps.stamp()
            ui.info(if (g.settings.builtinInstalledDate == st) "OpenStreetMap roads and places from $d are installed for all islands, also resorts and airports. No internet needed."
                else "OpenStreetMap roads and places from $d are built into the app. They are installed automatically when the app starts.")
            ui.button("Re-install for an atoll or island") { host.show { AtollsScreen() } }
            ui.button("Re-install for all islands") {
                host.show { ConfirmScreen("Re-install the built-in maps of all islands? No internet needed; it takes a minute or two. Google places and your own places are kept.", "Re-install") {
                    host.backTo(this@OfflineMapsScreen)
                    startOfflineDownload(host, g.islands.allIslands, "the whole Maldives", builtin = true) { ok -> if (ok) g.settings.builtinInstalledDate = st ?: d }
                } }
            }
        }
        ui.heading("OpenStreetMap from the internet: free, newest")
        ui.info("${OfflineMaps.statuses().size} islands have an offline map. Downloading gets the newest data from the internet.")
        val mine = OfflineMaps.myIsland()
        if (mine != null) {
            ui.button("My island: ${mine.name}" + if (OfflineMaps.status(mine.key) != null) ". Update" else ". Download", color = UiColors.BUTTON_ON) {
                startOfflineDownload(host, listOf(mine), mine.name)
            }
        } else ui.info("My island: waiting for GPS.")
        ui.button("Geographical data status") { host.show { GeographicalDataStatusScreen() } }
        ui.button("Choose atoll or island") { host.show { AtollsScreen() } }
        ui.button("Whole Maldives from the internet, slow") {
            host.show {
                ConfirmScreen("Download all ${g.islands.allIslands.size} islands in all 20 atolls? It takes about 10 to 30 minutes and needs good internet. You can keep using the phone.", "Download all") {
                    host.backTo(this@OfflineMapsScreen)
                    startOfflineDownload(host, g.islands.allIslands, "the whole Maldives")
                }
            }
        }
        if (g.settings.googleReady) {
            ui.heading("Google: your API key, may cost money")
            ui.button("Get Google places") { host.show { GooglePlacesScreen() } }
        }
        ui.info("Map data © OpenStreetMap contributors.")
        ui.button("Back") { host.back() }
        return scroll
    }
}

/**
 * All airports, nearest first, by the airport's name and its island ("Thimarafushi Airport, on Thimarafushi").
 * Choosing one goes to its island (flight or boat); the airport itself is also a place (category Airport) for
 * walking or driving to the terminal.
 */
class AirportsScreen(private val onPick: (Island) -> Unit) : Screen() {
    override fun create(): View {
        val g = AppGraph
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Airports")
        val f = g.location.fix
        val airportPlaces = g.store.items.filter { it.categoryId == "airport" }
        val all = (g.islands.allIslands + g.shapes.extras)
        val withPlace = airportPlaces.map { it.islandKey }.toSet()
        val list = (g.shapes.airports() + all.filter { it.key in withPlace }).distinctBy { it.key }
            .let { l -> if (f != null) l.sortedBy { mv.haluvi.navigation.core.Geo.distance(f.lat, f.lon, it.lat, it.lon) } else l.sortedBy { it.name } }
        if (list.isEmpty()) ui.info("No airports found.")
        list.forEach { isl ->
            val place = airportPlaces.filter { it.islandKey == isl.key }
                .sortedByDescending { p -> listOf("international", "airport", "aerodrome").count { p.name.contains(it, true) } }.firstOrNull()
            val name = isl.airportName.ifBlank { place?.name ?: "${isl.name} airport" }
            val dist = f?.let { ", " + mv.haluvi.navigation.nav.Phrases.distance(mv.haluvi.navigation.core.Geo.distance(it.lat, it.lon, isl.lat, isl.lon)) } ?: ""
            ui.button("$name, on ${isl.name}$dist") { onPick(isl) }
        }
        ui.info("To walk or drive to an airport terminal, choose a place with category Airport.")
        ui.button("Back") { host.back() }
        return scroll
    }
}


/** Accessible status for map, official island, marine and atoll layers. */
class GeographicalDataStatusScreen : Screen() {
    override fun create(): View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Geographical data status")
        ui.info("OneMap island and marine files, administrative boundaries, and offline road and place data are stored separately.")
        ui.info("Administrative boundaries are not natural atolls. Marine layers are approximate references, not boat charts.")
        val islandLine = ui.info("OneMap islands: checking.")
        val marineLine = ui.info("OneMap marine layers: checking.")
        val osmMarineLine = ui.info("OpenStreetMap marine features: checking.")
        val atollLine = ui.info("Administrative atoll boundaries: checking.")
        val offlineLine = ui.info("Offline maps: checking.")
        val progress = ui.info("")
        var busy = false

        fun dateText(value: Long): String = if (value <= 0L) "not downloaded" else
            "updated " + java.text.DateFormat.getDateInstance().format(java.util.Date(value))
        fun storageText(bytes: Long): String = if (bytes < 1_000_000L) "${bytes / 1_000L} KB" else
            String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)

        fun refresh(update: Boolean) {
            if (busy) return
            busy = true
            progress.text = if (update) "Checking for geographical data updates…" else "Reading saved data status…"
            host.scope.launch {
                val result = runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val context = host.applicationContext
                        val failedSources = mutableListOf<String>()
                        if (update) {
                            val onProgress: (String) -> Unit = { message -> host.runOnUiThread { progress.text = message } }
                            suspend fun attempt(label: String, action: suspend () -> Unit) {
                                try { action() }
                                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                                catch (_: Exception) { failedSources += label }
                            }
                            attempt("OneMap islands") {
                                mv.haluvi.navigation.data.OneMapIslandLayer.ensureFresh(context, forceRetry = true, onProgress = onProgress)
                            }
                            attempt("OneMap marine data") {
                                mv.haluvi.navigation.data.OneMapMarineLayer.ensureFresh(context, force = false, onProgress = onProgress)
                            }
                            attempt("OpenStreetMap marine data") {
                                mv.haluvi.navigation.data.OsmMarineLayer.ensureFresh(context, force = false, onProgress = onProgress)
                            }
                            attempt("Administrative boundaries") {
                                mv.haluvi.navigation.data.AdministrativeAtollLayer.ensureFresh(context, force = false, onProgress = onProgress)
                            }
                        }
                        val islands = mv.haluvi.navigation.data.OneMapIslandLayer.status(context)
                        val marine = mv.haluvi.navigation.data.OneMapMarineLayer.status(context)
                        val osmMarine = mv.haluvi.navigation.data.OsmMarineLayer.status(context)
                        val atolls = mv.haluvi.navigation.data.AdministrativeAtollLayer.status(context)
                        val mapStatuses = mv.haluvi.navigation.nav.OfflineMaps.statuses().toMap()
                        val roadDir = java.io.File(context.filesDir, "roads")
                        val roadBytes = roadDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        val savedFileBytes = java.io.File(context.filesDir, "locations.json").length() +
                            java.io.File(context.filesDir, "offline_maps.json").length()
                        StatusResult(islands, marine, osmMarine, atolls, mapStatuses.size,
                            mapStatuses.values.sumOf { it.roads }, mapStatuses.values.sumOf { it.places },
                            mapStatuses.values.maxOfOrNull { it.timeMs } ?: 0L, roadBytes + savedFileBytes, failedSources)
                    }
                }
                busy = false
                result.onSuccess { value ->
                    islandLine.text = "OneMap islands: ${value.islands.count}. ${dateText(value.islands.updatedAt)}. ${storageText(value.islands.storageBytes)} stored."
                    val marine = value.marine
                    marineLine.text = if (marine.isEmpty()) "OneMap marine layers: not downloaded." else
                        "OneMap marine layers: " + marine.joinToString(". ") { layer ->
                            val bytes = java.io.File(host.filesDir, "onemap_${layer.category.replace(" ", "").lowercase()}.json").length()
                            "${layer.count} ${layer.category}, ${dateText(layer.updatedAt)}, ${storageText(bytes)}"
                        } + "."
                    val osm = value.osmMarine
                    osmMarineLine.text = if (osm == null) "OpenStreetMap marine features: not downloaded." else
                        "OpenStreetMap marine features: ${osm.count}. ${dateText(osm.updatedAt)}. ${storageText(java.io.File(host.filesDir, "osm_marine_points.json").length())} stored."
                    atollLine.text = "Administrative atoll boundaries: ${value.atolls.count}. ${dateText(value.atolls.updatedAt)}. ${storageText(java.io.File(host.filesDir, "admin_atoll_boundaries.json").length())} stored."
                    val latest = dateText(value.latestMapUpdate)
                    offlineLine.text = "Offline OpenStreetMap maps: ${value.mapCount} islands, ${value.roads} roads, ${value.places} places. Last map update ${latest}. ${storageText(value.mapBytes)} stored for road files, saved places and map index. Saved places are included in that storage total."
                    progress.text = when {
                        !update -> ""
                        value.failedSources.isEmpty() -> "Data check complete. Existing downloaded files were kept."
                        else -> "Some sources could not update: ${value.failedSources.joinToString()}. Existing downloaded files were kept."
                    }
                    if (progress.text.isNotBlank()) progress.announceForAccessibility(progress.text)
                }.onFailure {
                    progress.text = if (update) "Update could not complete. Existing downloaded data is kept." else
                        "Some status details could not be read. Existing downloaded data is kept."
                    progress.announceForAccessibility(progress.text)
                }
            }
        }

        ui.button("Check for updates") {
            if (!mv.haluvi.navigation.data.GeoDataAutoUpdate.canUseNetwork(
                    host.applicationContext, AppGraph.settings.geoDataMobileDownloads
                )) {
                progress.text = "Connect to Wi-Fi or allow geographical downloads on mobile in Settings."
                progress.announceForAccessibility(progress.text)
            } else refresh(update = true)
        }
        refresh(update = false)
        ui.button("Back") { host.back() }
        return scroll
    }

    private data class StatusResult(
        val islands: mv.haluvi.navigation.data.OneMapIslandLayer.Status,
        val marine: List<mv.haluvi.navigation.data.OneMapMarineLayer.LayerStatus>,
        val osmMarine: mv.haluvi.navigation.data.OsmMarineLayer.Status?,
        val atolls: mv.haluvi.navigation.data.AdministrativeAtollLayer.Status,
        val mapCount: Int, val roads: Int, val places: Int, val latestMapUpdate: Long, val mapBytes: Long,
        val failedSources: List<String>
    )
}
