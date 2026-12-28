package com.umedjon.dictationtj.util

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.service.DictationAccessibilityService

/**
 * Feedback helper without a bundled TextToSpeech engine.
 * All spoken messages are dispatched strictly through Android's standard
 * accessibility announcement channel so ONLY the user's screen reader
 * (Jieshuo or TalkBack) speaks — never a second overlapping voice.
 */
object TtsHelper {
    private lateinit var appContext: Context
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastAnnounceAt = 0L
    @Volatile private var lastAnnounceText = ""

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun speak(text: String, delayMs: Long = 0L, interrupt: Boolean = true) {
        if (!::appContext.isInitialized || text.isBlank()) return
        val run = {
            val now = System.currentTimeMillis()
            if (text != lastAnnounceText || now - lastAnnounceAt > 600L) {
                lastAnnounceText = text
                lastAnnounceAt = now
                announceViaScreenReader(text)
            }
        }
        if (delayMs > 0L) mainHandler.postDelayed(run, delayMs) else mainHandler.post(run)
    }

    private fun announceViaScreenReader(text: String) {
        try {
            val am = appContext.getSystemService(AccessibilityManager::class.java) ?: return
            if (!am.isEnabled) return
            val ev = if (Build.VERSION.SDK_INT >= 30) {
                AccessibilityEvent(AccessibilityEvent.TYPE_ANNOUNCEMENT)
            } else {
                @Suppress("DEPRECATION")
                AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT)
            }
            ev.apply {
                packageName = appContext.packageName
                className = DictationAccessibilityService::class.java.name
                this.text.add(text)
            }
            am.sendAccessibilityEvent(ev)
        } catch (_: Throwable) {
            toast(text, long = true)
        }
    }

    fun toast(text: String, long: Boolean = false) {
        if (!::appContext.isInitialized || text.isBlank()) return
        postMain {
            runCatching {
                Toast.makeText(appContext, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun stopSpeech() {
        // Intentionally no-op: do not interrupt the user's screen reader.
    }

    fun duckBriefly() {
        // Intentionally no-op: never hijack or kill the user's screen reader TTS.
    }

    fun isScreenReaderActive(): Boolean {
        return runCatching {
            val am = appContext.getSystemService(AccessibilityManager::class.java)
            am != null && am.isEnabled && am.isTouchExplorationEnabled
        }.getOrDefault(false)
    }

    fun vibrate(ms: Long) {
        if (!::appContext.isInitialized || !PrefsStore.settings.value.vibrationEnabled) return
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= 31) {
                appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib != null && vib.hasVibrator()) {
                vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
    }

    private fun playTone(toneType: Int, durationMs: Int) {
        if (!::appContext.isInitialized) return
        val s = PrefsStore.settings.value
        if (!s.soundEnabled || s.soundVolume < 10) return
        val vol = s.soundVolume.coerceIn(10, 100)
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, vol)
            val started = tg.startTone(toneType, durationMs)
            if (started) {
                mainHandler.postDelayed({ runCatching { tg.release() } }, (durationMs + 120).toLong())
            } else {
                runCatching { tg.release() }
            }
        }
    }

    /** Short clean high tone (~55 ms) when recording starts. */
    fun playStart() {
        playTone(ToneGenerator.TONE_PROP_ACK, 55)
    }

    /** Slightly lower short tone (~55 ms) when recording stops. */
    fun playStop() {
        playTone(ToneGenerator.TONE_PROP_BEEP, 55)
    }

    /** Soft short tick when transcribed text is successfully inserted. */
    fun playDone() {
        if (!::appContext.isInitialized) return
        val s = PrefsStore.settings.value
        if (!s.soundEnabled || s.soundVolume < 10) return
        runCatching {
            val am = appContext.getSystemService(AudioManager::class.java) ?: return
            am.playSoundEffect(AudioManager.FX_KEYPRESS_RETURN, s.soundVolume / 100f)
        }
    }

    /** Short low tone (~110 ms) on error or empty response. */
    fun playError() {
        playTone(ToneGenerator.TONE_PROP_NACK, 110)
    }

    fun playClick() {
        playDone()
    }

    fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    fun postDelayed(delayMs: Long, block: () -> Unit) {
        mainHandler.postDelayed(block, delayMs)
    }
}
