# AW 远程工作区

[English](README.en.md) | 简体中文

一套在**局域网内自建、自己托管**的安卓手机远程管控工具。在要被管理的手机上安装被控端后，用电脑浏览器或另一台手机连接，就能：

- 实时查看手机画面、远程点按 / 滑动 / 打字，声音同步回传；
- 推送文件、图片、视频、音乐到手机，并在手机上打开；
- 查看电量、存储、网络、已装应用，调节音量 / 亮度、震动、闪光灯等；
- 多台设备集中管理，支持扫码或局域网自动发现接入。

三部分组成，默认仅在局域网内通信：

- **AW Agent（被控端）**：装在被远程的安卓手机上，负责采集屏幕、执行操作、上报状态。
- **VW Server（独立服务端）**：Python FastAPI 后端，跑在电脑或服务器上，负责设备接入、指令转发与数据存储，自带网页控制面板。
- **AW Console（主控端）**：安卓控制 App，**内置一套本地服务端**（Kotlin / NanoHTTPD），默认启动本机内嵌服务即可直接管控；也可作为壳连接独立服务端，或直接用浏览器打开网页面板操作。

> 功能全貌与版本演进见 [CHANGELOG.md](CHANGELOG.md)。

## 架构

服务端能力有两套并行实现，对应两种部署形态：

**形态一：主控端内嵌服务端（`client/controller`，无需电脑后端）**

```
┌──────────────────────────────────────┐  /ws/device/{id}?key&token  ┌────────────────────┐
│  AW Console（主控端 App）              │ ◄─────────────────────────► │  Android 被控端     │
│  内嵌本地服务端 HTTP 18080 / WS 18081 │   设备独立 Token + 连接密钥    │  Kotlin / 前台服务  │
│  内嵌单文件面板 + 鉴权 / 账号 / 审计   │                              │                    │
└──────────────────────────────────────┘                              └────────────────────┘
```

**形态二：独立 Python 后端（`server/`）**

```
┌────────────────────┐  /ws/panel?token=   ┌─────────────────────┐  /ws/device/{id}?key&token  ┌────────────────────┐
│  Web 控制面板       │ ◄──────────────────► │  FastAPI 服务端       │ ◄─────────────────────────► │  Android 被控端     │
│  浏览器 (单文件页)  │   面板会话登录鉴权    │  HTTP + WS 共用 8000 │   设备独立 Token + 连接密钥    │  Kotlin / 前台服务  │
└────────────────────┘                      └─────────────────────┘                              └────────────────────┘
```

- 面板：浏览器或 Console 登录后凭会话 Token 连接 `/ws/panel`。
- 设备：安卓端凭连接密钥 + 设备独立 Token 连接 `/ws/device/{device_id}`。
- 两套后端的鉴权、账号、设备 Token、命令投递与审计语义对齐，面板与被控端可互通。

## 功能概览

- **设备接入**：连接密钥、设备独立 Token、扫码接入、局域网自动发现（UDP Beacon）、在线设备概览、断线重连。
- **远程控制与投屏**：回控手势、文字输入、剪贴板读写、投屏画面、声音回传、系统快捷动作。
- **系统控制与查询**：音量 / 亮度 / 铃声、闪光灯、震动、定位、电量 / 存储 / 网络 / 设备信息 / 已装应用。
- **文件与媒体推送**：音频播放与列表管理、图片、视频 / 文档 / 压缩包、网络链接、下载历史与去重。
- **账号与审计**：面板登录改密、凭据掩码、操作审计、历史登录设备、隐藏管理入口。
- **后台保活**：前台服务、开机拉起、电池 / 通知 / 自启动权限引导、低版本兼容。
- **界面与多语言**：三态主题、四色主色、简中 / English / 繁中、卡片式布局。
- **运维更新**：内置 OTA、运行日志与崩溃记录导出、资料导出。

> 受 Android 系统限制的能力（WiFi / 蓝牙开关、截屏、锁屏、解锁等）及规划中事项，详见 [CHANGELOG.md](CHANGELOG.md)「受系统限制的能力」「规划中 / 待补全」。

## 快速开始

### 形态一：主控端内嵌服务端（最简单，无需电脑后端）

> 该形态不依赖电脑后端，也没有独立配置文件或 `.env` 入口；内嵌服务端口固定为 18080（HTTP）/ 18081（WS），地址与密钥在被控端接入时填写。

1. 在另一台安卓手机上安装 **AW Console（主控端）**，打开后默认启动本机内嵌服务端。
2. 被控端与主控端连同一 WiFi，在被控端输入主控端地址（如 `http://192.168.1.100:18080`）与连接密钥，或扫码接入。
3. 在 Console 面板选择设备进行管控；按引导授予无障碍、悬浮窗等所需权限。

### 形态二：独立 Python 后端（`server/`）

```bash
cd server
pip install -r requirements.txt

# 可选：复制配置并修改连接密钥
cp .env.example .env

# 启动（HTTP + WebSocket 共用 8000 端口）
uvicorn app.main:app --host 0.0.0.0 --port 8000
```

- 面板地址：`http://localhost:8000`（8000 为电脑后端的 HTTP + WS 共用端口，非手机内嵌形态的 18080）
- 局域网访问：手机与电脑连同一 WiFi，用 `http://<本机 IPv4>:8000`（IP 用 `ipconfig` 查看）
- Windows 也可直接运行 `server/start-server.bat`。

### Android 客户端

#### 方式一：Android Studio 编译
1. 用 Android Studio 打开 `client/` 目录。
2. 同步 Gradle 项目（JDK 17）。
3. 连接安卓设备或启动模拟器，运行应用。

#### 方式二：命令行编译

```bash
cd client
# Windows: gradlew.bat assembleDebug
# Linux / macOS: ./gradlew assembleDebug
gradlew.bat assembleDebug
# APK 输出：app/build/outputs/apk/debug/app-debug.apk
```

> 构建需 JDK 17（Gradle 8.2）；`minSdk 22`（Android 5.1）、`compileSdk 34`。

### 配置连接

1. 确保被控端与主控端（或独立后端）在同一局域网。
2. 内嵌形态：启动 Console 即可，服务端监听本机 `18080`；独立后端：先启动 `server/` 服务端。
3. 在安卓被控端输入服务端地址（内嵌 `http://<主控端 IPv4>:18080`，独立后端 `http://<后端 IPv4>:8000`）与连接密钥，或扫码接入。
4. 连接后在面板选择设备进行控制；按引导授予无障碍、悬浮窗等所需权限。

## 安全说明

- **连接密钥**：设备端与面板端必须使用相同密钥才能建立 WebSocket 连接。两套形态出厂默认密钥均为 `AwAgent2026`，面板默认账号均为 `admin` / `12345678`，首登请立即改密。
- **独立 Python 后端（电脑 / 服务器，端口 8000）**：连接密钥、面板账号、端口、监听网卡等可在电脑 `server/.env`（或同名环境变量）覆盖，对应项为 `CONNECT_KEY`、`PANEL_ADMIN_USER`、`PANEL_ADMIN_PASSWORD`、`SERVER_PORT`、`SERVER_HOST`；改完重启服务生效。
- **内嵌主控端（手机 AW Console，端口 18080 / 18081）**：密钥、面板账号、端口为 App 出厂常量（见 `client/controller` 内 `ServerConfig.kt`），手机上不提供 `.env` 文件或环境变量入口，无法在手机内修改；如需更换须改源码并重新打包 APK。
- 密钥 / Token 无效时 WebSocket 连接被拒绝（close code 4001）。
- 面板使用会话登录 Token；设备使用独立 Token，凭据在界面默认掩码展示。
- 生产 / 公网部署前请修改默认密钥，并限制 CORS 来源。

## 项目结构

```
aw-vw/
├── server/                          # 独立服务端（Python FastAPI）
│   ├── app/
│   │   ├── main.py                  # 主入口 + 面板/设备 WebSocket
│   │   ├── auth.py                  # 会话 / 设备 Token / 密钥校验
│   │   ├── discover.py               # UDP 广播 Beacon 局域网发现
│   │   ├── storage.py               # SQLite 审计与命令记录
│   │   ├── apkmeta.py               # APK 版本号解析
│   │   ├── upload_dedupe.py         # 上传去重
│   │   ├── routers/                 # devices / commands / audio / files / images / status / ops
│   │   └── static/
│   │       └── index.html           # Web 控制面板（单文件）
│   ├── uploads/                    # 上传文件与 OTA 发布包
│   ├── .env.example                 # 配置模板
│   ├── requirements.txt
│   └── start-server.bat
├── client/                          # Android 端（Kotlin）
│   ├── app/                        # AW Agent 被控端
│   │   └── src/main/
│   │       ├── AndroidManifest.xml
│   │       ├── java/org/aw/agent/
│   │       └── res/                # 布局 / 图标 / 三语字符串 / XML 配置
│   ├── controller/                 # AW Console 主控端（WebView 壳 + 内嵌本地服务端）
│   │   └── src/main/
│   │       ├── java/org/aw/console/server/   # 内嵌本地服务端（HTTP 18080 / WS 18081，对齐 FastAPI 后端）
│   │       └── assets/index.html            # 内嵌单文件面板
│   ├── build.gradle
│   └── gradle/wrapper/
├── README.md
├── CHANGELOG.md
├── LICENSE
├── CONTRIBUTING.md
└── SECURITY.md
```

## 技术栈

- **独立服务端**：Python 3.10+，FastAPI 0.104，Uvicorn 0.24，WebSockets，psutil，qrcode，Pillow，python-dotenv，python-multipart。
- **主控端内嵌服务端**：Kotlin，NanoHTTPD 2.3.1，阻塞式 WebSocket，本地 SQLite 持久化。
- **前端**：原生 HTML / CSS / JavaScript（单文件面板）。
- **客户端**：Kotlin，AndroidX（AppCompat / MaterialComponents），OkHttp WebSocket，ZXing 扫码。

## 文档与许可

- [CHANGELOG.md](CHANGELOG.md)：功能特性与版本演进。
- [CONTRIBUTING.md](CONTRIBUTING.md)：开发环境、分支策略与提交规范。
- [SECURITY.md](SECURITY.md)：安全策略与漏洞报告渠道。
- 许可：[MIT](LICENSE)。
