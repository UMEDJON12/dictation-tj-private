package com.umedjon.dictationtj.util

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import com.umedjon.dictationtj.data.PrefsStore
import java.util.Locale

object TtsHelper {
    private lateinit var appContext: Context
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var lastMuteAt = 0L
    private val pendingQueue = ArrayDeque<Pair<String, Boolean>>()

    fun init(context: Context) {
        appContext = context.applicationContext
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ready = true
                    runCatching { tts?.language = Locale("ru", "RU") }
                    flushPending()
                }
            }
        }
    }

    private fun flushPending() {
        mainHandler.post {
            synchronized(pendingQueue) {
                while (pendingQueue.isNotEmpty()) {
                    val (text, interrupt) = pendingQueue.removeFirst()
                    speakNow(text, interrupt)
                }
            }
        }
    }

    private fun speakNow(text: String, interrupt: Boolean) {
        val mode = if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        runCatching { tts?.speak(text, mode, null, "dtj_${System.nanoTime()}") }
    }

    fun speak(text: String, delayMs: Long = 0L, interrupt: Boolean = true) {
        if (text.isBlank()) return
        val run = {
            if (ready && tts != null) {
                speakNow(text, interrupt)
            } else {
                // Keep cold-start gesture prompts so they play as soon as TTS finishes initializing.
                synchronized(pendingQueue) {
                    if (interrupt) pendingQueue.clear()
                    if (pendingQueue.size < 4) pendingQueue.addLast(text to interrupt)
                }
            }
        }
        if (delayMs > 0L) mainHandler.postDelayed(run, delayMs) else mainHandler.post(run)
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
        synchronized(pendingQueue) { pendingQueue.clear() }
        runCatching { tts?.stop() }
    }

    fun duckBriefly() {
        val now = System.currentTimeMillis()
        if (now - lastMuteAt < 450L) return
        lastMuteAt = now
        stopSpeech()
    }

    fun isScreenReaderActive(): Boolean {
        return runCatching {
            val am = appContext.getSystemService(AccessibilityManager::class.java)
            am != null && am.isEnabled && am.isTouchExplorationEnabled
        }.getOrDefault(false)
    }

    fun vibrate(ms: Long) {
        if (!PrefsStore.settings.value.vibrationEnabled) return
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

    fun playClick() {
        val s = PrefsStore.settings.value
        if (!s.soundEnabled || s.soundVolume < 10) return
        runCatching {
            val am = appContext.getSystemService(AudioManager::class.java) ?: return
            am.playSoundEffect(AudioManager.FX_KEYPRESS_STANDARD, s.soundVolume / 100f)
        }
    }

    fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    fun postDelayed(delayMs: Long, block: () -> Unit) {
        mainHandler.postDelayed(block, delayMs)
    }
}
