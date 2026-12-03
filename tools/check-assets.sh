#!/bin/sh
# 检查「源码仓库」里故意不带的运行时二进制是否已补齐。
#
#   ./tools/check-assets.sh          # 只检查
#   ./tools/check-assets.sh --pack   # 检查通过后再打包 APK
#
# 缺件时退出码为 1，并逐条说明去哪里拿。
set -eu
cd "$(dirname "$0")/.."

ok=0
bad=0

# 路径 | 最小字节数 | 说明
check() {
    path="$1"; min="$2"; hint="$3"
    if [ ! -f "$path" ]; then
        printf '缺失  %-58s\n       %s\n' "$path" "$hint"
        bad=$((bad + 1))
        return
    fi
    size=$(wc -c < "$path" | tr -d ' ')
    if [ "$size" -lt "$min" ]; then
        printf '过小  %-58s %s 字节（至少 %s）\n       %s\n' "$path" "$size" "$min" "$hint"
        bad=$((bad + 1))
        return
    fi
    printf 'OK    %-58s %s 字节\n' "$path" "$size"
    ok=$((ok + 1))
}

echo '== QEMU 与依赖库（Termux arm64 构建，patchelf 改 rpath 为 $ORIGIN）=='
check app/src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so 50000000 \
    '见 README「内置的 QEMU 是怎么来的」'
qemu_deps=$(find app/src/main/jniLibs/arm64-v8a -name '*.so' 2>/dev/null | wc -l | tr -d ' ')
printf '      jniLibs 里共有 %s 个 .so\n' "$qemu_deps"

echo '== 固件（Debian qemu-efi-aarch64，gzip 后改名 .gzp）=='
check app/src/main/assets/firmware/AAVMF_CODE.fd.gzp 1000000 'apt-get download qemu-efi-aarch64，取 AAVMF_CODE.fd'
check app/src/main/assets/firmware/AAVMF_VARS.fd.gzp 1000    '同上，取 AAVMF_VARS.fd'

echo '== 引导与内核 =='
check app/src/main/assets/hakios/loader.efi   50000  'mkidentity.sh 生成后 clang + lld-link 编译'
check app/src/main/assets/hakios/payload.bin  20000000 'tools/rebuild-payload.py 生成'

echo '== Gunyah 路径（可选，只做串口诊断时才需要）=='
if [ -f app/src/main/assets/firmware/gunyah-boot.fd ]; then
    printf 'OK    %-58s %s 字节\n' app/src/main/assets/firmware/gunyah-boot.fd \
        "$(wc -c < app/src/main/assets/firmware/gunyah-boot.fd | tr -d ' ')"
else
    printf '可选  %-58s 没有则 Gunyah 路径不可用\n' app/src/main/assets/firmware/gunyah-boot.fd
fi

echo '== 系统镜像分卷（只有打包 APK 时才需要）=='
vols=$(find image/assets/system -name 'system.apfs.hki.*' 2>/dev/null | wc -l | tr -d ' ')
if [ "$vols" -ge 1 ]; then
    printf 'OK    %s 个分卷，合计 %s\n' "$vols" \
        "$(du -sh image/assets/system 2>/dev/null | cut -f1)"
else
    printf '缺少  image/assets/system/system.apfs.hki.*\n       tools/prepare-images.sh + tools/embed-image.py\n'
    bad=$((bad + 1))
fi

echo
if [ "$bad" -eq 0 ]; then
    echo "全部就绪（$ok 项）。"
else
    echo "还差 $bad 项：上面标「缺失/过小/缺少」的都要补齐，否则编译出的 APK 能装但启动不起来。"
    echo "只跑纯逻辑单元测试不需要这些文件。"
    exit 1
fi

if [ "${1:-}" = "--pack" ]; then
    exec bash tools/pack-image.sh \
        app/build/outputs/apk/debug/app-debug.apk \
        ../HakiosVM-gunyah.apk
fi
