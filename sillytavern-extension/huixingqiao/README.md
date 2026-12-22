# 汇星桥 · SillyTavern 扩展

把 **汇星桥**（Android 本地 Gemini 多渠道网关）注册成 SillyTavern 里的一个具名 Provider：
端点、模型发现、鉴权方式都已预置，在「API 连接」里选它、填本地 API Key、点 Connect 即可。

要求：**SillyTavern 1.20.0 或更新**（依赖 `customProviders` API v1）。

## 安装

把 `huixingqiao` 整个文件夹放到酒馆安装目录下的：

```
SillyTavern/public/scripts/extensions/third-party/huixingqiao/
```

放好后刷新酒馆页面，在「扩展 → 管理扩展」里能看到「汇星桥」并确认已启用。

## 使用

1. 手机上打开汇星桥 App，启动本地服务。
2. 在 App 概览页复制 **本地 API Key**。
3. 酒馆里打开 **API 连接**（插头图标）→ 选 **Chat Completion**。
4. **Chat Completion Source** 里选 **汇星桥**（在 Custom Providers 分组）。
5. 密钥框粘贴刚才复制的 Key，点 **Connect**。
6. 模型下拉框里会出现网关提供的全部模型，前缀含义：

| 前缀 | 渠道 |
|---|---|
| `pg-` | Playground 账号池 |
| `ver-` | Vertex Express（`AQ.` Key） |
| `rb-` | Robin（Gemini App OAuth） |
| `ai-` | Gemini API 免费 Key（`AIza`） |

## 扩展自己的设置

选中「汇星桥」后，Provider 卡片下方会出现本扩展的输入区：

- **网关地址**：本机填 `http://127.0.0.1:18080/v1`。手机和电脑不是同一台设备时，先在 App 里开启
  「局域网访问」，再填 App 概览页显示的局域网地址（形如 `http://192.168.1.5:18080/v1`）。
  点「保存地址」生效；只会自动补齐 `/v1`、去掉 `/chat/completions`，带账号密码或查询参数的地址会被拒绝。
- **思考等级**：给模型 ID 追加 `-minimal` / `-low` / `-medium` / `-high` / `-xhigh` 后缀来切换思考等级。
  只对支持思考等级的模型有效，不支持的模型会返回 `Unknown model`——遇到这种情况把等级改回「默认」。
- **检测网关**：不带密钥探测网关是否可达，用来区分「服务没开」「地址错了」和「需要 Key」。

## 网关不生效的参数

网关只读取 `temperature` / `top_p` / `top_k` / `max_tokens` / `stop` / `tools` / `response_format`。
以下参数扩展已从界面隐藏并从请求体剔除，避免调了没反应：
`top_a`、`min_p`、`repetition_penalty`、`frequency_penalty`、`presence_penalty`、`seed`、`n`、
`logit_bias`、`reasoning_effort`、`verbosity`、联网搜索、请求图片相关开关。

## 连不上怎么排查

| 现象 | 原因与处理 |
|---|---|
| 检测提示「无法连接」 | App 里服务没启动，或地址/端口不对（默认 18080） |
| HTTP 403 `Only loopback connections are allowed` | 跨设备访问但没开「局域网访问」 |
| HTTP 403 `Host is not allowed` | 地址用了不被允许的主机名，换成局域网 IP |
| HTTP 401 `Invalid API key` | Key 复制错了，或 App 里重新生成过 Key |
| 选了 `ai-` 模型报 503 | Gemini API 免费 Key 渠道没配 Key |
| 一直 429 | 触发了上游限流；网关会自动切下一个 Key/账号，也可在 App 里看各渠道冷却状态 |

## 文件

- `manifest.json` — 扩展清单
- `index.js` — 注册 Provider、扩展输入区、逐请求调整
- `style.css` — 输入区样式
