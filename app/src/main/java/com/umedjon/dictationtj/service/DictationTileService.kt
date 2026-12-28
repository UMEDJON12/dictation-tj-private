package com.umedjon.dictationtj.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class DictationTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        DictationController.toggleDictation(this)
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
