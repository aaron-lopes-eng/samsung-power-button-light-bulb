package com.aaronlopes.sidebuttonbulb.assistant

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.aaronlopes.sidebuttonbulb.data.BulbConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Optional Quick Settings tile to toggle the Elgin bulb from the notification shade
 * or lock screen Quick Settings panel.
 */
class BulbTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val configured = BulbConfigStore(this).load().isConfigured()
        qsTile?.apply {
            state = if (configured) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
            subtitle = if (configured) "Tap to toggle" else "Not configured"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        qsTile?.apply {
            subtitle = "Toggling..."
            updateTile()
        }
        val appContext = applicationContext
        BulbToggleController.appScope.launch {
            val result = BulbToggleController.toggleConfiguredBulb(appContext, "Quick Tile")
            withContext(Dispatchers.Main) {
                qsTile?.apply {
                    result.onSuccess { res ->
                        state = if (res.newState) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                        subtitle = if (res.newState) "On" else "Off"
                    }.onFailure {
                        state = Tile.STATE_INACTIVE
                        subtitle = "Failed"
                    }
                    updateTile()
                }
            }
        }
    }
}
