package com.umedjon.dictationtj.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.umedjon.dictationtj.MainActivity
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.util.TtsHelper

/**
 * Windowless broadcast trigger for Jieshuo Lua gestures.
 * Starts/stops dictation directly through DictationAccessibilityService (when active)
 * without opening DictateActivity or switching Android windows.
 */
class DictationToggleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TOGGLE_DICTATION) return

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val msg = "Нужно разрешение на микрофон для Диктовки TJ"
            PrefsStore.saveLaunchInfo("broadcast", "нет разрешения микрофона")
            TtsHelper.speak(msg)
            openSettings(context, tab = 0)
            return
        }

        val a11y = DictationAccessibilityService.instance
        if (DictationController.state.value == DictationUiState.IDLE) {
            val preflight = DictationController.launchPreflightError()
            if (preflight != null) {
                val (msg, targetTab) = preflight
                PrefsStore.saveLaunchInfo("broadcast", "не готово: $msg")
                TtsHelper.speak(msg)
                openSettings(context, tab = targetTab)
                return
            }

            if (a11y != null && !PrefsStore.settings.value.focusMode && a11y.findEditableNode() == null) {
                PrefsStore.saveLaunchInfo("broadcast", "нет поля ввода -> открыты настройки")
                openSettings(context, tab = 0)
                return
            }
        }

        DictationController.toggleDictation(a11y ?: context, source = "broadcast")
    }

    private fun openSettings(context: Context, tab: Int) {
        context.startActivity(
            Intent(context, MainActivity::class.java).apply {
                putExtra("open_settings", true)
                putExtra("tab", tab)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        )
    }

    companion object {
        const val ACTION_TOGGLE_DICTATION = "com.umedjon.dictationtj.action.TOGGLE_DICTATION"
    }
}
