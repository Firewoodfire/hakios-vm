# 构建说明（源码仓库不含二进制）

**想直接用成品**：去 [Releases](https://github.com/Firewoodfire/hakios-vm/releases) 下载 APK 分卷，
用 `tools/join-apk.sh` 拼回并校验哈希，再 `adb install -r`。不需要自己编译。

想自己构建，看下面这些需要补齐的文件。

本仓库按「源码 + 脚本」发布。下面这些文件体积过大、或属于第三方/Apple 的二进制，
**不进入 Git**，需要你自己准备到对应路径，否则 `assembleDebug` 能编过但装出来跑不起来。

## 克隆之后先跑这个

```sh
./tools/check-assets.sh          # 逐项检查，缺什么、去哪拿都写清楚
./tools/check-assets.sh --pack   # 检查通过后直接打包 APK
```

### 少踩一个坑：直接下「可再分发包」

QEMU 与依赖库（143 MB）和 AAVMF 固件不用自己从 Termux/Debian 折腾，
Release 里有一个只含**可再分发**部分的压缩包：

```sh
curl -LO https://github.com/Firewoodfire/hakios-vm/releases/download/v1.2.28-gunyah/hakios-runtime-deps-1.2.28.tar.gz
./tools/unpack-runtime.sh hakios-runtime-deps-1.2.28.tar.gz
```

脚本会先校验包内每个文件的 SHA-256，再解到正确路径，最后跑一遍 `check-assets.sh`。
许可与来源写在 `third_party/RUNTIME-NOTICE.md`（QEMU 是 GPL-2.0，AAVMF 是 BSD-2-Clause-Patent）。

**包里没有 Apple 派生的三样**：`payload.bin`、`loader.efi`、`system.apfs.hki.*`。
它们不随本项目分发，必须自己准备，这一点无法通过打包绕过。

缺件时**不会静默失败**，各阶段表现如下：

| 阶段 | 缺件时的表现 |
|---|---|
| `assembleDebug` | 照常成功；`preBuild` 会先打印 `Runtime binaries missing: N` 和具体路径 |
| 安装后点「启动」 | 停在「运行文件不完整」，逐条列出缺哪一项（`VmService` 的 preflight 拦截，不会闪退或卡死） |
| `testDebugUnitTest` | 纯逻辑测试照常通过；依赖真实 payload / 镜像的用例用 `assumeTrue` 自动 skip |
| `tools/pack-image.sh` | 直接失败：没有镜像分卷 |

也就是说：**别人克隆下来能编译、能跑单元测试、能读懂代码，但装出的 APK 起不来虚拟机**。
这是有意的取舍——不放二进制是为了仓库能公开、也不夹带 Apple 的固件与镜像。

## 需要补齐的文件

| 路径 | 大小 | 来源 |
|---|---|---|
| `app/src/main/jniLibs/arm64-v8a/lib*.so` | ~143 MB | Termux 的 arm64 QEMU 构建，`patchelf` 改 rpath 为 `$ORIGIN` 并重命名为 `lib*.so`，见 README「内置的 QEMU 是怎么来的」 |
| `app/src/main/assets/hakios/payload.bin` | 23 MB | `tools/rebuild-payload.py` 用内核 + `root.apfs` + `rdres` 生成 |
| `app/src/main/assets/hakios/loader.efi` | 69 KB | `mkidentity.sh` 从 `DeviceTree.d22ap.im4p` 生成，clang + lld-link 编译 |
| `app/src/main/assets/firmware/AAVMF_CODE.fd.gzp`、`AAVMF_VARS.fd.gzp` | 1.3 MB | Debian `qemu-efi-aarch64`，gzip 后改后缀为 `.gzp` |
| `app/src/main/assets/firmware/gunyah-boot.fd` | 4 MB | 仅 Gunyah 路径需要，从设备固件提取 |
| `image/assets/system/system.apfs.hki.*` | 2.3 GB | iOS 16.5 的 `system.apfs`，由 `tools/prepare-images.sh` + `tools/embed-image.py` 分卷 |

`.gitignore` 已经把这些路径排除，`git status` 不会提示它们。

## 编译

```sh
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export ANDROID_BUILD_TOOLS=<你的 build-tools 目录>
./gradlew --offline --no-daemon :app:assembleDebug :app:testDebugUnitTest \
  -Pandroid.aapt2FromMavenOverride=<aapt2 的绝对路径>
```

- AGP 8.5.2 / Gradle 8.7 / JDK 17 / compileSdk 34 / minSdk 26，只出 arm64。
### 测试：全量是红的，纯逻辑子集是绿的

`./gradlew testDebugUnitTest` 在当前状态下共 158 个用例、**23 个失败**，原因分两类，
都不是「缺资产」造成的：

| 数量 | 失败原因 | 说明 |
|---|---|---|
| 22 | `UnsatisfiedLinkError: no conscrypt_openjdk_jni-linux-aarch_64` | Robolectric 在缺少 x86_64 conscrypt 原生库的环境（aarch64 Linux）上起不来，换 x86_64 主机或真机会消失 |
| 1 | `RealPayloadTest`：expected 16809112, was 19804856 | 测试里写死的 payload 尺寸与当前 `payload.bin` 版本不同步，已知夹具漂移，待修 |

去掉这两类之后，纯逻辑子集 79 个用例全绿：

```sh
./gradlew --offline --no-daemon :app:testDebugUnitTest \
  --tests 'dev.hakios.vm.SettingsCategoryTest' --tests 'dev.hakios.vm.MemoryCleanupPolicyTest' \
  --tests 'dev.hakios.vm.GunyahResourcesTest' --tests 'dev.hakios.vm.GunyahRunTest' \
  --tests 'dev.hakios.vm.LogFilesTest' --tests 'dev.hakios.vm.LogRetentionTest' \
  --tests 'dev.hakios.vm.QemuDiagnosticsTest' --tests 'dev.hakios.vm.PayloadTest' \
  --tests 'dev.hakios.vm.BootArgsTest' --tests 'dev.hakios.vm.VmBeatTest'
```

## 打包成可安装的 APK

```sh
bash tools/pack-image.sh app/build/outputs/apk/debug/app-debug.apk ../HakiosVM-x.y.z-gunyah.apk
```

`pack-image.sh` 会把系统镜像分卷追加进 APK（不压缩）、4 字节对齐并签名。产物 2.3–2.4 GB。

## 关于 Gunyah

1.2.x 的 Gunyah 路径需要设备暴露 `/dev/gunyah` 并且 root 可用。它当前只用于**限时串口诊断**：
能创建 VM、拿到串口输出，但 fw_cfg DMA 在 `0x09020010` 处退出码 86，还没进入内核，
所以**没有 iOS 画面**。不要把「VM 起来了」当成「iOS 跑起来了」。
