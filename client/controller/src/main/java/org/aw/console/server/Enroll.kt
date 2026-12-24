package org.aw.console.server

import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.text.Regex

/**
 * 接入二维码基址与深链负载构造，对齐后端 ops.py 的 _http_base / _enroll_payload / _console_payload。
 * 内嵌场景面板经 127.0.0.1 打开，下发给手机的回环地址需改写为主控本机局域网 IP。
 */
object Enroll {

    private val LOOPBACK = Regex("""(?i)^https?://(?:127\.0\.0\.1|localhost|0\.0\.0\.0)(?::\d{1,5})?""")

    private val LOOPBACK_URL_RE = Regex("""(?i)^https?://(?:127\.0\.0\.1|localhost|0\.0\.0\.0)(?::\d{1,5})?(/.*)?$""")

    /**
     * 递归把命令/参数里的回环地址 URL 改写成局域网基址，避免被控设备拿到 127.0.0.1 后无法下载，
     * 对齐后端 main.py 的 _rewrite_local_url。
     */
    fun rewriteLocalUrl(value: Any?, lanBase: String): Any? = when (value) {
        is String -> {
            val m = LOOPBACK_URL_RE.matchEntire(value.trim())
            if (m == null) value
            else lanBase.trimEnd('/') + (m.groups[1]?.value ?: "/")
        }
        is JSONObject -> {
            val out = JSONObject()
            val keys = value.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out.put(k, rewriteLocalUrl(value.get(k), lanBase))
            }
            out
        }
        is JSONArray -> {
            val out = JSONArray()
            for (i in 0 until value.length()) out.put(rewriteLocalUrl(value.get(i), lanBase))
            out
        }
        else -> value
    }

    fun httpBase(hostOverride: String?, httpPort: Int = ServerConfig.HTTP_PORT): String {
        var raw = (hostOverride ?: "").trim()
        if (raw.isEmpty()) {
            raw = "http://127.0.0.1:$httpPort"
        } else if (!raw.startsWith("http", ignoreCase = true)) {
            raw = "http://$raw"
        }
        var base = raw.trimEnd('/')
        if (LOOPBACK.matches(base)) {
            base = "http://${lanIp()}:$httpPort"
        }
        return base
    }

    /** 被控端深链：含服务端地址、共享密钥、自动连接、WS 独立端口（缺省同端口向后兼容）。 */
    fun enrollPayload(base: String, wsPort: Int = ServerConfig.WS_PORT): String {
        val query = urlEncode(mapOf(
            "server" to base,
            "key" to ServerConfig.CONNECT_KEY,
            "wsport" to wsPort.toString(),
            "autoconnect" to "1",
        ))
        return "awconnect://connect?$query"
    }

    /** 主控端深链：只带服务端地址，不含密钥。 */
    fun consolePayload(base: String): String {
        val query = urlEncode(mapOf("server" to base))
        return "awconsole://connect?$query"
    }

    /** 探测本机对外局域网 IP（不实际发包），失败回环 127.0.0.1。 */
    fun lanIp(): String {
        return try {
            val socket = DatagramSocket()
            try {
                socket.connect(InetAddress.getByName("8.8.8.8"), 80)
                socket.localAddress?.hostAddress ?: "127.0.0.1"
            } finally {
                socket.close()
            }
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    private fun urlEncode(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${enc(k)}=${enc(v)}"
        }

    private fun enc(s: String): String =
        URLEncoder.encode(s, StandardCharsets.UTF_8.name())
}
