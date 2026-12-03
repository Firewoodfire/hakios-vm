@echo off
REM HakiosVM 一键安装（Windows）
REM 现在只需要装一个 APK —— 系统镜像已经打在包里了。

setlocal
cd /d "%~dp0"

for %%f in (HakiosVM-*.apk) do set APK=%%f
if "%APK%"=="" (
    echo 找不到 APK：HakiosVM-*.apk 要和本脚本放一起
    pause
    exit /b 1
)

where adb >nul 2>&1
if errorlevel 1 (
    echo 没有 adb。装一个 Android Platform Tools，并把它加进 PATH：
    echo   https://developer.android.com/studio/releases/platform-tools
    pause
    exit /b 1
)

adb devices | findstr /r /c:"device$" >nul
if errorlevel 1 (
    echo 没有检测到设备。确认：
    echo   1. 手机用 USB 连上电脑
    echo   2. 「开发者选项 → USB 调试」已打开
    echo   3. 手机上点过「允许调试」
    pause
    exit /b 1
)

echo == 安装 %APK%（2.3 GB，传输需要一会儿）==
adb install -r -t "%APK%"

echo.
echo 装好了。手机上打开「HakiOS VM」，点「启动」。
echo 首次会展开 2.3 GB 系统镜像（1～3 分钟），之后每次都是秒开。
pause
