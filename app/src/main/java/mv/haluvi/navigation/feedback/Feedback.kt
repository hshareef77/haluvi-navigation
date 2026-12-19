package mv.haluvi.navigation.feedback

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import mv.haluvi.navigation.data.Settings
import mv.haluvi.navigation.data.VibrationPatterns

/**
 * Text to speech for navigation guidance.
 *  - Uses the phone's DEFAULT speech engine (the one chosen in Android settings), not Google TTS.
 *  - Uses the engine's own language and voice (nothing is forced).
 *  - Uses ACCESSIBILITY volume by default, or MUSIC volume when selected in Voice settings.
 * Works with the screen off (unlike screen reader announcements).
 */
class Speaker(context: Context, private val settings: Settings) {
    private val appContext = context.applicationContext
    private var ready = false
    private var pending: String? = null
    private var lastText = ""
    private var lastMs = 0L
    private val main = Handler(Looper.getMainLooper())
    private var exploreRequest: Pair<String, (Boolean) -> Unit>? = null
    private var exploreSequence = 0L
    private var explorePriority = 0
    private lateinit var tts: TextToSpeech

    init { connect() }

    private fun defaultEngine(): String? = runCatching {
        android.provider.Settings.Secure.getString(appContext.contentResolver, android.provider.Settings.Secure.TTS_DEFAULT_SYNTH)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** (Re)connects to the current default engine, e.g. after the user changes it in Android settings. */
    fun connect() {
        ready = false
        finishExplore(false)
        if (this::tts.isInitialized) runCatching { tts.shutdown() }
        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                ready = true
                configure()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String) = Unit
                    override fun onDone(utteranceId: String) { resolveExplore(utteranceId, true) }
                    @Deprecated("Deprecated in Android")
                    override fun onError(utteranceId: String) { resolveExplore(utteranceId, false) }
                    override fun onStop(utteranceId: String, interrupted: Boolean) { resolveExplore(utteranceId, false) }
                })
                pending?.let { speakNow(it, true) }
                pending = null
            }
        }
        val engine = defaultEngine()
        tts = if (engine != null) TextToSpeech(appContext, listener, engine) else TextToSpeech(appContext, listener)
    }

    val engineName: String get() = runCatching { tts.defaultEngine }.getOrNull() ?: defaultEngine() ?: "default"

    private fun configure() {
        applyVolumeMode()
        applyRate()
    }

    /** Applies the selected output stream without changing voice, language or speech rate. */
    fun applyVolumeMode() {
        val usage = if (settings.voiceFeedbackMusicVolume) AudioAttributes.USAGE_MEDIA
            else AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
        runCatching {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        }
    }

    fun applyRate() { runCatching { tts.setSpeechRate(settings.speechRate) } }

    /**
     * Speaks [text]. [flush] interrupts what is being said. Identical text within 1.5 s is dropped so
     * that fast repeated events do not stutter.
     */
    fun speak(text: String, flush: Boolean = true, force: Boolean = false, background: Boolean = false) {
        if (!settings.voiceOn && !force) return
        // Quiet while you use another app, unless allowed in Settings ([background]: an alert you turned on for that).
        if (!force && !background && !mv.haluvi.navigation.AppGraph.feedbackAllowed) return
        val t = text.trim()
        if (t.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (t == lastText && now - lastMs < 1500) return
        lastText = t; lastMs = now
        if (!ready) { pending = t; return }
        if (flush) finishExplore(false)
        speakNow(t, flush)
    }

    /** Explore only submits a current event when the engine can speak it without interrupting guidance. */
    fun speakExplore(text: String, priority: Int = 0, complete: (Boolean) -> Unit): Boolean {
        if (!settings.voiceOn || !mv.haluvi.navigation.AppGraph.feedbackAllowed || !ready) return false
        val interrupt = exploreRequest != null && priority > explorePriority
        if (!interrupt && (exploreRequest != null || runCatching { tts.isSpeaking }.getOrDefault(true))) return false
        if (interrupt) finishExplore(false)
        val id = "explore:${++exploreSequence}"
        exploreRequest = id to complete
        explorePriority = priority
        if (!speakNow(text, flush = interrupt, id = id)) {
            finishExplore(false)
            return false
        }
        main.postDelayed({ if (exploreRequest?.first == id) finishExplore(false) }, 25_000)
        return true
    }

    private fun resolveExplore(id: String, played: Boolean) {
        if (id.startsWith("explore:")) main.post { if (exploreRequest?.first == id) finishExplore(played) }
    }

    private fun finishExplore(played: Boolean) {
        val request = exploreRequest ?: return
        exploreRequest = null
        explorePriority = 0
        request.second(played)
    }

    private fun speakNow(text: String, flush: Boolean, id: String = "h" + SystemClock.elapsedRealtime()): Boolean {
        applyVolumeMode()
        val params = android.os.Bundle()
        params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM,
            if (settings.voiceFeedbackMusicVolume) android.media.AudioManager.STREAM_MUSIC
            else android.media.AudioManager.STREAM_ACCESSIBILITY)
        return runCatching {
            tts.speak(text, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, params, id) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
    }

    fun stop() { finishExplore(false); runCatching { tts.stop() } }
}

/** Vibration: direction-focus vibration (continuous or a repeating pattern) and one-shot patterns. */
class Haptics(context: Context, private val settings: Settings) {
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    @Volatile var focusRunning = false
        private set

    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()

    val hasVibrator: Boolean get() = vibrator?.hasVibrator() == true

    /** Starts the non-stop focus vibration (Lua v32 "shared continuous focus vibration"). */
    fun startFocus(continuous: Boolean = false) {
        if (!settings.vibrationOn || focusRunning || !hasVibrator) return
        // Direction vibration only while Haluvi is on screen.
        if (!mv.haluvi.navigation.AppGraph.uiVisible) return
        focusRunning = true
        val name = settings.focusVibration
        val effect = if (continuous || name == VibrationPatterns.CONTINUOUS || VibrationPatterns.patterns[name] == null) {
            VibrationEffect.createWaveform(longArrayOf(0, 1000), intArrayOf(0, 255), 0)
        } else {
            VibrationEffect.createWaveform(VibrationPatterns.patterns[name]!!, 0)
        }
        @Suppress("DEPRECATION")
        runCatching { vibrator?.vibrate(effect, attrs) }
    }

    fun stopFocus() {
        if (!focusRunning) return
        focusRunning = false
        runCatching { vibrator?.cancel() }
    }

    /** Cancels any vibration, also one the app may have lost track of (used when Haluvi leaves the screen). */
    fun stopAll() {
        focusRunning = false
        runCatching { vibrator?.cancel() }
    }

    fun playPattern(name: String) {
        if (!settings.vibrationOn || !hasVibrator) return
        if (!mv.haluvi.navigation.AppGraph.feedbackAllowed) return
        focusRunning = false
        val p = VibrationPatterns.patterns[name] ?: VibrationPatterns.patterns["Double pulse"]!!
        @Suppress("DEPRECATION")
        runCatching { vibrator?.cancel(); vibrator?.vibrate(VibrationEffect.createWaveform(p, -1), attrs) }
    }

    /** Preview used by the pattern picker; plays even the "Continuous" choice briefly. */
    fun preview(name: String) {
        if (!hasVibrator) return
        focusRunning = false
        val effect = if (name == VibrationPatterns.CONTINUOUS) VibrationEffect.createOneShot(1200, 255)
        else VibrationEffect.createWaveform(VibrationPatterns.patterns[name] ?: return, -1)
        @Suppress("DEPRECATION")
        runCatching { vibrator?.cancel(); vibrator?.vibrate(effect, attrs) }
    }

    fun arrival() = playPattern(settings.arrivalVibration)

    fun tick() {
        if (!settings.vibrationOn || !hasVibrator) return
        if (!mv.haluvi.navigation.AppGraph.feedbackAllowed) return
        @Suppress("DEPRECATION")
        runCatching { vibrator?.vibrate(VibrationEffect.createOneShot(60, 200), attrs) }
    }
}
