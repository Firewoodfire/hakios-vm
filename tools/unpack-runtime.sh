#!/bin/sh
# 把 Release 里的可再分发包解到仓库根目录，并校验每个文件的 SHA-256。
#
#   ./tools/unpack-runtime.sh ~/Downloads/hakios-runtime-deps-1.2.28.tar.gz
#
# 包内只含可再分发的部分（QEMU 与依赖库、AAVMF 固件）；
# Apple 派生的 payload / loader / 系统镜像仍需自行准备，见 BUILD.md。
set -eu
cd "$(dirname "$0")/.."

tarball="${1:-}"
if [ -z "$tarball" ] || [ ! -f "$tarball" ]; then
    echo "用法: $0 <hakios-runtime-deps-*.tar.gz>" >&2
    exit 2
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT INT TERM

tar -xzf "$tarball" -C "$tmp"

if [ ! -f "$tmp/SHA256SUMS.txt" ]; then
    echo "包里没有 SHA256SUMS.txt，来源可疑，已中止" >&2
    exit 1
fi

if ! (cd "$tmp" && sha256sum -c SHA256SUMS.txt >/dev/null); then
    echo "SHA-256 校验失败：包不完整或被改过" >&2
    exit 1
fi

mkdir -p app/src/main
cp -a "$tmp/app/src/main/jniLibs" app/src/main/
cp -a "$tmp/app/src/main/assets/firmware" app/src/main/assets/
chmod +x app/src/main/jniLibs/arm64-v8a/*.so 2>/dev/null || true

if [ -f "$tmp/NOTICE.md" ]; then
    mkdir -p third_party
    cp "$tmp/NOTICE.md" third_party/RUNTIME-NOTICE.md
fi

echo "已解开 $(find app/src/main/jniLibs -name '*.so' | wc -l | tr -d ' ') 个 .so 和 2 个固件。"
echo
exec ./tools/check-assets.sh
