package org.aw.console.server

import org.json.JSONObject
import java.util.Collections
import java.util.LinkedHashMap
import java.util.LinkedHashSet

/**
 * 本地服务端连接中枢：维护面板连接、设备连接与设备档案缓存。
 * 连接对象为弱类型（具体传输层由 BlockingWsServer 持有），状态语义对齐 Python 后端
 * main.py 的 active_connections / panel_connections / device_info。
 */
class Hub {

    /** 已连接的控制面板连接对象。 */
    val panels: MutableSet<Any> = Collections.synchronizedSet(LinkedHashSet())

    /** 设备连接对象：device_id -> socket。 */
    val devices: MutableMap<String, Any> = Collections.synchronizedMap(LinkedHashMap())

    /** 设备档案缓存（在线状态以实际连接为准）。 */
    val deviceInfo: MutableMap<String, JSONObject> = Collections.synchronizedMap(LinkedHashMap())

    /** 命令结果缓存：command_id -> 结果。 */
    val commandResults: MutableMap<String, JSONObject> = Collections.synchronizedMap(LinkedHashMap())

    fun onlineDeviceIds(): List<String> = synchronized(devices) { devices.keys.toList() }

    fun removePanel(socket: Any) {
        panels.remove(socket)
    }

    fun removeDevice(deviceId: String) {
        devices.remove(deviceId)
    }
}
