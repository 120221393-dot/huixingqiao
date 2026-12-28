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

> 本仓库以 **Android** 版本为主；另在 `feat/desktop` 分支提供 Windows 桌面版（`desktop/`，Compose Desktop + sing-box TUN 代理，详见 [desktop/README.md](desktop/README.md)）。基于 [GGGateway](https://github.com/GoldenglowMeow/GGGateway)（AGPL-3.0）修改，iOS 部分已移除。

## 下载安装

- 前往 [最新 Release](https://github.com/120221393-dot/huixingqiao/releases/latest) 下载 `GGGateway-Android-v<版本号>.apk`
- 支持 Android 10 及以上；独立包名 `com.huixingqiao.app`（与旧 GG Gateway 的 `com.gggateway.app` 不同），可与旧版同机共存，数据独立
- 安装后默认更新源就是本仓库：App 内「检查更新」会自动下载 APK 并拉起安装器

## 功能一览

| 渠道 | 模型前缀 | 说明 |
|---|---|---|
| Playground | `pg-` | Google AI Studio 网页账号池（网页登录 / 导入 Cookie），多账号轮询 |
| Vertex Express | `ver-` | Vertex AI Express API Key（`AQ.` 开头），支持自动获取 Key |
| Robin | `rb-` | Gemini App 协议（Google OAuth） |
| Gemini API 免费 Key | `ai-` | AI Studio API Key（`AIza.` 开头），内置 RPM / TPM / RPD 限额，多 Key 轮询与冷却 |

- 本地 OpenAI 兼容接口：`http://127.0.0.1:18080/v1`；另提供 `/v1beta/` Gemini 原生接口
- **融合模式**（App：设置 → 服务与接入；桌面版：概览页开关）：开启后把不同渠道的同名模型合并为 `fusion-<模型>` 虚拟模型，每次请求由后台在可用渠道中随机挑选一个调用，原渠道模型继续可用
- **同模型渠道融合（无前缀）**（App：设置 → 服务与接入）：开启后客户端从 `/v1/models` 拉取的模型不带渠道前缀，每个模型只列一次，请求到达时由后台在提供该模型的渠道（`pg-` / `ver-` / `rb-` / `ai-`）中随机挑选一个调用；带前缀的模型 ID 仍可继续使用
- 内置 sing-box 代理（Clash 订阅，支持保存多个订阅并随时「切换使用」，同一时刻只启用其中一个），前台服务保活与悬浮球
- 调用记录、模型目录、模型详情、用量与额度状态

## 酒馆（SillyTavern）接入

扩展已独立成仓库：**[120221393-dot/huixingqiao-sillytavern](https://github.com/120221393-dot/huixingqiao-sillytavern)**（当前 v3.0.1）

**v3 起插件自带「内置网关」：不用启动 App、不需要后台服务，只要酒馆页面开着，网关就在运行。**

1. 酒馆 → **Extensions** → **Install Extension**，填 `https://github.com/120221393-dot/huixingqiao-sillytavern`，确认安装并刷新页面（需要本机装有 git）
2. 点聊天输入框左下角的**魔法棒菜单** → 找到「**汇星桥**」→ 打开全屏工作台（顶栏 Extensions 里的「汇星桥」抽屉也能打开）
3. 工作台 → **密钥** → 点「内置浏览器领取 Key」到 Google AI Studio 免费创建 Key（或从剪贴板读取 / 手动粘贴）→ 点「添加 Key」
4. 工作台 → **概览** → 点「接入酒馆」：自动选中「汇星桥」并写入内置网关地址（哨兵地址，无需填写 API Key）→ 在模型下拉框选任意 `ai-` 模型即可聊天

工作台六个标签页对应 App 的主要操作：**概览**（状态 / 模式 / 启停 / 测试 / 接入 / 今日统计 / 最近调用）、**密钥**（多 Key 池，每个模型独立 RPM/TPM/RPD 限额与冷却，支持启用 / 测试 / 重命名 / 删除 / 批量验证）、**模型**（`ai-` 目录与限额，一键设默认）、**记录**（最多 200 条，含耗时 / tokens / 尝试过的 Key / 请求响应预览，可筛选清空）、**网络**（内置上游中转地址与测试；反代向导：Cloudflare Worker / Caddy / Nginx 模板一键复制；外部网关地址与探测；软件版 / 内置网关 / 外部网关能力对照表）、**设置**（接入状态、思考等级、**悬浮窗开关 / 大小 220–460px / 透明度 30%–100% / 收起悬浮球 / 重置位置**、诊断信息）。

- **反代怎么搭（无法直连 Google 时）**：反代只是把请求转发到 `https://generativelanguage.googleapis.com`，但内置网关由浏览器直接请求，所以反代必须返回 CORS 跨域响应头（允许 `Authorization`）且不能缓冲 SSE。工作台 → **网络** 里有三种可一键复制的模板：Cloudflare Worker（免费、自带 HTTPS）、Caddy、Nginx；部署后把地址填到「Gemini 上游地址」→「保存地址」→「测试连接」。模板源文件也在扩展仓库 `reverse-proxy/` 目录。反代会经手 API Key，请自己部署，不要用来路不明的公共反代；本机已开系统代理 / VPN 时无需反代。
- **为什么扩展只有约 90 KB、APK 有 40 MB**：APK 里约 26.6 MB 是 sing-box 的 `libbox.so`（VPN / 代理内核）、约 11.7 MB 是 Android 运行时与 Kotlin / Compose 库（`*.dex`），真正的业务代码占比很小。浏览器扩展是纯文本脚本，不能也不需要加载 VPN 内核和 Android 运行时，所以体积小不代表没功能；需要和软件版一样的全渠道与内置代理时，在「概览」切到「外部网关（APK）」模式，由 App 继续做网关与代理本体。
- **悬浮窗**：页面右下角的状态悬浮窗（状态 / 今日请求 / 成功率 / 可用 Key / 当前模型），可拖动、可收起为悬浮球；开关、大小、透明度都在工作台「设置」里调，保存在本机酒馆设置中。
- **内置网关能力**：直接调用 Gemini API 免费层（`ai-` 渠道，`AIza` 开头的 Key），多 Key 轮询、429 指数冷却并降额、401/403 Key 冷却 5 分钟、5xx/网络错误切换下一个 Key、连续 8 次成功恢复、流式 SSE 透传、思考等级后缀转 `reasoning_effort`。
- **浏览器做不到的部分**（不是扩展缺陷）：无法创建 VPN / 代理订阅（Hysteria2、sing-box、Cloudflare 隧道等）；无法运行依赖 WebView 签名与 Google 登录态的 `pg-` / `ver-` / `rb-` 渠道；无法像 WebView 那样自动读取 Google 页面内容与 Cookie 来提取 Key（改为打开 AI Studio 窗口 + 读剪贴板 + 手动粘贴）。需要这些时在工作台「概览」切到「**外部网关（APK）**」模式，按提示填入 App 本地 API Key 即可继续使用全部渠道。
- **兼容旧版酒馆**：没有 Custom Providers API 时自动进入兼容模式（写入内置 Custom 连接），功能一致。
- **隐私**：Key 只保存在本机酒馆的扩展设置里，不上传；调用记录只在本地浏览器 localStorage（最多 200 条）；诊断信息只含 Key 掩码。
- 升级提示：从 v2.x / v1.x 更新后 `Ctrl + F5` 强刷页面；原网关地址、默认模型与思考等级会保留，v3 默认使用内置网关模式。

## 仓库结构

```text
Android/       Android 工程（Kotlin + Jetpack Compose；app 界面 + gateway 引擎）
desktop/       桌面版（Windows · Compose Desktop，复用 Android/gateway 引擎 + sing-box TUN 代理）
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

- Debug 包：`Android/app/build/outputs/apk/debug/app-debug.apk`，包名 `com.huixingqiao.app.dev`，显示名「汇星桥 Dev」，可与正式版同机共存
- 正式签名包：配置 `ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 后执行 `./gradlew :app:assembleRelease`，产物在 `Android/app/build/outputs/apk/release/app-release.apk`
- 模拟器需要 x86_64 时：`./gradlew :app:assembleRelease -PproxyAbis=arm64-v8a,x86_64`

## 发版

见 [release-kit/README.md](release-kit/README.md)：创建正式 Release（tag `android-v<版本号>`、附件 `GGGateway-Android-v<版本号>.apk`），脚本最后会模拟 App 的检查逻辑自检。

## 隐私与声明

- 默认只监听 `127.0.0.1`，可选开启局域网访问或 Cloudflare Tunnel；账号凭据与 Cookie 使用系统安全存储加密保存，日志自动隐去密钥
- 网络代理默认关闭，由用户自行导入订阅后开启；支持保存多个订阅并单独使用，订阅与节点只保存在本机，不保存密钥类凭据
- 本项目为独立开源工具，与 Google 无任何关联，仅供个人学习、研究与本地开发测试使用；使用前请确保遵守相关服务条款及所在地区的法律法规

