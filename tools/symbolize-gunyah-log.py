#!/usr/bin/env python3
"""Symbolize a Gunyah log only with a known ELF function anchor (never guess ASLR)."""
import argparse
import hashlib
import json
import re
import struct
import zipfile
from pathlib import Path


def symbols(data):
    if data[:6] != b"\x7fELF\x02\x01":
        raise ValueError("Expected little-endian ELF64")
    h = struct.unpack_from("<16sHHIQQQIHHHHHH", data)
    if h[2] != 183:
        raise ValueError("Expected AArch64 ELF")
    sections = [struct.unpack_from("<IIQQQQIIQQ", data, h[6] + i * h[11])
                for i in range(h[12])]
    result = {}
    for sec in sections:
        if sec[1] not in (2, 11) or not sec[9]:
            continue
        st = sections[sec[6]]
        names = data[st[4]:st[4] + st[5]]
        for off in range(sec[4], sec[4] + sec[5], sec[9]):
            n, info, _, _, value, size = struct.unpack_from("<IBBHQQ", data, off)
            if not value or not size or info & 15 != 2:
                continue
            end = names.find(b"\0", n)
            name = names[n:end].decode("utf-8", "replace")
            result[name] = (value, size)
    return result


def analyze(data, text):
    syms = symbols(data)
    anchors = [(name, int(addr, 16)) for name, addr in re.findall(
        r"CODE_ANCHOR symbol=(\w+) runtime=(0x[0-9a-fA-F]+)", text)]
    if not anchors:
        # This exact fw_cfg entry is RAMFB's callback in the verified 1.2.24 ELF.
        cb = re.findall(r"fw_cfg_write: COMPLETE entry=0x25 len=28 write_cb=(0x[0-9a-fA-F]+)", text)
        anchors = [("ramfb_fw_cfg_write", int(v, 16)) for v in cb]
    if not anchors:
        raise ValueError("No verified code anchor in log; refusing to guess ASLR")
    bases = set()
    for name, address in anchors:
        if name not in syms:
            raise ValueError("Anchor missing from ELF: " + name)
        bases.add(address - syms[name][0])
    if len(bases) != 1:
        raise ValueError("Code anchors disagree; ELF/log mismatch or mixed runs")
    base = bases.pop()
    if base < 0 or base & 4095:
        raise ValueError("Unaligned code bias; refusing to claim a symbol")
    out = {"nativeSha256": hashlib.sha256(data).hexdigest(),
           "loadBias": hex(base), "anchors": [n for n, _ in anchors], "registers": []}
    for pc, lr, sp in re.findall(r"PC=(0x[0-9a-fA-F]+) LR=(0x[0-9a-fA-F]+) SP=(0x[0-9a-fA-F]+)", text):
        frame = {"sp": sp}
        for label, addr in (("pc", pc), ("lr", lr)):
            offset = int(addr, 16) - base
            hits = [{"name": n, "offset": hex(offset - a)}
                    for n, (a, size) in syms.items() if a <= offset < a + size]
            frame[label] = {"runtime": addr, "elfOffset": hex(offset), "symbols": hits}
        out["registers"].append(frame)
    return out


def main():
    p = argparse.ArgumentParser(description=__doc__)
    g = p.add_mutually_exclusive_group(required=True)
    g.add_argument("--elf", type=Path)
    g.add_argument("--apk", type=Path)
    p.add_argument("--log", required=True, type=Path)
    args = p.parse_args()
    if args.apk:
        with zipfile.ZipFile(args.apk) as z:
            data = z.read("lib/arm64-v8a/libqemu-system-aarch64.so")
    else:
        data = args.elf.read_bytes()
    print(json.dumps(analyze(data, args.log.read_text()), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
