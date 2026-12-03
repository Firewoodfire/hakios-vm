#!/bin/sh
# 把 Release 里的分卷按顺序拼回 APK，并校验 SHA-256。
#
#   ./tools/join-apk.sh part-00.bin part-01.bin ...
#   ./tools/join-apk.sh parts/*.bin
#
# 分卷由 `split -b 1300M -d -a 2` 生成，按文件名排序即为原始顺序。
set -eu

if [ "$#" -eq 0 ]; then
    echo "用法: $0 <part-00.bin> <part-01.bin> ..." >&2
    exit 2
fi

OUT="${OUT:-HakiosVM-1.2.28-gunyah.apk}"
EXPECTED="5aab6aeb27c7e8cb5df80899c136226b610be6ecacfe9533a53de63c41b33655"

[ ! -e "$OUT" ] || { echo "已存在 $OUT，先移走它" >&2; exit 1; }

# 按传入顺序拼接；分卷数量不足时 split 产物会缺字节，靠哈希检出。
cat -- "$@" > "$OUT"
ACTUAL="$(sha256sum "$OUT" | cut -d' ' -f1)"

echo "输出: $OUT"
echo "大小: $(wc -c < "$OUT") 字节"
echo "SHA-256: $ACTUAL"

if [ "$ACTUAL" != "$EXPECTED" ]; then
    echo "校验失败：与发布的 1.2.28 成品不一致（分卷缺失或顺序错误）" >&2
    exit 1
fi
echo "校验通过。用 adb install -r $OUT 安装。"
