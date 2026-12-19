package mv.haluvi.navigation.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import android.widget.Switch
import android.widget.TextView
import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import kotlin.math.abs
import kotlin.math.roundToInt

internal object QiblaMath {
    const val LAT = 21.4225
    const val LON = 39.8262
    fun bearing(lat: Double, lon: Double) = Geo.bearing(lat, lon, LAT, LON)
    fun distance(lat: Double, lon: Double) = Geo.distance(lat, lon, LAT, LON)
    fun turn(heading: Double, target: Double) = ((target - heading + 540) % 360) - 180
}

class QiblaScreen : Screen() {
    private val prefs get() = host.getSharedPreferences("qibla", Context.MODE_PRIVATE)
    private var status: TextView? = null
    private var degrees: TextView? = null
    private var distance: TextView? = null
    private var location: TextView? = null
    private var dial: QiblaDial? = null
    private var lastSpeech = -3000L
    private var aligned = false
    private var wasStable = false
    private var vibrating = false
    private var listening = false
    private var lastHeading: Double? = null
    private var lastSensorMs = 0L
    private var lastRenderMs = 0L
    private var lastMotion = 0L
    private var rawMagnetic: Double? = null
    private var targetBearing: Double? = null
    private var locationValid = false
    private fun updateVibration(magnetic: Double) {
        val g = AppGraph
        val target = targetBearing
        val fix = g.location.freshFix(60_000)
        val valid = locationValid && (!prefs.getBoolean("auto", true) || (fix != null && fix.accuracy <= 1000))
        val exact = target != null && valid && abs(QiblaMath.turn(Geo.normalize(magnetic + correction), target)) <= 1.0
        val enabled = g.uiVisible && host.currentScreen() === this && g.compass.available && !g.compass.needsCalibration && !g.nav.isActive && !g.explore.active && !g.routeTrip.active && prefs.getBoolean("vibration", true)
        if (exact && enabled) {
            if (!g.haptics.focusRunning) { g.haptics.startFocus(continuous = true); vibrating = g.haptics.focusRunning }
        } else if (vibrating) { g.haptics.stopFocus(); vibrating = false }
    }
    private val listener: (Double) -> Unit = { heading ->
        lastSensorMs = SystemClock.elapsedRealtime()
        rawMagnetic = heading
        updateVibration(heading)
        if (AppGraph.uiVisible && host.currentScreen() === this && lastSensorMs-lastRenderMs >= 150) {
            lastRenderMs=lastSensorMs; update(heading)
        }
    }
    private fun tr(en: String, dv: String) = if (prefs.getBoolean("dv", false)) dv else en
    private fun text(v: TextView?, s: String) { if (v?.text?.toString() != s) v?.text = s }
    override fun create(): View {
        val (scroll, ui) = UiBuilder.scrolling(host)
        titleView = ui.title(tr("Find Qibla", "ޤިބްލަ"))
        status = ui.card(tr("Rotate to find Qibla", "ޤިބްލަ ހޯއްދުމަށް ޑިވައިސް އަނބުރާ"))
        status?.setOnClickListener { host.speak(status?.text.toString()) }
        dial = QiblaDial(host).also { ui.root.addView(it, android.widget.LinearLayout.LayoutParams(-1, host.dp(220))) }
        degrees = ui.info("")
        distance = ui.info("")
        location = ui.info("")
        if (prefs.getBoolean("large", false)) listOf(status,degrees,distance,location).forEach { it?.textSize = 26f }
        if (!host.hasLocationPermission()) ui.button(tr("Allow location","ސަރަހައްދު ހޯދަން ހުއްދަ ދޭ")) { host.requestPermissionsIfNeeded() }
        else if (!AppGraph.location.isGpsEnabled()) ui.button(tr("Turn on location","ސަރަހައްދު ހޯދުން އޮންކުރޭ")) { host.openLocationSettings() }
        ui.button(tr("Settings", "ސެޓިންގް")) { host.show { QiblaSettingsScreen(this) } }
        ui.button(tr("About", "އެޕްލިކޭޝަނާއި ބެހޭ މައުލޫމާތު")) {
            host.show { TextScreen("Qibla", listOf("Offline great-circle direction to the Kaaba. Hold the phone flat or upright and turn slowly. Keep away from magnetic objects.", "Based on Qibla MV by Hussain Shareef.")) }
        }
        ui.button(tr("Back", "ފަހަތަށް")) { host.back() }
        if (!listening) { AppGraph.compass.addFastListener(listener); listening = true }
        lastHeading = null
        rawMagnetic = null; targetBearing = null; locationValid = false
        lastSensorMs = 0L
        lastMotion = SystemClock.elapsedRealtime()
        update(AppGraph.compass.heading)
        return scroll
    }
    private fun stopFeedback() {
        if (vibrating) AppGraph.haptics.stopFocus()
        vibrating = false
        aligned = false
        wasStable = false
    }
    private var correctionKey: Pair<Double,Double>? = null
    private var correction = 0.0
    private fun update(heading: Double) {
        val g = AppGraph
        val now = SystemClock.elapsedRealtime()
        val auto = prefs.getBoolean("auto", true)
        val fix = g.location.freshFix(60_000)
        val lat = if (auto) fix?.lat else prefs.getString("lat", null)?.toDoubleOrNull()
        val lon = if (auto) fix?.lon else prefs.getString("lon", null)?.toDoubleOrNull()
        if (lat == null || lon == null) {
            locationValid = false; targetBearing = null
            stopFeedback()
            text(status, tr("Waiting for location. Open Settings to choose a location.", "ސަރަހައްދު ސެޓް ވެފައެއް ނެތް. ސެޓިންގްއަށް ދޭ"))
            text(degrees, ""); text(distance, ""); text(location, "")
            dial?.setDirection(0f, false)
            return
        }
        val target = QiblaMath.bearing(lat, lon)
        targetBearing = target
        locationValid = !auto || (fix != null && fix.accuracy <= 1000)
        val correctionLat = lat
        val correctionLon = lon
        val key = Pair(kotlin.math.round(correctionLat*100)/100, kotlin.math.round(correctionLon*100)/100)
        if (correctionKey != key) {
            correction = android.hardware.GeomagneticField(correctionLat.toFloat(),correctionLon.toFloat(),0f,System.currentTimeMillis()).declination.toDouble()
            correctionKey = key
        }
        val trueHeading = Geo.normalize((rawMagnetic ?: g.compass.magneticHeading) + correction)
        val delta = QiblaMath.turn(trueHeading, target)
        val deg = tr("degrees", "ޑިގުރީ")
        text(degrees, "${tr("Compass", "ސަމުގާ")}: ${Geo.degreesInt(trueHeading)} $deg. ${tr("Qibla", "ޤިބްލަ")}: ${Geo.degreesInt(target)} $deg.")
        text(distance, "${tr("Distance to Kaaba", "ކައުބާއާއި ދެމެދު ހުރި ދުރުމިން")}: ${(QiblaMath.distance(lat,lon)/1000).roundToInt()} ${tr("km","ކިލޯމީޓަރު")}")
        text(location, if (auto) "${tr("Current location", "ތިބާ މިހާރު ހުރި ސަރަހައްދު")}: ${g.shapes.islandAt(lat,lon)?.name ?: "%.4f, %.4f".format(lat,lon)}" else prefs.getString("name","Manual location") ?: "Manual location")
        if (!g.compass.available || g.compass.needsCalibration || !g.uiVisible || lastSensorMs == 0L || now-lastSensorMs > 2000 || (auto && (fix == null || fix.accuracy > 1000))) {
            stopFeedback()
            text(status, if (!g.compass.available) tr("Compass unavailable","ސަމުގާ ލިބެން ނެތް") else if (g.compass.needsCalibration) tr("Compass needs calibration. Move the phone in a figure eight.","ސަމުގާ ރަނގަޅުކުރަން ފޯނު 8 ގެ ޝަކުލަށް ހިއްލާ") else if (auto && (fix == null || fix.accuracy > 1000)) tr("Waiting for accurate location.","ރަނގަޅު ސަރަހައްދެއް ލިބެން މަޑުކުރަނީ") else tr("Waiting for compass readings.","ސަމުގާގެ މަޢުލޫމާތު ލިބެން މަޑުކުރަނީ"))
            dial?.setDirection(delta.toFloat(), false)
            return
        }
        val old = lastHeading
        if (old == null || abs(QiblaMath.turn(old,trueHeading)) >= 1.0) { lastMotion = now; lastHeading = trueHeading }
        val stable = now-lastMotion >= 600
        val exact = abs(delta) <= 1.0
        val message = if (exact) tr("Qibla aligned","ޤިބްލަ ދިމާވެއްޖެ") else
            "${if(delta < 0) tr("Turn left","ވާތްފަރާތަށް އަނބުރާލާ") else tr("Turn right","ކަނާތްފަރާތަށް އަނބުރާލާ")} ${abs(delta).roundToInt()} $deg"
        text(status,message)
        dial?.setDirection(delta.toFloat(),exact)
        val exclusive = g.uiVisible && !g.nav.isActive && !g.explore.active && !g.routeTrip.active
        rawMagnetic?.let { updateVibration(it) }
        if (exclusive && prefs.getBoolean("voice",true) && stable &&
            ((exact && !aligned) || (stable && !wasStable) || now-lastSpeech>=3000)) {
            host.speak(message); lastSpeech=now
        }
        aligned=exact; wasStable=stable
    }
    override fun onSecond() { update(AppGraph.compass.heading) }
    override fun onDispose() {
        if (listening) AppGraph.compass.removeFastListener(listener)
        listening=false
        stopFeedback()
    }
}

private class QiblaDial(context: Context): View(context) {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private var angle=0f
    private var aligned=false
    init { importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO }
    fun setDirection(value: Float, exact: Boolean) { angle=value; aligned=exact; invalidate() }
    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val x=width/2f; val y=height/2f; val r=minOf(x,y)*.85f
        paint.color=0xFF0D1F35.toInt(); paint.style=Paint.Style.FILL; c.drawCircle(x,y,r,paint)
        paint.color=0xFFF0C040.toInt(); paint.style=Paint.Style.STROKE; paint.strokeWidth=3f; c.drawCircle(x,y,r,paint)
        paint.style=Paint.Style.FILL
        c.save(); c.rotate(angle,x,y)
        paint.color=if(aligned) 0xFFFFD700.toInt() else 0xFF3EDB8C.toInt()
        val path=android.graphics.Path().apply { moveTo(x,y-r*.78f); lineTo(x-r*.18f,y); lineTo(x,y-r*.12f); lineTo(x+r*.18f,y); close() }
        c.drawPath(path,paint); c.restore()
    }
}

class QiblaSettingsScreen(private val parent: QiblaScreen): Screen() {
    private val prefs get()=host.getSharedPreferences("qibla",Context.MODE_PRIVATE)
    private fun tr(en:String,dv:String)=if(prefs.getBoolean("dv",false)) dv else en
    override fun create(): View {
        val (scroll,ui)=UiBuilder.scrolling(host)
        titleView=ui.title(tr("Qibla settings","ޤިބްލަ ސެޓިންގް"))
        fun toggle(label:String,key:String,default:Boolean) {
            val s=Switch(host); s.text=label; s.setTextColor(UiColors.TEXT); s.textSize=18f; s.minHeight=host.dp(56)
            s.isChecked=prefs.getBoolean(key,default)
            s.setOnCheckedChangeListener { _,v -> prefs.edit().putBoolean(key,v).apply() }
            ui.root.addView(s)
        }
        toggle(tr("Automatic location","އޮޓޯއިން ސަރަހައްދު ދެނެގަތުން"),"auto",true)
        ui.button(tr("Select saved place","ރައްކާ ކުރެވިފައިވާ ސަރަހައްދުތަށް")) {
            host.show { ChoosePlaceScreen("Qibla location") { place ->
                save(place.name,place.lat,place.lon); host.backTo(parent)
            } }
        }
        ui.button(tr("Select Maldives island","ދިވެހި ރާއްޖޭގެ ރަށްތަށް")) {
            host.show { AtollPickerScreen { island -> save(island.name,island.lat,island.lon); host.backTo(parent) } }
        }
        ui.button(tr("Save current location","މިހާރު ހުރި ސަރަހައްދު ރައްކާ ކޮށްލާ")) {
            val fix=AppGraph.location.freshFix(60_000)
            if(fix==null) host.say("Waiting for GPS.") else { save("Saved current location",fix.lat,fix.lon); host.backTo(parent) }
        }
        ui.button(tr("Enter coordinates","ކޯޑިނޭޓް ޖަހާލާ")) {
            host.show { object: Screen() {
                override fun create():View {
                    val (s,u)=UiBuilder.scrolling(host); titleView=u.title("Manual location")
                    val name=u.edit("Location name"); val lat=u.edit("Latitude"); val lon=u.edit("Longitude")
                    u.button("Save") {
                        val a=lat.text.toString().toDoubleOrNull(); val b=lon.text.toString().toDoubleOrNull()
                        if(a==null||b==null||a !in -90.0..90.0||b !in -180.0..180.0) host.say("Enter valid coordinates.")
                        else { save(name.text.toString().ifBlank{"Manual location"},a,b); host.backTo(parent) }
                    }
                    u.button("Back"){host.back()}; return s
                }
            } }
        }
        toggle(tr("Voice instruction","އަޑުން އިރުޝާދު ދިނުން"),"voice",true)
        toggle(tr("Alignment vibration","ވައިބުރޭޓުވުން"),"vibration",true)
        toggle(tr("Large text","ލިޔުމުގެ ބޮޑުމިން"),"large",false)
        toggle("Language: Dhivehi / ދިވެހި","dv",false)
        ui.button(tr("Back","ފަހަތަށް")){host.back()}
        return scroll
    }
    private fun save(name:String,lat:Double,lon:Double) {
        prefs.edit().putString("name",name).putString("lat",lat.toString()).putString("lon",lon.toString()).putBoolean("auto",false).apply()
    }
}
