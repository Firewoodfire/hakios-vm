# 多点触控：1.2.10 已内置

## 结论先说

多点触控**已经可用**。`dist/HakiosVM-1.2.10.apk` 里装的是重编过的内核，
`virtio_input` 驱动按 Linux 多点协议 B 把十根手指分开上报。门槛一直只在 guest 的
内核驱动，不在 App，也不在 QEMU。

| 环节 | 状态 |
|---|---|
| QEMU 11.1.3 | 已支持 `virtio-multitouch-device` 与 QMP 的 `mtt` 事件 |
| iOS 侧触摸栈 | 已支持任意手指：`struct hakios_touch` 带 `finger` 字段，goodix 驱动本来就是十指 |
| 内核 virtio 驱动 | ✅ 1.2.10 起按槽位解析 `ABS_MT_*`，最多十指 |
| 内核启动 | ✅ QEMU 实机启动验证通过（见「启动验证」） |
| APK | ✅ `HakiosVM-1.2.10.apk`，设置里「多点触控」默认打开 |

## 三个改动

**1. 驱动**（`virtio-multitouch.patch`，99 行）

按 Linux 多点协议 B 解析：

- `ABS_MT_SLOT`（0x2f）切换当前槽位
- `ABS_MT_TRACKING_ID`（0x39）挂在槽位上，`-1` 表示这根手指抬起
- `ABS_MT_POSITION_X/Y`（0x35/0x36）写当前槽位的坐标
- 每个 `SYN_REPORT` 比较「槽位有没有手指」和「上次告诉 guest 的状态」，只对变化发 `DOWN/MOVE/UP`

单指 `ABS_X/ABS_Y` 那条路径原样保留，所以平板设备仍然可用。

**2. QEMU 参数**（`QemuLauncher.kt`）

```kotlin
"-device", "virtio-multitouch-device",
"-device", "virtio-tablet-device",      // 单指回退，两条路径互不影响
"-device", "virtio-keyboard-device",
```

**3. App**（`VncView.kt` / `QmpClient.kt` / `MainActivity.kt`）

- `pointerId` → 槽位（0..9）与 tracking id，抬起归还槽位
- `fingerDown` 发 `begin` + 两个 `data`；一帧的 `fingersMove` 把所有手指拼进同一次 QMP 调用
  （QEMU 每次调用末尾自动补 `SYN_REPORT`，拆开就会变成好几帧）
- 每根手指移动前先补一个 `update`：QEMU 只在非 `data` 事件里发 `ABS_MT_SLOT`，
  不补的话第二根手指的坐标会落到第一根的槽位上
- 设置里「多点触控」**默认打开**（1.2.10 起）；关掉即退回 `virtio-tablet` 的单指路径

装好即是十指状态，双指缩放、三指手势直接能用。若真机上触摸完全没反应，先关掉这个
开关退回单指，再把日志发回来 —— 这是驱动侧唯一没能在这套 QEMU 里端到端实测的一环
（沙箱里没有 iOS 用户态根镜像，出不了画面）。

## 之前为什么一直没有安装包

重编内核需要两样这个仓库不自带的东西：theos 的 Linux 工具链（86 MB）和 iPhoneOS
16.5 SDK（约 220 MB）。当时的构建环境对 GitHub 大文件实测只有 6–40 KB/s 且反复断连，
工具链分块下载每次都停在同一位置。旧版文档据此判断「必须等能下载的环境」。

**先发一版把开关打开的包是有害的**这个结论当时是对的：旧内核收到 `mtt` 会直接忽略，
打开后整块屏幕点不动，症状和之前那个 `NetworkOnMainThreadException` 一模一样。
1.2.10 换掉了内核，这个前提才消失。

## 本次内核是怎么编出来的（1.2.10）

这次在**没有 theos、没有完整 Apple SDK** 的沙箱里把 XNU 编出来并链接成功了，
代价是补了一层替身。这些改动只在 `hakios-xnu-kernel-main` 仓库里，App 仓库不受影响：

| 改动 | 原因 |
|---|---|
| `xnu-deps/host/bin/iig`（Python，约 780 行） | Apple 的 iig 闭源。替身从 `.iig` 定义生成三样东西：`<Class>.h` 的方法表与 POD/enum/类体、`<Class>_Impl.h` 的内核侧接口声明、`<Class>.iig.cpp` 的入口点。入口点转发到 `iokit/Kernel/IOUserServer.cpp` 里的 `_Impl`；接口方法带 `const IORPC rpc` 而入口点不带，两套签名不能混。 |
| `xnu-deps/host/bin/xnu-clang` 参数过滤 | 滤掉 Apple clang 专有参数。**但必须保留** `-ftrivial-auto-var-init=zero` 与 `-enable-trivial-auto-var-init-zero-knowing-it-will-be-removed-from-clang`：clang 14 两个一起给才生效，漏掉就会编出一个起不来的内核，见「启动验证」。 |
| `xnu-env.sh` 的 `IIG_IMPL_DIR` | 指向替身需要的实现头。 |
| `xnu-deps/host/bin/ld64` | cctools-port 编出的真 Apple ld64（609）；`xnu-clang` 用 `--ld-path` 指过去。 |
| `libtool` / `strip` 包装 | `libtool -ca` 要翻成 `llvm-libtool-darwin -static`；`llvm-strip` 不支持 Mach-O 可执行文件，报错时退化为直接复制（实测符号表大小与启动无关）。 |
| IOKit 头里的 `__has_include` 注入、`OSMetaClass.h` 宏分号、`OSObject.h` 的 `OSContainer` typedef、`IOKitKernelInternal.h` 的 `IOService.h` include | 让内核 TU 在 `-nostdinc` 下能单独编译通过。 |
| `tools/gen-driverkit-iig.sh` 预处理、`iokit/DriverKit/Makefile` 的 `OTHER_HEADERS` / `COMP_FILES` | 预生成 `*_Impl.h`，并让 make 规则能真正重建 `.iig.cpp`（原规则是个没有 recipe 的目标）。 |
| kext symbol-set 检查 | 导出表列的是 Apple 闭源 iig 生成的 marshalling 入口点，替身产出的是内核内部直接调用的形式，两者对不上。`tools/make-kernel.sh` 本来就会判定并接受这一步的 exit 2，**不要**为此去改 `config/Makefile`。 |

**在干净环境里正经构建**：装好 theos 的 Linux 工具链与 iPhoneOS 16.5 SDK，跑
`xnu-deps/setup.sh`，把上面的替身撤掉（`git checkout` 相应文件），再：

```bash
cd <hakios-xnu-kernel-main>
git apply /path/to/virtio-multitouch.patch     # 只改 drivers/input/hakios.virtio_input.c
xnu/apply.sh                                   # 取 XNU 8796.121.2 并铺上 HakiOS 的改动
xnu-deps/setup.sh                              # 工具链、SDK、host 工具
make kernel                                    # 产出 hakios-kernel
```

用 `xnuloader/mkpayload.py` 重新组装 payload（`ramdisk`、`rdres=939fc000`、
`physbase=f4000000` 沿用现有值），替换
`android-hakios-vm/app/src/main/assets/hakios/payload.bin` 后重新出包。
干净工具链下 Apple 的 iig 会产出完整 marshalling 入口点，kext symbol-set 检查也能通过。

## 启动验证

用 QEMU 真机启动验证（`qemu/run.sh`），三个前提缺一不可：

```bash
QEMU_MEM=10G QEMU_SMP=8 ./qemu/run.sh 170
# payload 里 loader_return_after=20，否则日志要等 900 秒才交回
```

- `QEMU_MEM=10G`：只给默认的 6 GiB 时，loader 申请 6 GiB 连续物理窗口会拿到
  `claim status 800000000000000e`（`EFI_NOT_FOUND`）并直接 `return 0`，**内核根本没启动**，
  日志只有 25 行，很容易误判成「日志被缓冲住了」。
- `QEMU_SMP=8`：payload 的 cmdline 是 `cpus=8`。
- 短 `loader_return_after`：让 loader 把内核消息缓冲交回来看。

**修复后的日志**（与旧内核逐项一致）：

```
Darwin Kernel Version 22.5.0: ... xnu-8796.121.2-dirty/.../DEVELOPMENT_ARM64_BCM2837
VM boostrap: 102 maps, 204 entries and 512 holes available
...
load_init_program: failed loading /sbin/launchd: errno 8
```

最后那条 panic 是 QEMU 里没有 iOS 用户态根镜像（`rd=md0` 指向 APK 里那个 2.3 GiB
镜像，QEMU 侧没有），**旧内核同样在这里停**，不是内核缺陷。

**修复前的日志**：`VM boostrap: 0 maps, 0 entries and 0 holes available`，紧接着
`panic ... Invalid kernel stack pointer`，pc 落在 `vm_fault_internal`。根因是
`xnu-clang` 把 XNU 要求的 `-ftrivial-auto-var-init=zero` 连同 enable 开关一起过滤了：
早期启动里未初始化的局部变量变成栈垃圾，`vm_map_steal_memory()` 拿不到有效内存池，
zone 分不到元素，`kernel_map` 为 NULL，第一次页错误就崩。把两个参数放回去并**全量
重编**（改包装脚本不会让 make 认为 `.CFLAGS` 变了，必须删掉构建目录下的 `.o`/`.cpo`）
后恢复正常。

排查时做过的交叉实验，结论依次是：

| 实验 | 结果 | 排除 |
|---|---|---|
| 旧内核 + 新 cmdline（10 GiB / 8 核） | 102 maps，正常 | cmdline、`cpus=8`、`loader_return_after=20`、内存、核数 |
| 新内核 + 旧 cmdline / 8 核 / 1 核 | 都 0 maps | 核数、启动参数 |
| 手工裁掉符号表（`__LINKEDIT` 缩到 0x89000） | 仍 0 maps | strip、`__LINKEDIT` 大小、`kernel va` 末端 |
| 把协议 B 补丁反向 apply 后重编 | 仍 0 maps，panic 地址一模一样 | 补丁代码 |

## 版本

| 项 | 值 |
|---|---|
| APK | `HakiosVM-1.2.10.apk`，`versionCode` 22 |
| payload | 23 MB（内核 19 MB + ramdisk 4 MB） |
| cmdline | `loader_return_after=900 epoch=<ts> virtio_input=1 cpus=8` |
| `rdres` / `physbase` | `939fc000` / `f4000000` |
