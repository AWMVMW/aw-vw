package org.aw.console.server

import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局域网 UDP 广播 Beacon，供被控端自动发现本机内嵌服务端。
 * 与电脑版 FastAPI 后端协议保持一致：固定 UDP 端口 18090，JSON 含 http / ws 端口。
 * 广播只携带地址，不携带连接密钥。
 */
object DiscoverBeacon {
    private const val DISCOVER_PORT = 18090
    private const val INTERVAL_MS = 3000L
    private const val TAG = "AWConsole"

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    @Synchronized
    fun start(httpPort: Int, wsPort: Int) {
        stop()
        running.set(true)
        thread = Thread {
            val payload = JSONObject()
                .put("p", "aw")
                .put("v", 1)
                .put("http", httpPort)
                .put("ws", wsPort)
                .put("name", "AW Console")
                .toString()
                .toByteArray(Charsets.UTF_8)
            val sock = DatagramSocket()
            try {
                sock.broadcast = true
                val broadcastAddr = InetAddress.getByName("255.255.255.255")
                while (running.get()) {
                    try {
                        sock.send(DatagramPacket(payload, payload.size, broadcastAddr, DISCOVER_PORT))
                    } catch (e: Exception) {
                        Log.d(TAG, "Beacon broadcast skipped: ${e.message}")
                    }
                    Thread.sleep(INTERVAL_MS)
                }
            } catch (e: Exception) {
                Log.e(TAG, "DiscoverBeacon thread failed", e)
            } finally {
                try { sock.close() } catch (_: Exception) {}
            }
        }.apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        thread?.let { runCatching { it.join(200) } }
        thread = null
    }
}
