package com.umedjon.dictationtj.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.umedjon.dictationtj.DictateActivity
import com.umedjon.dictationtj.MainActivity

class DictationTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val preflight = if (DictationController.state.value == DictationUiState.IDLE) {
            DictationController.launchPreflightError()
        } else {
            null
        }
        if (!hasMic || preflight != null) {
            val target = if (!hasMic) {
                Intent(this, DictateActivity::class.java)
            } else {
                Intent(this, MainActivity::class.java)
                    .putExtra("open_settings", true)
                    .putExtra("tab", preflight!!.second)
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(
                    this,
                    31,
                    target,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(target)
            }
            return
        }
        DictationController.toggleDictation(this, source = "tile")
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.state = when (DictationController.state.value) {
            DictationUiState.RECORDING -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.updateTile()
    }
}
