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
| `pg-` Playground（AI Studio 网页账号池 + WAA 页面签名） | ⛔ 暂不支持：依赖内嵌 Chromium 完成 Google 登录与页面签名，桌面首版未集成 |
| 代理：Clash 订阅、规则 / 全局模式、策略组、节点选择、节点测速 | ✅ |
| 代理：`sing-box.exe` 子进程，本地 `mixed` 入站 `127.0.0.1:2080`（HTTP / SOCKS5） | ✅ 自检实测可监听 |
| 代理：**TUN 模式**（`tun` 入站 + `auto_route` / `strict_route` / `stack: mixed`，DNS `hijack-dns`，IPv4 + IPv6） | ✅ 配置经 `sing-box check` 校验；实际启动需 **管理员权限** |
| 托盘 / 单实例 / 开机自启 | ⛔ 暂未实现 |

> 关于 TUN：Windows 上创建 TUN 虚拟网卡需要管理员权限。普通权限启动应用时，代理页的 TUN 开关保持开启会明确提示并拒绝启动；关闭 TUN 仍可使用 `127.0.0.1:2080` 本地混合端口。右键 `HuixingqiaoDesktop.exe` →「以管理员身份运行」即可使用 TUN 全局代理（系统流量经隧道）。

## 构建与运行

环境：JDK 17（`JAVA_HOME`）。Gradle Wrapper 已随仓库提供，依赖已缓存可离线构建（还原包中的 `env.sh` 会设好 `JAVA_HOME` 与 `GRADLE_USER_HOME`）。

```sh
# 在仓库根目录执行；如使用还原包环境先 source ../env.sh
cd desktop
./gradlew run                 # 直接运行 GUI
./gradlew run --args="--selftest"   # 无界面自检（网关 + 代理）
```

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
settings.json                网关设置、密钥、Robin 账号（沿用 Android 的 GatewayPreferences 结构）
subscriptions.json           代理订阅（节点 / 策略组 / 规则 / DNS）
proxy/geoip-cn.srs           内置 GeoIP 规则集（自检会校验 36036 字节）
sing-box/sing-box.exe        sing-box 内核（首次启动代理时自动获取）
sing-box/wintun.dll          TUN 虚拟网卡驱动（sing-box 官方包不含，自动从 wintun.net 补齐）
sing-box/config.json         当前生成的运行配置
sing-box/sing-box.log        代理运行日志（代理页「查看日志」）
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

- `pg-` 渠道未在桌面版实现（需要内嵌 Chromium，见上表）。
- TUN 需要管理员权限；当前自动化环境为普通权限，仅验证了「非管理员被拒」与「mixed 端口模式实际起停」，管理员下的 TUN 建卡/接管需在管理员终端实际点一次确认。
- 界面未做托盘、单实例、自动更新；仅 Windows x64 打包。
