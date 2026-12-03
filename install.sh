#!/usr/bin/env bash
# HakiosVM 一键安装（macOS / Linux）
#
# 现在只需要装一个 APK —— 系统镜像已经打在包里了。
#
# 用法：
#   ./install.sh              装同目录的 HakiosVM-*.apk
#   ./install.sh -s <serial>  多台设备时指定序列号（adb devices 里看）
set -euo pipefail

cd "$(dirname "$0")"

APK=$(ls HakiosVM-*.apk 2>/dev/null | head -1 || true)
SERIAL=""

while [ $# -gt 0 ]; do
    case "$1" in
        -s|--serial) SERIAL="$2"; shift 2 ;;
        -h|--help)   sed -n '2,9p' "$0"; exit 0 ;;
        *) echo "未知参数：$1（用 --help 看用法）" >&2; exit 1 ;;
    esac
done

[ -n "$APK" ] || { echo "找不到 APK（HakiosVM-*.apk 要和本脚本放一起）" >&2; exit 1; }

command -v adb >/dev/null 2>&1 || {
    echo "没有 adb。装一个 Android Platform Tools：" >&2
    echo "  macOS:  brew install --cask android-platform-tools" >&2
    echo "  Ubuntu: sudo apt install android-tools-adb" >&2
    exit 1
}

ADB=(adb)
[ -n "$SERIAL" ] && ADB=(adb -s "$SERIAL")

if [ -z "$SERIAL" ]; then
    N=$("${ADB[@]}" devices | awk 'NR>1 && $2=="device"' | wc -l | tr -d ' ')
    if [ "$N" -eq 0 ]; then
        echo "没有检测到设备。确认：" >&2
        echo "  1. 手机用 USB 连上电脑" >&2
        echo "  2. 「开发者选项 → USB 调试」已打开" >&2
        echo "  3. 手机上点过「允许调试」" >&2
        exit 1
    elif [ "$N" -gt 1 ]; then
        echo "检测到多台设备，用 -s <serial> 指定：" >&2
        "${ADB[@]}" devices >&2
        exit 1
    fi
fi

SIZE=$(( $(stat -f%z "$APK" 2>/dev/null || stat -c %s "$APK") / 1024 / 1024 ))
echo "== 安装 $APK（$SIZE MB，传输需要一会儿）=="

# 2.3 GB 的包，默认超时可能不够，放到 30 分钟
"${ADB[@]}" install -r -t --no-streaming "$APK" || "${ADB[@]}" install -r -t "$APK"

echo
echo "装好了。手机上打开「HakiOS VM」，点「启动」。"
echo "首次会展开 2.3 GB 系统镜像（1～3 分钟），之后每次都是秒开。"
