package org.aw.agent

import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 下拉快捷设置里的被控端连接开关磁贴：
 *  - 已连接 / 连接中：磁贴高亮，点击断开；
 *  - 未连接：磁贴置灰，点击按已保存的地址与密钥发起连接；未配置时跳转到主界面填写。
 */
class ConnectionTileService : TileService() {

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action == ConnectionService.ACTION_STATE_CHANGED) refresh()
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        registerReceiverCompat()
        refresh()
    }

    override fun onStopListening() {
        super.onStopListening()
        unregisterReceiverCompat()
    }

    override fun onClick() {
        super.onClick()
        val connected = ConnectionService.isConnected
        val connecting = ConnectionService.isConnecting
        if (connected || connecting) {
            disconnect()
        } else {
            connectOrOpenSetup()
        }
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val connected = ConnectionService.isConnected
        val connecting = ConnectionService.isConnecting
        tile.state = if (connected || connecting) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val status = when {
            connected -> getString(R.string.status_connected)
            connecting -> getString(R.string.tile_connecting)
            else -> getString(R.string.status_disconnected)
        }
        tile.label = getString(R.string.tile_connection) + " · " + status
        tile.updateTile()
    }

    private fun disconnect() {
        val intent = Intent(this, ConnectionService::class.java).apply {
            action = ConnectionService.ACTION_DISCONNECT
        }
        startService(intent)
    }

    private fun connectOrOpenSetup() {
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        val url = prefs.getString("server_url", "")?.trim().orEmpty()
        val key = prefs.getString("connect_key", "")?.trim().orEmpty()
        val wsPort = prefs.getString("ws_port", "")?.toIntOrNull()?.takeIf { it in 1..65535 }

        if (url.isEmpty() || key.isEmpty()) {
            // 还没填地址/密钥，直接进主界面引导配置。
            val setup = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(setup)
            return
        }

        val intent = Intent(this, ConnectionService::class.java).apply {
            action = ConnectionService.ACTION_CONNECT
            putExtra(ConnectionService.EXTRA_SERVER_URL, url)
            putExtra(ConnectionService.EXTRA_CONNECT_KEY, key)
            if (wsPort != null) putExtra(ConnectionService.EXTRA_WS_PORT, wsPort)
            putExtra(ConnectionService.EXTRA_FORCE_RECONNECT, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun registerReceiverCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stateReceiver, IntentFilter(ConnectionService.ACTION_STATE_CHANGED),
                    RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(stateReceiver, IntentFilter(ConnectionService.ACTION_STATE_CHANGED))
            }
        }
    }

    private fun unregisterReceiverCompat() {
        runCatching { unregisterReceiver(stateReceiver) }
    }
}
