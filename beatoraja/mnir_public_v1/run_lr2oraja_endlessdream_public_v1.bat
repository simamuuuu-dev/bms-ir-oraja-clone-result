@echo off
setlocal EnableExtensions

set "MNIR_DIR=%~dp0"
if "%MNIR_DIR:~-1%"=="\" set "MNIR_DIR=%MNIR_DIR:~0,-1%"
for %%I in ("%MNIR_DIR%\..") do set "BEATORAJA_HOME=%%~fI"

set "JAVA_EXE=%BEATORAJA_HOME%\jre\bin\javaw.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=%BEATORAJA_HOME%\jdk\bin\javaw.exe"

set "ENDLESS_JAR=%BEATORAJA_HOME%\EndlessDream.jar"
set "CLASSPATH=%ENDLESS_JAR%;%BEATORAJA_HOME%\ir\*"

if not exist "%JAVA_EXE%" (
  echo [ERROR] Missing bundled javaw.exe under "%BEATORAJA_HOME%\jre\bin" or "%BEATORAJA_HOME%\jdk\bin".
  pause
  exit /b 1
)
if not exist "%ENDLESS_JAR%" (
  echo [ERROR] Missing EndlessDream.jar: %ENDLESS_JAR%
  pause
  exit /b 1
)

for %%D in (logs replays requests results payloads queue records state summaries) do (
  if not exist "%MNIR_DIR%\%%D" mkdir "%MNIR_DIR%\%%D"
)

set "_JAVA_OPTIONS=-Dsun.java2d.opengl=true -Dawt.useSystemAAFontSettings=on -Dswing.aatext=true -Dswing.defaultlaf=com.sun.java.swing.plaf.gtk.GTKLookAndFeel"
set "SHUT_UP_TACHI=yes"

echo [INFO] Starting public-v1 slot4 watcher for LR2oraja-EndlessDream. No javaagent is used.
start "mnir-public-v1-endlessdream-watch" powershell -NoProfile -ExecutionPolicy Bypass -File "%MNIR_DIR%\workers\watch_replay_slot4.ps1" -Root "%MNIR_DIR%" -BeatorajaHome "%BEATORAJA_HOME%" -SourcePlayer "lr2oraja-endlessdream" -SourceJar "EndlessDream.jar" -Slot 4

pushd "%BEATORAJA_HOME%"
echo [INFO] Launching LR2oraja-EndlessDream.
echo [INFO] Replay slot 4 must be set to always save in EndlessDream/LR2oraja config.
start "lr2oraja-endlessdream-public-v1" /wait "%JAVA_EXE%" ^
  -Xms1024m -Xmx4096m ^
  -cp "%CLASSPATH%" ^
  -Djava.util.logging.config.file=logging.properties ^
  bms.player.beatoraja.MainLoader
popd

endlocal
