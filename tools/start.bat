@echo off
setlocal
cd /d "%~dp0"
chcp 65001 >nul
set "HTTP_PROXY="
set "HTTPS_PROXY="
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0service.ps1" -Action Start
set "result=%errorlevel%"
if not "%result%"=="0" pause
exit /b %result%
