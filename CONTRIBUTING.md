# 贡献指南

[English](CONTRIBUTING.en.md) | 简体中文

感谢对本项目的关注！这是一个个人维护、非商用的自托管远程工作区（AW / VW），欢迎反馈问题、提交改进。

## 开发环境

### 独立服务端（`server/`）

- Python 3.10+
- 依赖：`pip install -r requirements.txt`
- 本地运行：`uvicorn app.main:app --host 0.0.0.0 --port 8000`（Windows 也可运行 `start-server.bat`）
- 配置：复制 `.env.example` 为 `.env`，按需修改连接密钥与端口；`.env` 不入库。

### 安卓端（`client/`）

- JDK 17、Gradle 8.2、Android SDK（compileSdk 34 / minSdk 22）
- 两个模块：`:app`（AW Agent 被控端）、`:controller`（AW Console 主控端，含内嵌本地服务端）。
- 命令行构建：

```bash
cd client
./gradlew assembleDebug
# :app  产物：app/build/outputs/apk/debug/app-debug.apk
# :controller 产物：controller/build/outputs/apk/debug/
```

> 注意：Gradle 8.2 不兼容 JDK 24/25，构建时请显式指定 JDK 17。

## 分支策略

- `main`：稳定分支，可发布版本，打语义化 tag（`vMAJOR.MINOR.PATCH`）。
- `dev`（或特性分支）：日常开发与合并新功能，允许存在未完成改动。
- 提交改动请从特性分支发起，经评审后合并回 `main`。

## 提交信息规范

采用约定式提交（Conventional Commits），标题用简短英文或中文描述：

- `feat:` 新功能
- `fix:` 缺陷修复
- `docs:` 文档改动
- `refactor:` 重构（不改变行为）
- `chore:` 构建、依赖、工程配置等杂项
- `i18n:` 多语言文案

示例：`fix: 修复已是最新版本时检查更新闪退`

## 提交前检查

- 独立服务端与两个安卓模块均可正常构建、启动，基础连接与命令投递可用。
- 新增/修改界面文案时，三语（简体中文 / English / 繁体中文）字符串需同步更新。
- 不要提交 `.env`、密钥、Token、`build/` 产物、APK 与本机运行日志（`.gitignore` 已覆盖）。
- 涉及权限、鉴权、设备控制的改动，请在说明里写清对应的系统限制与授权前提。

## 反馈与问题

- 功能建议、缺陷反馈：优先提交 Issue，附复现步骤、设备型号、系统版本与相关日志。
- 安全相关问题请走 [SECURITY.md](SECURITY.md) 的私密渠道，不要公开披露可利用细节。
