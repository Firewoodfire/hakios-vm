#!/usr/bin/env bash
# 从源码一路打到可安装的 APK。
#
# 相对于旧版的最大变化：系统镜像现在打进 APK 里了，不再需要单独推 2.4 GB 的文件。
# 代价是构建分成两步 —— 先让 Gradle 产出普通 APK，再把镜像分卷追加进去并重新签名。
#
# 前置：
#   /tmp/hakios-src/userland/system.apfs     （2.4 GB，由 HakiOS 的 userland/build.sh 产出）
#   /tmp/hakios-src/userland/root.apfs
#   /tmp/hakios-src/prebuilt/hakios-kernel
#   /tmp/hakios-src/xnuloader/loader.efi
#
# 产物：
#   dist/HakiosVM-1.1.1.apk                   可直接安装，内含镜像
#   dist/android-hakios-vm-source.zip         源码
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
SRC=${HAKIOS_SRC:-/tmp/hakios-src}
VER=1.2.10
DIST=$HERE/dist
ASSETS=$HERE/app/src/main/assets

echo "==> 1/6 检查素材"
SYS=$SRC/userland/system.apfs
[ -f "$SYS" ] || { echo "缺 $SYS（先跑 HakiOS 的 userland/build.sh）" >&2; exit 1; }
SYS_SIZE=$(stat -c %s "$SYS")
echo "    system.apfs: $((SYS_SIZE / 1048576)) MB"

echo "==> 2/6 生成 payload（kernel + root.apfs + rdres + physbase）"
if [ -f "$SRC/xnuloader/mkpayload.py" ] && [ -f "$SRC/prebuilt/hakios-kernel" ]; then
    RDRES=$(printf '%x' "$SYS_SIZE")
    # 这三样缺一个都会让真机变成「点了启动、什么都没有」，而且不报错：
    #   loader_return_after  内核卡住时主动把日志交回来（没有就永远静默）
    #   cpus=8               内核据此枚举 8 个核；只给 QEMU 的 -smp 不算数
    #   physbase             把内核窗口钉在 f4000000（= 0xFC000000 - RESIDENT_RD_OFFSET），
    #                        否则内存开到 10 GB 以上时窗口和镜像地址错开
    # cmdline 的槽位长度直接决定 App 之后能不能原地改写，所以这里就要写满（63 字节），
    # 别只写 epoch + virtio_input —— 那样 App 每次都得「删掉重摊再写」，而重摊出来的还是同一个短槽位。
    python3 "$SRC/xnuloader/mkpayload.py" \
        -o "$ASSETS/hakios/payload.bin" \
        kernel="$SRC/prebuilt/hakios-kernel" \
        ramdisk="$SRC/userland/root.apfs" \
        --rdres "$RDRES" \
        --physbase f4000000 \
        --cmdline "loader_return_after=900 epoch=$(date +%s) virtio_input=1 cpus=8"
    echo "    rdres=$RDRES  physbase=f4000000"
else
    echo "    跳过（沿用仓库里已有的 payload.bin）"
fi

echo "==> 3/6 打包镜像容器"
python3 "$HERE/tools/embed-image.py" "$SYS" "$HERE/image/assets/system/system.apfs.hki" \
    --workers "${WORKERS:-8}" --volume-mb 900

echo "==> 4/6 生成界面字体子集"
python3 "$HERE/tools/subset-font.py" || true

echo "==> 5/6 编译 APK"
cd "$HERE"
./gradlew :app:assembleDebug --console=plain -q

echo "==> 6/6 追加镜像 + 对齐 + 签名"
mkdir -p "$DIST"
bash "$HERE/tools/pack-image.sh" \
    "$HERE/app/build/outputs/apk/debug/app-debug.apk" \
    "$DIST/HakiosVM-$VER.apk" \
    "$HERE/image"

echo
echo "完成："
ls -lh "$DIST/HakiosVM-$VER.apk"
