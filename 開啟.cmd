@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo 建置 APK 中...
call "%~dp0gradlew.bat" assembleDebug -q
if errorlevel 1 (
  echo 建置失敗
  pause
  exit /b 1
)
for /f "tokens=2 delims='" %%v in ('findstr /c:"versionName" app\build.gradle') do set "VER=%%v"
set "APK=檔案管理-Claude版-v%VER%.apk"
copy /y "app\build\outputs\apk\debug\app-debug.apk" "%APK%" >nul
echo 已產生 %APK%
adb get-state >nul 2>&1
if errorlevel 1 (
  echo 沒偵測到 USB 連線的手機，請把 %APK% 傳到手機安裝。
  explorer /select,"%~dp0%APK%"
) else (
  echo 偵測到手機，安裝中...
  adb install -r "%APK%"
)
pause