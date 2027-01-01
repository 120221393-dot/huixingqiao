@echo off
chcp 65001 >nul
setlocal
rem TUN end-to-end test requires Administrator; UAC prompt will appear.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\verify-desktop.ps1" -Tun %*
set "RC=%ERRORLEVEL%"
echo.
if "%RC%"=="0" (
  echo [OK] TUN E2E and all other checks passed.
) else (
  echo [FAIL] Verification failed, exit code %RC%. See %TEMP%\hxq-verify-results
)
if "%~1"=="" pause
exit /b %RC%
