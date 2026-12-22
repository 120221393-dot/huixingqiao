<p align="center">
  <img src="shared/assets/AppIcon.png" alt="汇星桥" width="96" />
</p>

<h1 align="center">汇星桥</h1>

<p align="center">
  Android 本地 Gemini 多渠道网关 · 汇星入桥，一路通到 Gemini
</p>

<p align="center">
  <a href="https://github.com/120221393-dot/huixingqiao/releases/latest"><img src="https://img.shields.io/github/v/release/120221393-dot/huixingqiao?label=APK&color=4D1D78" alt="最新 APK"></a>
  <a href="https://github.com/120221393-dot/huixingqiao-sillytavern">SillyTavern 扩展</a>
  <a href="LICENSE">AGPL-3.0</a>
</p>

汇星桥把手机变成一台本地大模型网关：把多个 Gemini 渠道汇总成统一的 OpenAI / Gemini 兼容接口，供酒馆（SillyTavern）等客户端调用。

> 本仓库仅维护 **Android** 版本；基于 [GGGateway](https://github.com/GoldenglowMeow/GGGateway)（AGPL-3.0）修改，iOS 部分已移除。

## 下载安装

- 前往 [最新 Release](https://github.com/120221393-dot/huixingqiao/releases/latest) 下载 `GGGateway-Android-v<版本号>.apk`
- 支持 Android 10 及以上；与旧版同签名，可直接覆盖安装
- 安装后默认更新源就是本仓库：App 内「检查更新」会自动下载 APK 并拉起安装器

## 功能一览

| 渠道 | 模型前缀 | 说明 |
|---|---|---|
| Playground | `pg-` | Google AI Studio 网页账号池（网页登录 / 导入 Cookie），多账号轮询 |
| Vertex Express | `ver-` | Vertex AI Express API Key（`AQ.` 开头），支持自动获取 Key |
| Robin | `rb-` | Gemini App 协议（Google OAuth） |
| Gemini API 免费 Key | `ai-` | AI Studio API Key（`AIza.` 开头），内置 RPM / TPM / RPD 限额，多 Key 轮询与冷却 |

- 本地 OpenAI 兼容接口：`http://127.0.0.1:18080/v1`；另提供 `/v1beta/` Gemini 原生接口
- 内置 sing-box 代理（Hysteria2 等订阅），前台服务保活与悬浮球
- 调用记录、模型目录、模型详情、用量与额度状态

## 酒馆（SillyTavern）接入

扩展已独立成仓库：**[120221393-dot/huixingqiao-sillytavern](https://github.com/120221393-dot/huixingqiao-sillytavern)**

1. 酒馆 → **Extensions** → **Install Extension**，填 `https://github.com/120221393-dot/huixingqiao-sillytavern`，确认安装并刷新页面（需要本机装有 git）
2. 手机打开汇星桥 App 并启动服务，在概览页复制本地 API Key
3. 酒馆 → **Extensions** 里展开「汇星桥」管理面板：确认网关地址（跨设备填局域网地址）→ 点「检测网关」→ 粘贴 API Key 拉取模型目录 → 选默认模型，可用「测试对话」验证连通
4. 酒馆 → **API 连接** → **Chat Completion** → **Chat Completion Source** 选「汇星桥」（Custom Providers 分组）→ 粘贴 API Key → **Connect** → 选模型即可；面板里的「一键接入」会自动完成这一步

扩展 v2.0.0 还提供：模型按渠道（`ai-` / `pg-` / `ver-` / `rb-`）分组浏览、默认模型、思考等级后缀（`-minimal` / `-low` / `-medium` / `-high` / `-xhigh`）、诊断信息导出；旧版酒馆不支持 Custom Providers 时会自动切到兼容模式（把地址写入内置 Custom 连接）。API Key 只在页面内存中使用，不写入设置也不会上传。

## 仓库结构

```text
Android/       Android 工程（Kotlin + Jetpack Compose；app 界面 + gateway 引擎）
shared/        共享资源（应用图标、Playground 网页挂钩脚本、站点 Key）
release-kit/   一键发版脚本（创建 Release 并上传 APK）
LICENSE        GNU AGPL-3.0
```

## 本地构建（Android）

环境要求：JDK 17、Android SDK 36（platforms;android-36）、Build Tools 36.0.0。Gradle Wrapper 已随仓库提供。

1）配置 `Android/local.properties`（该文件被 `.gitignore` 忽略，不进仓库）：

```properties
sdk.dir=/path/to/Android/sdk
# 可选：Robin 渠道（rb-）所需的 Google OAuth 客户端凭据，构建时生成为内部常量，不会写入源码
robin.client.id=你的客户端ID
robin.client.secret=你的客户端密钥
```

也可用环境变量 `ROBIN_CLIENT_ID`、`ROBIN_CLIENT_SECRET` 提供。缺少这两项仍可正常构建，只是 `rb-` 渠道不可用。

2）编译与测试：

```sh
cd Android
./gradlew :gateway:test :app:assembleDebug
```

- Debug 包：`Android/app/build/outputs/apk/debug/app-debug.apk`，包名 `com.gggateway.app.dev`，显示名「汇星桥 Dev」，可与正式版同机共存
- 正式签名包：配置 `ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 后执行 `./gradlew :app:assembleRelease`，产物在 `Android/app/build/outputs/apk/release/app-release.apk`
- 模拟器需要 x86_64 时：`./gradlew :app:assembleRelease -PproxyAbis=arm64-v8a,x86_64`

## 发版

见 [release-kit/README.md](release-kit/README.md)：创建正式 Release（tag `android-v<版本号>`、附件 `GGGateway-Android-v<版本号>.apk`），脚本最后会模拟 App 的检查逻辑自检。

## 隐私与声明

- 默认只监听 `127.0.0.1`，可选开启局域网访问或 Cloudflare Tunnel；账号凭据与 Cookie 使用系统安全存储加密保存，日志自动隐去密钥
- 网络代理默认关闭，由用户自行导入订阅后开启
- 本项目为独立开源工具，与 Google 无任何关联，仅供个人学习、研究与本地开发测试使用；使用前请确保遵守相关服务条款及所在地区的法律法规

