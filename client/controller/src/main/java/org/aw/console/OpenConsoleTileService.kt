package org.aw.console

import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import org.aw.console.server.LocalServerManager
import org.aw.console.server.LocalServerService

/**
 * 下拉快捷设置里的主控端磁贴：点击直接打开主控面板，同时确保内嵌服务端已拉起；
 * 高亮表示内嵌服务正在运行，置灰表示尚未启动。
 */
class OpenConsoleTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        // 先拉起内嵌服务，再打开面板界面。
        ContextCompat.startForegroundService(
            this, Intent(this, LocalServerService::class.java)
        )
        val panel = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(panel)
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val running = LocalServerManager.get().isRunning
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val status = if (running) getString(R.string.tile_server_running)
        else getString(R.string.tile_server_stopped)
        tile.label = getString(R.string.tile_console) + " · " + status
        tile.updateTile()
    }
}
