# 服务端（Gateway）现状盘点与开发路线

> 核对日期：2026-12-24。**本文只盘点 `server/` Python 独立后端**；AW Console（`client/controller`）内的 Kotlin 本地服务端是对齐该后端的平行实现，两套部署形态的关系见 [README](../README.md) 与 [naming-and-modules.md](naming-and-modules.md)。
> 三端定位：被控端 APK（agent）只上报与被控制；后端（gateway）做聚合、中继、鉴权与持久化；Web 面板是轻量设备墙。控制端 App 已落地为 **AW Console**（含内嵌本地服务端），早期规划稿中“未来另起独立控制端”一项已完成。

## 一、技术栈与代码结构

- 框架：FastAPI 0.104.1 + uvicorn 0.24 + websockets 12，HTTP 与 WebSocket 同端口（默认 8000）。
- 语言：Python 3.10+；依赖见 `server/requirements.txt`（pydantic 2.5、psutil、qrcode、pillow、python-dotenv）。
- 持久化：SQLite（WAL），库文件 `server/data/remote_manager.db`，单例连接 + 线程锁。
- 代码目录：

| 文件 | 职责 |
| --- | --- |
| `app/main.py` | 应用入口、WS 设备/面板通道、内存连接表、指令下发与广播、部分 HTTP 接口 |
| `app/auth.py` | 面板账号、会话、设备独立 Token、密码/资料/改用户名 |
| `app/storage.py` | SQLite：指令记录、审计事件表与读写 |
| `app/routers/devices.py` | 设备列表 / 单设备信息（HTTP，未鉴权） |
| `app/routers/commands.py` | 命令目录（HTTP） |
| `app/routers/status.py` | 服务端 CPU/内存/磁盘状态（HTTP，未鉴权） |
| `app/routers/ops.py` | 接入二维码、审计、历史设备聚合、OTA 检查/下载/上传 |
| `app/routers/audio.py / images.py / files.py` | 音频 / 图片 / 文件上传、列表、推送素材 |
| `app/static/index.html` | 单文件网页面板 |
| `app/apkmeta.py / upload_dedupe.py` | APK 版本读取、上传去重 |

## 二、已具备能力（代码已实现）

### 2.1 鉴权与账号
- 面板账号：PBKDF2-SHA256（12 万轮次）存哈希；会话 Token 存 SHA-256，默认 12 小时过期；登录失败限流（5 次 / 300 秒）。
- 设备身份：首次用全局 `CONNECT_KEY` 换取独立设备 Token；后续用 Token 连接；旧版全局密钥接入标记 `legacy`，面板提示升级。
- 账号资料：显示名、头像（emoji 或 data URL，≤200KB）、邮箱；可改密、改用户名（会话迁移不断线）；操作员徽章下发给设备。
- 相关表：`panel_accounts`、`panel_sessions`、`device_tokens`。

### 2.2 连接与消息通道
- 设备 WS：`/ws/device/{device_id}?token=`（或 legacy `key=`）；面板 WS：`/ws/panel?token=`（会话校验）。
- **支持多面板同时在线**；设备连接/断开、心跳、注册、ack、回执、状态、投屏帧、音频块均转发给全部在线面板。
- 命令投递监控协程：每 5 秒扫描未 ACK 的陈旧命令，在线设备有限重试（最多 3 次），120 秒未回执标记 `timeout`。
- 多机同步播放：`ping/pong` 时钟偏差；音频同步用统一 `sync_deadline_ms` 锚定开始时刻。
- 回环地址改写：面板用 127.0.0.1/localhost 打开时，下发给设备的 URL 统一改写为局域网 IP。

### 2.3 指令可靠投递与审计
- 每条命令带 `command_id`；状态机：`queued → delivered → acked → succeeded/failed`，另有 `timeout / offline`；记录 attempts、投递/回执/完成时间戳、结果与错误。
- 审计事件表按设备、时间建索引；登录、注册、投递、回执、重试、离线、OTA、改密等均留痕。
- 历史设备视图：从审计事件聚合设备名、型号、品牌、系统版本、连接次数、最后在线。

### 2.4 媒体与 OTA
- 音频 / 图片 / 视频 / 文档上传去重、列表、素材下发；文件存 `server/uploads/`。
- OTA：`/api/ota/latest` 检查、`/api/ota/download/<file>` 下载、`/api/ota/upload` 发布；上传时可从 APK 自动读取版本名/号，计算 SHA256，写 `latest.json` 清单。

### 2.5 其他
- 服务端即时状态：`/api/status` 返回在线数、CPU、内存、磁盘（psutil）。
- 导出：账号资料、审计、命令记录 CSV / ZIP 本地下载（带 BOM）。
- 反馈邮件由 App 端调起系统邮件应用发送（收件人内置），服务端不做 SMTP 发信。
- 配置：`.env`（`CONNECT_KEY`、`SERVER_PORT`、`PANEL_SESSION_HOURS`、管理员账号密码）。

## 三、已确认缺口（对照代码核对）

### 3.1 数据层
| 缺口 | 现状 | 影响 | 规划项 |
| --- | --- | --- | --- |
| 无设备档案表 | `device_info` 纯内存 dict，重启即丢；`device_tokens` 表只有 token_hash/last_seen/legacy | 重启后设备名、型号、版本、状态快照丢失；历史设备只能从审计事件反推 | A1/A2 |
| 设备状态快照不落库 | 心跳 `data` 直接合并进内存 dict，schema 不固定 | 无持久化电量/网络/存储/定位/权限快照，详情页与告警无数据来源 | A2/A3 |
| 无分组/标签表 | 设备未分组 | 无法按组折叠、组内批量操作 | B5 |
| 无推送任务表 | 媒体/推送记录散落文件列表与命令记录 | 无推送任务状态、回执、定时、清理视图 | D1 |
| 无投屏会话表 | 投屏帧/状态只转发不落库 | 无法登记并发会话、计时、释放 | C4 |
| 无状态时序 | 仅审计事件，无周期指标留存 | 无法画电量/在线时长趋势 | B7 |

### 3.2 在线判定与投递
| 缺口 | 现状 | 影响 | 规划项 |
| --- | --- | --- | --- |
| 无心跳超时离线判定 | 在线只看 WS 是否连着；`last_heartbeat` 记了但没有协程扫描 | 半死连接/异常掉线可能仍显示在线 | A3 |
| 离线命令不排队 | 设备离线时命令直接标 `offline` 失败，未入队等重连投递 | 离线期间下发的命令无法在重连后补发 | C3 |
| 全量广播，无订阅 | 状态/帧/结果广播给所有面板 | 设备增多后无按设备订阅、无增量推送；未来多端/独立 App 效率低 | C1 |

### 3.3 接口与安全
| 缺口 | 现状 | 风险/说明 | 规划项 |
| --- | --- | --- | --- |
| 部分接口未鉴权 | `/api/devices`、`/api/devices/{id}`、`/api/status` 未校验会话；面板实际走 WS init，未直接调这两个 HTTP 接口 | 遗留/备用接口，暴露在线设备与服务端指标；补鉴权前需确认无外部调用 | E2 |
| CORS 全开放 | `allow_origins=["*"]` 且带凭证 | 公网/跨域风险，应收敛为白名单 | E5 |
| 无开放 API 凭证 | 只有面板会话 Token，无 API Key | 未来独立 App / 第三方无法接入 | E6/G3 |
| 无角色/只读账号 | 单账号模型（表结构支持多行，但未做多角色） | 无法区分管理员与只读监控 | E1 |
| 无设备准入管理 | 无吊销/删除/白名单审批/黑名单接口；换 Token 即旧 Token 失效 | 陌生设备无法在服务端侧拦截审批 | B4/E4 |
| Token 走 URL query | 设备/会话凭证在 query param | 公网下易进代理/访问日志，远期宜改握手头/子协议 | E5 |
| legacy 兼容开启 | `LEGACY_KEY_LOGIN=True` 常量 | 公网前应可关闭并默认关闭 | E4 |
| 命令目录重复 | 命令列表在 `main.py` 与 `commands.py` 两处硬编码 | 维护易不一致，应收敛到单一来源 | 可维护性 |

### 3.4 功能域
| 缺口 | 现状 | 规划项 |
| --- | --- | --- |
| 无批量聚合接口 | 服务端逐设备单命令；面板循环下发，无成功/失败/受限汇总 | C2 |
| 设备详情单薄 | 仅内存 info + 审计聚合，无持久化详情与历史 | B2 |
| 媒体库管理弱 | 待核对 `audio/images/files` 存储与去重；无容量统计/清理/缩略图视图 | D2 |
| 服务端监控仅即时值 | `/api/status` 一次取值，无指标留存、健康检查、告警 | F2 |
| 接口耦合面板 | 无独立稳定的 REST/WS 分层，未来 App 需复用同一套后端 | G1 |

## 四、修正后的分期路线（结合真实代码）

| 里程碑 | 目标 | 包含项（标注现有基础） |
| --- | --- | --- |
| **P0 地基** | 设备档案持久化、状态真实可信、接口收口 | 新增设备档案表并落库（SQLite 已有连接/锁模式，可复用）；注册/心跳字段规范化并补 `device_type`/`app_version`/权限/能力；心跳超时离线判定协程；补未鉴权接口会话校验；消除重复 `/api/devices` 路由 |
| **P1 Web 轻量设备墙** | 浏览器看各设备、基础批量操作 | 设备列表/详情/筛选搜索/备注分组；多端订阅基础；批量命令与结果汇总（合并 #67） |
| **P2 完善** | 可追溯、推送可控、安全与部署收口 | 准入吊销/白名单/黑名单；分组；健康告警；离线指令排队；投屏会话登记；推送任务与媒体库；设备回传收纳；审计筛选；部署配置与协议版本握手 |
| **P3 远期** | 开放生态与多端接入 | 状态时序曲线；设备到设备中继；多账号角色；传输安全与 CORS 收敛；API Key 与移动端登录；OTA 灰度；服务端指标监控；稳定开放 REST/WS 接口 |

## 五、P0 落地清单（开工第一步）

> ✅ **服务端部分已于 2026-12-24 完成**（客户端补字段除外）。
> - `storage.py` 新增 `device_profiles` 表与 `touch / record_device_registration / record_device_heartbeat / get / list / load_device_info_cache`；心跳 `status_json` 按层合并，`group_id/notes` 不被上报覆盖。
> - `main.py`：连接 `touch`、注册字段多命名兼容抽取并落库、心跳落库、启动恢复档案到内存；新增 `heartbeat_monitor` 协程，超时阈值环境变量 `DEVICE_HEARTBEAT_TIMEOUT`（默认 90s，仅对发过心跳的设备判定，旧客户端不误踢）；断开清理幂等化；心跳广播补 `timestamp`。
> - 鉴权：`/api/devices`、`/api/devices/{id}`、`/api/status` 均需会话 Token；删除 `main.py` 中被遮蔽的重复 `/api/devices`，路由统一在 `routers/devices.py`。
> - 兼容性：面板设备墙仍只按 WS `init.devices`（在线集合）渲染，恢复的离线档案仅作 `device_info` 字典，不会冒出离线卡片。
> - 验证：四文件 `py_compile` 通过；临时库注册/心跳合并/重启恢复断言通过；三接口无 Token 直调均返回 401。
> - **生效方式：重启 server 进程（`server/start-server.bat`）；重启会短暂断开现有设备连接。**
> - 遗留：客户端实际字段（`brand/app_version/权限/能力`）需对照 `ConnectionService` 核对补齐；`group_id/notes` 列已建但写入接口随 P1 分组/备注一起做。

1. **设备档案表**（`storage.py` 或新 `devices.py` 数据模块）
   - 表 `device_profiles`：`device_id` 主键、`device_type`、`device_name`、`brand`、`model`、`android_version`、`app_version`、`app_code`、`last_battery`、`network`、`storage`、`location`、`ip`、`permissions`、`capabilities`、`group_id`、`notes`、`first_seen`、`last_seen`、`last_heartbeat`、`legacy`。
   - 启动时从库恢复档案到内存快照；`register`/`heartbeat`/`status_update` 写入并更新快照；内存 dict 仅作在线缓存，重启不丢档案。
2. **上报字段规范化**
   - 约定注册与心跳的固定 schema；客户端侧补 `device_type`、`app_version/app_code`、关键权限与能力清单（需对照客户端上报代码补字段）。
3. **心跳超时判定**
   - 新增协程（仿 `delivery_monitor`）：超过阈值（如 30 秒）未心跳的在线连接标记离线并广播 `device_disconnected`，更新 `last_seen`。
4. **接口收口**
   - `/api/devices`、`/api/devices/{id}`、`/api/status` 补会话校验；确认无外部调用后保留；合并 `main.py` 与 `devices.py` 重复的 `/api/devices`。
5. **不动项**：投屏帧/音频块仍只转发不落库；媒体域与批量聚合放 P1/P2。

## 六、待核对与风险

- 媒体三个路由（`audio/images/files`）的元数据是否入库、去重与容量统计现状，P2 动手前再读。
- 客户端当前实际上报了哪些字段（`ConnectionService` 的注册/心跳/状态消息），决定 P0 哪些字段先留空、哪些需客户端同步补。
- 补鉴权前确认 `/api/devices`、`/api/status` 无第三方/旧脚本调用。
- 离线排队涉及重连后补发时序与幂等，P2 再设计。

## 七、远期（另见任务 #121–#124）

- 公网部署：VPN 组网 / 反代 + TLS / 隧道三选一；前置安全项见 E2/E4/E5/F3。
- 开放 API 与第三方接入：复用账号体系、WS 协议与设备 Token，后端先拆稳定接口层（控制端 App 已由 AW Console 承担）。
- 被控 APK 不新增监控底栏；手表适配、语言包插件化、快捷磁贴均为远期独立项。
