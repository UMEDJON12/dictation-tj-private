package com.umedjon.dictationtj.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.umedjon.dictationtj.MainActivity
import com.umedjon.dictationtj.NotificationChannels
import com.umedjon.dictationtj.R

/**
 * Dedicated microphone foreground service so dictation starts reliably on Android 14–16
 * from gestures, Quick Settings tile, Voice IME, or Accessibility button — even when
 * AccessibilityService is disabled.
 */
class DictationForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                DictationController.stopRecording()
                stopSelfClean()
                return START_NOT_STICKY
            }
            ACTION_CLEAR -> {
                stopSelfClean()
                return START_NOT_STICKY
            }
            else -> {
                val text = intent?.getStringExtra(EXTRA_TEXT)
                    ?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.notif_recording)
                val ok = promoteForeground(text)
                if (!ok) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
        }
    }

    private fun promoteForeground(text: String): Boolean {
        NotificationChannels.ensure(this)
        val openIntent = PendingIntent.getActivity(
            this,
            21,
            Intent(this, MainActivity::class.java)
                .putExtra("open_settings", true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            22,
            Intent(this, DictationForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif: Notification = NotificationCompat.Builder(this, NotificationChannels.DICTATION)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stat_cancel, getString(R.string.action_stop), stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
        return runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
            running = true
            true
        }.getOrElse {
            running = false
            false
        }
    }

    private fun stopSelfClean() {
        running = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.umedjon.dictationtj.action.FGS_START"
        const val ACTION_STOP = "com.umedjon.dictationtj.action.FGS_STOP"
        const val ACTION_CLEAR = "com.umedjon.dictationtj.action.FGS_CLEAR"
        const val EXTRA_TEXT = "text"
        const val NOTIF_ID = 45

        @Volatile
        var running: Boolean = false
            private set

        fun start(context: Context, text: String): Boolean {
            val app = context.applicationContext
            val intent = Intent(app, DictationForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TEXT, text)
            return runCatching {
                ContextCompat.startForegroundService(app, intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            if (!running) return
            val app = context.applicationContext
            runCatching {
                app.stopService(Intent(app, DictationForegroundService::class.java))
            }
            running = false
        }
    }
}
