#!/bin/bash
# 一条命令出可安装的 APK（含 2.3 GB 系统镜像分卷）。
#
# 两步是必须分开的，原因写在 tools/pack-image.sh 头部：
#   AGP 打包 2.3 GiB 的 asset 会把 32 位长度的数组撑爆，
#   所以镜像分卷只能在 Gradle 出完 APK 之后用 `zip -0` 追加进去。
#
# 用法：
#   tools/build-apk.sh                  # debug 构建 + 打包
#   OUT=dist/my.apk tools/build-apk.sh  # 指定输出
#
# 可覆盖的环境变量：
#   ANDROID_HOME / ANDROID_SDK_ROOT   SDK 路径（默认 /opt/android-sdk）
#   ANDROID_BUILD_TOOLS               build-tools 路径（需含 zipalign、apksigner）
#   AAPT2                             aarch64 原生 aapt2（x86 容器里跑 aarch64 Gradle 才需要）
#   JAVA_HOME                         JDK 17
#   OUT                               输出 APK
#   SKIP_PACK=1                       只出未加镜像的瘦 APK（调试界面改动时用，快几十倍）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-arm64}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-$ANDROID_HOME/build-tools/34.0.0}"
export PATH="$ANDROID_BUILD_TOOLS:$JAVA_HOME/bin:$PATH"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"

# /tmp 常常是 tmpfs。打包峰值要 ~5 GB 临时空间，放在内存盘上会直接把机器吃掉。
if [ -z "${TMPDIR:-}" ] || [ "${TMPDIR}" = "/tmp" ]; then
    export TMPDIR="$HOME/tmp"
fi
mkdir -p "$TMPDIR"

GRADLE_ARGS=(
    :app:assembleDebug
    --console=plain
    --no-daemon
    -Dorg.gradle.jvmargs="-Xmx3g -Dfile.encoding=UTF-8"
)
# 在 aarch64 主机上跑 x86 版 Gradle 时，Maven 下发的 aapt2 是 x86-64 二进制，
# 会报 "Aapt2 Daemon startup failed"。指定一个原生 aapt2 即可。
if [ -n "${AAPT2:-}" ]; then
    GRADLE_ARGS+=("-Pandroid.aapt2FromMavenOverride=$AAPT2")
fi

echo "== Gradle 构建 =="
./gradlew "${GRADLE_ARGS[@]}"

BASE="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
[ -f "$BASE" ] || { echo "没有产物：$BASE" >&2; exit 1; }

if [ "${SKIP_PACK:-0}" = "1" ]; then
    echo
    echo "输出（瘦 APK，不含系统镜像，不能直接当安装包用）：$BASE"
    exit 0
fi

OUT="${OUT:-$ROOT/dist/HakiosVM-$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts | head -1).apk}"
echo "== 追加镜像 + 对齐 + 签名 =="
bash tools/pack-image.sh "$BASE" "$OUT" "$ROOT/image"
