#!/bin/bash
# 在 PC 上把 HakiOS 的产物推进手机的 App 私有目录。
#
# 用法：
#   tools/prepare-images.sh <hakios源码目录>
#
# 前提：手机已连 adb、App 已装过一次（这样外部目录才存在）。
set -euo pipefail

HAKIOS=${1:-}
PKG=dev.hakios.vm
EXT=/sdcard/Android/data/$PKG/files

if [ -z "$HAKIOS" ] || [ ! -d "$HAKIOS" ]; then
	echo "用法: $0 <hakios-xnu-kernel 源码目录>" >&2
	exit 1
fi

need() {
	[ -f "$1" ] || { echo "缺少 $1" >&2; exit 1; }
}

SYS=$HAKIOS/userland/system.apfs
ROOT=$HAKIOS/userland/root.apfs
LOADER=$HAKIOS/xnuloader/loader.efi
PAYLOAD=$HAKIOS/qemu/payload.bin

need "$SYS"
need "$LOADER"

echo "== 设备 =="
adb get-state || { echo "手机没连上" >&2; exit 1; }

echo "== 确保外部目录存在 =="
adb shell mkdir -p "$EXT/images"

echo "== 推 system.apfs（2.4 GB，慢）=="
adb push "$SYS" "$EXT/images/system.apfs"

if [ -f "$ROOT" ]; then
	echo "== 推 root.apfs =="
	adb push "$ROOT" "$EXT/images/root.apfs"
fi

echo "== 推 loader / payload（也可以直接放 assets 里重编 App）=="
adb shell mkdir -p "$EXT/staged"

if [ -f "$LOADER" ]; then
	echo "   loader.efi -> $EXT/staged/loader.efi"
	adb push "$LOADER" "$EXT/staged/loader.efi"
else
	echo "   跳过 loader.efi（没有）"
fi

if [ -f "$PAYLOAD" ]; then
	echo "   payload.bin -> $EXT/staged/payload.bin"
	adb push "$PAYLOAD" "$EXT/staged/payload.bin"
else
	echo "   跳过 payload.bin（没有，需先跑 mkpayload.py）"
fi

echo
echo "完成。启动 App，点「启动」。"
echo "若 App 报缺文件，说明它只认 assets 里的，需要把 loader.efi / payload.bin"
echo "放进 app/src/main/assets/hakios/ 后重新编译。"
