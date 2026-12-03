#!/bin/bash
# 把系统镜像分卷塞进已经构建好的 APK，然后重新对齐 + 签名。
#
# 为什么不在 Gradle 里做：AGP 的 compressDebugAssets 会用 32 位长度的数组
# 去读每个 asset，2.3 GiB 的文件直接把堆撑爆（`Required array size too large` /
# `Java heap space`，两种都踩过）。而 zip 的 STORED 模式本来就是流式的，
# 交给系统 zip 命令反而更稳。
#
# 顺序很重要：追加 → 对齐 → 签名。反过来的话签名会失效（签名块在文件末尾，
# zipalign 重排后所有偏移都变了）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BT="${ANDROID_BUILD_TOOLS:-/opt/android-sdk/build-tools/34.0.0}"
ZIPALIGN="$BT/zipalign"
APKSIGNER="$BT/apksigner"

IN="${1:-$ROOT/app/build/outputs/apk/debug/app-debug.apk}"
OUT="${2:-$ROOT/dist/HakiosVM-1.1.1.apk}"
IMAGE_DIR="${3:-$ROOT/image}"

KS="${DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}"
KS_PASS="${DEBUG_KEYSTORE_PASS:-android}"

[ -f "$IN" ] || { echo "没有输入 APK：$IN" >&2; exit 1; }
[ -d "$IMAGE_DIR/assets/system" ] || { echo "没有镜像分卷：$IMAGE_DIR/assets/system" >&2; exit 1; }

mkdir -p "$(dirname "$OUT")"
TMP_BASE="$(realpath "${TMPDIR:-/tmp}")"
WORK="$(mktemp -d "$TMP_BASE/hakios-pack.XXXXXXXX")"
printf 'HakiOS packaging work directory\n' > "$WORK/.hakios-pack-work"
cleanup() {
    local resolved
    resolved="$(realpath "$WORK")"
    if [[ "$resolved" == "$WORK" && "$WORK" == "$TMP_BASE/hakios-pack."* && -f "$WORK/.hakios-pack-work" ]]; then
        printf '清理已核验临时目录：%s\n' "$resolved"
        rm -rf -- "${WORK:?}"
    else
        printf '临时目录身份未核实，不删除：%s\n' "$WORK" >&2
    fi
}
trap cleanup EXIT

echo "== 1/4 追加镜像分卷（不压缩）=="
cp "$IN" "$WORK/base.apk"
VOLS=("$IMAGE_DIR"/assets/system/system.apfs.hki.*)
[ -e "${VOLS[0]}" ] || { echo "分卷为空" >&2; exit 1; }
for v in "${VOLS[@]}"; do
    echo "   $(basename "$v")  $(( $(stat -c %s "$v") / 1024 / 1024 )) MiB"
done

# -0 不压缩，-X 不写额外属性，-q 安静。
# 在 image 目录下执行，这样 entry 名自然是 assets/system/xxx。
# 带上目录 entry：某些 ROM 的 AssetManager.list("system") 依赖它；
# 我们按文件名直读不依赖，但加上没坏处。
( cd "$IMAGE_DIR" && zip -0 -X -q "$WORK/base.apk" assets/system/ assets/system/system.apfs.hki.* )

echo "== 2/4 4 字节对齐 =="
"$ZIPALIGN" -f -p 4 "$WORK/base.apk" "$WORK/aligned.apk"

echo "== 3/4 签名 =="
if [ ! -f "$KS" ]; then
    echo "   没有 $KS，生成一个临时调试证书"
    keytool -genkeypair -keystore "$KS" -storepass "$KS_PASS" -keypass "$KS_PASS" \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"$APKSIGNER" sign \
    --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
    --out "$OUT" "$WORK/aligned.apk"

echo "== 4/4 校验 =="
"$APKSIGNER" verify --verbose --print-certs "$OUT"
python3 - "$OUT" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    names = z.namelist()
    assert len(names) == len(set(names)), "APK contains duplicate entries"
    volumes = [n for n in names if n.startswith("assets/system/system.apfs.hki.")]
    assert len(volumes) == 3, "Unexpected image volume count"
    print("   分卷 entry：", len(volumes))
    print("   总 entry：", len(names))
PY
echo
echo "完成：$OUT  ($(( $(stat -c %s "$OUT") / 1024 / 1024 )) MiB)"
