# HakiOS VM — 在安卓上跑 iOS 的虚拟机外壳

一个安卓 App：内嵌 QEMU，跑 [HakiOS](https://github.com/oosexgang/hakios-xnu-kernel) 移植的
XNU 内核 + iOS 16.5 用户态，把画面和触摸做成一个全屏应用。

**不是**模拟器套壳，**不是**改过的 AOSP，**不是**越狱工具。它就是一个 QEMU 的图形前端。

---

## 当前状态（1.2.28）

本仓库的 **Git 里只放源码**：QEMU 原生库、固件与 iOS 系统镜像体积太大（单个 APK 就有 2.3–2.4 GB，
超过 GitHub 的 Git 单文件 100 MB 与 Release 附件 2 GiB 限制），也不适合随源码分发。

**成品在 Release 里**：[v1.2.28-gunyah](https://github.com/Firewoodfire/hakios-vm/releases/tag/v1.2.28-gunyah)。
APK 被切成两个分卷附件，下载后拼回并校验：

```sh
./tools/join-apk.sh HakiosVM-1.2.28-gunyah.apk.part-*.bin
# 期望 SHA-256：5aab6aeb27c7e8cb5df80899c136226b610be6ecacfe9533a53de63c41b33655
```

构建与补齐方式见 [BUILD.md](BUILD.md)。

如果不想自己折腾 QEMU 交叉编译，Release 里另有一个**可再分发依赖包**（QEMU + 依赖库 + AAVMF 固件），
用 `./tools/unpack-runtime.sh` 解开即可；署名与许可见 [third_party/RUNTIME-NOTICE.md](third_party/RUNTIME-NOTICE.md)。
Apple 派生的 payload、loader 与系统镜像仍然不随仓库分发。

从源码构建时，先跑 `./tools/check-assets.sh`：它逐项列出缺的运行时文件（QEMU 原生库、固件、
loader、payload、系统镜像）。缺件不会静默失败——`assembleDebug` 会提示，装上去点「启动」会停在
「运行文件不完整」并列出缺哪一项。详见 [BUILD.md](BUILD.md)。

> **完整的情况说明见 [docs/STATUS.md](docs/STATUS.md)**：能做什么、缺什么、为什么缺、验证到哪一步、已知问题。

一句话版本：**这个仓库能编译、能跑逻辑测试、能装成品，但源码本身开不了机**——
`payload.bin`、`loader.efi`、`system.apfs.hki.*` 是 Apple 派生的内容，不随仓库分发，必须自备。

功能进度如实标注：

| 路径 | 状态 |
|---|---|
| TCG（软件模拟） | 能拉起 QEMU、写入 cmdline 与 physbase、8 核全开；真机出画面仍未确认 |
| Gunyah（1.2.x 新增，`-accel gunyah`） | 能在真机上创建 VM 并收到串口输出，属于**限时诊断**；fw_cfg DMA 在 `0x09020010` 处退出码 86，**尚未进入内核，也没有 iOS 桌面** |

下面「先说结论」一节是 TCG 路径的历史记录，其中的「点启动就能开机」不代表 Gunyah 路径当前可用。

---

## 先说结论：验证到哪一步

**产物是一个 2.3 GB 的 APK，装完点「启动」就能开机**，不需要再下载或推送任何文件。

| 部分 | 状态 | 怎么验证的 |
|---|---|---|
| Gradle 工程编译 | ✅ BUILD SUCCESSFUL | AGP 8.5.2 + Gradle 8.7 + JDK 20 + compileSdk 34 |
| QEMU 二进制与 69 个依赖库 | ✅ 已内置并改好 rpath | 取 Termux 的 arm64 构建，`patchelf` 把 rpath 改成 `$ORIGIN`，全部 `lib*.so` 命名，依赖闭包零缺失 |
| AAVMF 固件（pflash 64 MB ×2） | ✅ 已内置（gzip 压到 1.3 MB） | Debian `qemu-efi-aarch64`，APK 内以 `.gzp` 存放，首次启动解压 |
| loader（带 iPhone X 身份） | ✅ 已内置 | `mkidentity.sh` 从 `DeviceTree.d22ap.im4p` 生成 `identity.h`，clang + lld-link 编译，69 KB |
| payload（内核 + root.apfs） | ✅ 已内置（23 MB） | `mkpayload.py`，`rdres` 取自 system.apfs 的实际大小 |
| system.apfs（iOS 16.5 镜像，2.3 GiB） | ✅ **已打进 APK** | 分块压缩 + 3 卷，APK 里占 2.23 GiB；见下文「镜像怎么塞进 APK」 |
| 镜像的读取/解压链路 | ✅ 自动测试通过 | `ImageContainerTest` 直接拿成品 APK 解 591 个块，CRC32 与源镜像一致（`678b7274`） |
| 镜像写到 guest 内存的固定偏移 | ✅ 自动测试通过 | `ImageExtractTest` 在 0xBC000000 处写入再读回比对 CRC |
| 界面 | ✅ 三个状态渲染成图 | Robolectric + native graphics 真渲染，见 `docs/screens/` |
| VNC 客户端 / QMP 注入 | ✅ 实测通过 | 用 Python 照搬 `VncClient.kt` 的每一步连真实 QEMU，还原出苹果 logo（`docs-vnc-实测截图.png`） |
| 在真机上端到端运行 | ⚠️ 部分验证 | 用户回传的日志确认：QEMU 拉起、`cmdline` 与 `physbase` 写入正确、8 核全开；出画面尚未确认 |

顺带实测出的坑：**QEMU 的初始帧缓冲是 1136×2048，随后通过 DesktopSize 消息改成 1125×2048**，
不处理 `-223` 这个编码会画面错位；**按键要发 qcode 字符串而不是 Linux 扫描码**。

---

## 装完就能用

```sh
./install.sh          # macOS / Linux
install.bat           # Windows，双击
```

脚本只做一件事：`adb install -r HakiosVM-1.1.8.apk`。
APK 里已经带了 QEMU、固件、loader、内核、**以及整个 iOS 16.5 系统镜像**。

不想跑脚本就把 APK 拷进手机，用文件管理器点开装。

### 装完之后会发生什么

1. 打开 App，启动页显示这台机器的内存 / 核数 / 有没有硬件加速
2. 点「启动」
3. **首次**：展开 2.3 GiB 系统镜像到 guest 物理内存的落点，进度条会走，1～3 分钟
4. 之后每次启动跳过第 3 步（比对一次戳记，几十毫秒）
5. 苹果标志 → 转圈 → 主屏幕（无 KVM 时 20～40 分钟）

界面结构：启动页一张卡片放规格，一个主按钮；进入系统后整屏是 guest 画面，
底部浮一条控制栏（主屏 / 锁屏 / 音量± / 收起），左上角一个胶囊显示分辨率或连接状态。

---

## 镜像怎么塞进 APK

这是这一版最大的改动。以前 `system.apfs` 要单独放，用户得自己用 adb 推 2.4 GB，
或者装完在 App 里手动选文件再复制一遍 —— 磁盘上还要多占一份。

现在它直接躺在 APK 里。三个问题依次解决的：

**1. 2.4 GB 太大，装不下。**
按 4 MiB 分块做 deflate，能压到 1.04×（APFS 镜像里大部分是已压缩的 IPA 内容和稀疏区，
本来就没多少水分）。APK 里占 2.23 GiB，加上解压后的 2.4 GB，总共要 5 GB 空闲 ——
一台 128 GB 的手机能接受。
> 试过 xz 和 zstd：LZMA 只多压 3~7 个百分点，代价是解压慢五倍、手机上还要多带一个解码器。
> deflate 是 JDK 自带、解压最快，所以选它。

**2. 镜像要落到 guest 物理内存的固定偏移（3016 MiB 处）。**
一条 gzip 流只能从头顺解，解到 3 GB 得先把前面 3 GB 白解一遍。
分块之后每块的压缩长度写在索引里，边解边写，一趟线性 IO 就够了，而且不需要临时文件 ——
直接解到 `ram.img` 里（QEMU 通过 `mem-path` 把它当 RAM 用，这本来就是镜像的终点）。

**3. 单个文件超过 2 GiB，AGP 打不进去。**
`compressDebugAssets` 用 32 位长度的数组读 asset，2.3 GiB 直接
`Required array size too large`（加大堆会变成 `Java heap space`）。
所以切成 900 MiB 一卷，构建完用 `zip -0` 追加进 APK，再 `zipalign` + `apksigner` 重签。
顺序不能反：签名块在文件末尾，对齐重排会让签名失效。

容器格式（全部小端）只有 48 字节头 + 一段变长整数索引：

```
0   4  "HAKI"        24  8  索引偏移
4   4  版本 = 1       32  8  索引字节数
8   8  原始大小       40  8  第一个数据块的偏移
16  4  块大小（4 MiB）
20  4  块数量
```

索引是 `varint(压缩长度) varint(与块大小的差)` 重复 N 次。600 个块一共 3 KB。

---

## 架构

```
┌──────────────────────────── 安卓 App 进程 ────────────────────────────┐
│                                                                      │
│  MainActivity ──┬── VncView ────── VncClient ──┐                     │
│                 │      │                        │  TCP 127.0.0.1:5900│
│                 │      └── onTouchEvent         │                     │
│                 │              ↓                │                     │
│                 │          QmpClient ───────────┼─ TCP 127.0.0.1:4445 │
│                 │                               │                     │
│  VmService（前台服务）                          │                     │
│      └── QemuLauncher ── exec ──→ qemu-system-aarch64                 │
│                                        │                              │
└────────────────────────────────────────┼──────────────────────────────┘
                                         │
                          ┌──────────────┴──────────────┐
                          │  UEFI (AAVMF_CODE.fd)       │
                          │    ↓                        │
                          │  xnuloader/loader.efi       │
                          │    ↓                        │
                          │  XNU (Darwin 22.5)          │
                          │    ↓                        │
                          │  launchd → SpringBoard      │
                          └─────────────────────────────┘
```

**为什么用 VNC 而不是自己写显示后端**：QEMU 的 `-vnc` 是现成的显示通道，走 loopback，
App 端只要实现一个 RFB 客户端（约 300 行），比改 QEMU 的 ui 层再编译（几千行 C，还要写
Android 的 gralloc/EGL 胶水）省两个数量级的工作量。

**为什么触摸走 QMP 而不是 VNC**：VNC 协议只有单指针 + 相对/绝对移动，
而 QEMU 的 `input-send-event` 能一次发多个 abs 事件，将来要接双指缩放只需要改 `VncView`。

**system.apfs 怎么进 guest 内存**：hakios 的内核约定系统镜像就在 guest 物理地址
`0xFC000000`（RAM 基址 `0x40000000` 之后的 3 GB 处），由内核直接当 `/dev/md0` 挂载。
QEMU 里没法把「一个文件映射到固定物理地址」，标准做法是让 guest RAM 本身成为某个宿主
文件的 mmap，再把镜像写进这个文件的对应偏移。`QemuLauncher.prepareRamImage()` 做的就是这个。

---

## 内置的 QEMU 是怎么来的

APK 里那份是 Termux 的 arm64 构建（qemu-system-aarch64 11.1.3，headless），
做过两处适配：

- **rpath 全部改成 `$ORIGIN`**：原来硬编码 `/data/data/com.termux/files/usr/lib`，
  在别的 App 里根本找不到。
- **17 个库改名成 `lib*.so`**：`libz.so.1` → `libz_1.so`、`libcrypto.so.3` → `libcrypto_3.so`。
  Android 的 `NativeLibraryHelper` 只认 `lib*.so` 结尾，不改名的会被静默跳过，
  装上后报 `cannot locate symbol` 或 `UnsatisfiedLinkError`。改名同时用 `patchelf`
  改了 SONAME 和所有引用方的 NEEDED。

**想自己交叉编译一份？** NDK r26+，`--target-list=aarch64-softmmu --enable-vnc`，
先把 glib / pixman 交叉编译出来。`QemuLauncher.buildCommand()` 里的参数就是最终形态。

> 老版本有个「远程模式」按钮，可以连 Termux 里另起的 QEMU。这一版把它去掉了 ——
> 镜像已经在包里，多一个入口只会让人困惑。要调试的话，直接改 `MainActivity.connectVncIfNeeded()`
> 里的 host 就行。

---

## 硬约束：请先读这一段

这三个问题不是配置问题，是物理限制。

### 0. 1.1.5 补的三条参数（真机黑屏的直接原因）

对着官方 `qemu/run-darwin.sh` 逐行比，我们的命令行少了三样东西。它们都不报错，只是**安静地不工作**：

| 参数 | 加在哪 | 不加会怎样 |
|---|---|---|
| `-machine memory-backend=ram` | 必须作为**第二段** `-machine`，紧跟 `-object` 之后 | 塞进第一段 QEMU 不报错，但后端没挂上：guest RAM 变匿名内存，镜像不在里面、ramfb 的显存也归错位 |
| `loader_return_after=900 epoch=… virtio_input=1` | payload 的 `cmdline` 条目 | 内核卡住时**永远不交日志**，控制台一个字都不给；`epoch` 缺了系统时钟停在 1970 |
| `-global virtio-mmio.force-legacy=false` | QEMU 命令行 | virtio-input 走 legacy MMIO，画面出来了也点不动 |

payload 那一条由 `QemuLauncher.writePayloadCmdline()` 在每次启动前原地改写（`Payload.kt`），
只改 `cmdline` 这一条，23 MB 的 payload 里内核镜像那一段一个字节不动。日志里会打出来：

```
cmdline: loader_return_after=900 epoch=1794387976 virtio_input=1 cpus=8  (rdres=939fc000)
```

> **1.1.6 补的这一条**：1.1.5 及之前的 payload 里，`cmdline` 的槽位只有 32 字节
> （`epoch=… virtio_input=1`），而 App 要写的那条是 55/63 字节 —— 每次都放不下，
> 每次都走「删掉、从 assets 重摊一份、再写」，而重摊出来的还是 32 字节的那个槽位，
> 于是 1.1.5 在真机上打的日志是：
>
> ```
> payload cmdline 放不下（余 0 字节），重新摊一份
> payload cmdline 仍写不进去，沿用镜像里的：epoch=1794186838 virtio_input=1
> ```
>
> **也就是说 `loader_return_after` 根本没写进去。** 1.1.6 改用 `mkpayload.py` 重新生成
> payload，`--cmdline` 直接带上完整那一条，槽位就是 63 字节，App 每次原地改写即可（`RealPayloadTest` 钉住这一点）。

### 0.1 8 核全开（1.1.6）

`cpus=` 是**内核 boot-arg**，和 QEMU 的 `-smp` 是两回事：只给 `-smp 8` 不给它，
日志里照样是 `cpus=1` / `mcache: 1 CPU(s)`，八个核只有一个在跑。所以核数要同时喂给两处，
两处取同一个值 `Config.effectiveCpus`：

| 位置 | 作用 |
|---|---|
| QEMU `-smp N` | 把 N 个 vCPU 摆出来（TCG 下每个 vCPU 一条宿主线程） |
| payload `cmdline` 里的 `cpus=N` | 内核据此去枚举这 N 个核并填好 `cpu_mpidr[]` |

上限 8 —— loader 里 `uint64_t cpu_mpidr[8]` 写死，再多内核也不认；`qemu-virt` 平台的
`small_cores = 0` 意味着 8 个全按大核调度，正好适合 TCG。默认就是**全开**，
但会夹到宿主实际核数（4 核机器上开 8 个只会互相抢，还捎带抢安卓自己的）。

本机实测（7 GB + 8 核，`-smp 8` + `cpus=8`，payload 直接取自成品 APK）：

```
cores for the kernel, in the order it takes them: 0 1 2 3 4 5 6 7
GenericARMCPU: cpu 0..7 (phys id 0x0..0x7) registered
mcache: 8 CPU(s), 64 bytes CPU cache line size
Successfully spawned SpringBoard[7]
StartWindowServer: initial main screen size:{1125, 2436} scale:3
MiniIOMobileFramebuffer: 51 frames in 5004 ms (10 a second)
```

对比单核（`-smp 1`、不带 `cpus=`）：`mcache: 1 CPU(s)`，帧率同样是 10 fps，
WindowServer 在 17.0 s 起来（8 核那趟 21.0 s）。
**8 核不会更快** —— iOS 用户态在 TCG 下基本是单线程瓶颈，多出来的核只是让
`backboardd` / `SpringBoard` / 各类 daemon 不再挤在一条线程上排队。
一次跑一趟的数字别当真（同一份镜像两次跑能差 4 秒），但「不劣于 4 核」是稳的：
没有任何 `Ticket spinlock timeout`、没有 `THE KERNEL HUNG`。
真正的收益是**卡顿变少**，不是帧率变高。真机想要帧率，只能指望 `/dev/kvm`。

顺带一条实测账：8 核比的不是「快多少」，而是**宿主有没有 8 个核**。
TCG 的 MTTCG 一个 vCPU 一条宿主线程，4 核机器上 `-smp 8` 的 8 条线程抢 4 个物理核，
比 `-smp 4` 更差。所以 24 GB / 1 TB 这一档如果 SoC 是 8 核（骁龙 8 Gen 2/3、
天玑 9200+ 都是 1+3/4+4 的 8 核），就是 8 核全开；如果是 4 核老机器，界面上的滑条
最大也只到 4。

### 1. 内存：6～24 GB 自选，但内核只认 6 GB

完整 iOS 16.5 的 `system.apfs` 被放在 guest 物理内存 **0xFC000000（约 4 GB）** 处、本身 2.31 GB。
loader 用它自己的窗口机制把内核放进去，这个窗口就是所有内存问题的根源。

`loader.c` 里两个常量决定了上限：

```c
#define MAX_MEM_SIZE       0x180000000ULL   /* 6 GB；内核 bootstrap 页表覆盖 8 */
#define RESIDENT_RD_OFFSET 0x08000000ULL    /* 镜像在窗口内的偏移 */
```

`win_base` 必须等于 `0xFC000000 - 0x08000000 = 0xF4000000`，否则镜像和内核看到的地址空间错位。

#### 以前为什么卡在 7 GB

以前用的是 loader 的**自动窗口**：它去找 EFI 内存图里最大的空闲块。这条路在 6/7/8 GB 上
恰好也能落到 `f4000000`，但**窗口大小随内存总量浮动**：

| guest RAM | 自动选中的窗口 | 内核拿到 |
|---|---|---|
| 6 GB | `f4000000 + 0xC6000000`（3.1 GB） | — |
| 7 GB | `f4000000 + 0x106000000`（4.09 GB） | `memory 4192 MB` |
| 8 GB | `f4000000 + 0x146000000`（3.28 GB） | `memory 5216 MB` |

一旦窗口边界和镜像地址错开，loader 就报 `rdres … does not fit in the memory window`，
然后**静默返回**——不 panic、不退出、没画面。这比起不来更难查。

#### 现在：用 `physbase` 把窗口钉死

loader 支持 payload 里的 `physbase` 条目强制窗口起点（`loader.c:2800`）：

```c
if (pi->forced_base != 0) {
    best_base = pi->forced_base;
    best_size = MAX_MEM_SIZE;      /* 6 GB，和内存总量无关了 */
}
```

写成 `00000000` 就等价于「不强制」（判断条件是 `!= 0`）。所以**同一份 payload** 靠改这
9 个字节就能在两种模式间切换，由 App 按内存档位决定：

| 内存档位 | payload `physbase` | 窗口 | 内核拿到 |
|---|---|---|---|
| 6 / 7 / 8 GB | `00000000`（自动） | `f4000000`，3.1～4.1 GB | 3～5 GB |
| 10 / 12 / 16 / 20 / 24 GB | `f4000000`（锁定） | `f4000000 + 0x180000000`，**恒 6 GB** | `memory 6144 MB` |

为什么阈值是 10 而不是 9：强制窗口占 `f4000000 .. 0x274000000`，也就是 **9.81 GB 地址空间**。
9 GB 只剩 0.19 GB 余量，AAVMF 自己在高地址也占一点，实测 9 GB 会 `claim status 800000000000000e`
（`EFI_OUT_OF_RESOURCES`）直接失败。10 GB 留一档更稳。

本机实测（24 GB + 8 核 + 成品 APK 里的 payload）：

```
phys window f4000000 size 180000000, claim status 0
cores for the kernel, in the order it takes them: 0 1 2 3 4 5 6 7
mcache: 8 CPU(s), 64 bytes CPU cache line size
memory 6144 MB, page size 16384, 8 cpu
Successfully spawned SpringBoard[7]
StartWindowServer: initial main screen size:{1125, 2436} scale:3
```

#### 所以 24 GB 有意义吗

**对 guest 没有。** `MAX_MEM_SIZE` 写死 6 GB，20 GB 和 10 GB 跑出来的内核日志一模一样
（都是 `memory 6144 MB`）。多给的钱买不到更多内存。

有意义的是这三件事：

1. **mmap 更从容**：`memory-backend-file` 要按 `-m` 的大小映射 ram.img，地址空间紧张时更容易失败；
2. **ram.img 更长**：`ramImageLength()` = `-m + 512 MB`，24 GB 时是 24.5 GB 稀疏文件（实际占用仍是 2.4 GB 左右）；
3. **不会被系统当内存压力来源杀掉**：24 GB 机器上留 4 GB 给安卓，QEMU 的常驻（约 3.6 GB）占比例更低。

想省电 / 省内存，选 10 GB 就够；想稳，选 12～16 GB。24 GB 是「我有，我就要」那一档。

#### 老的档位值怎么迁

旧版本存过 7 / 8 / 10 GB，`ramMb()` 会把它吸附到 `RAM_CHOICES` 里最近的一档
（`6/7/8/10/12/16/20/24`）。7 GB 的老用户升级后什么都不用改。

#### 内存后端：仍然是 ram.img

镜像要落在 guest 物理内存的固定偏移处，所以「RAM 是 ram.img 的 mmap」这件事不能省。
`ANON_BACKEND_READY = false` 保持不变——匿名后端需要把镜像改成 QMP 注入，
那套还没写，切过去会起一个没有系统的虚拟机。

### 1.4 日志：500 行不够，而且不能只留最近

真机上「怎么老是报这个错」查下去，发现是两个缺陷叠在一起：

1. `VmState` 只留 **500 行**。内核一接管，launchd 就开始刷
   `failed lookup: name = com.apple.sleepd.sleepserver`（每秒几十条），
   500 行的窗口**十几秒就被冲干净**；
2. `QemuDiagnostics` 吃的正是这份被冲掉的日志，于是只能给出
   「日志里没有明确错误」—— 而真相（比如 `File too large`）早就滚出去了。

修法（1.1.8）：

| 改动 | 说明 |
|---|---|
| 容量 500 → **20000** | 约 2.4 MB，`logText()` 只在点开日志时调一次 |
| 新增 **关键行固定区** | `isPinned()` 匹配 `qemu-system` / `XNULOADER` / `panic` / `does not fit` 等，另存 400 条，不受滚动影响 |
| 诊断改吃关键行 | `importantLines() + 最近 200 行`，噪声已滤掉 |
| 「复制」改走 `exportText()` | 关键行摆在最前，一贴出来第一屏就是答案 |

> 踩过的坑：`diagnose()` 里原本还有一句 `log.takeLast(200)`，而调用方传进去的是
> 「关键行（在最前）+ 最近 200 行」—— 这一 takeLast 正好把关键行全裁掉，等于白做。
> 是 `LogRetentionTest` 红了一次才发现的。

顺带补了两条大内存档最可能的死法：`File too large` / `EFBIG`（ram.img 撑不到
`-m + 512 MB`）与 `No space left`，都直接建议降档而不是「把日志发我」。

### 1.5 存储：也要一起算

| 用途 | 占用 |
|---|---|
| APK 安装 | 2.4 GB |
| 首次展开镜像（`ram.img`，稀疏） | 2.4 GB（与内存档位无关，镜像位置固定） |
| 运行时 guest RAM 落地 | 只算实际写到的页，约 3.6 GB（与 `-m` 无关） |
| **合计** | **约 5 GB 空闲** |

低于这个数会在准备阶段直接报「存储空间不够」，而不是解到一半失败。

### 1.6 死了要知道为什么死

`QemuDiagnostics` 在进程退出的那一刻判死因，按「QEMU 自己打印的错误 → 退出信号 → 走到了哪一步」
三级顺序，输出标题 / 细节 / 建议三段，弹窗里同时带上本次的 `-m` / `-smp` / TCG 或 KVM。
覆盖的分支：内存申请失败、被 OOM 回收、被 SIGKILL、SIGSEGV、SIGABRT、参数不被支持、
文件打不开、设备缺失。判定逻辑有 4 条单测钉着，其中包括真机回传的那种大小写混合的输出。

---

### 2. 性能：没有 KVM 就是软件模拟

### 2.1 硬件虚拟化：芯片有，但我们这套 QEMU 接不上

这是最容易被误解的一点。骁龙 8 Elite、天玑 9400 这类旗舰**确实有**硬件虚拟化，
但它们的 EL2 被厂商自己的 hypervisor 占着，内核跑在 EL1：

| 平台 | 暴露的节点 | 本项目的 QEMU 11.1.3 能用吗 |
|---|---|---|
| 高通 8 Gen 2 及以上（含 8 Elite） | `/dev/gunyah`（Gunyah） | ❌ 这套二进制里没有 gunyah 加速器 |
| 联发科 天玑 9000 及以上 | `/dev/gzvm`（GenieZone） | ❌ 同上 |
| 谷歌 Tensor | `/dev/kvm`（pKVM） | ✅ |
| 解锁 + 让内核拿到 EL2 的老机器 | `/dev/kvm` | ✅ |

注意表格第三列说的是**这一套** QEMU，不是「所有人都不行」。高通自己往上游提过 Gunyah 加速器，
另外一些虚拟机 App（例如 DroidVM，商店里叫「骁龙虚拟机」）用的是自己 fork 的 QEMU 10.0，
里面就带 `-accel gunyah`，能在 `/dev/gunyah` 上跑 Windows/Linux ARM 的 guest。

我用 `strings` 核对过两边的二进制：

```
本项目  libqemu-system-aarch64.so   QEMU 11.1.3   "gunyah" 出现 0 次
DroidVM qemu-system-aarch64         QEMU 10.0.2   "gunyah" 出现 64 次
                                    含 "-accel gunyah"、"Could not access Gunyah kernel module at /dev/gunyah"
```

这解释了「为什么那个 App 是硬件虚拟化，我们这套不是」：差别在 QEMU 的编译选项，
不在手机。要接上，得换一套带 Gunyah 加速器的 QEMU（见 §2.1.1）。

另外量产机的 hyp 分区受 XBL 签名校验，改了就是黑砖 —— 所以「刷个内核就能开 KVM」在 8 Elite 上不成立。

`AccelProbe` 就是干这个的：它分别探测 `/dev/kvm`、`/dev/gunyah`、`/dev/gzvm` 和 `AT_HWCAP`，
**只有 `/dev/kvm` 会被当作可用加速**，其余一律显示「芯片支持，这套 QEMU 用不了」，
点那一行能看完整解释。5 条单测钉着这个判定。

#### 2.1.1 接入 Gunyah 要动多少东西（未做，只是评估）

| 要动的 | 工作量 | 风险 |
|---|---|---|
| 换 QEMU 二进制（带 `-accel gunyah` 的那个），并把依赖库一起换 | 中：两套库的 rpath、命名、依赖闭包都要重做 | 低，构建层面 |
| 启动参数改 `-accel gunyah`，去掉 `-accel tcg,tb-size=256` | 小 | 中：Gunyah 下 GIC 由 hypervisor 提供，`gic-version=3` 和 `-smp` 的写法要重验 |
| guest RAM 换成 Gunyah 的 memory lend，不再是 `mem-path=ram.img` | **大**：镜像注入、physbase 锁窗口、loader 的窗口 claim 全部要重做 | 高 |
| 内核侧：XNU 在 Gunyah 的受保护 VM 里能不能跑通 launchd 起步 | 未知 | **最高**：这是整条链最不确定的一环 |

换句话说：换加速器不是改一行参数，是把「RAM 怎么给 guest」这一整层重写。在 iOS 用户态
都还没跑通之前做这个，收益（速度）抵不上风险（把已经能跑的部分推翻）。
留到 SpringBoard 稳定出画面之后再谈。

### 2.2 那 8 Elite 到底快多少

快，但快在别处。TCG 是逐条翻译，瓶颈在**单核整数性能**和内存带宽：

| | 老中端机 | 8 Elite |
|---|---|---|
| TCG 启动到主屏 | 40–60 分钟 | **约 15–25 分钟**（估计值，待真机验证） |
| 能否跑满 7 GB guest | 常被系统杀掉 | 16 GB 机型有希望 |

差距来自单核性能大约三倍、LPDDR5X 带宽更高，以及 3 nm 制程不容易提前降频。
但**不会**变成几分钟 —— 那是 KVM 才能做到的事。

没有 KVM 时走 TCG，每一条 ARM64 指令都要翻译执行。参考数据：
**在这台 32 核 EPYC 上，到主屏幕用了 8 分钟**。手机单核性能更低、还会发热降频，
保守估计 20–40 分钟，且很可能中途被系统杀掉。

没有 KVM 时走 TCG，每一条 ARM64 指令都要翻译执行。参考数据：
**在这台 32 核 EPYC 上，到主屏幕用了 8 分钟**。手机单核性能更低、还会发热降频，
保守估计 20–40 分钟，且很可能中途被系统杀掉。

### 3. 图形：没有 GPU 加速

QEMU 的 `ramfb` 是纯 CPU 画帧缓冲。iOS 的 SpringBoard 在真机上走 Metal + Adreno，
在虚拟机里全部退回软件渲染（这跟我在服务器上跑的情况一样，能出画面，但卡）。

---

## 目录结构

```
android-hakios-vm/
├── app/src/main/
│   ├── assets/
│   │   ├── firmware/AAVMF_CODE.fd.gzp    ← 64 MB pflash，gzip 后 1.2 MB
│   │   ├── firmware/AAVMF_VARS.fd.gzp
│   │   ├── hakios/loader.efi             ← 带 iPhone X 身份的 UEFI 引导
│   │   ├── hakios/payload.bin            ← 内核 + root.apfs + rdres
│   │   ├── fonts/ui.ttf                  ← 界面中文字体子集（148 KB）
│   │   └── qemu-share/keymaps/           ← VNC 键盘映射
│   ├── jniLibs/arm64-v8a/                ← 70 个文件：QEMU + 69 个依赖
│   ├── java/dev/hakios/vm/
│   │   ├── MainActivity.kt      启动页 + guest 画面 + 侧键接线
│   │   ├── VmService.kt         前台服务：解固件 → 解镜像 → 起 QEMU
│   │   ├── VmState.kt           界面与服务之间的状态（同进程静态对象）
│   │   ├── Fonts.kt             内置中文字体
│   │   ├── image/
│   │   │   ├── ImageContainer.kt   容器格式：分卷 + 索引 + 顺序解压
│   │   │   ├── ImageInstaller.kt   解到 ram.img 的固定偏移，带戳记缓存
│   │   │   └── ImageInfo.kt        构建时生成：镜像 ID / 大小 / 卷数
│   │   ├── qemu/
│   │   │   ├── QemuLauncher.kt  命令行组装、ram.img、assets 摊平、进程管理
│   │   │   └── QmpClient.kt     触摸 / 按键注入
│   │   ├── ui/
│   │   │   ├── FloatingPad.kt   可拖动悬浮球 + 竖排侧键
│   │   │   └── DisplayOptions.kt 画面适配 / 色彩档位 / 缩放换算
│   │   └── vnc/
│   │       ├── VncClient.kt     RFB 3.8 客户端（协议核心）
│   │       ├── PixelDecoder.kt  Raw 32/16 位像素解码
│   │       └── VncView.kt       渲染 + 触摸映射
│   ├── res/layout/activity_main.xml   两层：启动页 / 画面
│   └── test/java/dev/hakios/vm/
│       ├── ImageContainerTest.kt  拿成品 APK 验镜像
│       ├── ImageExtractTest.kt    验偏移写入
│       └── UiRenderTest.kt        渲染界面成图
├── image/assets/system/          ← 镜像分卷（不进 Gradle，构建后由 pack-image.sh 追加）
├── tools/
│   ├── embed-image.py            生成分块/分卷容器 + ImageInfo.kt
│   ├── pack-image.sh             追加分卷 → 对齐 → 签名
│   ├── subset-font.py            按界面用字生成字体子集
│   └── fonts/source.ttf          文泉驿微米黑（GPL v3 + 字体例外）
├── build-deploy.sh               一条命令从源码打到成品 APK
├── install.sh / install.bat      装到手机
└── README.md

dist/
├── HakiosVM-1.1.1.apk             2.3 GB，内含镜像，可直接安装
└── android-hakios-vm-source.zip   34 MB
```

---

## 构建

```sh
export ANDROID_HOME=/path/to/android-sdk
bash build-deploy.sh          # 全流程：payload → 镜像容器 → 字体 → APK → 追加签名
```

六步：
1. 校验 `userland/system.apfs`（由 HakiOS 的 `userland/build.sh PREBUILT=1` 产出）
2. `mkpayload.py` 重新生成 `payload.bin`，`rdres` 取自镜像实际大小
3. `tools/embed-image.py` 把镜像切成 591 个 4 MiB 块压好、分成 3 卷
4. `tools/subset-font.py` 按界面实际用字重新生成 148 KB 字体子集
5. `./gradlew :app:assembleDebug` 出普通 APK（50 MB）
6. `tools/pack-image.sh` 追加分卷 → `zipalign -p 4` → `apksigner` 重签

> **只想改代码不动镜像**：`./gradlew :app:assembleDebug && bash tools/pack-image.sh`，
> 前者 10 秒，后者 20 秒（大部分时间花在复制 2.3 GB）。

测试：

```sh
./gradlew :app:testDebugUnitTest
```

三个测试分别验证：成品 APK 里的镜像能完整解出且 CRC 对、解出来的字节落到
`0xBC000000` 处不差分毫、三个界面状态能真渲染。

---

## 几个实现细节（踩过的坑）

1. **二进制必须叫 `lib*.so`**。Android 10 起 app 私有目录 `noexec`，
   只有 `nativeLibraryDir` 可执行。配合 `useLegacyPackaging = true` + `extractNativeLibs = true`
   才会被解压成真实文件。

2. **`vars.fd` 每次启动都要从模板重置**。否则上一次崩溃留下的 UEFI 启动项会让
   guest 直接跳进 shell 而不是 boot loader。

3. **按键不是物理键码**。HakiOS 内核把键盘上的 `L`/`H`/`↑`/`↓` 当作锁屏/Home/音量，
   所以要发 qcode 字符串 `"l"`/`"h"`/`"up"`/`"down"`，而不是 Linux 的 `KEY_POWER`(116)。
   最初按 keycode 写，QEMU 接受但 guest 无反应。

4. **触摸在慢速模拟下会被判成长按**。参考实现里 `tap` 只按住 60 ms 就会弹出
   「移除 App」菜单；这里把 `ACTION_MOVE` 限流到 16 ms 一次。

5. **`-vnc 127.0.0.1:0` 里的 `0` 是 display 号，不是端口**。实际端口 = 5900 + display。

6. **`aapt2` 见到 `.gz` 会自动解压并去掉后缀**。把 64 MB 的 AAVMF 压成 1.2 MB 的
   `.gz` 放进 assets，结果 APK 里存的是解压后的 64 MB 原文件，整体 155 MB。
   改名成 `.gzp` 才挡住。同类：`.tar.gz`、`.tgz` 也会被处理。

7. **自检必须排在解压之后**。`preflight()` 检查 `AAVMF_CODE.fd` / `loader` / `payload` 在不在，
   而这些文件是 `stageAssets()` 从 assets 摊出来的。第一版把自检写在摊平之前，
   于是**第一次启动必定弹「缺少运行文件」**，四个文件全报缺，看着像装错了包。
   这个 bug 是真机上撞出来的：显示是对的，顺序是错的。

8. **AGP 打不进 2 GiB 以上的 asset**。`compressDebugAssets` 报
   `Required array size too large`，堆加到 8 GB 就变成 `Java heap space`。
   不是配置问题，它就是用 32 位数组读文件。只能构建后追加。

9. **签名必须在 zipalign 之后**。反过来做，对齐会重排文件偏移，签名块（在文件末尾）
   指向的摘要全失效，装的时候报 `INSTALL_PARSE_FAILED_NO_CERTIFICATES`。

10. **界面状态不能只放在 Activity 里**。首次解压要几分钟，用户一退到桌面，
    Activity 就可能被回收。所以准备流程全在 Service 里，界面通过 `VmState`
    （同进程静态对象 + 主线程 Handler）订阅，`onDestroy` 里 `detach()`。

11. **字体要按用字裁剪**。直接带一份 5 MB 中文字体，APK 白胖且加载慢；按
    `strings.xml` + 源码里出现过的字符做子集，148 KB 就够。代价是新增文案必须重跑
    `tools/subset-font.py`，否则那个字显示成豆腐块 —— 所以它挂在构建第 4 步。

12. **Android 只认 `lib*.so` 结尾的原生库**。`libz.so.1`、`libcrypto.so.3` 会被
    `NativeLibraryHelper` 静默跳过，装上后 `UnsatisfiedLinkError`。17 个库改名成
    `libz_1.so` 这种形式，同时用 `patchelf --set-soname` + `--replace-needed` 把
    SONAME 和所有引用方同步改掉。

13. **QEMU 的 `-object memory-backend-file,size=N` 必须严格等于 `-m N`**，不等直接报错退出。
    文件本身的大小只需不小于 N（多出来的是 system.apfs 的落点）。

14. **`bash cmd | tail -1` 会吞掉 cmd 的退出码**（取的是 tail 的）。HakiOS 的 build.sh 里
    4 处 `mkapfs.py ... | tail -1` 导致压缩被杀后依然报成功，system.apfs 没生成却不报错。

15. **`ProcessPoolExecutor` 默认并发数 = CPU 核数**，32 核上跑 mkapfs 的压缩会死锁
    （worker 阻塞在结果管道写入，主进程在 do_wait）。`max_workers=4` 解决。

16. **`while read` 循环会丢掉最后一行**（文件末尾没换行符时）。用 bash 逐行读闭包清单
    复制文件，最后一个库没复制进去，直到静态检查才发现。

17. **网盘上传接口返回的 JSON 里 `&` 是 `\u0026`**。手工转命令行容易漏字符，
    签名就 `SignatureDoesNotMatch`。把返回值原样存盘再 `json.loads`，稳。

18. **AGP 的 `stripDebugDebugSymbols` 会把这批库的 ELF 段表改坏**（1.2.3 修的，最贵的一个坑）。
    strip 删掉调试节后文件内容整体前移，却**没有同步 program header 的 `p_vaddr`**。
    70 个库里 32 个中招，包括主二进制：`libqemu-system-aarch64.so` 的 `.interp` 段变成
    `p_offset=0x1d84340 / p_vaddr=0x1dd0000`（差 0xBCC0，不是页的整数倍）。

    bionic 算 mmap 偏移时用的是 `p_offset - (p_vaddr & 0xfff)`，得到非页对齐值 →
    `MAP_FAILED` → 错误路径上踩空 → SIGSEGV。**崩在 `main()` 之前，一句输出都没有，
    debuggerd 也来不及接管，`logcat -b crash` 和 `/data/tombstones/` 都是空的。**

    表现就是真机上那句 `probe: 探针退出码 139（没有任何输出）`，非常有迷惑性：
    它长得像内存不足、像 TCG 不支持、像 SELinux 拦截，实际跟设备一点关系没有 ——
    这个包在任何 Android 机器上都起不来。

    修法：`packaging { jniLibs { keepDebugSymbols.addAll(listOf("**/*.so")) } }`，
    让 AGP 别碰它们。代价是 APK 多几 MB。

    另有一个源头就坏的：`libc++_shared.so` 的最后一个 LOAD 是
    `p_offset=0x15ae90 / p_vaddr=0x170000`。这段里装着 `.dynsym`/`.dynstr`/`.dynamic`，
    vaddr 动不了，只能**在文件 0x15ae90 处插入 0x170 个零字节**把它顶到 4 KB 边界，
    再把所有 ≥ 该偏移的 `p_offset` / `sh_offset` / `e_shoff` 一起加 0x170。

    自查脚本（改进包之前先跑一遍，比装上去试快得多）：

    ```python
    import zipfile, struct, sys
    z = zipfile.ZipFile(sys.argv[1])
    for n in z.namelist():
        if not (n.endswith(".so") and n.startswith("lib/")): continue
        h = z.open(n).read(4096)
        phoff, = struct.unpack_from("<Q", h, 32)
        esz, num = struct.unpack_from("<HH", h, 54)
        for i in range(num):
            o = phoff + i * esz
            t, _, off, va = struct.unpack_from("<IIQQ", h, o)
            if t == 1 and (va & 0xfff) != (off & 0xfff):
                print(f"BAD {n} off=0x{off:x} va=0x{va:x}")
    ```

19. **触摸走不了界面线程**（1.2.5 修的）。`onTouchEvent` 里顺手 `new Socket().connect()`
    是很自然的写法，但 targetSdk ≥ 24 时主线程做网络操作会抛
    `NetworkOnMainThreadException`。它被 `catch (e: Exception)` 吞掉，
    于是「点屏幕完全没反应」，一行日志都没有 —— 比崩溃更难查。

    同一个功能上还有第二处：QEMU 冷启动要摊镜像、建内存，QMP 十几秒后才监听，
    早先的重试线程只试 20 次就放弃，之后没有任何重连路径（唯一的重连在界面线程，
    而那正是会抛异常的地方）。现在改成独立 io 线程 + 惰性重连 + 700 ms 节流。

    验证通路时有个好用的办法：`qemu-system-aarch64 -trace "enable=input_event_*" -trace file=/tmp/tr.log`，
    发一次 `input-send-event` 后看 trace —— QEMU **会自动补 `input_event_sync`**，
    所以协议的 `abs`+`btn` 已经足够，不需要额外发 SYN。

20. **真机侧键不能「按下就发」**（1.2.7）。音量 + 和 − 物理上挨着，想按组合（锁屏）必然
    先碰到其中一个，按下即发就会先漏一格音量。`KeyRouter` 让单键等 160 ms：窗口内另一个
    也按下就改发电源，窗口过去才落单键。0.16 s 在手上感觉不到，但足够区分「按一下」和
    「两个一起按」。

    - **电源键收不到**。`PhoneWindowManager` 在事件进 App 之前就把 `KEYCODE_POWER` 消费了，
      没有系统签名或无障碍服务拿不到，所以「锁屏」只能用音量组合代替。
    - **每个 Down 必须配对 Up**。关闭接管、停虚拟机时走 `releaseAll()`，否则 guest 会以为键
      一直按着 —— 这类 bug 的表现是「iOS 音量自己往上跑」，很难往按键上想。
    - **返回键在抬起时才发 Home**，按住 650 ms 改成切控制条。按下即发的话，长按就没法复用。
    - 状态机不读时钟，`now` 从外面传，测试可以把 160 / 650 ms 的边界精确钉死。

21. **悬浮球不能吃掉画面的触摸**（1.2.8）。`FloatingPad` 为了能拖到任何位置必须
    `match_parent`，覆盖在 VncView 上面。它一旦 `clickable`，整块 iOS 画面就点不动了，
    而症状和「触控又坏了」一模一样。所以容器自己保持不可点击、空白区 `onTouchEvent`
    返回 false，事件才会继续传给下层的 VncView；收起后的按钮用 `INVISIBLE` 而不是
    `GONE` —— 后者不参与布局，展开动画就没有起点。

    另外两个容易翻车的点：按钮比球宽，球贴着右边时整列会被裁掉，所以按钮的 x 要
    再 clamp 一次（代价是列心和球心错开几 dp，看不出来）；球拖到屏幕中间时上下都
    可能放不下整列，向下展开要兜底上移。

22. **分辨率不能做成下拉框**（1.2.9）。iOS 的 `WindowServer` 在镜像里把主屏写死成
    1125×2436（串口日志 `StartWindowServer: initial main screen size:{1125, 2436}`），
    QEMU 的 `ramfb` 只负责跟着 guest 的帧缓冲走，没有 `-device ramfb,width=...,height=...`
    这种参数。硬塞一个 `video=` boot-arg 没有证据能生效，所以设置页只显示原生值，
    不提供「1080P / 720P」这种假开关。

    真正能调的是安卓侧：

    - **FILL / FIT**：`DisplayGeometry.scaleFactor()` 是绘制和触摸共用的唯一公式。
      两者分开算过一次就会「画面在这里、点击偏到那里」，所以测试直接钉住 max/min。
      1125×2436 放进 1080×2340 时 FILL 只裁掉不到 2%，基本是左右空白边距。
    - **16 位模式**：VNC `SetPixelFormat` 协商 RGB565，每像素 4→2 字节。QEMU 的
      `VncState` 按协商格式直接发 16 位 Raw，不需要客户端做色彩量化。5 位展开到 8 位
      必须「复制高位到低位」（`31 → 255`），只左移 3 位会得到 248，白色会发灰。
    - **改色彩只重连 VNC**：QMP 和触摸通道不动。旧连接可能还有一帧排在主线程队列里，
      所以用 `vncGeneration` 序号丢弃过期回调，否则切到 16 位后偶尔会闪回一张旧画面。
    - **设置立即生效的边界**：适配、色彩、触摸圈、状态条立即生效；内存和 CPU 核数写进
      下一次启动的 `QemuLauncher.Config`，运行中的虚拟机不热改 —— 改 `-m` 需要重建
      memory-backend，等于重启。

23. **重编内核时不能丢掉自动变量零初始化**（1.2.10，最隐蔽的一个）。XNU 的
    `MakeInc.def` 强制 `-ftrivial-auto-var-init=zero`（Apple clang 还要配一个
    `-enable-trivial-auto-var-init-zero-knowing-it-will-be-removed-from-clang`）。
    在 Linux 上用 clang 14 编时，包装脚本顺手把这两个一起过滤了，结果编译和链接全过、
    内核也能跳进去，却在 `VM boostrap: 0 maps, 0 entries and 0 holes available`
    之后崩在 `vm_fault_internal`：早期启动的局部变量是栈垃圾，`vm_map_steal_memory()`
    拿不到内存池，zone 分不到元素，`kernel_map` 是 NULL。把参数放回去**全量重编**
    （改包装脚本不会让 make 认为 `.CFLAGS` 变了，必须删掉构建目录里的 `.o`/`.cpo`）
    才是 `102 maps, 204 entries and 512 holes available`。

    另外两个看着像内核坏了、其实不是的现象：QEMU 只给 6 GiB 时 loader 的
    `claim status 800000000000000e` 是 `EFI_NOT_FOUND`，内核根本没启动；
    以及内核走到 `Process 1 exec of /sbin/launchd failed, errno 8` 是 QEMU 里没有
    iOS 用户态根镜像，旧内核也一样。完整排查记录见 `docs/patches/README.md`。

---

## 它做不到什么

- **登录 Apple ID / App Store**：密钥在 Secure Enclave 里，安卓 SoC 没有这颗协处理器，
  FairPlay 会直接退出。这是硬件信任链的问题，不是驱动适配问题。
- **蜂窝网络**：modem 固件只能从真机 dump，虚拟机里没有。
- **Wi-Fi / 蓝牙**：同上。
- **合法性问题**：Apple 的 iOS 许可限定只能在 Apple 品牌设备上运行，项目自己的法务评审
  明说这属于违反许可的灰色地带。用于研究、复现、演示可以，**不要商用，不要分发打包好的镜像**。

---

## 许可证

本仓库的**源码**采用 [MIT License](LICENSE)。

需要注意仓库里不包含、也不授权任何第三方二进制：QEMU（GPL-2.0）、AAVMF/EDK2（BSD 系）、
Apple 固件与 iOS 系统镜像都不在 Git 中，需要自行准备并遵守各自许可。上面「它做不到什么」
里的合法性说明同样适用：**不要分发打包好的 iOS 镜像**。
