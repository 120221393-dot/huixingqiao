<#
.SYNOPSIS
    汇星桥一键发版：创建 android-vX.Y.Z 正式 Release 并上传 APK。

.DESCRIPTION
    汇星桥 App 的内置更新按以下规则识别新版本，脚本会严格遵守并在最后自检：
      - Tag 必须是 android-v<版本号>，例如 android-v0.3.43
      - 附件名必须是 GGGateway-Android-v<版本号>.apk，且已上传完成、大小 > 0
      - 必须是正式 Release（不能是 Draft 或 Pre-release）

    需要一个有仓库写权限的 GitHub Personal Access Token（classic，勾选 repo）。

.PARAMETER Version
    版本号，形如 0.3.43（不带 v、不带 android- 前缀）。

.PARAMETER Apk
    APK 文件路径。省略时在 -SearchDir 下按 GGGateway-Android-v<版本号>.apk 查找。

.PARAMETER Repository
    目标仓库，格式 用户名/仓库名。省略时读环境变量 HXQ_REPOSITORY。

.PARAMETER Token
    GitHub Token。省略时读环境变量 GH_TOKEN 或 GITHUB_TOKEN。

.PARAMETER Notes
    Release 说明正文。省略时自动生成。

.PARAMETER SearchDir
    省略 -Apk 时在此目录查找 APK，默认 dist。

.EXAMPLE
    $env:GH_TOKEN = 'ghp_xxx'
    $env:HXQ_REPOSITORY = 'yourname/GGGateway'
    .\publish-release.ps1 -Version 0.3.43
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^\d+(\.\d+)+$')]
    [string]$Version,

    [string]$Apk,
    [string]$Repository = $env:HXQ_REPOSITORY,
    [string]$Token = $(if ($env:GH_TOKEN) { $env:GH_TOKEN } else { $env:GITHUB_TOKEN }),
    [string]$Notes,
    [string]$SearchDir = 'dist'
)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

function Fail($message) {
    Write-Host "✗ $message" -ForegroundColor Red
    exit 1
}

if (-not $Repository) { Fail '未指定仓库：请传 -Repository 或设置环境变量 HXQ_REPOSITORY（格式 用户名/仓库名）。' }
if ($Repository -notmatch '^[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+$') { Fail "仓库格式不合法：$Repository（应为 用户名/仓库名）。" }
if (-not $Token) { Fail '未找到 GitHub Token：请设置环境变量 GH_TOKEN，或传 -Token。' }

$tag = "android-v$Version"
$assetName = "GGGateway-Android-v$Version.apk"

if (-not $Apk) {
    $Apk = Join-Path $SearchDir $assetName
    if (-not (Test-Path -LiteralPath $Apk)) { Fail "找不到 APK：$Apk（可用 -Apk 指定，或把文件放到 $SearchDir\ 并命名为 $assetName）。" }
}
if (-not (Test-Path -LiteralPath $Apk)) { Fail "APK 不存在：$Apk" }
$apkItem = Get-Item -LiteralPath $Apk
if ($apkItem.Length -le 0) { Fail "APK 大小为 0：$Apk" }
if ($apkItem.Name -ne $assetName) {
    Write-Host "提示：本地文件名为 $($apkItem.Name)，上传时会重命名为 $assetName（App 只认这个名字）。" -ForegroundColor Yellow
}

$api = 'https://api.github.com'
$headers = @{
    Authorization        = "Bearer $Token"
    Accept               = 'application/vnd.github+json'
    'X-GitHub-Api-Version' = '2022-11-28'
    'User-Agent'         = "huixingqiao-publish/$Version"
}

function Invoke-GitHub($method, $uri, $body) {
    $params = @{ Method = $method; Uri = $uri; Headers = $headers }
    if ($null -ne $body) {
        # Windows PowerShell 5.1 默认按非 UTF-8 发送字符串正文，中文会变成问号；这里显式编码为 UTF-8 字节
        $params.Body = [System.Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Depth 10))
        $params.ContentType = 'application/json; charset=utf-8'
    }
    try {
        return Invoke-RestMethod @params
    } catch {
        $detail = $_.Exception.Message
        if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
            try { $detail = ($_.ErrorDetails.Message | ConvertFrom-Json).message } catch { $detail = $_.ErrorDetails.Message }
        }
        Fail "$method $uri 失败：$detail"
    }
}

Write-Host "→ 校验仓库 $Repository …"
$repo = Invoke-GitHub 'GET' "$api/repos/$Repository" $null
if ($repo.private) { Write-Host '  注意：仓库是私有的，App 的更新检查会 404，请改为公开仓库。' -ForegroundColor Yellow }
Write-Host "  ✓ 仓库存在（默认分支 $($repo.default_branch)）"

Write-Host "→ 检查是否已存在 $tag …"
$existing = $null
try {
    $existing = Invoke-RestMethod -Method Get -Uri "$api/repos/$Repository/releases/tags/$tag" -Headers $headers
} catch {
    $status = $null
    if ($_.Exception.Response) { try { $status = [int]$_.Exception.Response.StatusCode } catch { $status = $null } }
    if ($status -eq 404) {
        $existing = $null
    } else {
        Fail "检查已有 Release 失败：$($_.Exception.Message)"
    }
}
if ($existing) { Fail "Release $tag 已存在：https://github.com/$Repository/releases/tag/$tag（请先删除或换版本号）。" }

if (-not $Notes) {
    $Notes = @"
汇星桥 v$Version

安装包：``$assetName``（$([math]::Round($apkItem.Length / 1MB, 1)) MB）

独立包名共存版（``com.huixingqiao.app``）：可与旧 GG Gateway（``com.gggateway.app``）同时安装，数据独立，不会覆盖旧版。
"@
}

Write-Host "→ 创建 Release $tag …"
$release = Invoke-GitHub 'POST' "$api/repos/$Repository/releases" @{
    tag_name         = $tag
    name             = "汇星桥 v$Version"
    body             = $Notes
    draft            = $false
    prerelease       = $false
    target_commitish = $repo.default_branch
}
Write-Host "  ✓ Release 已创建"

$uploadUrl = ($release.upload_url -replace '\{.*\}$', '') + "?name=$([uri]::EscapeDataString($assetName))"
Write-Host "→ 上传 $assetName（$([math]::Round($apkItem.Length / 1MB, 1)) MB）…"
$curl = Get-Command curl.exe -ErrorAction SilentlyContinue
try {
    if ($curl) {
        # 用 curl 流式上传大文件，避免 Windows PowerShell 5.1 把整个 APK 读进内存后失败
        $raw = & $curl.Source -sS -X POST `
            -H "Authorization: Bearer $Token" `
            -H 'Accept: application/vnd.github+json' `
            -H 'Content-Type: application/vnd.android.package-archive' `
            -H "User-Agent: huixingqiao-publish/$Version" `
            --data-binary "@$($apkItem.FullName)" `
            $uploadUrl
        if ($LASTEXITCODE -ne 0) { Fail "上传失败：curl 退出码 $LASTEXITCODE（Release 已创建但缺 APK，可在网页补传，文件名必须是 $assetName）" }
        $asset = ($raw -join "`n") | ConvertFrom-Json
        if (-not $asset -or -not $asset.id) { Fail "上传失败：$($asset.message)（Release 已创建但缺 APK，可在网页补传，文件名必须是 $assetName）" }
    } else {
        $bytes = [System.IO.File]::ReadAllBytes($apkItem.FullName)
        $uploadHeaders = @{
            Authorization        = "Bearer $Token"
            Accept               = 'application/vnd.github+json'
            'X-GitHub-Api-Version' = '2022-11-28'
            'User-Agent'         = "huixingqiao-publish/$Version"
            'Content-Type'       = 'application/vnd.android.package-archive'
        }
        $asset = Invoke-RestMethod -Method POST -Uri $uploadUrl -Headers $uploadHeaders -Body $bytes
    }
} catch {
    $detail = $_.Exception.Message
    if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
        try { $detail = ($_.ErrorDetails.Message | ConvertFrom-Json).message } catch { $detail = $_.ErrorDetails.Message }
    }
    Fail "上传失败：$detail（Release 已创建但缺 APK，可在网页补传，文件名必须是 $assetName）"
}
Write-Host "  ✓ 上传完成"

Write-Host '→ 自检（模拟 App 的更新检查）…'
$releases = Invoke-GitHub 'GET' "$api/repos/$Repository/releases?per_page=30" $null
$target = $releases | Where-Object { $_.tag_name -eq $tag } | Select-Object -First 1
if (-not $target) { Fail '自检失败：Release 列表里找不到刚创建的版本。' }
if ($target.draft -or $target.prerelease) { Fail '自检失败：Release 被标记为草稿或预发布，App 会忽略它。' }
$hit = $target.assets | Where-Object { $_.name -eq $assetName -and $_.state -eq 'uploaded' -and $_.size -gt 0 } | Select-Object -First 1
if (-not $hit) { Fail "自检失败：附件 $assetName 不存在、未上传完成或大小为 0。" }

Write-Host ''
Write-Host '✓ 发版完成，App 的「检查更新」现在能发现这个版本。' -ForegroundColor Green
Write-Host "  版本页面：https://github.com/$Repository/releases/tag/$tag"
Write-Host "  APK 直链：$($hit.browser_download_url)"
Write-Host "  附件大小：$($hit.size) 字节"
Write-Host ''
Write-Host "在 App 里确认更新源为：$Repository"
