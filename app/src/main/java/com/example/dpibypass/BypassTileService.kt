package com.example.dpibypass

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Плитка в шторке быстрых настроек: нажатие включает и выключает обход. */
class BypassTileService : TileService() {

    private val main = Handler(Looper.getMainLooper())
    private val onStatus: () -> Unit = { main.post { refresh() } }

    override fun onStartListening() {
        Status.addListener(onStatus)
        refresh()
    }

    override fun onStopListening() {
        Status.removeListener(onStatus)
    }

    override fun onClick() {
        when (Status.state) {
            State.OFF, State.ERROR -> start()
            State.SEARCHING, State.ON ->
                startService(Intent(this, BypassService::class.java).setAction(BypassService.ACTION_STOP))
            State.STOPPING -> Unit
        }
    }

    private fun start() {
        if (Apps.needsChoice(this)) {
            openApp()
            return
        }
        // Разрешение на VPN выдаётся один раз через окно в самом приложении
        if (VpnService.prepare(this) != null) {
            openApp()
            return
        }
        val i = Intent(this, BypassService::class.java).setAction(BypassService.ACTION_START)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (e: Exception) {
            openApp()
        }
    }

    @Suppress("DEPRECATION")
    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(i)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val on = Status.state == State.ON || Status.state == State.SEARCHING
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Обход YouTube"
        tile.updateTile()
    }
}
