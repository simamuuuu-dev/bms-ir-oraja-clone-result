@echo off
setlocal EnableExtensions

set "MNIR_DIR=%~dp0"
if "%MNIR_DIR:~-1%"=="\" set "MNIR_DIR=%MNIR_DIR:~0,-1%"
for %%I in ("%MNIR_DIR%\..") do set "BEATORAJA_HOME=%%~fI"

set "JAVA_EXE=%BEATORAJA_HOME%\jre\bin\javaw.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=%BEATORAJA_HOME%\jdk\bin\javaw.exe"

set "LR2ORAJA_JAR=%BEATORAJA_HOME%\LR2oraja.jar"
set "SOURCE_JAR_NAME=LR2oraja.jar"
if not exist "%LR2ORAJA_JAR%" (
  set "LR2ORAJA_JAR=%BEATORAJA_HOME%\lr2oraja.jar"
  set "SOURCE_JAR_NAME=lr2oraja.jar"
)
set "CLASSPATH=%LR2ORAJA_JAR%;%BEATORAJA_HOME%\ir\*"

if not exist "%JAVA_EXE%" (
  echo [ERROR] Missing bundled javaw.exe under "%BEATORAJA_HOME%\jre\bin" or "%BEATORAJA_HOME%\jdk\bin".
  pause
  exit /b 1
)
if not exist "%LR2ORAJA_JAR%" (
  echo [ERROR] Missing LR2oraja.jar or lr2oraja.jar under "%BEATORAJA_HOME%".
  pause
  exit /b 1
)

for %%D in (logs replays requests results payloads queue records state summaries) do (
  if not exist "%MNIR_DIR%\%%D" mkdir "%MNIR_DIR%\%%D"
)

set "_JAVA_OPTIONS=-Dsun.java2d.opengl=true -Dawt.useSystemAAFontSettings=on -Dswing.aatext=true -Dswing.defaultlaf=com.sun.java.swing.plaf.gtk.GTKLookAndFeel"

echo [INFO] Starting public-v1 slot4 watcher. No javaagent is used.
start "mnir-public-v1-lr2oraja-watch" powershell -NoProfile -ExecutionPolicy Bypass -File "%MNIR_DIR%\workers\watch_replay_slot4.ps1" -Root "%MNIR_DIR%" -BeatorajaHome "%BEATORAJA_HOME%" -SourcePlayer "lr2oraja" -SourceJar "%SOURCE_JAR_NAME%" -Slot 4

pushd "%BEATORAJA_HOME%"
echo [INFO] Launching stock LR2oraja.
echo [INFO] Replay slot 4 must be set to always save in LR2oraja config.
start "lr2oraja-public-v1" /wait "%JAVA_EXE%" ^
  -Xms1024m -Xmx4096m ^
  -cp "%CLASSPATH%" ^
  -Djava.util.logging.config.file=logging.properties ^
  bms.player.beatoraja.MainLoader
popd

endlocal
