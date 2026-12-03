# 第三方二进制说明（hakios-runtime-deps）

这个压缩包只包含**可以再分发**的运行时文件，用于补齐源码仓库故意不带的二进制。
把它解到仓库根目录即可（`./tools/unpack-runtime.sh <tarball>`）。

## 包含什么

```
app/src/main/jniLibs/arm64-v8a/*.so     70 个：QEMU 主程序 + 69 个依赖库
app/src/main/assets/firmware/AAVMF_CODE.fd.gzp
app/src/main/assets/firmware/AAVMF_VARS.fd.gzp
```

## 不包含什么，以及为什么

| 文件 | 原因 |
|---|---|
| `hakios/payload.bin` | 内含 Apple 的 XNU 内核与 `root.apfs`，属 Apple 专有内容，不随本项目分发 |
| `hakios/loader.efi` | 由 Apple `DeviceTree.d22ap.im4p` 派生 |
| `firmware/gunyah-boot.fd` | 从设备固件提取 |
| `image/assets/system/system.apfs.hki.*` | iOS 16.5 系统镜像，体积 2.3 GB 且属 Apple 专有内容 |

这四项必须由使用者自行准备，并自行承担相应许可责任。

## QEMU 与依赖库

- 来源：Termux 的 arm64 构建，`qemu-system-aarch64` 11.1.3（headless）。
- 许可：**GPL-2.0**（QEMU 本体）；依赖库各自沿用其上游许可（LGPL-2.1-or-later、GPL-2.0-or-later、BSD、MIT 等）。
- 本项目对二进制做的改动**只有打包层面**：
  1. `RPATH` 由 `/data/data/com.termux/files/usr/lib` 改为 `$ORIGIN`；
  2. 17 个库改名为 `lib*.so` 形式（例如 `libz.so.1` → `libz_1.so`），并同步修改 `SONAME` 与引用方的 `NEEDED`。
  **没有修改任何源代码**，因此对应的源码就是 Termux 打包的上游版本。
- 对应源码：<https://github.com/termux/termux-packages>（`qemu-system-aarch64` 及其依赖包），
  QEMU 上游：<https://gitlab.com/qemu-project/qemu>，版本 11.1.3。
- 如需本项目分发的这份二进制对应的完整源码，请在本仓库开 Issue 索取，会提供打包所用版本的源码归档。

## AAVMF 固件

- 来源：Debian `qemu-efi-aarch64` 包中的 `AAVMF_CODE.fd` 与 `AAVMF_VARS.fd`，gzip 后改名 `.gzp`
  （`.gz` 后缀会被 aapt2 自动解压并去掉后缀，导致 128 MB 原始固件进包）。
- 许可：**BSD-2-Clause-Patent**（EDK2）。上游：<https://github.com/tianocore/edk2>。

## 免责

二进制按「现状」提供，不附带任何担保。请自行确认在你的使用场景下符合上述许可，
尤其是 GPL-2.0 对再分发的要求。
