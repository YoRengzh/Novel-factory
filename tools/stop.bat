@echo off
setlocal
cd /d "%~dp0"
chcp 65001 >nul
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0service.ps1" -Action Stop
set "result=%errorlevel%"
pause
exit /b %result%
