#requires -Version 5.1
<#
汇星桥 Desktop 快速验证脚本（Windows）
用法：
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\verify-desktop.ps1
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\verify-desktop.ps1 -Tun        # 追加管理员 TUN 实测（会请求 UAC）
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\verify-desktop.ps1 -SkipBuild  # 不重新编译，直接复用上次 classpath
可选环境变量：
  HXQ_SINGBOX_PATH / HXQ_WINTUN_ZIP  离线指定代理内核与 wintun 压缩包（不联网下载）
  HXQ_VERIFY_HOME                    指定缓存目录（默认 %LOCALAPPDATA%\HuixingqiaoVerify）
#>
param(
    [switch]$Tun,
    [switch]$SkipBuild,
    [string]$HomeDir = ""
)

$ErrorActionPreference = "Continue"

function Test-IsAdmin {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

# ---------- 目录定位 ----------
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$desktopDir = Split-Path -Parent $scriptDir
$repoRoot = Split-Path -Parent $desktopDir
$workspaceDir = Split-Path -Parent (Split-Path -Parent $repoRoot)
$bundleRoot = Split-Path -Parent $workspaceDir

$toolchainJdk = Join-Path $workspaceDir "toolchain\jdk17\jdk-17.0.2"
$androidSdk = Join-Path $workspaceDir "toolchain\android-sdk"
$gradleHome = Join-Path $bundleRoot "gradle-home"
if (Test-Path $toolchainJdk) {
    $env:JAVA_HOME = $toolchainJdk
    $env:PATH = (Join-Path $toolchainJdk "bin") + ";" + $env:PATH
}
if ((Test-Path $androidSdk) -and -not $env:ANDROID_HOME) { $env:ANDROID_HOME = $androidSdk }
if ((Test-Path $gradleHome) -and -not $env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME = $gradleHome }

if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $java = Join-Path $env:JAVA_HOME "bin\java.exe"
} else {
    $javaCmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if (-not $javaCmd) {
        Write-Host "[FAIL] 找不到 java.exe，请先安装 JDK 17 或运行仓库根目录的还原脚本。" -ForegroundColor Red
        exit 2
    }
    $java = $javaCmd.Source
}

if ($HomeDir -and $HomeDir.Trim().Length -gt 0) {
    $verifyHome = $HomeDir
} elseif ($env:HXQ_VERIFY_HOME) {
    $verifyHome = $env:HXQ_VERIFY_HOME
} else {
    $verifyHome = Join-Path $env:LOCALAPPDATA "HuixingqiaoVerify"
}
if (-not (Test-Path $verifyHome)) { New-Item -ItemType Directory -Force -Path $verifyHome | Out-Null }

$resultDir = Join-Path $env:TEMP "hxq-verify-results"
if (-not (Test-Path $resultDir)) { New-Item -ItemType Directory -Force -Path $resultDir | Out-Null }

Write-Host "== 汇星桥 Desktop 快速验证 ==" -ForegroundColor Cyan
Write-Host "仓库目录 : $repoRoot"
Write-Host "JAVA     : $java"
Write-Host "缓存目录 : $verifyHome"
Write-Host "管理员   : $(Test-IsAdmin)"
Write-Host ""

# ---------- 编译 / classpath ----------
$cpFile = Join-Path $desktopDir "build\runtime-classpath.txt"
if ((-not $SkipBuild) -or (-not (Test-Path $cpFile))) {
    $gradlew = Join-Path $desktopDir "gradlew.bat"
    if (-not (Test-Path $gradlew)) {
        Write-Host "[FAIL] 找不到 $gradlew" -ForegroundColor Red
        exit 2
    }
    Write-Host ">> 编译并解析运行时 classpath…" -ForegroundColor Yellow
    Push-Location $desktopDir
    try {
        & $gradlew --console=plain writeRuntimeClasspath | ForEach-Object { Write-Host "   $_" }
        $buildCode = $LASTEXITCODE
    } finally {
        Pop-Location
    }
    if ($buildCode -ne 0) {
        Write-Host "[FAIL] Gradle 构建失败（exit=$buildCode）" -ForegroundColor Red
        exit 2
    }
}
if (-not (Test-Path $cpFile)) {
    Write-Host "[FAIL] 缺少 $cpFile" -ForegroundColor Red
    exit 2
}
$classpath = (Get-Content $cpFile -Raw).Trim()
if (-not $classpath) {
    Write-Host "[FAIL] runtime-classpath.txt 为空" -ForegroundColor Red
    exit 2
}

# ---------- TUN 提权 ----------
if ($Tun -and -not (Test-IsAdmin)) {
    Write-Host ">> TUN 实测需要管理员权限，正在请求 UAC 提权（请在弹出的窗口点『是』）…" -ForegroundColor Yellow
    $relaunchArgs = "-NoProfile -ExecutionPolicy Bypass -File `"$($MyInvocation.MyCommand.Path)`" -Tun -SkipBuild -HomeDir `"$verifyHome`""
    $elevated = Start-Process -FilePath "powershell.exe" -Verb RunAs -ArgumentList $relaunchArgs -Wait -PassThru
    exit $elevated.ExitCode
}

# ---------- 单项执行 ----------
$script:classpath = $classpath
$script:java = $java
$script:verifyHome = $verifyHome

function Invoke-DesktopCheck {
    param(
        [string]$Name,
        [string]$Label,
        [string[]]$ModeArgs
    )
    $resultFile = Join-Path $resultDir ("$Name.txt")
    $argFile = Join-Path $resultDir ("$Name.args")
    if (Test-Path $resultFile) { Clear-Content $resultFile -ErrorAction SilentlyContinue }
    $homeArg = $verifyHome -replace '\\', '/'
    $cpArg = $script:classpath -replace '\\', '/'
    $argLines = @(
        "-Dfile.encoding=UTF-8",
        "-cp",
        "`"$cpArg`"",
        "com.gggateway.desktop.MainKt"
    ) + $ModeArgs + @("`"$($resultFile -replace '\\','/')`"", "`"--home=$homeArg`"")
    Set-Content -Path $argFile -Value $argLines -Encoding ASCII

    Write-Host ">> [$Label]" -ForegroundColor Yellow
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $output = & $script:java "@$argFile" 2>&1
    $exit = $LASTEXITCODE
    $sw.Stop()
    foreach ($line in $output) {
        $text = "$line"
        if ($text.Trim().Length -gt 0) { Write-Host "   $text" }
    }
    $lastLine = ""
    if (Test-Path $resultFile) {
        $content = Get-Content $resultFile -Encoding UTF8 -ErrorAction SilentlyContinue
        if ($content) {
            $nonEmpty = @($content | Where-Object { "$_".Trim().Length -gt 0 })
            if ($nonEmpty.Count -gt 0) { $lastLine = "$($nonEmpty[$nonEmpty.Count - 1])" }
        }
    }
    $passed = ($exit -eq 0)
    $script:results += [pscustomobject]@{
        Item = $Label
        Result = $(if ($passed) { "PASS" } else { "FAIL" })
        Seconds = [math]::Round($sw.Elapsed.TotalSeconds, 1)
        Detail = $(if ($lastLine) { $lastLine } else { "exit=$exit" })
    }
    Write-Host ""
}

$script:results = @()

Invoke-DesktopCheck -Name "selftest" -Label "引擎自检（代理内核 / mixed / 非管理员 TUN 拦截）" -ModeArgs @("--selftest")

$cefHome = $verifyHome
Invoke-DesktopCheck -Name "cef-selftest" -Label "内嵌 Chromium 自检（JS 桥 / WAA 空壳 / Cookie）" -ModeArgs @("--cef-selftest")

Invoke-DesktopCheck -Name "pg-selftest" -Label "Playground 渠道自检（签名器装配 / Cookie Jar / 站点 Key / 未登录拒绝）" -ModeArgs @("--pg-selftest")

Invoke-DesktopCheck -Name "robin-selftest" -Label "Robin 渠道自检（OAuth 凭据 / PKCE / 换令牌 / 刷新 / 账号信息）" -ModeArgs @("--robin-selftest")

Invoke-DesktopCheck -Name "desktop-selftest" -Label "桌面外壳自检（单实例 / 系统托盘）" -ModeArgs @("--desktop-selftest")

if ($Tun) {
    Invoke-DesktopCheck -Name "tun-e2e" -Label "TUN 端到端实测（管理员）" -ModeArgs @("--tun-e2e")
} else {
    Write-Host "· 未执行管理员 TUN 实测（需要时加 -Tun，或双击 scripts\verify-tun-admin.bat）" -ForegroundColor DarkGray
    Write-Host ""
}

# ---------- 汇总 ----------
Write-Host "===== 验证汇总 =====" -ForegroundColor Cyan
$failed = 0
foreach ($r in $script:results) {
    $color = if ($r.Result -eq "PASS") { "Green" } else { "Red" }
    Write-Host ("{0,-6} {1,-60} {2,5}s  {3}" -f $r.Result, $r.Item, $r.Seconds, $r.Detail) -ForegroundColor $color
    if ($r.Result -ne "PASS") { $failed++ }
}
Write-Host ""
Write-Host "结果文件目录：$resultDir"
if ($failed -eq 0) {
    Write-Host "全部验证通过。" -ForegroundColor Green
    exit 0
} else {
    Write-Host "存在 $failed 项失败，请查看上方输出与结果文件。" -ForegroundColor Red
    exit 1
}
