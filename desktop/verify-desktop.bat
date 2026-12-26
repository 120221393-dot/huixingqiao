@echo off
chcp 65001 >nul
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\verify-desktop.ps1" %*
set "RC=%ERRORLEVEL%"
echo.
if "%RC%"=="0" (
  echo [OK] Huixingqiao Desktop verification passed.
) else (
  echo [FAIL] Huixingqiao Desktop verification failed, exit code %RC%.
)
if "%~1"=="" pause
exit /b %RC%
