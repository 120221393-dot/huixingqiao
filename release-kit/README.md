# 汇星桥 · 自己的更新仓库

这个仓库用来发布**汇星桥**（Android 本地 Gemini 多渠道网关）的安装包，App 的内置更新会从这里检查、下载并安装新版本。

## 仓库要求

- **必须公开（Public）**。App 用 GitHub 公开 API 读版本，私有仓库会 404。
- 仓库名任意，App 里填 `用户名/仓库名` 即可（设置 → 关于 → 软件更新 → 更新源仓库）。
- 仓库里不需要放源码，只要发 Release 就行。

## 发版规则（App 只认这套）

| 项 | 要求 |
|---|---|
| Tag | `android-v<版本号>`，如 `android-v0.3.43` |
| 附件名 | `GGGateway-Android-v<版本号>.apk`，如 `GGGateway-Android-v0.3.43.apk` |
| 附件状态 | 已上传完成，大小 > 0 |
| Release 类型 | 正式版，**不能**是 Draft 或 Pre-release |

版本号必须比 App 当前版本高，App 才会提示更新。少任何一条，App 都会忽略这个 Release。

## 一键发版

仓库建好后，用脚本发版最省事——它会按上面的规则创建 Release、上传 APK，并在最后自检是否真的能被 App 识别。

### Windows（PowerShell）

```powershell
$env:GH_TOKEN = 'ghp_你的token'
$env:HXQ_REPOSITORY = '你的用户名/仓库名'
.\publish-release.ps1 -Version 0.3.43
```

### macOS / Linux（bash）

```bash
export GH_TOKEN=ghp_你的token
export HXQ_REPOSITORY=你的用户名/仓库名
./publish-release.sh 0.3.43
```

脚本默认从 `dist/GGGateway-Android-v<版本号>.apk` 找安装包，也可以直接指定：

```powershell
.\publish-release.ps1 -Version 0.3.43 -Apk C:\path\to\汇星桥-v0.3.43.apk
```

```bash
APK=/path/to/汇星桥-v0.3.43.apk ./publish-release.sh 0.3.43
```

本地文件名可以随便叫，脚本上传时会自动重命名成 App 认的那个名字。

### Token 怎么拿

GitHub 右上角头像 → **Settings** → 最下面 **Developer settings** → **Personal access tokens** → **Tokens (classic)** → **Generate new token (classic)**，勾选 **repo** 权限，生成后复制（只显示一次）。

Token 等同密码，不要提交进仓库、不要发到聊天里。放环境变量里用完就关掉终端。

## 手动发版

不想用脚本，在网页上操作也可以，注意三件事：

1. **Choose a tag** 填 `android-v0.3.43`（新建 tag）
2. 上传附件，文件名必须是 `GGGateway-Android-v0.3.43.apk`
3. 不要勾 “Set as a pre-release”，直接点 **Publish release**

## 脚本做了什么

1. 校验仓库存在、是否私有
2. 检查同 tag 的 Release 是否已存在（防重复）
3. 创建正式 Release
4. 上传 APK 并重命名为规定文件名
5. **自检**：重新读一遍 Release 列表，按 App 的判断逻辑确认「tag 匹配 + 附件名匹配 + 已上传 + 大小 > 0 + 非草稿/预发布」，任何一条不满足都会报错

## 常见问题

| 现象 | 原因 |
|---|---|
| 脚本报 401 | Token 无效或过期 |
| 脚本报 404 | 仓库名写错，或 Token 没有 `repo` 权限 |
| 脚本提示「Release 已存在」 | 同版本号发过了，换版本号或先删掉旧 Release |
| App 里检查更新一直失败 | 仓库是私有的，或 App 里填的 `用户名/仓库名` 和实际不符 |
| App 提示发现新版本但下载失败 | 附件没上传完，等一会儿再试 |
