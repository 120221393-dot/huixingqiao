<p align="center">
  <img src="shared/assets/AppIcon.png" alt="汇星桥" width="96" />
</p>

<h1 align="center">汇星桥</h1>

<p align="center">
  Android 本地多渠道大模型网关 · 汇星入桥，一路通到 Gemini
</p>

<p align="center">
  <a href="https://github.com/120221393-dot/huixingqiao/releases/latest"><img src="https://img.shields.io/github/v/release/120221393-dot/huixingqiao?label=APK&color=4D1D78" alt="最新 APK"></a>
  <a href="LICENSE">GNU AGPL-3.0</a>
</p>

> **下载最新 APK**：<https://github.com/120221393-dot/huixingqiao/releases/latest>（附件名 `GGGateway-Android-v<版本号>.apk`，与旧版同签名，直接覆盖安装）
>
> 本仓库基于 [GGGateway](https://github.com/GoldenglowMeow/GGGateway)（AGPL-3.0）修改：新增第四渠道 **Gemini API 免费 Key**（`ai-` 前缀，内置 RPM/TPM/RPD 限流与多 Key 轮询冷却）、四渠道界面与记录对齐、修复 Hysteria2 代理订阅、更名「汇星桥」并更换图标、内置更新源可配置并支持应用内下载安装、附 SillyTavern 扩展与 `release-kit/` 一键发版脚本。

---

GG Gateway 将手机本机的 Google AI Studio 网页登录态转换为标准的 **OpenAI / Gemini** 接口，支持本机、同局域网以及通过内置 Cloudflare Tunnel 的公网 HTTPS 调用。

---

## 下载与安装

前往 [GitHub Releases](https://github.com/120221393-dot/huixingqiao/releases) 下载安装包：

- **Android（汇星桥，本仓库维护）**：需 Android 10 / API 29 及以上。在 [最新 Release](https://github.com/120221393-dot/huixingqiao/releases/latest) 下载 `GGGateway-Android-v<版本号>.apk` 直接安装；与旧版同签名（`CN=Vertex Gateway`），可直接覆盖安装。安装后默认更新源即本仓库，App 内「检查更新」会自动发现新版本、下载并拉起安装器。老旧系统 WebView 行为见下方[兼容说明](#android-webview-兼容说明)。
- **iOS**：源码保留在 `iOS/`（上游工程，需 iOS 17.0 及以上），本仓库不发布 `.ipa`；如需自签可参考下方「本地构建 → iOS」。

---

## 快速上手

1. **添加账号**：打开「账号 → 添加账号」，通过「网页登录」完成 Google 登录，或使用「导入 Cookie」粘贴已导出的登录态。
2. **启动服务**：在「概览」页点击启动按钮，等待服务进入「运行中」状态。
3. **复制地址与密钥**：
   - **同机调用**：在「概览」页直接复制 `Base URL`（默认 `http://127.0.0.1:18080`）与 `API Key`。
   - **局域网设备调用**：先在「设置 → 服务与接入」开启「允许局域网访问」，再回到「概览」页复制「局域网地址」与 `API Key`。
   - **公网访问**：在 Cloudflare 后台创建 Tunnel 并将公网域名指向 `http://127.0.0.1:18080`，在「设置 → 服务与接入 → Cloudflare Tunnel」粘贴 Token 或完整 `cloudflared` 安装命令并开启隧道，连接成功后在「概览」页复制「公网地址」与 `API Key`。
4. **配置客户端**：参照下表在客户端填入对应格式的 Base URL 与 API Key，拉取模型列表即可调用。

### 本地接口速查

默认端口为 `18080`（可在「设置」中自定义），鉴权支持 `Authorization: Bearer <API Key>`、`x-api-key: <API Key>`、`x-goog-api-key: <API Key>` 或查询参数 `?key=<API Key>`。

| 协议 | 模型列表 | 对话 / 生成接口 | 常见客户端 Base URL 填法 |
| --- | --- | --- | --- |
| **OpenAI** | `GET /v1/models` | `POST /v1/chat/completions` | `http://<地址>:<端口>/v1` |
| **Gemini 原生** | `GET /v1beta/models` | `POST /v1beta/models/{model}:generateContent`<br>`POST /v1beta/models/{model}:streamGenerateContent` | `http://<地址>:<端口>` |

模型 ID 统一带前缀（拉取模型列表即可获取）：Playground 渠道（Google 账号池）为 `pg-`，Vertex Express 渠道为 `ver-`，Gemini API 免费 Key 渠道为 `ai-`，Robin 渠道为 `rb-`；支持思考等级的模型也可直接在名称后追加 `-minimal` / `-low` / `-medium` / `-high` / `-xhigh` 后缀切换思考等级。

### Vertex Express 渠道（本机整合版）

Android 端在同一网关内额外内置了 **Vertex Express** 渠道（在「设置 → Vertex Express 渠道」添加 `AQ.` 开头的 Vertex Express API Key，或直接使用下方的一键自动获取）：

- 支持多个 Key 轮换；按「Key + 模型 + 区域」维护每分钟滑动窗口配额：窗口满时自动轮询下一个 Key/区域，上游返回 429 时只冷却该通道并把本地限额减半，成功后逐步恢复（不会因为某个模型限流而封掉整把 Key）。
- 配额写入软件内并标注来源：官网 Express 速率表明确公布的 Gemini 2.5 系按 **10 次/分钟**；`gemini-3-flash-preview` / `gemini-3.1-pro-preview` 官方仅标注 **Dynamic（未给数字）**，`gemini-3.1-flash-lite`、`gemini-4-argon`、`gemini-4-carbon` 不在官方 Express 速率表内，这些模型使用保守的本地轮询值（分别为 10 / 2 / 10 / 3 / 3 次/分钟），在模型详情与「Vertex Express 渠道」页会注明「官方未公布数字」。官方 `gemini-4-argon` 已标注 2026-12-15 起弃用，请求自动路由至 `gemini-4-carbon`（共享速率限制）。
- `ver-gemini-3.1-flash-lite`、`ver-gemini-3-flash-preview`、`ver-gemini-3.1-pro-preview`、`ver-gemini-4-argon`、`ver-gemini-4-carbon` 等模型会出现在 `/v1/models` 与 `/v1beta/models` 中；其它 `ver-<模型名>` 会原样透传给上游。
- `gemini-4-*` 模型优先走 `eu.rep`，429 / 超时 / 网络错误时自动切到 `us.rep` 再轮换 Key。所有请求（含非流式）都经由上游 SSE 接口，非流式由网关内部聚合；等待上游响应头最多 75 秒，超时按可重试失败换下一条路由；流式响应建立后按「最后一次新内容」滑动计时：只有连续 **200 秒没有新内容**（思考内容和正文都算新内容）才判定超时断开，每来一块新内容都会重新计时，不会因为总时长超过 200 秒而误掐仍在持续输出的长回答。
- 实测记录（2026-12-20）：`gemini-4-argon` / `gemini-4-carbon` 的 `global` 端点全部 429、`us.rep` 大量 429 或挂起（35 秒以上无响应），`eu.rep` 三把 Key 大多可用；旧版 `us.rep ⇄ eu.rep` 轮流起手导致一半请求先撞 429/挂起，是「4a/4c 连不上」的主要原因，现已改为 `eu.rep` 优先并按通道各自冷却。
- 与 Playground 渠道共用同一个 Base URL、本地 API Key、隧道与前台保活；调用记录统一保存在「记录」页，Vertex 记录会标注渠道、Key 与参考估算费用（按官网标价换算，非账单）。
- **实时动态**：请求进行中时，概览页与调用详情会显示当前阶段（等待上游响应 / 模型思考中 / 调用工具中 / 正在输出正文）、已用秒数，以及思考内容与正文的最新片段（流式刷新，约 150 ms 一次）；结束后在调用详情保留思考与正文的末尾预览，方便排查客户端“半天不出字”时模型究竟在做什么。
- **一键自动出 Key（OAuth 自动出项目、项目 ID / 编号与密钥）**：两个入口都提供——渠道项目里的 Vertex Express 卡片（「自动获取 Key」，空池时另有整行「一键自动获取 Key」）与「管理 Key」页（Vertex 渠道页）顶部的「自动获取 Key」卡片。App 用系统浏览器完成 Google OAuth（授权码 + PKCE，仅申请一次性的 `cloud-platform` 与 `userinfo.email` 在线令牌，不保存刷新令牌），随后全自动完成：读取该账号已有的 Express 项目与默认 Key；若没有则依次对 `us-central1` → `europe-west1` → `asia-southeast1` 自动做 Express Mode 资格检查并创建项目，最后把提取到的 `AQ.` Key 自动加入 Key 池并去重。Key 卡片会显示「自动」标记、Google 账号邮箱（`userinfo.email` 只用于标注来源账号；未授权或读取失败时自动降级为「自动 · 项目 ID」标注，不影响出 Key）、项目 ID、项目编号、区域与套餐。结果页有「换账号再获取一个 Key」按钮，可连续用不同 Google 账号获取多把 Key。首次使用需在界面勾选同意条款并在浏览器确认授权；之后一键即可，授权成功页会自动跳回 App 继续，无需手工复制或粘贴。v0.3.24 起还提供「使用内置授权页获取（备选）」入口：不离开 App，在全屏 WebView 里打开 Google 授权页并直接截获 `127.0.0.1` 回调；因为 Google 可能对内置 WebView 返回 `disallowed_useragent`，授权页顶部始终保留「系统浏览器」一键切换，两者共用同一个回环回调监听，流程不会中断。v0.3.27 起该页与 Robin 授权页采用同一套紧凑布局：底部默认只显示「手动粘贴回调地址」入口与剩余倒计时，弹出输入法时自动隐藏底部栏，不再遮住网页里的输入框。失败页会逐区列出资格鉴定结果（`INELIGIBLE` / `IN_SCOPE` / `ELIGIBILITY_CHECK_FAILED` 等）并可一键「复制诊断信息」（仅含阶段与错误文本，不含令牌与 Key）。流程移植自开源脚本 `vertex-express-key`（作者 Discord：892833326627426395，CC BY-NC-SA 4.0，完全免费，任何收费代取 Key 均为诈骗）。

### Robin 渠道（Gemini App 协议 · `rb-`）

Android 端在网关内内置了 **Robin** 渠道（v0.3.22 引入；v0.3.23 起移除了原 Gemini 网页版渠道，目前为 Playground / Vertex Express / Robin 三个渠道）：参考开源项目 [VVVVVVVILK/Robin2API](https://github.com/VVVVVVVILK/Robin2API) v1.2.4 的协议实现，用 Google OAuth 令牌直接调用 Gemini 移动客户端后端（`robinfrontend-pa.googleapis.com` 的 `RobinService`），不依赖网页 Cookie 或 WebView，模型以 `rb-` 前缀并入同一个 `/v1/models`、`/v1beta/models` 与本地网关。

- **授权方式**：在「设置 → Robin 渠道（Gemini App）」、概览页「Robin 渠道」卡片或账号页「渠道项目 → Robin 渠道」点「授权 Google 账号」，进入 App 内置授权页（与 Playground 网页登录同款的全屏 WebView，不再跳外部浏览器）：在页面内登录 Google 并同意授权，回调地址 `http://127.0.0.1:18765` 会被内置 WebView 直接截获，自动换取 `access_token` / `refresh_token`、读取邮箱并探测订阅档位后返回账号页。若 Google 提示无法在应用内登录，可点授权页右上角「系统浏览器」改用系统浏览器并在本机回环监听/粘贴地址栏回调链接（底部「手动粘贴回调地址」默认收起，切到系统浏览器时自动展开）；v0.3.27 起重排了授权页：顶栏状态与「重新加载 / 系统浏览器」按钮更紧凑，弹出输入法时自动隐藏底部栏，网页区域不会被压缩到看不见，输入 Google 账号或回调地址时内容完整可见；令牌只保存在本机加密配置里，过期前自动用 `refresh_token` 续期。
- **模型与档位**：目录沿用 Robin2API `models.json`（2026-12-18）的模式分类与档位要求，模型 ID 对齐 Google 官方具体版本：`rb-gemini-auto`（智能选模，免费；无固定版本，由 Google 自动选择）、`rb-gemini-3.5-flash-lite`（mode 6，免费，旧别名 `rb-gemini-flash-lite`）、`rb-gemini-helium`（mode 1，免费，Google 官方名为 Gemini Helium / 4 Hydrogen，旧别名 `rb-gemini-hydrogen`、`rb-gemini-4-hydrogen`、`rb-gemini-4-helium`）、`rb-gemini-4-neon`（mode 3，需 Pro，旧别名 `rb-gemini-neon`）、`rb-gemini-4-carbon`（mode 8，需 Ultra，旧别名 `rb-gemini-carbon`）。网关按账号订阅档位筛选可见模型，档位不足时返回 403 并说明所需档位；`gemini-auto` 不发送固定模式/思考档位，其余模型按请求的 `thinkingLevel` 映射到 0/1/2（MINIMAL/关闭→0、LOW→1、其余→2）。
- **请求流程**：每次请求压平成单条 prompt（系统指令单独放在字段 29，历史按 `User:` / `Assistant:` 拼接），按上游要求组装 3 帧 gRPC 消息（`ProcessQuery`），解析 `1003` 扩展帧里的累计正文并按增量输出；遇到 gRPC 9 / HTTP 412 自动确认一次 Google 服务条款后重试；令牌失效时自动刷新一次，失败标记「需要重新授权」；429 / 额度降级按账号冷却 60 秒并切换下一个已授权账号；请求结束后尽力调用 `DeleteConversation` 清理会话。流式读取空闲超过 200 秒判定超时。
- **与同类项目对比（2026-12-21 调研）**：`gemini-web2api-go`、`Mag1cFall/Gemini-Web2API`、`Gemini-API-Server`、`Sophomoresty/gemini-web2api` 等均为「Gemini 网页端 Cookie 反向代理」，与此前内置的 Gemini 网页版（`web-`）渠道同源（网页版渠道已于 v0.3.23 移除），主要差异是上游更新速度与附加能力（生图/视频、指纹浏览器、管理面板）；`gcli2api` / `gemini-cli-proxy` 走 Gemini CLI OAuth；`AIStudio2API` 走 AI Studio Build 网页端；`Robin2API` 是少数直接走 Gemini 移动端 gRPC 协议的项目。是否使用：Robin 的优势是不用浏览器 Cookie、支持移动端订阅档位；风险是使用第三方公开的 Google OAuth 客户端凭据并申请了 `drive`、`calendar`、`photos`、`cloud-platform` 等较宽权限，属于非官方逆向调用，可能随 Google 调整失效或触发账号风控，因此仅建议作为个人学习研究的可选实验渠道，日常优先使用官方 API / Vertex Express。
- **当前范围**：支持文本对话与流式/非流式输出；`temperature`、`max_tokens` 等采样参数、图片输入、工具调用、网页端多轮续聊缓存暂未移植；输出按账号冷却自动换号；调用记录会标注渠道「Robin 渠道」与作者账号、档位。v0.3.28 修复：首次调用若 Robin 上游以 gRPC trailer（HTTP 200 + `grpc-status: 9`）要求同意服务条款，会自动调用 `GetTermsOfServiceVersion` / `AcceptTermsOfService` 完成同意并重试原请求，不再误报「上游返回了空响应」；同时补齐 trailer 中的 7/16（重新刷新令牌）、8（限流/额度）等错误映射，并在日志里记录上游 HTTP/状态诊断。v0.3.29 修复输出疑似截断：识别到 `completed` 或 `CompletenessState=2` 后不再立刻断开，而是继续读取收尾最多 800ms（迟到/尾部的正文帧不再被丢弃，上游长连接不关闭时也不会久等）；若上游在输出中途经 HTTP/2 trailer 返回非 0 gRPC 状态（如 8/13/14）、响应帧畸形或被截断、或生成超过 10 分钟上限，会以明确错误结束（提示回答可能不完整/被截断）而非静默按正常 `stop` 结束；流结束时在调试日志记录字节数、帧数、字符数、`completed`/`completeness` 与 trailer 状态，方便后续排查。
- 注意：本渠道为社区逆向协议，仅限个人学习与自用，请遵守 Google 服务条款并自行评估账号风险。

### Gemini API 免费 Key 渠道（`ai-`）

Android 端在网关内内置了 **Gemini API 免费 Key** 渠道（v0.3.37 引入），是 Playground / Vertex Express / Robin 之外的第四个渠道：在「设置 → Gemini API 免费 Key」粘贴 Google AI Studio 免费层的 API Key（`AIza` 开头，每行一个），请求 `ai-` 前缀的模型时直接走官方 `generativelanguage.googleapis.com` 接口，无需网页 Cookie、OAuth 或 Vertex 项目。

- **模型范围**：免费层模型 `gemini-4-hydrogen`、`gemini-helium`、`gemini-3.8-flash`、`gemini-3.6-flash`、`gemini-3-flash-preview`、`gemini-3.5-flash-lite`、`gemini-3.1-flash-lite` 以 `ai-` 前缀并入 `/v1/models` 与 `/v1beta/models`；付费档模型（Neon / Carbon / Pro、Nano Banana、Veo、Lyria 等）不列出。
- **官方免费层限额（按项目，不按 Key）**：主力 Flash 与 Hydrogen 档 **5 次/分钟 · 25 万 token/分钟 · 20 次/天**；两个 Flash-Lite 档 **15 次/分钟 · 25 万 token/分钟 · 500 次/天**；以太平洋时间午夜为日界重置。额度按 AI Studio **项目** 计算——同一个项目下多建几个 Key 不会叠加每日次数，跨项目轮换才能加量。
- **本地提前限流（防超额）**：网关在发请求前对每个「Key + 模型」独立维护 RPM（60 秒滑动窗口）、TPM（由上游 usage 回填）与 RPD（太平洋日界）三重本地预算，达到任一上限即自动切换到下一个 Key，尽量在 Google 侧 429 之前就被拦住；上游仍返回 429 时只冷却该「Key + 模型」路由并把本地限额减半，连续成功后逐步恢复；401 / 403 则对整把 Key 冷却 5 分钟。订阅 Pro 会提升 AI Studio 网页端配额与每月赠金，但不直接提高免费 API Key 的 20 次/天，突破该限额需绑定结算走付费层或多账号多项目轮换。
- 与其它渠道共用同一个 Base URL、本地 API Key、隧道与前台保活；调用记录统一保存在「记录」页，标注渠道「Gemini API 免费 Key」。

### 网络代理（Android · sing-box 内核）

Android 端在底部导航的「代理」标签页内置了一个基于 [sing-box](https://github.com/SagerNet/sing-box) 官方 Android 绑定 `libbox`（1.14.10）的网络代理页（v0.3.15 起从「设置 → 网络代理」独立为一级标签），不用再另装一个 VPN 软件：

- **订阅导入**：粘贴 Clash YAML 订阅链接（仅 `http` / `https`），App 拉取并解析 `proxies` 节点，支持 `ss`（含 obfs / v2ray-plugin）、`vmess`、`vless`（含 TLS / Reality）、`trojan`、`hysteria2`、`socks5`、`http` 等常见协议；机场用于展示流量/到期/官网的「信息节点」（名称以 `剩余流量`、`套餐到期`、`建议：`、`放丢失官网` 等开头的条目）会被自动跳过并计数，避免像以前那样被当成默认节点。同时解析订阅的 `proxy-groups`（select / url-test / fallback）、`rules` 与 `dns`。订阅地址、节点与规则只保存在本机。
- **规则分流（v0.3.24 新增）**：导入带规则的订阅后默认进入「规则分流」模式，把 Clash 规则翻译成 sing-box 路由：
  - 策略组：`select` → `selector`；`url-test` / `fallback` / `load-balance` → `urltest`（按组内 `url` 自动择优，例如订阅里的「自动选择」组）。`urltest` 的探测间隔限制在 60~600 秒并显式写入 `idle_timeout: 30m`（sing-box 要求 `interval <= idle_timeout`，订阅里常见的 86400 秒会导致内核拒绝启动）；首个成员为 `REJECT` / `DIRECT` 的组（如广告拦截）其规则直接翻译为 `reject` / `direct`；
  - 规则：`DOMAIN` / `DOMAIN-SUFFIX` / `DOMAIN-KEYWORD` / `IP-CIDR` / `IP-CIDR6` / `GEOIP,CN`（内置 36 KB 的 sing-box `geoip-cn.srs` rule-set，通过本地 `rule_set` 匹配）/ `MATCH`；其它类型（`RULE-SET` 远程规则集、`PROCESS-NAME`、`DST-PORT`、逻辑规则等）会跳过并计入「暂不支持」；
  - 域名匹配：路由首条规则启用 `sniff`（TLS SNI / HTTP Host / QUIC SNI），TUN 收到真实 IP 连接时也能恢复域名再匹配规则；
  - DNS 分流：`DIRECT` 域名、`.cn` 与 `DOMAIN-KEYWORD,-cn` 走订阅里的国内 DNS（直连 UDP），其余域名走经代理的远程 DoH（`1.1.1.1`，detour 主策略组），节点服务器域名由 `default_domain_resolver` 走国内直连 DNS；与 Clash 一致，订阅未显式写 `ipv6: true` 时 DNS 使用 `ipv4_only`（不解析 AAAA）；
  - 也可随时切到「全局代理」（忽略规则，全部走所选节点）；没有规则的订阅自动按全局代理工作。
- **节点选择与连接**：节点列表展示协议与 `server:port`。规则模式下默认「自动选择」，由订阅的 `url-test` 策略组自动选最快节点；点选某个节点会把它设为主策略组（`MATCH` 指向的策略组）的出口，点列表右上角「自动选择」可恢复自动择优。全局模式下点选节点即出口节点。点「连接 VPN」后由系统弹出一次 VPN 授权，确认后建立 `VpnService` 隧道（通知栏常驻「GG Gateway · 网络代理」，可在通知栏或页面内「断开连接」）。切换节点、切换模式、更新订阅时若代理已连接会自动重连。
- **延迟显示**：每个节点右侧显示到节点端口的 TCP 握手延迟（≤150 ms 绿色、≤300 ms 黄色、更高或超时为红色），导入订阅或首次进入页面会自动测速，也可点节点右侧数值单独重测，或点列表右上角「测速」全量重测。测速时**全部节点同时开始**（不再分批排队），节点域名先用国内 DNS（223.5.5.5 / 119.29.29.29，失败退回系统解析）解析并缓存，解析耗时不计入延迟结果；测量套接字优先绑定到非 VPN 底层网络以绕过隧道。hysteria2 为 UDP/QUIC 协议，其 TCP 握手结果仅供参考。连接后状态卡额外显示「隧道延迟」（经代理访问 `cp.cloudflare.com` / `gstatic` 探测地址的完整耗时），可点「重测」。
- **流量范围**：规则模式下按订阅规则分流（直连 / 代理 / 拦截），本机回环 `127.0.0.1` 与私有地址始终直连，因此 `http://127.0.0.1:18080` 的本地网关服务不受影响，网关与代理可同时运行；全局模式则全部经所选节点。Android 同时只允许一个 VPN，连接后会替换其他 VPN 连接。
- **IPv6 与双栈（v0.3.34）**：TUN 同时配置 IPv4（`172.19.0.1/30`）与 IPv6（`fdfe:dcba:9876::1/126`）地址并添加 `0.0.0.0/0` 与 `::/0` 路由；即使内核只给出 IPv4 地址也会补 IPv6 地址与路由。之前仅配置 IPv4 时，双栈手机访问带 AAAA 记录的域名（Google API 均如此）会绕过 VPN 直连导致间歇性十几秒超时才回退，表现为「代理时好时坏、网关内超时但用其他代理客户端正常」。同时 DNS 默认改为与 Clash 一致的 `ipv4_only`（订阅显式 `ipv6: true` 才解析 AAAA），旧版本已保存的 DNS 状态会自动迁移，无需重新导入订阅。
- **体积与架构**：自 v0.3.14 起默认只打包 `arm64-v8a` 的 `libbox.so`（覆盖绝大多数真机），安装包约 41 MB；v0.3.13 曾同时打包 `x86_64`（约 70.7 MB）。不含代理内核时约 12.9 MB。x86_64 模拟器调试可传 `-PproxyAbis=arm64-v8a,x86_64` 构建。32 位 / x86 设备未内置内核，打开网络代理页连接时会提示「当前设备架构未内置代理内核」。
- **省电与性能**：隧道使用 `stack: mixed`（TCP 走内核协议栈、UDP 走 gvisor）与 `mtu: 1500`，比纯 gvisor 用户态协议栈更省 CPU；未连接时服务不启动、内核不加载，待机零额外耗电。规则模式只让需要代理的流量经节点，国内流量直连并由国内 DNS 解析，延迟与耗电均低于全局模式；全局模式会多一次代理转发与经节点的 DoH 解析，不用时建议断开。
- **许可说明**：`libbox` 随 sing-box 以 GPL-3.0 发布，本项目整体同为 AGPL-3.0；订阅解析使用 snakeyaml（Apache-2.0）；内置的 `geoip-cn.srs` 来自 [SagerNet/sing-geoip](https://github.com/SagerNet/sing-geoip)（GPL-3.0）。
- **暂未支持**：远程 `rule-providers` / `RULE-SET`、`PROCESS-NAME` / 端口类规则与逻辑规则、分应用代理、订阅自动更新、按延迟排序节点列表、hysteria2 端口跳跃（`ports`）与 TUIC / WireGuard / Snell 等节点。

---

## 核心特性

- **双协议兼容**
  - 同时提供 OpenAI Chat Completions 与 Gemini 原生接口，共享同一套本地端口、鉴权与账号调度。
  - 支持流式 / 非流式响应、函数工具调用、图片多模态输入、模型内置 Google 搜索、思考等级控制以及长输出自动续写。
- **双签名模式**
  - **轻量 WAA 桥接（默认）**：仅在极简空壳 WebView 中运行官方 WAA 签名脚本，免加载完整 AI Studio 网页，启动快、内存占用低。
  - **完整网页兼容**：在后台加载完整 AI Studio 网页并挂钩签名，轻量模式出现异常时可在设置中切回兜底。
- **多渠道合一（Android 整合版）**
  - Playground 渠道（`pg-` 模型）、Vertex Express 渠道（`ver-` 模型）与 Robin 渠道（`rb-` 模型）可同时运行，按模型前缀分发，共用端口、本地 API Key、隧道与调用记录。
- **Playground（账号池）与自动调度**
  - 支持网页登录与 Cookie 导入（浏览器导出的 JSON 数组、键值对 JSON、原始 HTTP Cookie 请求头，Android 端另支持 Netscape 文件）。
  - 支持粘性调度 / 轮询调度、拖拽调整顺位、模型级与账号级冷却、失败自动重试与自动切号，以及按账号等级自动合并可调度模型目录。
  - **全模型长输出自动续写（v0.3.30）**：Playground 渠道所有模型默认开启续写，不再只限 `gemini-4-*` / `gemini-helium`。输出达到单段上限（32K）或上游返回续写标记时，网关自动带上 checkpoint 续写下一段并拼接为同一条回答，累计上限 1,048,576 token（或客户端请求的 `max_tokens`，取较小值）；`/v1/models` 的 `max_output_tokens` 与 Gemini 的 `outputTokenLimit` 显示续写后的总上限。若某个模型上游明确拒绝续写参数（首轮 HTTP 400 且无任何输出，错误文案不限），网关会自动改发不带续写参数的普通请求重试一次并在进程内记住该模型，不向客户端报错；去掉续写参数后仍报 400 时，再按真实错误返回客户端。注意：思考 Token 仍计入输出总量与 `max_tokens`，记录页「输出 Token」为正文 + 思考合计。
  - **本地流式首字前保活（v0.3.32）**：大上下文或思考模型首字可能超过 10 秒。本机/局域网 SSE 请求若上游 1.5 秒内还没有任何输出，网关会提前提交 HTTP 200，并在等待首字期间每 2 秒发送 `: keepalive` 注释（受「流式空闲心跳」开关控制，关闭则恢复等待首字后再响应）；1.5 秒内返回的错误仍保留原始 HTTP 状态码。避免酒馆等客户端因长时间收不到响应头而误报「连接不上 API」或反复等待/重试。
  - **启动与首包延迟收紧（v0.3.33）**：① 若本机已保存过模型目录，网关启动/被系统重新拉起后**立即进入运行态**并开始接受请求（模型目录在后台刷新），不再先等最多 6 秒刷新才放行，避免启动窗口内请求返回 503「正在启动」；尚无保存目录的首次配置仍保留最多 6 秒等待。② 账号等级未知时，发往上游的请求前探测账号等级（`GetAiStudioBenefitTier`）最多等待 1.5 秒，超时直接继续发出生成请求，避免控制接口慢/经不稳定代理时给每条消息额外叠加最长 12 秒首包延迟。
  - **内置网络代理 IPv6/双栈修复（v0.3.34）**：内置 sing-box TUN 之前只配置 IPv4 地址与 `0.0.0.0/0` 路由，Android 双栈手机解析到 AAAA（Google API 等均有）时 IPv6 流量会绕过 VPN 直连，被网络丢弃后要等 OkHttp 15 秒连接超时才回退 IPv4，表现为「内置代理时好时坏、网关内请求超时，但同订阅用其他代理客户端正常」。现 TUN 同时带 IPv6 地址并路由 `::/0`，且 DNS 默认 `ipv4_only`（与 Clash 一致，仅订阅显式 `ipv6: true` 才解析 AAAA）；旧版本保存的状态自动迁移。
- **每日额度追踪与渠道余额**
  - 概览页「渠道项目（3 个）」与账号页「账号」段均按渠道分为三个可折叠项目卡片，**只管理账号 / Key 与登录入口，不再内嵌模型余额**：Playground（`pg-`，展开后内容顶部显示「登录 Google 账号」「导入 Cookie」两个入口，折叠时随内容收起不占位；下方是一行扁平小 chip 的调度切换（粘性调度 / 轮询调度，右侧短提示），不再单独占一张大卡片；账号列表改为紧凑扁平列表——每项两行：顺位/名称/状态/脱敏邮箱/启用开关 + 刷新/本周期次数/额度/更多操作，账号间仅分隔线）、Vertex Express（`ver-`，Key 列表 + 「自动获取 Key」/「管理 Key」，空池时给出「一键自动获取 Key」与「手动添加 / 粘贴 Key」）、Robin 渠道（`rb-`，已授权账号列表 + 单一入口「授权 Google 账号 / 管理账号」）；默认全部折叠，点击标题展开/收起。模型余额只在账号页「模型额度」段（两个可折叠渠道卡片）查看；Playground 模型额度只统计本渠道（账号池）的调用记录，不会混入 Vertex / Robin 的模型或账号。
  - 按太平洋时间零点周期统计各模型在单账号与全池的调用次数、Token 消耗及剩余次数，支持自定义或通过 JSON 导入导出配额上限。
  - 账号页「模型额度」按渠道分开显示余额，互不混在一起：Playground（`pg-`）显示每日额度剩余；Vertex Express（`ver-`）显示各 Key × 区域的本分钟配额剩余、本周期调用与参考估算费用（两个渠道均无官方余额查询接口，数值来自网关本地配额与统计；Robin 渠道暂无独立余额页）。
  - 概览顶部按渠道显示「可用/总数」三列（Playground `x/y` 账号、Vertex `x/y` Key、Robin `x/y` 账号），本周期调用独占下一行；概览快捷区与账号页顶栏的「添加账号」已移除，统一收进 Playground 项目内。
  - 模型目录汇总三个渠道的全部可用模型：支持搜索，列表直接按项目（Playground / Vertex Express / Robin 渠道）以扁平可折叠分组展示（不再提供渠道与模型系列筛选条，打开即按项目分类）；子项为紧凑两行扁平模型行（模型名 + 徽标 / `模型 ID · 输入 x · 输出 y`，Token 数缩写如 `1.0M`、`65.5K`，右侧小号复制按钮，无卡片包裹、行间距仅分隔线），一屏可显示更多模型。
- **移动端后台保活**
  - **iOS**：支持无声音频、画中画与定位服务三种后台保活方式，默认使用无声音频。
  - **Android**：默认仅基于前台服务维持后台运行，建议在「设置 → 后台运行」配置忽略电池优化与悬浮窗保活。**v0.3.31** 起，服务运行期间默认持续持有 CPU 唤醒锁与 WLAN 锁（「设置 → 后台运行 → 锁屏保持连接」可关闭），不再只在正在生成时持锁，避免两条消息之间锁屏空闲被系统休眠导致酒馆等客户端下一次请求超时或断联；服务被系统回收后以 `START_REDELIVER_INTENT` 自动重启并重新拉起网关（用户手动停止则不重启）。若仍频繁掉线，请同时允许忽略电池优化、开启悬浮窗保活、在多任务界面锁定应用并允许自启动；经隧道访问时建议把「隧道连接数」调到 2 条。
- **内置网络代理（Android）**
  - 基于 sing-box `libbox` 内核的 `VpnService` 网络代理，独立「代理」标签页：Clash 订阅导入、节点选择、节点延迟与隧道延迟显示、一键连接 / 断开、通知栏快捷断开，详见上文[网络代理](#网络代理android--sing-box-内核)。
- **内置 Cloudflare Tunnel 公网隧道**
  - 原生内置 Cloudflare Named Tunnel 客户端，支持直接粘贴 Token 或完整安装命令，可配置 1–4 条连接，支持切网自动重连与流式心跳保活。
  - 默认关闭，开启时强制要求配置 API Key。
- **本地观测与排障**
  - 可记录运行日志、调用记录，以及可选的原始请求与响应报文。
  - **实时动态**：进行中的调用会在概览页与记录列表实时刷新阶段和最新输出（思考 / 正文），调用详情页同步展示流式片段；结束后保留思考与正文的末尾预览（思考最多保留末尾 1600 字，正文最多 800 字）。

---

## Android WebView 兼容说明

Android 端会根据设备当前系统 WebView 能力自动降级，无需手动配置：

- **支持 `MULTI_PROFILE` 的较新系统 WebView**：各账号使用完全独立的 WebView 存储，支持全部功能（完整网页模式另需 `DOCUMENT_START_SCRIPT`）。
- **缺少 `MULTI_PROFILE` 但支持 `GET_COOKIE_INFO` 的旧版 WebView**：自动使用轻量 WAA 桥接，支持逐个网页登录或导入 Cookie，登录态按账号独立加密保存并支持多账号调度。
- **仅提供普通 `CookieManager` 的更老 WebView**：自动使用轻量 WAA 桥接，支持逐个网页登录（登录完成后从内置浏览器提取 Cookie 存入独立账号存储并清理默认浏览器）或导入 Cookie 参与多账号调度。
- **不支持 `WEB_MESSAGE_LISTENER`**：请先更新系统 WebView；可通过 `adb shell dumpsys webviewupdate` 查看当前生效的 WebView 包名与版本。

---

## 项目结构

```text
.
├── iOS/                 # SwiftUI 原生 iOS 工程（XcodeGen + XCTest）
├── Android/             # Kotlin + Jetpack Compose 原生 Android 工程（gateway + app）
├── shared/              # 双端共享资源（应用图标、完整网页挂钩脚本、默认站点 Key）
├── release-kit/         # 一键发版脚本（创建 android-v* Release 并上传 APK）
├── sillytavern-extension/ # SillyTavern 扩展（把汇星桥注册为具名 Provider）
├── .github/workflows/   # 双端自动化测试与按标签发布工作流（ios-v* / android-v*）
└── LICENSE              # GNU AGPL-3.0 协议
```

---

## 本地构建

### iOS

环境要求：macOS、Xcode 16+ 与 [XcodeGen](https://github.com/yonaskolb/XcodeGen)。

```sh
cd iOS
xcodegen generate --spec project.yml
```

生成 `GGGateway.xcodeproj` 后即可在 Xcode 中打开运行，或使用命令行构建并打包未签名 `.ipa`：

```sh
xcodebuild \
  -project GGGateway.xcodeproj \
  -scheme GGGateway \
  -configuration Release \
  -sdk iphoneos \
  -destination "generic/platform=iOS" \
  -derivedDataPath build/DerivedData \
  CODE_SIGNING_ALLOWED=NO \
  CODE_SIGNING_REQUIRED=NO \
  CODE_SIGN_IDENTITY="" \
  DEVELOPMENT_TEAM="" \
  build

rm -rf build/Payload build/GGGateway-iOS.ipa
mkdir -p build/Payload
cp -R build/DerivedData/Build/Products/Release-iphoneos/GGGateway.app build/Payload/
(cd build && zip -qry GGGateway-iOS.ipa Payload)
```

- 产物路径：`iOS/build/GGGateway-iOS.ipa`。
- `Debug` 配置使用 `com.gggateway.app.dev`，显示名为 `GG Gateway Dev`，可与正式版 `com.gggateway.app`（`GG Gateway`）同机共存。

### Android

环境要求：JDK 17、Android SDK 36（platforms;android-36）、Build Tools 36.0.0。Gradle Wrapper 已随仓库提供，无需另装 Gradle。

1）配置 `Android/local.properties`（该文件被 `.gitignore` 忽略，不进仓库）：

```properties
sdk.dir=/path/to/Android/sdk
# 可选：Robin 渠道（rb-）所需的 Google OAuth 客户端凭据，构建时生成为内部常量，不会写入源码
robin.client.id=你的客户端ID
robin.client.secret=你的客户端密钥
```

也可以用同名环境变量 `ROBIN_CLIENT_ID`、`ROBIN_CLIENT_SECRET` 提供。缺少这两项时仍可正常构建，只是 `rb-` 渠道不可用。

2）编译与测试：

```sh
cd Android
./gradlew :gateway:test :app:assembleDebug
```

- `Debug` 产物位于 `Android/app/build/outputs/apk/debug/app-debug.apk`，包名为 `com.gggateway.app.dev`，显示名为「汇星桥 Dev」，可与正式版 `com.gggateway.app`（「汇星桥」）同机共存、数据完全隔离。
- 构建正式签名包：配置 `ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 四个环境变量后执行 `./gradlew :app:assembleRelease`，产物位于 `Android/app/build/outputs/apk/release/app-release.apk`。签名证书需自行生成并妥善保管（丢失后无法覆盖安装升级）。
- 网络代理内核 `libbox` 默认只打包 `arm64-v8a`；需要在 x86_64 模拟器上验证时使用 `./gradlew :app:assembleRelease -PproxyAbis=arm64-v8a,x86_64`（安装包会增大约 30 MB）。

### 发版与客户端接入

- **一键发版**：`release-kit/publish-release.ps1`（Windows）/ `publish-release.sh`（macOS、Linux）会创建 `android-v<版本号>` 正式 Release 并上传 `GGGateway-Android-v<版本号>.apk`，最后按 App 的识别规则自检。用法见 [release-kit/README.md](release-kit/README.md)。
- **SillyTavern 扩展**：将 `sillytavern-extension/huixingqiao/` 整个文件夹放到酒馆的 `public/scripts/extensions/third-party/huixingqiao/`，刷新后即可在 Chat Completion Source 里选择「汇星桥」。详见 [sillytavern-extension/huixingqiao/README.md](sillytavern-extension/huixingqiao/README.md)。

---

## 隐私、安全与声明

- **默认本机运行**：默认仅监听本机回环地址，可选开启局域网访问或自建 Cloudflare Tunnel。未开启隧道时所有流量均不经过第三方服务器，上游请求均直接发往 Google 官方域名。
- **本地安全存储**：账号凭据与 Cookie 使用系统级安全存储加密保存；日志与请求头会自动隐去密钥和 Cookie，原始报文保存默认关闭，所有数据仅留在设备本地。
- **网络代理（默认关闭）**：需用户手动导入订阅并点击「连接 VPN」才会开启；开启后设备流量（含网关上游请求）会经用户所选代理节点转发，由所选节点的运营方处理，App 自身不收集或转发这些流量，订阅与节点仅保存在本机。
- **免责声明**：本项目为独立开源工具，与 Google 无任何关联。本项目仅供个人学习、研究与本地开发测试使用，使用前请确保遵守 Google AI Studio 相关服务条款及所在地区的法律法规。

## 开源协议

本项目采用 [GNU Affero General Public License v3.0 (AGPL-3.0)](LICENSE) 开源协议。
