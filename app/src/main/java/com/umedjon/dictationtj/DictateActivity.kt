package com.umedjon.dictationtj

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.service.DictationAccessibilityService
import com.umedjon.dictationtj.service.DictationController
import com.umedjon.dictationtj.service.DictationUiState
import com.umedjon.dictationtj.util.TtsHelper

/**
 * NoDisplay single-tap launcher activity for Jieshuo gestures, app shortcuts, and launchers.
 * Finishes synchronously inside onCreate() to eliminate screen flicker and satisfy Theme.NoDisplay.
 */
class DictateActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransition(open = true)
        handleTrigger("gesture")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTrigger("gesture")
    }

    private fun handleTrigger(source: String) {
        val act = intent?.action.orEmpty()
        val cats = intent?.categories?.joinToString(",").orEmpty()
        val ref = runCatching { referrer?.host.orEmpty() }.getOrDefault("")
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val msg = "Нужно разрешение на микрофон для Диктовки TJ"
            PrefsStore.saveLaunchInfo(source, "нет разрешения микрофона (act=${act.ifEmpty { "null" }} ref=${ref.ifEmpty { "-" }})")
            TtsHelper.speak(msg)
            TtsHelper.toast(msg, long = true)
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    putExtra("open_settings", true)
                    putExtra("tab", 0)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
            finishNoAnim()
            return
        }

        if (DictationController.state.value == DictationUiState.IDLE) {
            val preflight = DictationController.launchPreflightError()
            if (preflight != null) {
                val (msg, targetTab) = preflight
                PrefsStore.saveLaunchInfo(source, "не готово: $msg (act=${act.ifEmpty { "null" }} cats=${cats.ifEmpty { "-" }})")
                TtsHelper.speak(msg)
                TtsHelper.toast(msg, long = true)
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        putExtra("open_settings", true)
                        putExtra("tab", targetTab)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                )
                finishNoAnim()
                return
            }

            val a11y = DictationAccessibilityService.instance
            if (a11y != null && !PrefsStore.settings.value.focusMode && a11y.findEditableNode() == null) {
                PrefsStore.saveLaunchInfo(source, "нет поля ввода -> открыты настройки")
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        putExtra("open_settings", true)
                        putExtra("tab", 0)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                )
                finishNoAnim()
                return
            }
        }

        DictationController.toggleDictation(this, source = source)
        finishNoAnim()
    }

    private fun disableTransition(open: Boolean) {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                if (open) OVERRIDE_TRANSITION_OPEN else OVERRIDE_TRANSITION_CLOSE,
                0,
                0,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun finishNoAnim() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            finish()
        } else {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
