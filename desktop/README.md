# 汇星桥桌面版（Windows · Compose Desktop）

与 Android 版同源的本地 Gemini 网关，加上带 **TUN 全局模式** 的 sing-box 网络代理。复用 `Android/gateway` 纯 JVM 引擎，界面用 Compose Multiplatform（Material 3）。

> 当前开发分支：`feat/desktop`。首个平台为 Windows（x64），其他桌面系统尚未打包验证。

## 功能范围

| 能力 | 状态 |
|---|---|
| 本地网关 `http://127.0.0.1:18080/v1`（OpenAI 兼容 + `/v1beta` Gemini 原生接口） | ✅ 与 Android 同源引擎，自检通过 |
| `ai-` Gemini API Key 渠道（多 Key、限额冷却等沿用引擎） | ✅ |
| `ver-` Vertex Express Key 渠道 | ✅ |
| `rb-` Robin（Google OAuth，本机回环 + 系统浏览器授权） | ✅ 需构建时提供 OAuth 凭据（见下） |
| `pg-` Playground（AI Studio 网页账号池 + WAA 页面签名） | ✅ 内嵌 Chromium（JCEF 135）登录 AI Studio 并导出 Cookie；空壳页完成 WAA 签名，首次运行自动获取 Chromium 原生包 |
| 代理：Clash 订阅、规则 / 全局模式、策略组、节点选择、节点测速 | ✅ |
| 代理：`sing-box.exe` 子进程，本地 `mixed` 入站 `127.0.0.1:2080`（HTTP / SOCKS5） | ✅ 自检实测可监听 |
| 代理：**TUN 模式**（`tun` 入站 + `auto_route` / `strict_route` / `stack: mixed`，DNS `hijack-dns`，IPv4 + IPv6） | ✅ 配置经 `sing-box check` 校验；实际启动需 **管理员权限** |
| 系统托盘（显示主窗口 / 启停本地网关 / 退出，关闭窗口最小化到托盘） | ✅ 自检 + 启动冒烟通过 |
| 单实例（重复启动时唤起已有窗口并退出新进程） | ✅ 自检 + 双进程实测通过 |
| **融合模式**（把 `pg-` / `ver-` / `rb-` / `ai-` 中同名模型合并为 `fusion-<模型>`，后台每次请求随机挑选一个可用渠道） | ✅ 概览页开关，即时生效 |

> 关于 TUN：Windows 上创建 TUN 虚拟网卡需要管理员权限。普通权限启动应用时，代理页的 TUN 开关保持开启会明确提示并拒绝启动；关闭 TUN 仍可使用 `127.0.0.1:2080` 本地混合端口。右键 `HuixingqiaoDesktop.exe` →「以管理员身份运行」即可使用 TUN 全局代理（系统流量经隧道）。

## 构建与运行

环境：JDK 17（`JAVA_HOME`）。Gradle Wrapper 已随仓库提供，依赖已缓存可离线构建（还原包中的 `env.sh` 会设好 `JAVA_HOME` 与 `GRADLE_USER_HOME`）。

```sh
# 在仓库根目录执行；如使用还原包环境先 source ../env.sh
cd desktop
./gradlew run                 # 直接运行 GUI
./gradlew run --args="--selftest"   # 无界面自检（网关 + 代理）
```

### 快速验证（自动化脚本）

Windows 下直接双击 `verify-desktop.bat`，或在终端执行：

```powershell
cd desktop
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\verify-desktop.ps1
# 追加管理员 TUN 实测（自动弹 UAC）：双击 verify-tun-admin.bat，或：
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\verify-desktop.ps1 -Tun
```

脚本会自动编译（`writeRuntimeClasspath`）并依次执行：

| 检查 | 入口 | 说明 |
|---|---|---|
| 引擎自检 | `--selftest` | 网关起停、`/v1/models`、代理规则配置、`sing-box check`、mixed 端口实测、非管理员 TUN 拦截 |
| 内嵌 Chromium 自检 | `--cef-selftest` | JCEF 初始化（首次会自动下载原生包）、JS 桥、本地 WAA 空壳页（`https://aistudio.google.com` 源）、Cookie 导入导出 |
| Playground 渠道自检 | `--pg-selftest` | 不访问 Google：签名器装配、Cookie Jar 构造与 Set-Cookie 回写、站点 Key 资源、未登录 / 非 JAR 账号拒绝路径 |
| Robin 渠道自检 | `--robin-selftest` | 校验 OAuth 客户端凭据、PKCE 授权链接、本地 mock 令牌服务完成换令牌 / 刷新 / 账号信息、错误回调拒绝；并探测 Google 端点连通性 |
| 桌面外壳自检 | `--desktop-selftest` | 单实例（再起一个子进程验证唤起通知）、系统托盘图标安装 / 移除 |
| TUN 端到端实测 | `--tun-e2e`（`-Tun`） | 需要管理员权限：本地 mock SOCKS5 上游 + 真实 sing-box TUN 启动，向 `203.0.113.10:80` 发起原始 TCP 请求，校验流量确实经 TUN → mock 并返回 `TUN_ROUTED_OK!` |

结果写入 `%TEMP%\hxq-verify-results\`，末尾输出 PASS / FAIL 汇总；全部通过退出码为 0。缓存目录默认 `%LOCALAPPDATA%\HuixingqiaoVerify`，可用 `-HomeDir` 或 `HXQ_VERIFY_HOME` 覆盖；离线环境可设置 `HXQ_SINGBOX_PATH` / `HXQ_SINGBOX_ZIP` / `HXQ_WINTUN_ZIP` / `HXQ_JCEF_TARBALL`。运行时 classpath 缓存在 `desktop/build/runtime-classpath.txt`，加 `-SkipBuild` 可直接复用。

### 融合模式（`fusion-` 模型）

- 概览页「本地服务」里打开「融合模式」开关（设置写入 `settings.json` 的 `config.fusionMode`，即时生效，无需重启服务）。
- 开启后，若同一个基础模型在至少两个已启用渠道（`pg-` Playground、`ver-` Vertex Express、`rb-` Robin、`ai-` Gemini API 免费 Key）都可用，`/v1/models` 与模型目录会多出一个 `fusion-<基础模型>` 虚拟模型（`owned_by=fusion`，思考档位取各渠道并集）。
- 调用 `fusion-<模型>` 时，后台在该模型当前可用的渠道里随机选一个，并把请求换成对应渠道的真实模型规格执行；同一个请求内不会中途换渠道，流式请求同样只走选中的那个渠道。可用渠道不足或该思考档位没有渠道支持时返回 400/404。
- 原渠道模型 ID（`pg-*`、`ver-*`、`rb-*`、`ai-*`）继续照常可用；关闭融合模式后 `fusion-` 模型立即从列表中消失并拒绝请求（404），无需重启。
- 引擎自检与自动化测试：`:gateway:test` 的 `FusionTest`（融合清单 / 思考档位 / 目录合并）与 `FusionRoutingTest`（模拟 `ai-` 与 `ver-` 双渠道，20 次 `fusion-` 请求确认两边都被随机命中、原渠道 ID 可用、关闭后 404）。

### 内嵌 Chromium（pg- 渠道）

- 依赖 `me.friwi:jcefmaven:135.0.20`（Chromium 135）。首次初始化时自动下载 Windows x64 原生包（约 140 MB，Maven Central 失败会回退阿里云 Maven 镜像），解压到 `<数据目录>/chromium/jcef/`，之后离线可用；也可用 `HXQ_JCEF_TARBALL` 指向本地原生包 `.tar.gz` 离线安装。
- 「渠道密钥 → Playground 账号」点「打开内嵌浏览器登录 AI Studio」，在弹出的窗口完成 Google 登录后点「完成登录」：导出 Google Cookie 存入 `settings.json`（`account.cookieSource=JAR`），并用内嵌空壳页完成 WAA 签名（`WaaNetworkClient` 走系统/环境网络，`DesktopAccountSigner` 驱动空壳页脚本）。
- 登录 AI Studio 与 WAA 校验都需要能访问 Google；网络不可达时会明确报错在面板上。选择器里的 `pg-` 模型通过 `PlaygroundClient` 自动刷新。

Robin（`rb-`）渠道凭据：与 Android 共用 `Android/local.properties` 中的 `robin.client.id` / `robin.client.secret`（也可用环境变量 `ROBIN_CLIENT_ID` / `ROBIN_CLIENT_SECRET`）。`desktop` 工程的 `:gateway` 会按 `desktop/local.properties` → `Android/local.properties` 顺序查找。缺少时仍可运行，只是 `rb-` 不可用。

### 打包

```sh
./gradlew createDistributable   # 免安装目录：build/compose/binaries/main/app/HuixingqiaoDesktop/
./gradlew packageMsi            # 安装包：build/compose/binaries/main/msi/HuixingqiaoDesktop-0.1.0.msi
```

- `createDistributable` 需要 WiX（Compose 插件会自动下载 `wix311.zip` 到 `$GRADLE_USER_HOME/compose-jb/`）。若 GitHub 直连较慢，可手动下载 `https://github.com/wixtoolset/wix3/releases/download/wix3112rtm/wix311-binaries.zip`（或其镜像）放到 `$GRADLE_USER_HOME/compose-jb/wix311.zip`，再执行即可跳过下载。
- 产物说明：免安装目录里的 `HuixingqiaoDesktop.exe` 是启动器，同目录 `app/`、`runtime/` 需一起保留；MSI 安装后开始菜单会有「汇星桥桌面版」快捷方式。

## 数据目录

默认 `%APPDATA%\HuixingqiaoDesktop\`，可用 `-Dhxq.home=<目录>` 或环境变量 `HXQ_DESKTOP_HOME` 覆盖。

```text
settings.json                网关设置、密钥、Robin / Playground 账号（沿用 Android 的 GatewayPreferences 结构）
subscriptions.json           代理订阅（节点 / 策略组 / 规则 / DNS）
proxy/geoip-cn.srs           内置 GeoIP 规则集（自检会校验 36036 字节）
sing-box/sing-box.exe        sing-box 内核（首次启动代理时自动获取）
sing-box/wintun.dll          TUN 虚拟网卡驱动（sing-box 官方包不含，自动从 wintun.net 补齐）
sing-box/config.json         当前生成的运行配置
sing-box/sing-box.log        代理运行日志（代理页「查看日志」）
chromium/jcef/               内嵌 Chromium 运行时（首次打开 Playground 登录或自检时获取）
chromium/cef-data/           Chromium 用户数据（登录态缓存）
waa-interpreters/            WAA 解释器缓存
logs/ invocations/ captures/ 运行日志、调用记录、抓包
```

## 内核获取（sing-box）

首次启动代理时按以下顺序准备 `sing-box.exe` + `wintun.dll`：

1. `HXQ_SINGBOX_PATH` 指向本地 `sing-box.exe` → 直接复制该文件及同目录的 `wintun.dll`、`libcronet.dll`；
2. `HXQ_SINGBOX_ZIP` 指向本地 `sing-box-*-windows-amd64.zip` → 解压其中的 `sing-box.exe` / `libcronet.dll`（离线安装用）；
3. 自动从 GitHub API 取最新 Windows amd64 发布包，直连失败时回退 `https://gh-proxy.com/` 镜像；内置回退版本 v1.14.11；
4. 缺少 `wintun.dll` 时从 `wintun.net` 补齐，也可用 `HXQ_WINTUN_ZIP` 指向本地 `wintun-0.14.1.zip` 离线提供。

获取到内核后每次启动代理都会先执行 `sing-box check -c <config>`，通过后才拉起 `sing-box run -c ... -D <sing-box 目录>`。

## 自检（`--selftest`）

在临时目录中完整跑一遍，不污染真实数据：

- 网关：启动到 `RUNNING`、`/v1/models` 带 Key 返回 200（10 个模型）、不带 Key 返回 401；
- 代理：解析内置 Clash 样例（2 节点 / 1 策略组 / 4 规则）、GeoIP 规则集、规则与全局两份配置结构（含 TUN 入站与 mixed 入站）、`sing-box check`；
- 订阅端到端：本地 HTTP 服务提供带 `profile-title: base64:测试订阅` 的订阅，验证自动命名与节点数；
- 权限与运行：非管理员启动 TUN 被拒绝并给出提示；关闭 TUN 后启动 sing-box，TCP 连接 `127.0.0.1:2080` 成功，停止后 `running=false`；打印内核文件大小（`proxy.core`）。

## 已知限制

- 管理员权限下的 TUN 建卡 / 接管需通过 UAC 提权运行 `verify-tun-admin.bat`（或 `scripts\verify-desktop.ps1 -Tun`）在桌面会话确认；无法在不具备交互式提权的环境里自动完成。
- 内嵌 Chromium 首次使用需联网下载约 140 MB 原生包（或提供 `HXQ_JCEF_TARBALL`）；Playground 登录与 WAA 签名需要能访问 Google。
- Robin 真实授权需要浏览器能访问 `accounts.google.com` 与 `www.googleapis.com`；离线自检已用本地 mock 覆盖完整流程。
- 暂未实现开机自启、自动更新；仅 Windows x64 打包。
