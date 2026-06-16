@echo off
setlocal EnableExtensions

set "MNIR_DIR=%~dp0"
if "%MNIR_DIR:~-1%"=="\" set "MNIR_DIR=%MNIR_DIR:~0,-1%"
for %%I in ("%MNIR_DIR%\..") do set "BEATORAJA_HOME=%%~fI"

set "JAVA_EXE=%BEATORAJA_HOME%\jdk\bin\java.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=%BEATORAJA_HOME%\jre\bin\java.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=java"

set "ENDLESS_JAR=%BEATORAJA_HOME%\EndlessDream.jar"
set "OPENJFX_PATH=%BEATORAJA_HOME%\javafx-sdk\lib"
set "ADD_MODULES=javafx.controls,javafx.fxml"
set "CLASSPATH=%ENDLESS_JAR%;%BEATORAJA_HOME%\ir\*"

if not exist "%ENDLESS_JAR%" (
  echo [ERROR] Missing EndlessDream.jar: %ENDLESS_JAR%
  pause
  exit /b 1
)
if not exist "%OPENJFX_PATH%" (
  echo [ERROR] Missing JavaFX lib directory: %OPENJFX_PATH%
  pause
  exit /b 1
)

for %%D in (logs replays requests results payloads queue records state) do (
  if not exist "%MNIR_DIR%\%%D" mkdir "%MNIR_DIR%\%%D"
)

set "_JAVA_OPTIONS=-Dsun.java2d.opengl=true -Dawt.useSystemAAFontSettings=on -Dswing.aatext=true -Dswing.defaultlaf=com.sun.java.swing.plaf.gtk.GTKLookAndFeel"
set "JVM_OPTIONS=-XX:+UseShenandoahGC -XX:+ExplicitGCInvokesConcurrent -XX:+TieredCompilation -XX:+UseNUMA -XX:+AlwaysPreTouch -XX:+UsePerfData -XX:+UseThreadPriorities -XX:+ShowCodeDetailsInExceptionMessages"
set "SHUT_UP_TACHI=yes"

echo [INFO] Starting public-v1 slot4 watcher for LR2oraja-EndlessDream. No javaagent is used.
start "mnir-public-v1-endlessdream-watch" powershell -NoProfile -ExecutionPolicy Bypass -File "%MNIR_DIR%\workers\watch_replay_slot4.ps1" -Root "%MNIR_DIR%" -BeatorajaHome "%BEATORAJA_HOME%" -SourcePlayer "lr2oraja-endlessdream" -SourceJar "EndlessDream.jar" -Slot 4

pushd "%BEATORAJA_HOME%"
echo [INFO] Launching LR2oraja-EndlessDream.
echo [INFO] Replay slot 4 must be set to always save in EndlessDream/LR2oraja config.
start "lr2oraja-endlessdream-public-v1" /abovenormal /wait /b "%JAVA_EXE%" ^
  -Xms4g -Xmx4g ^
  --module-path "%OPENJFX_PATH%" ^
  --add-modules %ADD_MODULES% ^
  %JVM_OPTIONS% ^
  -cp "%CLASSPATH%" ^
  -Djava.util.logging.config.file=logging.properties ^
  bms.player.beatoraja.MainLoader
popd

endlocal
