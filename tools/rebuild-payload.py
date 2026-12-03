#!/usr/bin/env python3
"""从 APK 里现有的 .hki 分卷还原出 system.apfs，再重新打 payload。

不重新 encode 镜像：分块容器是「索引 + zlib 块」的直接拼接，按索引解一遍就是原始字节，
比从 2.4 GB 的原始镜像重跑一次压缩快得多，也不会动 image_id（App 不会以为镜像换了）。

用法：rebuild-payload.py <apk> <out-apfs> <out-payload> [--cmdline "..." ...]
"""
import argparse
import os
import struct
import sys
import zlib


def reassemble_container(volumes):
    """把多个分卷按顺序当成一条字节流读。"""
    class Stream:
        def __init__(self, paths):
            self.fs = [open(p, 'rb') for p in paths]

        def read(self, n):
            out = b''
            while len(out) < n and self.fs:
                chunk = self.fs[0].read(n - len(out))
                if not chunk:
                    self.fs.pop(0).close()
                    continue
                out += chunk
            return out

    return Stream(volumes)


def varint(buf, at):
    n = 0
    shift = 0
    while True:
        b = buf[at]
        at += 1
        n |= (b & 0x7F) << shift
        if not b & 0x80:
            return n, at
        shift += 7


def extract(volumes, out_path):
    s = reassemble_container(volumes)
    header = s.read(48)
    assert header[:4] == b'HAKI', header[:4]
    version, = struct.unpack_from('<I', header, 4)
    raw_size, = struct.unpack_from('<Q', header, 8)
    bs, = struct.unpack_from('<I', header, 16)
    nblocks, = struct.unpack_from('<I', header, 20)
    token_len, = struct.unpack_from('<Q', header, 32)
    data_off, = struct.unpack_from('<Q', header, 40)
    tokens = s.read(token_len)
    assert len(tokens) == token_len

    at = 0
    comp, raw = [], []
    for i in range(nblocks):
        c, at = varint(tokens, at)
        d, at = varint(tokens, at)
        comp.append(c)
        raw.append(d if i == 0 else bs - d)

    with open(out_path, 'wb') as o:
        done = 0
        for i in range(nblocks):
            blob = s.read(comp[i])
            assert len(blob) == comp[i], (i, len(blob), comp[i])
            data = zlib.decompress(blob)
            assert len(data) == raw[i], (i, len(data), raw[i])
            o.write(data)
            done += len(data)
    got = os.path.getsize(out_path)
    print(f'容器 v{version}  {nblocks} 块  还原 {got:,} 字节（头部记 {raw_size:,}）')
    assert got == raw_size, '还原长度与头部不符'
    return got


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('apk')
    ap.add_argument('apfs')
    ap.add_argument('payload')
    ap.add_argument('--cmdline', action='append', default=[])
    ap.add_argument('--kernel')
    ap.add_argument('--ramdisk')
    ap.add_argument('--rdres')
    args = ap.parse_args()

    import zipfile
    z = zipfile.ZipFile(args.apk)
    names = sorted(n for n in z.namelist() if '/system.apfs.hki.' in n)
    assert names, 'APK 里没有镜像分卷'
    vols = []
    for n in names:
        p = f'/tmp/_reassemble_{os.path.basename(n)}'
        with open(p, 'wb') as o:
            with z.open(n) as f:
                while True:
                    c = f.read(32 << 20)
                    if not c:
                        break
                    o.write(c)
        vols.append(p)
        print(f'  抽出 {n}  {os.path.getsize(p) / 1048576:.0f} MiB')

    size = extract(vols, args.apfs)
    for p in vols:
        os.unlink(p)
    print(f'rdres = {size:x}')


if __name__ == '__main__':
    main()
