package org.aw.agent

import java.net.URLEncoder

/**
 * 服务器地址解析工具。
 *
 * 用户可能输入：
 *   192.168.x.x:8000
 *   http://192.168.x.x:8000
 *   ws://192.168.x.x:8000/
 *   ws：//192.168.x.x:8000（中文标点）
 * 这里统一提取 host:port，避免简单拼接协议头时出现 host="ws" 之类的畸形 URL。
 */
object ServerConfig {

    data class Endpoint(val host: String, val port: Int, val wsPort: Int = port)

    private const val DEFAULT_PORT = 8000

    /** 只迁移旧版本首次安装时写入的本机回环默认值（旧 8000 / 内嵌 18080、18081），避免误伤 adb reverse 等自定义配置。 */
    fun isLegacyLoopbackDefault(rawInput: String?): Boolean {
        val url = rawInput?.trim().orEmpty().trimEnd('/')
        val m = Regex("""(?i)^(?:ws|http)s?://(127\.0\.0\.1|localhost|0\.0\.0\.0):(\d{1,5})/?$""").matchEntire(url)
            ?: return false
        val port = m.groupValues[2].toIntOrNull() ?: return false
        return port == 8000 || port == 18080 || port == 18081
    }

    private val HOST_PORT_REGEX = Regex(
        """(?i)(\d{1,3}(?:\.\d{1,3}){3}|localhost|[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])+))(?::(\d{1,5}))?"""
    )

    fun parse(rawInput: String?, wsPort: Int? = null): Endpoint {
        if (rawInput.isNullOrBlank()) {
            throw IllegalArgumentException("地址为空")
        }

        // 兼容中文标点、误输入空格
        val cleaned = rawInput.trim()
            .replace("：", ":")
            .replace("／", "/")
            .replace(" ", "")

        val match = HOST_PORT_REGEX.find(cleaned)
            ?: throw IllegalArgumentException("未找到有效的 IP 地址或域名")

        val host = match.groupValues[1]
        val portText = match.groupValues[2]
        val port = portText.toIntOrNull() ?: DEFAULT_PORT

        if (host.matches(Regex("""\d+(\.\d+){3}"""))) {
            val validIpv4 = host.split(".").all { part ->
                val n = part.toIntOrNull()
                n != null && n in 0..255
            }
            if (!validIpv4) {
                throw IllegalArgumentException("IP 地址格式不正确")
            }
        }

        if (port !in 1..65535) {
            throw IllegalArgumentException("端口必须在 1-65535 之间")
        }

        val ws = wsPort?.takeIf { it in 1..65535 } ?: port
        return Endpoint(host, port, ws)
    }

    fun normalizeBaseUrl(rawInput: String?): String {
        val endpoint = parse(rawInput)
        return "ws://${endpoint.host}:${endpoint.port}"
    }

    fun panelUrl(rawInput: String?): String {
        val endpoint = parse(rawInput)
        return "http://${endpoint.host}:${endpoint.port}"
    }

    fun deviceWsUrl(rawInput: String?, deviceId: String, key: String, wsPort: Int? = null): String {
        val endpoint = parse(rawInput, wsPort)
        val encodedDeviceId = URLEncoder.encode(deviceId, "UTF-8")
        val encodedKey = URLEncoder.encode(key, "UTF-8")
        return "ws://${endpoint.host}:${endpoint.wsPort}/ws/device/$encodedDeviceId?key=$encodedKey"
    }

    /** 优先用设备独立 Token；同时附带全局密钥作为兜底，旧 token 在新服务端失效时可回退 legacy 接入。 */
    fun deviceWsUrlAuth(rawInput: String?, deviceId: String, key: String, token: String, wsPort: Int? = null): String {
        if (token.isBlank()) return deviceWsUrl(rawInput, deviceId, key, wsPort)
        val endpoint = parse(rawInput, wsPort)
        val encodedDeviceId = URLEncoder.encode(deviceId, "UTF-8")
        val query = mutableListOf<String>()
        query += "token=" + URLEncoder.encode(token, "UTF-8")
        if (key.isNotBlank()) query += "key=" + URLEncoder.encode(key, "UTF-8")
        return "ws://${endpoint.host}:${endpoint.wsPort}/ws/device/$encodedDeviceId?${query.joinToString("&")}"
    }
}
