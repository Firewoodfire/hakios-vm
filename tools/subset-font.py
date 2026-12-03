#!/usr/bin/env python3
"""
生成界面中文字体子集。

做法很土：把所有会被显示出来的文本源扫一遍，收集里面出现过的每一个字符，
再把这份字符集交给 pyftsubset。好处是绝不会漏字；代价是新增文案后忘了重跑，
那个字就会显示成豆腐块 —— 所以每次构建前都应该跑一次（build-deploy.sh 里有）。

字体来源：文泉驿微米黑（GPL v3 + 字体例外），实际只保留界面用到的百来个字。

用法：
    tools/subset-font.py [--source /path/to/font.ttf]
"""
import argparse
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "app/src/main/assets/fonts/ui.ttf")

# 基础符号：ASCII 可打印 + 中英标点 + 常用符号
BASE = (
    "".join(chr(c) for c in range(0x20, 0x7F))
    + "·—–…‰′″‹›«»„“”‘’‚"
    + "　、。，．：；？！（）【】〔〕《》〈〉「」『』…～￥·"
    + "×÷±≈≠≤≥∞∆∑√"
    + "←→↑↓⇧⇩"
    + "⁰¹²³⁴⁵⁶⁷⁸⁹₀₁₂₃₄₅₆₇₈₉"
    + "─│┌┐└┘├┤┬┴┼"
    + "█▉▊▋▌▍▎▏░▒▓"
    + "◀▶▲▼●○◎◇◆□■△▽"
)

SOURCES = [
    "app/src/main/res/values/strings.xml",
    "app/src/main/res/layout",
    "app/src/main/java",
]


def collect_chars() -> set:
    chars = set(BASE)
    for rel in SOURCES:
        path = os.path.join(ROOT, rel)
        files = []
        if os.path.isdir(path):
            for base, _, names in os.walk(path):
                files += [os.path.join(base, n) for n in names]
        else:
            files = [path]
        for f in files:
            if not f.endswith((".xml", ".kt", ".java")):
                continue
            with open(f, encoding="utf-8", errors="ignore") as fh:
                text = fh.read()
            # 只取非 ASCII，省得把代码里的标点塞进去（那些本来就在 BASE 里）
            for ch in text:
                if ord(ch) > 0x7F:
                    chars.add(ch)
    return chars


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--source", default=os.path.join(ROOT, "tools/fonts/source.ttf"))
    ap.add_argument("--out", default=OUT)
    args = ap.parse_args()

    if not os.path.exists(args.source):
        print(f"没有源字体 {args.source}，跳过（APK 里会回退到系统字体）", file=sys.stderr)
        return 0

    chars = collect_chars()
    text = "".join(sorted(chars))
    print(f"字符集 {len(chars)} 个")

    tmp = args.out + ".chars.txt"
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)

    cmd = [
        "pyftsubset", args.source,
        f"--output-file={args.out}",
        f"--text-file={tmp}",
        "--no-hinting",
        "--desubroutinize",
        "--layout-features=",
        "--drop-tables+=FFTM",
        "--name-IDs=*",
        "--recalc-bounds",
    ]
    r = subprocess.run(cmd, capture_output=True, text=True)
    os.unlink(tmp)
    if r.returncode != 0:
        print(r.stdout, r.stderr, file=sys.stderr)
        return r.returncode

    print(f"字体子集 {os.path.getsize(args.out) / 1024:.0f} KB -> {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
