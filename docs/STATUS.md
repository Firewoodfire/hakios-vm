# 现状说明

这份文档回答一个问题：**拿到这个仓库，你到底能做什么、不能做什么。**
不写愿景，只写已验证的事实和已知的缺口。

- 仓库：<https://github.com/Firewoodfire/hakios-vm>
- 成品：<https://github.com/Firewoodfire/hakios-vm/releases/tag/v1.2.28-gunyah>
- 许可证：源码 MIT；随包分发的第三方二进制见 [third_party/RUNTIME-NOTICE.md](../third_party/RUNTIME-NOTICE.md)

---

## 1. 这个仓库是什么

一个 Android 应用（`dev.hakios.vm`），把 QEMU 内嵌进去，用来启动
[HakiOS](https://github.com/oosexgang/hakios-xnu-kernel) 移植的 XNU 内核和 iOS 16.5 用户态。

它是**虚拟机前端**，不是模拟器套壳、不是改过的 AOSP、不是越狱工具。

## 2. 三种用法，前提各不同

| 你想做什么 | 需要下载什么 | 能不能成 |
|---|---|---|
| 直接装成品跑 | Release 里两个 APK 分卷，`tools/join-apk.sh` 拼回 | ✅ 能装能启动；能否出画面见第 4 节 |
| 自己从源码编译 | 仓库 + `hakios-runtime-deps-1.2.28.tar.gz` | ✅ 能编出可安装的 APK，但**开不了机**（缺镜像） |
| 完整从零构建 | 还要自己准备 Apple 派生的 payload / loader / 系统镜像 | ⚠️ 取决于你自己镜像的来源是否合法 |

## 3. 缺什么，为什么缺

仓库里**没有**这四样，这是有意为之：

| 文件 | 大小 | 为什么不在仓库 |
|---|---|---|
| `hakios/payload.bin` | 23 MB | 内含 Apple 的 XNU 内核与 `root.apfs`，属 Apple 专有内容 |
| `hakios/loader.efi` | 69 KB | 由 Apple `DeviceTree.d22ap.im4p` 派生 |
| `firmware/gunyah-boot.fd` | 4 MB | 从设备固件提取 |
| `image/.../system.apfs.hki.*` | 2.3 GB | iOS 16.5 系统镜像，Apple 专有，且远超 GitHub 限制 |

另外两样**体积原因**进不了 Git，但已经放在 Release 里（可再分发）：

- QEMU 与 69 个依赖库（143 MB）：单个 `libqemu-system-aarch64.so` 就 106 MB，超过 Git 单文件 100 MB 限制；
- AAVMF 固件（1.3 MB）：与上面打包在一起。

APK 本身 2.48 GB，超过 GitHub Release 单个附件 2 GiB 的上限，所以切成两个分卷。

## 4. 验证到哪一步（如实）

| 项目 | 状态 | 依据 |
|---|---|---|
| 源码在干净克隆里能编译 | ✅ | 全新 `git clone` + 解依赖包 → `BUILD SUCCESSFUL`，产物 62.5 MB，含 70 个 `lib/arm64-v8a/*.so` |
| 纯逻辑单元测试 | ✅ 79/79 | 见 [BUILD.md](../BUILD.md) 里的 `--tests` 命令 |
| 全量单元测试 | ❌ 158 个用例 23 失败 | 22 个是 Robolectric 缺 `conscrypt_openjdk_jni-linux-aarch_64`；1 个是 `RealPayloadTest` 夹具漂移（期望 16809112，实际 19804856） |
| 成品 APK 完整性 | ✅ | 2,481,871,398 字节，SHA-256 `5aab6aeb27c7e8cb5df80899c136226b610be6ecacfe9533a53de63c41b33655`，v2+v3 签名 |
| TCG 路径拉起 QEMU | ⚠️ 部分 | 真机日志确认 QEMU 进程、`cmdline` 与 `physbase` 写入、8 核全开；**出画面未确认** |
| Gunyah 路径 | ⚠️ 仅串口诊断 | 能创建 VM、拿到串口输出；`fw_cfg` DMA 在 `0x09020010` 处退出码 86，**未进入内核** |
| iOS 桌面 | ❌ 未达成 | 上面两条路都还没走到 `WindowServer` |
| 界面外观 | ⚠️ 未在真机核对 | 深浅色与对比度是静态计算（5.44–16.98），实际观感没有截图证据 |

**不要把「VM 起来了」「串口有输出」当成「iOS 跑起来了」。**

## 5. 已知问题

1. **Gunyah 的 fw_cfg DMA 不可用**：`0x09020010` 退出码 86，这是当前卡住启动的位置。
2. **全量测试 23 个失败**：22 个是环境问题（aarch64 上 Robolectric 起不来），1 个是测试与 `payload.bin` 版本不同步。
3. **界面未经真机核对**：1.2.28 的视觉改动只做了静态验证。
4. **能力边界**：登录 Apple ID / App Store、蜂窝、Wi-Fi、蓝牙都不可用——密钥在 Secure Enclave 里，虚拟机没有。

## 6. 如果你有合法来源的镜像，怎么补齐

```sh
git clone https://github.com/Firewoodfire/hakios-vm.git
cd hakios-vm
curl -LO https://github.com/Firewoodfire/hakios-vm/releases/download/v1.2.28-gunyah/hakios-runtime-deps-1.2.28.tar.gz
./tools/unpack-runtime.sh hakios-runtime-deps-1.2.28.tar.gz   # QEMU + 固件就位
# 然后自行准备下面三样，放到对应路径：
#   app/src/main/assets/hakios/payload.bin
#   app/src/main/assets/hakios/loader.efi
#   image/assets/system/system.apfs.hki.000 … .002
./tools/check-assets.sh        # 逐项确认
./tools/check-assets.sh --pack # 通过后打包
```

缺件时**不会静默失败**：编译前会打印缺哪几项，装上去点「启动」会停在「运行文件不完整」并逐条列出。

## 7. 法律与免责

iOS 的许可限定只能在 Apple 品牌设备上运行，本项目跑 iOS 用户态属于违反该许可的灰色地带，
只适合研究、复现、演示。**不要商用，不要分发打包好的 iOS 镜像。**

源码按 MIT 提供；QEMU 是 GPL-2.0，AAVMF 是 BSD-2-Clause-Patent，
再分发时请遵守各自许可，详见 [third_party/RUNTIME-NOTICE.md](../third_party/RUNTIME-NOTICE.md)。
