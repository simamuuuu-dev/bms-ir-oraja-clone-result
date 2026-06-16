@echo off
setlocal EnableExtensions

set "MNIR_DIR=%~dp0"
if "%MNIR_DIR:~-1%"=="\" set "MNIR_DIR=%MNIR_DIR:~0,-1%"

powershell -STA -NoProfile -ExecutionPolicy Bypass -File "%MNIR_DIR%\scripts\open_public_v1_launcher_gui.ps1"

endlocal
