package io.dong.sidecargp

import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** 下拉快捷开关：一键启停代理（重启手机后也能从通知栏直接恢复）。 */
class ProxyTile : TileService() {
    override fun onStartListening() {
        val t = qsTile ?: return
        t.state = if (ProxyService.serviceRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "SidecarGo"
        t.icon = Icon.createWithResource(this, android.R.drawable.sym_def_app_icon)
        t.updateTile()
    }

    override fun onClick() {
        if (ProxyService.serviceRunning) {
            stopService(Intent(this, ProxyService::class.java))
        } else {
            startForegroundService(Intent(this, ProxyService::class.java))
        }
        val t = qsTile ?: return
        t.state = if (ProxyService.serviceRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.updateTile()
    }
}
