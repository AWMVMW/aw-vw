package org.aw.console.server

import org.json.JSONArray

/** 可用命令目录，对齐 Python 后端 routers/commands.py 的静态列表。 */
object CommandCatalog {

    val commands: JSONArray by lazy {
        JSONArray(
            """
            [
              {"category":"system","command":"get_volume","name":"获取音量","description":"获取当前系统音量"},
              {"category":"system","command":"set_volume","name":"设置音量","description":"设置系统音量 (0-15)","params":{"level":"0-15"}},
              {"category":"system","command":"get_brightness","name":"获取亮度","description":"获取当前屏幕亮度"},
              {"category":"system","command":"set_brightness","name":"设置亮度","description":"设置屏幕亮度 (0-255)","params":{"level":"0-255"}},
              {"category":"system","command":"screenshot","name":"截屏","description":"截取设备屏幕（需授权）","limited":true},
              {"category":"system","command":"toggle_wifi","name":"切换WiFi","description":"开关WiFi（Android 10+ 受限）","limited":true},
              {"category":"system","command":"toggle_bluetooth","name":"切换蓝牙","description":"开关蓝牙"},
              {"category":"system","command":"toggle_flashlight","name":"切换闪光灯","description":"开关闪光灯"},
              {"category":"system","command":"lock_screen","name":"锁屏","description":"锁定设备（需设备管理员权限）","limited":true},
              {"category":"system","command":"unlock_screen","name":"解锁","description":"解锁设备（非 root 不可用）","limited":true},
              {"category":"system","command":"go_home","name":"返回桌面","description":"返回主屏幕"},
              {"category":"system","command":"go_back","name":"返回","description":"返回上一页（需 Activity 上下文）","limited":true},
              {"category":"system","command":"app_stop","name":"停止应用","description":"尝试停止后台进程（能力有限）","params":{"package":"应用包名"},"limited":true},
              {"category":"system","command":"app_launch","name":"启动应用","description":"启动指定应用","params":{"package":"应用包名"}},
              {"category":"notification","command":"show_toast","name":"Toast消息","description":"显示短暂提示","params":{"message":"提示内容","duration":"short/long"}},
              {"category":"notification","command":"show_dialog","name":"弹窗消息","description":"显示对话框","params":{"title":"标题","message":"内容"}},
              {"category":"notification","command":"show_notification","name":"通知栏消息","description":"在通知栏显示消息","params":{"title":"标题","message":"内容","priority":"high"}},
              {"category":"audio","command":"play_audio","name":"播放音频","description":"播放音频文件","params":{"url":"音频URL"}},
              {"category":"audio","command":"stop_audio","name":"停止播放","description":"停止当前音频播放"},
              {"category":"audio","command":"set_ringer_volume","name":"设置铃声音量","description":"设置铃声音量 (0-7)","params":{"level":"0-7"}},
              {"category":"info","command":"get_battery","name":"获取电量","description":"获取电池信息"},
              {"category":"info","command":"get_storage","name":"获取存储","description":"获取存储空间信息"},
              {"category":"info","command":"get_network","name":"获取网络","description":"获取网络信息"},
              {"category":"info","command":"get_device_info","name":"获取设备信息","description":"获取设备详细信息"},
              {"category":"info","command":"get_installed_apps","name":"获取已装应用","description":"获取已安装应用列表"}
            ]
            """.trimIndent()
        )
    }
}
