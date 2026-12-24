package org.aw.console.server

import android.content.Context
import android.util.Log
import java.net.ServerSocket

/**
 * 本地服务端单例：持有鉴权存储、连接中枢与 HTTP / WebSocket 服务，
 * 供前台 Service 与 MainActivity 共用。
 */
class LocalServerManager private constructor() {

    val hub = Hub()

    private var auth: AuthStore? = null
    private var storage: Storage? = null
    private var http: LocalHttpServer? = null
    private var ws: BlockingWsServer? = null

    /** 服务正在后台线程启动中，避免重复 onStartCommand 并发起两个实例自撞端口。 */
    @Volatile
    private var starting = false

    /** 实际监听的 HTTP / WS 端口（占用回退后可能与配置值不同）。 */
    var port: Int = ServerConfig.DEFAULT_PORT
        private set

    var wsPort: Int = ServerConfig.WS_PORT
        private set

    val isRunning: Boolean get() = http != null

    @Synchronized
    fun start(context: Context, httpPort: Int = 0, wsPort: Int = 0) {
        if (http != null || starting) return
        starting = true
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(ServerConfig.PREFS_NAME, Context.MODE_PRIVATE)
        val cfgHttp = httpPort.takeIf { it in 1..65535 }
            ?: prefs.getInt(ServerConfig.KEY_HTTP_PORT, ServerConfig.HTTP_PORT)
        val cfgWs = wsPort.takeIf { it in 1..65535 }
            ?: prefs.getInt(ServerConfig.KEY_WS_PORT, ServerConfig.WS_PORT)

        val actualHttp = findFreePort(cfgHttp)
        // HTTP 端口被占用而回退时，WS 跟随其后找可用端口，避免再撞同一占用者。
        val actualWs = if (actualHttp == cfgHttp) findFreePort(cfgWs) else findFreePort(actualHttp + 1)
        this.port = actualHttp
        this.wsPort = actualWs
        Log.d("AWConsole", "Manager.start cfg http=$cfgHttp ws=$cfgWs actual http=$actualHttp ws=$actualWs")

        Thread {
            try {
                val store = AuthStore(app).also { it.initDefaultAccount() }
                val storage = Storage(app)
                auth = store
                this.storage = storage

                // 恢复持久化的设备档案（在线状态仍以实际 WebSocket 连接为准）。
                val cached = storage.loadDeviceInfoCache()
                synchronized(hub.deviceInfo) {
                    val keys = cached.keys()
                    while (keys.hasNext()) {
                        val id = keys.next()
                        hub.deviceInfo.put(id, cached.getJSONObject(id))
                    }
                }

                val fileStore = FileStore(app)
                val otaStore = OtaStore(app)
                val httpServer = LocalHttpServer(app, actualHttp, hub, store, storage, fileStore, otaStore, actualWs)
                httpServer.start()
                http = httpServer
                Log.d("AWConsole", "HTTP started on $actualHttp")

                val wsServer = BlockingWsServer(actualWs, hub, store, storage)
                wsServer.start()
                ws = wsServer
                Log.d("AWConsole", "WS started on $actualWs")

                // 周期广播 Beacon，供被控端在局域网自动发现本机
                DiscoverBeacon.start(actualHttp, actualWs)
            } catch (e: Exception) {
                Log.e("AWConsole", "Manager.start failed", e)
                stop()
            } finally {
                starting = false
            }
        }.start()
    }

    /** 从配置端口起逐个探测可用端口；均不可用时由系统分配临时端口。 */
    private fun findFreePort(preferred: Int): Int {
        var p = preferred
        repeat(20) {
            if (bindTest(p)) return p
            p++
        }
        return ServerSocket(0).use { it.localPort }
    }

    private fun bindTest(port: Int): Boolean =
        runCatching { ServerSocket(port).apply { reuseAddress = true }.use { true } }
            .getOrElse { false }

    @Synchronized
    fun stop() {
        DiscoverBeacon.stop()
        try { http?.stop() } catch (_: Exception) {}
        try { ws?.stop() } catch (_: Exception) {}
        http = null
        ws = null
    }

    companion object {
        @Volatile
        private var instance: LocalServerManager? = null

        fun get(): LocalServerManager =
            instance ?: synchronized(this) {
                instance ?: LocalServerManager().also { instance = it }
            }
    }
}
