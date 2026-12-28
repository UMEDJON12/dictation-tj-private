package com.umedjon.dictationtj

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.service.DictationController
import com.umedjon.dictationtj.service.DictationUiState
import com.umedjon.dictationtj.util.TtsHelper

/**
 * Transparent single-tap launcher activity for Jieshuo gestures, app shortcuts, and launchers.
 * Starts the microphone foreground service before finishing so Android 14–16 never blocks mic
 * access, and redirects to MainActivity with spoken guidance if a prerequisite is missing.
 */
class DictateActivity : Activity() {
    private var waitingPermission = false
    private var finishScheduled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransition(open = true)
        handleTrigger("gesture")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!waitingPermission) {
            finishScheduled = false
            handleTrigger("gesture")
        }
    }

    private fun handleTrigger(source: String) {
        val act = intent?.action.orEmpty()
        val cats = intent?.categories?.joinToString(",").orEmpty()
        val ref = runCatching { referrer?.host.orEmpty() }.getOrDefault("")
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            waitingPermission = true
            PrefsStore.saveLaunchInfo(source, "нет разрешения микрофона (act=${act.ifEmpty { "null" }} ref=${ref.ifEmpty { "-" }})")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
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
        }

        DictationController.toggleDictation(this, source = source)
        scheduleSafeFinish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        waitingPermission = false
        if (requestCode == REQ_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            handleTrigger("gesture_after_perm")
        } else {
            val msg = "Нужно разрешение на микрофон для Диктовки TJ"
            PrefsStore.saveLaunchInfo("gesture", "нет разрешения на микрофон")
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
        }
    }

    private fun scheduleSafeFinish() {
        if (finishScheduled) return
        finishScheduled = true
        // Wait briefly after startForegroundService() so Android 16 accepts mic FGS eligibility without visible flicker.
        window.decorView.postDelayed({ finishNoAnim() }, 40L)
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

    companion object {
        private const val REQ_MIC = 101
    }
}
