# 品牌与模块拆分规范（AW / VW）

> 状态：**名称与前缀已定稿（2026-12-24）**；短名、包名、目录名、安装名均不带 M，字母 M（Management）只保留在正式全称里。
> 已拍板：被控端 **AW Agent**、操控端 **AW Console**、独立服务端 **VW Server**；安卓包名前缀 `org.aw.*`；Web 台继续内嵌服务端静态目录，暂不拆 `vw-web`。
> **内嵌服务端归属**：`client/controller` 内的 Kotlin 本地服务端（NanoHTTPD + 阻塞 WS，HTTP 18080 / WS 18081）是 AW Console 的内置模块，不单独起产品名；其鉴权、账号、设备 Token、命令投递与审计语义对齐 `server/` Python 后端。
> 关联任务：#70 品牌与包名重塑、#124 多设备聚合（独立控制端）。

## 一、组件对照（现状 → 目标）

当前仓库三个可运行组件，目标归入 AW / VW 家族：

| 现状路径 | 组件职责 | 目标目录（远期） | 目标标识 | 短名 | 全称（正式名） |
| --- | --- | --- | --- | --- | --- |
| `client/app/` | 安卓被控代理：屏幕采集、输入注入、文件传输、OTA、状态上报、保活 | `apps/aw-agent/` | applicationId `org.aw.agent` | AW Agent | Agent Workbench Management |
| `client/controller/` | 安卓控制端（WebView 壳 + 内嵌本地服务端）：登录、设备墙、投屏遥控、命令下发，内嵌鉴权 / 账号 / 设备 Token / 审计 / WS | `apps/aw-console/` | applicationId `org.aw.console` | AW Console | Access Workbench Management |
| `server/app/`（Python） | FastAPI 服务端：设备注册、会话、鉴权、WebSocket 事件、文件/OTA、审计 | `apps/vw-server/` | Python 包名远期 `vw_server` | VW Server | Virtual Workbench Management |
| `server/app/static/` | 单文件 Web 控制台 | `apps/vw-web/`（可选） | — | VW Web | Virtual Workbench Web |

> 说明：
> - **Agent** 指被控设备代理；**Console** 指人用来操控设备的控制台，二者同属 AW 家族但职责相反，命名上不要混用。
> - **Virtual** 指「多设备远程工作区」，不是云桌面 / VDI。
> - Web 台目前是内嵌在服务端静态目录的单文件；是否独立成 `vw-web` 模块，待部署形态确定后再拆。

## 二、命名规则

### 2.1 显示名
- 界面、安装名与日常代码只用短名：**AW Agent**、**AW Console**、**VW Server**。
- 全称（Agent / Access / Virtual Workbench Management）只出现在 README、仓库标题、发布说明等正式位置，不在 UI 反复展开。
- M（Management）不进短名、不进包名、不进目录名。

### 2.2 标识表

| 类别 | 取值 |
| --- | --- |
| 安卓被控端 applicationId / namespace | `org.aw.agent` |
| 安卓控制端 applicationId / namespace | `org.aw.console` |
| Python 服务端包名（远期） | `vw_server`（本轮仍为 `app`） |
| 内嵌服务端框架 / 端口 | Kotlin + NanoHTTPD 2.3.1，HTTP 18080 / WS 18081（归 AW Console，不独立命名） |
| Docker 镜像（远期） | `vw/server` |
| 服务名 / 进程名（远期） | `vw-server` |
| 协议文档标题 | `AW Agent ↔ VW Server Protocol` |
| 仓库根目录（远期） | `aw-vw` |
| 相册 / 下载目录名（驼峰） | `AwAgent` |
| 产物文件名前缀（连字符） | `aw-agent`（APK）、`VW-导出`（导出包） |

### 2.3 约束
- 不要用 `Android Worker` 这类词：未来可能支持 Windows / Linux 设备，避免把生态锁死在安卓。
- 非商用开源阶段，`org.aw` 只是反向域名风格的应用 ID，不代表已持有 `aw.org`；商业化或上架前需重新核验商标与域名。
- 内部功能模块名（control / wall / sync / ota 等）保留原内部命名；服务类名统一使用 `Aw` 前缀（如 `AwAgentApp`、`AwAccessibilityService`、`AwDeviceAdminReceiver`），类名不携带旧品牌词 RemoteManager / Remote。

## 三、目标仓库结构（方案）

```
aw-vw/
├── apps/
│   ├── aw-agent/        # 原 client/app，安卓被控端
│   ├── aw-console/      # 原 client/controller，安卓控制端（含内嵌本地服务端）
│   ├── vw-server/       # 原 server，独立 Python FastAPI 后端
│   └── vw-web/         # 原 server/app/static，Web 台（暂可内嵌）
├── packages/
│   ├── proto/           # AW ↔ VW 通信协议定义
│   └── shared/          # 公共类型、错误码、常量
├── docs/
│   ├── architecture.md
│   ├── protocol.md
│   ├── api.md
│   ├── deploy.md
│   ├── contributing.md
│   └── permissions.md
└── README.md
```

## 四、当前进度（2026-12-24）

### 已完成（阶段 1 + 阶段 4）
- **安卓被控端**：`namespace` / `applicationId` → `org.aw.agent`；Kotlin 包目录迁到 `org/aw/agent/`；显示名 **AW Agent**；主题、相册目录、下载前缀、User-Agent、通知与引导文案统一为 AW 口径。
- **安卓控制端**：`namespace` / `applicationId` → `org.aw.console`；包目录 `org/aw/console/`；显示名 **AW Console**。
- **服务端 Python**：FastAPI title、启动打印、邮件主题、导出包描述、导出 zip 名、邮件发件人显示名统一为 VW 口径；OTA APK 文件名前缀改为 `aw-agent-`。
- **Web 面板**：标题、相册目录提示、扫码说明、三语 i18n 字典、导出文件名统一为 AW / VW 口径。
- **根文档**：README、CONTRIBUTING、CHANGELOG 标题与描述对齐新品牌；Gradle `rootProject.name` → `aw-vw`。
- 两端 `assembleDebug` 编译通过。

### 未完成（阶段 2 / 阶段 3，本轮明确不做）
- **目录迁移**：`client/` 拆为 `apps/aw-agent`、`apps/aw-console`；`server/` 迁为 `apps/vw-server`。
- **Python 包改名**：`app` → `vw_server`，替换全部 `from app.` / `import app.` 与启动脚本、`.venv`、IDE 配置；静态资源目录跟随迁移。

### 凭据与标识（#144 / #145 已落地）
- 连接密钥：两套形态出厂统一为 `AwAgent2026`。独立 Python 后端可在电脑 `.env` 的 `CONNECT_KEY` 覆盖；内嵌主控端写死在 `ServerConfig.kt`，手机上不提供 `.env` / 环境变量入口，如需更换须改源码重新打包。
- 深链 scheme：`awconnect`。
- 反馈邮箱：`awmvmw@gmail.com`（保留不变）。
- 变更密钥 / scheme 会导致存量设备握手失效，需卸载重装 / 重新扫码注册。

## 五、分步迁移建议（低风险优先，建议在 git 分支进行）

### 阶段 1：轻量改名（不挪目录）—— 已完成
- 改两个安卓模块的 `applicationId` / `namespace` 与显示名；Kotlin 包目录与 `package` 声明批量迁移。
- 风险：`applicationId` 变更后视为新应用，旧版本无法覆盖安装，需先卸载旧版；被控端本地设置与设备 Token 会被清除，重新扫码/注册一次。

### 阶段 2：目录迁移（待做）
- `client/` 拆为 `apps/aw-agent`、`apps/aw-console`；`server/` 迁为 `apps/vw-server`。
- 同步调整 Gradle 工程路径、`settings.gradle`、启动脚本、`.gitignore`、文档链接；用 `git mv` 移动以保留 blame。

### 阶段 3：Python 包改名（待做）
- `app` → `vw_server`，替换全部 `from app.` / `import app.` 与启动脚本、`.venv`、IDE 配置；静态资源目录跟随迁移。

### 阶段 4：文案与品牌统一 —— 已完成
- README / CHANGELOG / 资源字符串 / HTML 标题 / 协议文档中的产品名与全称统一；许可证头部按需更新。

## 六、风险与注意事项

- **包名变更 ≠ 改图标**：两台已装机（一加 12 `1d7cb2d3`、三星 Note10+ `RFCMB00AW8L`）上的旧被控端需卸载重装，Token/设置清空。
- **Python 包改名**要同步：`start-server.bat`、`.venv` 依赖路径、IDE 运行配置、`requirements.txt` 无变化。
- **目录迁移**不应丢失 git 历史；移动文件用 `git mv`，避免整库大 diff 难以 review。
- 商标 / 域名：非商用阶段可先占位；正式发布前确认 `aw` 字号、`org.aw` 域名与应用商店名称可用。

## 七、已拍板结论（2026-12-24）

1. **名称定稿**：被控端 **AW Agent**、操控端 **AW Console**、独立服务端 **VW Server**；M 只留在全称，短名/包名/目录名不带 M。内嵌本地服务端随 AW Console 发布，不另立品牌。
2. **本轮范围**：阶段 1（安卓包名/目录/标识）+ 阶段 4（文案品牌统一）；阶段 2 目录迁移、阶段 3 Python 包改名待后续单独进行。
3. **包名前缀**：安卓使用 `org.aw.*`（`org.aw.agent` / `org.aw.console`）；Python 包名远期 `vw_server`。
4. **Web 台**：继续内嵌在服务端静态目录，暂不拆独立 `vw-web`；未来需要独立部署时再分。
