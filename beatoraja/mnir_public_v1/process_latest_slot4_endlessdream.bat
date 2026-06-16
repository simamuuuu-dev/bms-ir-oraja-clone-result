@echo off
setlocal EnableExtensions

set "MNIR_DIR=%~dp0"
if "%MNIR_DIR:~-1%"=="\" set "MNIR_DIR=%MNIR_DIR:~0,-1%"
for %%I in ("%MNIR_DIR%\..") do set "BEATORAJA_HOME=%%~fI"

powershell -NoProfile -ExecutionPolicy Bypass -File "%MNIR_DIR%\workers\watch_replay_slot4.ps1" -Root "%MNIR_DIR%" -BeatorajaHome "%BEATORAJA_HOME%" -SourcePlayer "lr2oraja-endlessdream" -SourceJar "EndlessDream.jar" -Slot 4 -Once -ProcessLatestOnStart
set "EXITCODE=%ERRORLEVEL%"
if not "%EXITCODE%"=="0" pause
exit /b %EXITCODE%
