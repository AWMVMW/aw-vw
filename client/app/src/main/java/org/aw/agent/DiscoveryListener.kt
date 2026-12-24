package org.aw.agent

import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * 局域网自动发现：监听固定 UDP 端口，接收服务端（电脑版 / 手机主控内嵌端）周期广播的 Beacon。
 * 只缓存地址与端口，连接密钥仍由扫码或手动输入下发。
 */
object DiscoveryListener {
    private const val DISCOVER_PORT = 18090
    private const val TAG = "AWAgent"
    private const val STALE_MS = 15_000L

    data class DiscoveredService(
        val host: String,
        val httpPort: Int,
        val wsPort: Int,
        val name: String,
        val lastSeen: Long,
    )

    private val services = LinkedHashMap<String, DiscoveredService>()
    private val lock = Any()

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        running = true
        Thread {
            val socket = runCatching {
                DatagramSocket(DISCOVER_PORT).apply {
                    reuseAddress = true
                    broadcast = true
                }
            }.getOrElse {
                Log.e(TAG, "DiscoveryListener bind $DISCOVER_PORT failed", it)
                running = false
                return@Thread
            }
            val buffer = ByteArray(1024)
            while (running) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: Exception) {
                    if (!running) break
                    continue
                }
                val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                ingest(packet.address?.hostAddress, raw)
            }
            runCatching { socket.close() }
        }.apply { isDaemon = true; start() }
    }

    private fun ingest(host: String?, raw: String) {
        if (host.isNullOrEmpty()) return
        runCatching {
            val obj = JSONObject(raw)
            if (obj.optString("p") != "aw") return
            val http = obj.optInt("http", 0)
            if (http !in 1..65535) return
            val ws = obj.optInt("ws", http)
            val name = obj.optString("name", "AW Console")
            val key = "$host:$http"
            val service = DiscoveredService(host, http, ws, name, System.currentTimeMillis())
            synchronized(lock) { services[key] = service }
        }
    }

    /** 返回最近仍在广播的服务，按主机名排序。 */
    fun snapshot(): List<DiscoveredService> {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            services.entries.removeIf { now - it.value.lastSeen > STALE_MS }
            return services.values.sortedBy { it.host }.toList()
        }
    }
}
