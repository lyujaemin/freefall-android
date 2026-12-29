package com.freefall.android.android

import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.freefall.android.FreefallController

/**
 * Android Quick Settings Tile:
 * - If Freefall is actively running a task, tapping the tile immediately stops it.
 * - If the floating companion is active, opens the floating Command Box over the current app.
 * - Otherwise starts the Freefall floating companion service.
 */
class FreefallQuickSettingsTile : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val controller = FreefallController.instanceOrNull()
        if (controller != null && controller.isWorkingOrConfirming()) {
            controller.stopAll("Stopped from Quick Settings")
        } else if (FreefallOverlayService.isRunning.value) {
            val intent = Intent(this, FreefallOverlayService::class.java)
                .setAction(FreefallOverlayService.ACTION_TOGGLE_COMMAND_BOX)
            startService(intent)
        } else if (Settings.canDrawOverlays(this)) {
            FreefallOverlayService.start(this)
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val running = FreefallOverlayService.isRunning.value
        val activeTask = FreefallController.instanceOrNull()?.isWorkingOrConfirming() == true
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (activeTask) "Stop Freefall" else "Freefall"
        tile.updateTile()
    }
}
