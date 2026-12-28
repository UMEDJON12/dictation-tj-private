package com.umedjon.dictationtj

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.tinyasr.TinyAsrModels
import com.umedjon.dictationtj.updates.UpdateScheduler
import com.umedjon.dictationtj.updates.Updates
import com.umedjon.dictationtj.util.TtsHelper

object NotificationChannels {
    const val DICTATION = "dictation_channel"
    const val UPDATES = "updates_channel"

    fun ensure(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(DICTATION) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    DICTATION,
                    context.getString(R.string.notif_channel_dictation),
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setSound(null, null); enableVibration(false) }
            )
        }
        if (nm.getNotificationChannel(UPDATES) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    UPDATES,
                    context.getString(R.string.notif_channel_updates),
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setSound(null, null); enableVibration(false) }
            )
        }
    }
}

class DictationApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensure(this)
        PrefsStore.init(this)
        TtsHelper.init(this)
        TinyAsrModels.init(this)
        Updates.initialize(this)
        UpdateScheduler.schedule(this)
    }
}
