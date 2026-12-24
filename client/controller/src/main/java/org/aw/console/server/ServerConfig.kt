package org.aw.console.server

/**
 * 内嵌本地服务端常量。
 * 默认凭据 / 接入密钥与电脑版 FastAPI 后端保持一致，便于同一套面板与设备端对接。
 */
object ServerConfig {
    /** 本地 HTTP 监听端口（避开设备上可能常驻的 8000）。 */
    const val HTTP_PORT = 18080

    /** 本地 WebSocket 监听端口（与 HTTP 分离，避免同端口冲突）。 */
    const val WS_PORT = 18081

    /** 本地 HTTP + WebSocket 默认监听端口（兼容旧调用）。 */
    const val DEFAULT_PORT = HTTP_PORT

    /** 面板出厂初始账号。 */
    const val PANEL_ADMIN_USER = "admin"

    /** 面板出厂初始密码。 */
    const val PANEL_ADMIN_PASSWORD = "12345678"

    /** 设备端全局注册密钥（旧版 App legacy 接入用）。 */
    const val CONNECT_KEY = "AwAgent2026"

    /** 会话有效期（小时）。 */
    const val SESSION_HOURS = 12L

    /** 密码哈希 PBKDF2 轮数，对齐 Python 后端 _PBKDF2_ROUNDS。 */
    const val PBKDF2_ROUNDS = 120_000

    /** 预设头像（emoji），对齐 Python 后端 DEFAULT_AVATARS。 */
    val PRESET_AVATARS = listOf(
        "🦊", "🐼", "🐯", "🐧", "🦉", "🐬", "🚀", "🛠️", "🌙", "🐨", "🦄", "🌵"
    )

    /** 头像 data URL 上限（约 1MB 原图）。 */
    const val MAX_AVATAR_LEN = 1_400_000

    /** 本地服务端口配置持久化（SharedPreferences）。 */
    const val PREFS_NAME = "aw_console_server"
    const val KEY_HTTP_PORT = "http_port"
    const val KEY_WS_PORT = "ws_port"
}
