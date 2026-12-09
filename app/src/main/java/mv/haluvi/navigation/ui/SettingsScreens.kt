package mv.haluvi.navigation.ui

import android.view.View
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.BuildConfig
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.nav.Phrases
import java.util.Locale
import kotlin.math.roundToInt

private fun onOff(b: Boolean) = if (b) "On" else "Off"

/** A toggle button: "Label: On". */
private fun Screen.toggle(ui: UiBuilder, label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
    ui.button("$label: ${onOff(get())}") {
        set(!get())
        host.say("${label.substringBefore(",")} ${if (get()) "on" else "off"}")
        rebuild()
    }
}

/** Background island alerts switch (also on the Islands screen). */
fun islandAlertsToggle(screen: Screen, ui: UiBuilder) {
    val s = AppGraph.settings
    val host = screen.host
    ui.button("Island alerts in background: ${onOff(s.islandAlertsOn)}") {
        if (!s.islandAlertsOn && !host.hasLocationPermission()) { host.requestPermissionsIfNeeded(); return@button }
        s.islandAlertsOn = !s.islandAlertsOn
        if (s.islandAlertsOn) mv.haluvi.navigation.nav.NavigationService.ensureRunning(host)
        else mv.haluvi.navigation.nav.NavigationService.updateOrStop(host)
        host.say(if (s.islandAlertsOn) "Island alerts on" else "Island alerts off")
        screen.rebuild()
    }
    if (s.islandAlertsOn) ui.info("At sea, islands are announced and shown as notifications, even when the app is closed.")
}

class SettingsScreen : Screen() {
    override fun create(): View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Settings")
        ui.button("Voice and vibration") { host.show { VoiceSettingsScreen() } }
        ui.button("Navigation") { host.show { NavigationSettingsScreen() } }
        ui.button("Google Maps") { host.show { GoogleSettingsScreen() } }
        ui.button("Manage islands and places") { host.show { ManageScreen() } }
        ui.button("Check for updates") { host.checkForUpdates() }
        ui.button("First-start guide") { host.show { GuideScreen() } }
        ui.button("About") {
            host.show { TextScreen("About", listOf(
                "Haluvi Navigation ${BuildConfig.VERSION_NAME}.",
                "Accessible navigation for blind and low vision people in the Maldives.",
                "Developed by Hussain Shareef.",
                "Map data © OpenStreetMap contributors, available under the Open Database License (openstreetmap.org/copyright).",
                "Marine harbour, jetty and marker records © OpenStreetMap contributors, available under the Open Database License.",
                "Official island names and boundaries may also come from OneMap Maldives. Contains information licensed under the Data Usage License of the Geomatics Department, Ministry of Infrastructure, Housing and Urban Development.",
                "Bus and ferry routes, stops and times: RTL (Raajje Transport Link), from its public route data. Times can change: check with RTL.",
                "Places can also come from Google Maps when you turn it on."
            )) }
        }
        ui.button("Back") { host.back() }
        return scroll
    }
}

class VoiceSettingsScreen : Screen() {
    override fun create(): View {
        val g = AppGraph
        val s = g.settings
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Voice and vibration")
        toggle(ui, "Voice", { s.voiceOn }) { s.voiceOn = it }
        toggle(ui, "Use music volume for voice feedback", { s.voiceFeedbackMusicVolume }) {
            s.voiceFeedbackMusicVolume = it
            g.speaker.applyVolumeMode()
        }
        ui.info(if (s.voiceFeedbackMusicVolume) "Voice feedback uses music volume."
            else "Voice feedback matches accessibility volume.")
        ui.button("Speech rate: ${String.format(Locale.US, "%.2f", s.speechRate)}") {
            host.show(Pickers.number(host, "Speech rate", "1.00 is normal.", listOf(75, 90, 100, 125, 150, 175, 200), (s.speechRate * 100).roundToInt(),
                { String.format(Locale.US, "%.2f", it / 100f) }) { s.speechRate = it / 100f; g.speaker.applyRate() })
        }
        ui.button("Test voice") { g.speaker.speak("This is Haluvi Navigation.", force = true) }
        ui.button("Reconnect speech engine") { g.speaker.connect(); host.say("Speech engine reconnected") }
        toggle(ui, "Vibration", { s.vibrationOn }) { s.vibrationOn = it; if (!it) g.haptics.stopFocus() }
        ui.button("Pointing: vibration and accuracy") { host.show { PointingSettingsScreen() } }
        ui.button("Arrival vibration: ${s.arrivalVibration}") {
            host.show { VibrationPatternScreen("Arrival vibration", s.arrivalVibration, false) { s.arrivalVibration = it } }
        }
        ui.button("Back") { host.back() }
        return scroll
    }
}

class NavigationSettingsScreen : Screen() {
    override fun create(): View {
        val s = AppGraph.settings
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Navigation")
        ui.heading("Walking and driving")
        ui.info("Walking or driving is chosen on the Places screen (Travel).")
        ui.button(if (s.clockDirections) "Directions: clock. Example: 2 o'clock is ahead to the right. Tap for compass."
            else "Directions: compass. Example: north east, 45 degrees. Tap for clock.") {
            s.clockDirections = !s.clockDirections
            host.say(if (s.clockDirections) "Directions as clock positions" else "Directions as compass degrees")
            rebuild()
        }
        toggle(ui, "Turn instructions, like turn right in 50 meters", { s.turnAnnouncementsOn }) { s.turnAnnouncementsOn = it }
        toggle(ui, "Direction hints without a route, like turn a little left", { s.directionVoiceHintsOn }) { s.directionVoiceHintsOn = it }
        ui.button("Arrival distance: ${Phrases.distance(s.arrivalDistance.toDouble())}") {
            host.show(Pickers.meters(host, "Arrival distance", listOf(5, 10, 15, 20, 30, 50), s.arrivalDistance) { s.arrivalDistance = it })
        }
        toggle(ui, "Miles too", { s.milesToo }) { s.milesToo = it }

        ui.heading("When I use another app")
        toggle(ui, "Voice and vibration in the background", { s.backgroundFeedback }) { s.backgroundFeedback = it }
        ui.info("Navigation, Explore and rides keep running when you leave Haluvi; open Haluvi to continue. Off: they are quiet while you use another app. Locking the phone with Haluvi open keeps guiding by voice. Swiping Haluvi away from recent apps stops everything. Direction vibration works only while Haluvi is on screen.")

        ui.heading("Islands and alerts")
        toggle(ui, "Island stop announcements", { s.islandStopAnnouncementsOn }) { s.islandStopAnnouncementsOn = it }
        toggle(ui, "Sea feature and atoll announcements", { s.marineFeatureAnnouncementsOn }) { s.marineFeatureAnnouncementsOn = it }
        islandAlertsToggle(this, ui)
        toggle(ui, "Download geographical data on mobile", { s.geoDataMobileDownloads }) { s.geoDataMobileDownloads = it }
        if (!s.geoDataMobileDownloads) ui.info("Automatic geographical downloads wait for Wi-Fi.")
        ui.button("Route settings") { host.show { RouteSettingsScreen() } }

        ui.heading("Advanced")
        ui.button("Island arrival without an outline: ${Phrases.distance(s.islandArrivalDistance.toDouble())}") {
            host.show(Pickers.meters(host, "Island arrival without an outline", listOf(300, 500, 1000, 2000), s.islandArrivalDistance) { s.islandArrivalDistance = it })
        }
        ui.info("Islands with an outline (all inhabited islands) use the shore instead of this distance.")
        toggle(ui, "Keep screen on", { s.keepAwake }) { s.keepAwake = it }
        ui.button("Refresh GPS") { AppGraph.location.restart(); host.say("GPS refreshed") }
        ui.button("Back") { host.back() }
        return scroll
    }
}

/** The phone vibrates while it points at the destination: pattern and accuracy together. */
class PointingSettingsScreen : Screen() {
    override fun create(): View {
        val s = AppGraph.settings
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Pointing")
        ui.info("While navigating, the phone vibrates when it points at the destination.")
        ui.button("Pointing vibration: ${s.focusVibration}") {
            host.show { VibrationPatternScreen("Pointing vibration", s.focusVibration, true) { s.focusVibration = it } }
        }
        ui.button("Pointing accuracy: ${s.focusAccuracy} degrees") {
            host.show(Pickers.number(host, "Pointing accuracy", "The phone vibrates when it points at the destination within this many degrees.",
                listOf(1, 2, 3, 5, 10, 15), s.focusAccuracy, { "$it degree" + if (it == 1) "" else "s" }) { s.focusAccuracy = it })
        }
        ui.button("Back") { host.back() }
        return scroll
    }
}

class GoogleSettingsScreen : Screen() {
    override fun create(): View {
        val g = AppGraph
        val s = g.settings
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title("Google Maps")
        ui.info("Optional. Gives road routes, road names and more places.")
        toggle(ui, "Google Maps", { s.googleEnabled }) { s.googleEnabled = it }
        val key = ui.edit("API key", s.googleApiKey, password = true)
        ui.row(
            "Save key" to {
                s.googleApiKey = key.text.toString().trim()
                if (s.googleApiKey.isNotEmpty()) s.googleEnabled = true
                host.say(if (s.googleApiKey.isEmpty()) "Key cleared" else "Key saved")
                rebuild()
            },
            "Check key" to {
                s.googleApiKey = key.text.toString().trim()
                if (s.googleApiKey.isEmpty()) host.speak("Please paste the key first.")
                else {
                    host.speak("Checking.")
                    host.scope.launch {
                        val (_, msg) = withContext(Dispatchers.IO) { g.google.checkKey() }
                        s.googleLastStatus = msg
                        host.speak(msg)
                        if (host.currentScreen() === this@GoogleSettingsScreen) rebuild()
                    }
                }
            }
        )
        if (s.googleLastStatus.isNotBlank()) ui.info(s.googleLastStatus)
        ui.button("How to get a key") {
            host.show { TextScreen("How to get a key", listOf(
                "1. On a computer, open console.cloud.google.com and create a project.",
                "2. Add billing to the project.",
                "3. Enable: Places API (New), Routes API, Geocoding API. Optional: Roads API, for more reliable road names in Explore.",
                "4. Create an API key in Credentials.",
                "5. Paste it here, press Save key, then Check key."
            )) }
        }
        ui.button("Clear key") { s.googleApiKey = ""; s.googleEnabled = false; s.googleLastStatus = ""; host.say("Key cleared"); rebuild() }
        ui.button("Back") { host.back() }
        return scroll
    }
}
