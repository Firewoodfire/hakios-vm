#!/usr/bin/env python3
"""
把 system.apfs 打成 APK 内使用的分块压缩容器（.hki），并生成 Kotlin 常量。

## 为什么要分块压缩

启动时镜像要落到 guest 物理内存的固定偏移（3016 MiB 处）。一条 gzip 流只能从头顺解，
分块后每块的压缩长度已知，解压时按顺序边解边写，一趟线性 IO 就够。
细节见 ImageContainer.kt 的注释。

## 为什么要分卷

AGP 打包 asset 时对单个文件用了 32 位长度的数组，超过 2 GiB 直接
`Required array size too large`。而 zip 单个 entry 也有 4 GiB 上限。
所以切成固定大小的卷（默认 900 MiB），App 侧用 SequenceInputStream 串起来，
对上层仍然是一条连续字节流 —— 索引格式完全不用改。

用法：
    tools/embed-image.py <system.apfs> <out_prefix> [--workers N] [--volume-mb 900]

输出：
    <out_prefix>.000, .001, ...      容器分卷
    app/src/main/java/dev/hakios/vm/image/ImageInfo.kt   版本常量（自动生成）
"""
import argparse
import concurrent.futures as cf
import hashlib
import os
import struct
import sys
import time
import zlib

MAGIC = b"HAKI"
VERSION = 1
HEADER = 48


def varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def compress_block(args):
    idx, raw, level = args
    return idx, len(raw), zlib.compress(raw, level)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("source")
    ap.add_argument("output_prefix")
    ap.add_argument("--workers", type=int, default=min(8, os.cpu_count() or 4))
    ap.add_argument("--block-size", type=int, default=4, help="MiB")
    ap.add_argument("--volume-mb", type=int, default=900, help="每个分卷的目标大小")
    ap.add_argument("--level", type=int, default=6)
    ap.add_argument("--kotlin-out", default=None)
    args = ap.parse_args()

    src = args.source
    raw_size = os.path.getsize(src)
    bs = args.block_size * 1024 * 1024
    nblocks = (raw_size + bs - 1) // bs

    t0 = time.time()
    print(f"源镜像 {raw_size:,} 字节，{nblocks} 块 × {args.block_size} MiB", flush=True)

    tmp_dir = args.output_prefix + ".blocks"
    os.makedirs(tmp_dir, exist_ok=True)

    comp_lens = [0] * nblocks
    raw_lens = [0] * nblocks

    def feed():
        with open(src, "rb") as f:
            for i in range(nblocks):
                yield i, f.read(bs), args.level

    done = 0
    with cf.ProcessPoolExecutor(max_workers=args.workers) as ex:
        for idx, rlen, comp in ex.map(compress_block, feed(), chunksize=1):
            with open(os.path.join(tmp_dir, f"{idx:06d}"), "wb") as o:
                o.write(comp)
            comp_lens[idx] = len(comp)
            raw_lens[idx] = rlen
            done += 1
            if done % 64 == 0 or done == nblocks:
                el = time.time() - t0
                print(f"  压缩 {done}/{nblocks}  已处理 {done * bs / 1024 / 1024:.0f} MiB  "
                      f"{el:.0f}s  预计剩余 {el / done * (nblocks - done):.0f}s", flush=True)

    print("  计算整体 CRC32 …", flush=True)
    crc = 0
    with open(src, "rb") as f:
        for chunk in iter(lambda: f.read(16 << 20), b""):
            crc = zlib.crc32(chunk, crc)
    crc &= 0xFFFFFFFF

    # 索引区：varint(压缩长度) + varint(原始长度与 block_size 的差)
    tokens = bytearray()
    for i in range(nblocks):
        tokens += varint(comp_lens[i])
        tokens += varint(raw_lens[i] if i == 0 else bs - raw_lens[i])

    data_offset = HEADER + len(tokens)

    header = bytearray(HEADER)
    header[0:4] = MAGIC
    struct.pack_into("<I", header, 4, VERSION)
    struct.pack_into("<Q", header, 8, raw_size)
    struct.pack_into("<I", header, 16, bs)
    struct.pack_into("<I", header, 20, nblocks)
    struct.pack_into("<Q", header, 24, HEADER)
    struct.pack_into("<Q", header, 32, len(tokens))
    struct.pack_into("<Q", header, 40, data_offset)

    volume_limit = args.volume_mb * 1024 * 1024
    paths = []
    h = hashlib.sha256()
    state = {"buf": 0, "idx": 0, "out": None}

    def new_volume():
        if state["out"]:
            state["out"].close()
        p = f"{args.output_prefix}.{state['idx']:03d}"
        paths.append(p)
        state["out"] = open(p, "wb")
        state["idx"] += 1

    def emit(data: bytes):
        state["out"].write(data)
        h.update(data)

    new_volume()
    emit(bytes(header))
    emit(bytes(tokens))
    state["buf"] = len(header) + len(tokens)

    print(f"  写出分卷（每卷 ≤ {args.volume_mb} MiB）…", flush=True)
    for i in range(nblocks):
        with open(os.path.join(tmp_dir, f"{i:06d}"), "rb") as f:
            chunk = f.read()
        if state["buf"] and state["buf"] + len(chunk) > volume_limit:
            new_volume()
            state["buf"] = 0
        emit(chunk)
        state["buf"] += len(chunk)

    if state["out"]:
        state["out"].close()

    for i in range(nblocks):
        os.unlink(os.path.join(tmp_dir, f"{i:06d}"))
    os.rmdir(tmp_dir)

    total = sum(os.path.getsize(p) for p in paths)
    image_id = h.hexdigest()[:16]

    print(f"完成：{raw_size:,} → {total:,} 字节（{raw_size / total:.2f}×），{len(paths)} 卷，"
          f"用时 {time.time() - t0:.0f}s")
    for p in paths:
        print(f"  {os.path.basename(p)}  {os.path.getsize(p) / 1024 / 1024:.0f} MiB")
    print(f"  CRC32 = {crc:08x}   image_id = {image_id}")

    kt = args.kotlin_out or os.path.join(
        os.path.dirname(os.path.abspath(__file__)), "..",
        "app/src/main/java/dev/hakios/vm/image/ImageInfo.kt")
    kt = os.path.abspath(kt)
    base = os.path.basename(args.output_prefix)
    with open(kt, "w") as f:
        f.write(f"""package dev.hakios.vm.image

/**
 * 由 tools/embed-image.py 自动生成，**不要手改**。
 *
 * 换镜像时重新跑一次脚本，ID 变了 App 会判定本机镜像过期并自动重新解压。
 */
object ImageInfo {{
    /** 容器内容指纹，用于判断本机已经解压出来的镜像是否过期。 */
    const val ID = "{image_id}"

    /** 原始 system.apfs 字节数。 */
    const val RAW_SIZE = {raw_size}L

    /** 分卷所在的 assets 目录。 */
    const val DIR = "system"

    /** 分卷文件名前缀，完整名字是 {base}.000、{base}.001 … */
    const val BASE = "{base}"

    /** 分卷数量。 */
    const val VOLUMES = {len(paths)}

    /** 每个块解出的原始字节数。 */
    const val BLOCK_SIZE = {bs}

    /** 全部分卷加起来的大小。 */
    const val CONTAINER_SIZE = {total}L
}}
""")
    print(f"  已生成 {kt}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
