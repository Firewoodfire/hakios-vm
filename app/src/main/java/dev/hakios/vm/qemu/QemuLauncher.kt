package dev.hakios.vm.qemu

import android.content.Context
import android.util.Log
import dev.hakios.vm.image.ImageInfo
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * 负责把 QEMU 拉起来，并把固件/loader 摆到它要的位置。
 *
 * 目录约定：
 *   filesDir/qemu/            pflash 固件（从 assets 解压，64 MB ×2）
 *   filesDir/qemu/share/      QEMU 的数据目录（keymaps、dtb），走 -L 指定
 *   filesDir/esp/EFI/BOOT/    BOOTAA64.EFI（即 hakios 的 loader.efi）
 *   filesDir/hakios/          payload.bin
 *   filesDir/ram.img          guest 物理内存的宿主文件（稀疏，见下）
 *   nativeLibraryDir/         libqemu-system-aarch64.so + 69 个依赖库
 *
 * 系统镜像不落磁盘：它在 APK 里以压缩容器存放，首次启动由 [dev.hakios.vm.image.ImageInstaller]
 * 直接解到 ram.img 的 3 GB 偏移处（也就是 guest 物理内存里），全程不产生第二份 2.4 GB 文件。
 *
 * 为什么 QEMU 放在 jniLibs：Android 10 起 app 私有目录默认 noexec，
 * 而 nativeLibraryDir 是允许执行的。把可执行文件命名成 lib*.so 放进 jniLibs，
 * 是绕开这个限制的标准做法。依赖库放同一个目录，rpath 改成了 $ORIGIN。
 */
class QemuLauncher(private val context: Context) {

    companion object {
        const val TAG = "QemuLauncher"

        const val QEMU_BIN = "libqemu-system-aarch64.so"
        const val DEFAULT_VNC_PORT = 5900
        const val DEFAULT_QMP_PORT = 4445

        /** system.apfs 在 guest 物理内存里的落点：(0xFC000000 - 0x40000000)。 */
        const val RAM_IMAGE_OFFSET = 0xBC000000L

        /**
         * guest RAM 超过这个值就改用匿名内存后端。
         *
         * 两次真机失败都卡在同一个地方：10 GB 的 memory-backend-file 直接 ENOMEM，
         * 7 GB 的能过、但进程随即被系统杀掉。两者之间差的不是 ram.img 的稀疏大小
         * （ram.img 本来就是稀疏的），而是 QEMU 对这一整段内存的提交方式。
         * 阈值取 6 GiB：镜像落在 3 GB 偏移处，再小就没地方放。
         */
        const val SMALL_RAM_LIMIT_MB = 6144

        /**
         * 匿名后端能不能用。
         *
         * 切过去就意味着镜像不能再靠「写 ram.img 的 3 GB 偏移」灌进去，必须改成
         * QMP 注入。那半截还没写完，所以这里是 false —— 参数继续走 file 后端，
         * 大内存配置会像以前一样以 ENOMEM / SIGKILL 收场，但**至少不会悄悄起一个没有系统的虚拟机**。
         * 注入做完把这个改成 true 即可。
         */
        private const val ANON_BACKEND_READY = false

        /**
         * 官方标定的 guest 内存，也是低内存机型上的默认值。
         *
         * `run-darwin.sh` 里 `QEMU_RAM_GB:-7` 的注释写得很明白：「内存终点和手机一致，
         * 内核拿到同样的 4.2 GB 窗口（含系统镜像）」。7 GB 时 loader 自动选中
         * `f4000000 + 0x106000000`（4.09 GB 窗口），内核报 `memory 4192 MB`。
         */
        const val OFFICIAL_RAM_MB = 7168

        /** 低于 6 GB 装不下「3 GB 偏移 + 2.31 GB 镜像」，ram.img 都写不进去。 */
        const val MIN_RAM_MB = 6144

        /**
         * 内存上限。
         *
         * 这个数**不是**「内核能用多少内存」—— loader 里 `MAX_MEM_SIZE` 写死 6 GB，
         * 内核最多只看到 6 GB（`memory 6144 MB`），再往上加对 guest 没有任何用处。
         *
         * 早先这里写过一句「给得越多 mmap 越不容易失败」，那是拿 x86 服务器试出来的
         * 结论，真机上正好相反：24 GB 档 QEMU 直接 SIGSEGV。所以上限留着是为了
         * 「用户坚持要试」，而不是因为大内存更好 —— 默认走 [SAFE_DEFAULT_RAM_MB]。
         */
        const val MAX_RAM_MB = 24576

        /**
         * 可选档位（MB）。
         *
         * 6~8 GB 交给 loader 自己挑窗口（实测都落在 `f4000000`，窗口 3.1～4.1 GB）；
         * 10 GB 起 payload 写 `physbase=f4000000` 把窗口钉死成 6 GB。跳过 9 GB 是因为
         * 强制窗口占 `f4000000 .. 0x274000000`（9.81 GB 地址空间），9 GB 只剩 0.19 GB 余量，
         * AAVMF 自己在高地址也要占一点。
         */
        val RAM_CHOICES = intArrayOf(6144, 7168, 8192, 10240, 12288, 16384, 20480, 24576)

        /**
         * 默认档封顶 = 16 GB。
         *
         * 24 GB 机型按「总内存 - 4 GB」会算出 20 GB，但这一档在真机上大概率起不来。
         * 16 GB 够用（内核本来只用 6 GB），且留出了自动降档的余量。
         */
        const val SAFE_DEFAULT_RAM_MB = 16384

        /**
         * 启动失败时的降档阶梯。
         *
         * 真机教训：24 GB 档 QEMU 直接 SIGSEGV；早期版本 10 GB 档报 ENOMEM；
         * 而同一套参数在 x86 服务器上跑得好好的 —— 宿主的内存提交策略、App 的
         * 地址空间上限都不一样，光看那几行日志判断不出来。与其让用户一档一档手试，
         * 不如失败就自动往下退，退到能起来为止。
         *
         * 每级退 1/4 再吸附到档位表里不超过它的最大档，一次退够（24→16 而不是 24→20→16）：
         *
         *   24576 → 16384 → 12288 → 8192
         *   16384 → 12288 → 8192 → 6144
         *   12288 → 8192 → 6144
         *
         * 返回值含起点本身，长度 ≤ maxSteps + 1。
         */
        fun downgradeLadder(startMb: Int, maxSteps: Int = 3): List<Int> {
            val out = mutableListOf(startMb.coerceIn(MIN_RAM_MB, MAX_RAM_MB))
            var cur = out.first()
            repeat(maxSteps) {
                val next = RAM_CHOICES.filter { it <= cur * 3 / 4 }.maxOrNull() ?: return out
                if (next >= cur || next < MIN_RAM_MB) return out
                out += next
                cur = next
            }
            return out
        }

        /**
         * 首次启动的默认内存档。
         *
         * 总内存减 4 GB 留给安卓，再封顶到 [SAFE_DEFAULT_RAM_MB]，最后吸附到档位表。
         * 24 GB 机型按减法会得到 20 GB，但那两档在真机上起不来，所以停在 16 GB。
         */
        fun defaultRamFor(totalMb: Int): Int {
            val usable = (totalMb - 4096).coerceAtLeast(MIN_RAM_MB)
            val cap = minOf(usable, SAFE_DEFAULT_RAM_MB)
            return RAM_CHOICES.filter { it <= cap }.maxOrNull() ?: RAM_CHOICES.first()
        }

        /**
         * 从这一档起改用 `physbase` 锁定窗口起点。
         *
         * 低于它（6/7/8 GB）走 loader 的自动选择：它自己找最大空闲块，实测恰好也是
         * `f4000000`，窗口 3.1～4.1 GB。但这条路的窗口大小随内存总量浮动，
         * 而且 8 GB 时只剩 3.28 GB —— 再小一点就装不下 2.31 GB 的镜像了。
         *
         * 到了 10 GB 就改用 `physbase=f4000000` 把起点钉死，窗口恒为 `MAX_MEM_SIZE`（6 GB）。
         * 为什么是 10 而不是 9：强制窗口占 `f4000000 .. 0x274000000`（9.81 GB 地址空间），
         * 9 GB 只剩 0.19 GB 余量，AAVMF 自己在高地址也会占一点，留一档更稳。
         */
        const val FORCE_PHYSBASE_FROM_MB = 10240

        /** 锁定窗口时用的起点：镜像在 0xFC000000，减去 loader 的 RESIDENT_RD_OFFSET(0x08000000)。 */
        const val FORCED_PHYSBASE = "f4000000"

        /** 不强制时写这个值 —— loader 判断 `forced_base != 0`，全零就等于「随你挑」。 */
        const val AUTO_PHYSBASE = "00000000"

        /** pflash 的两个 64 MB 文件在 assets 里以 .gz 存放，解压后落到 filesDir。 */
        private const val ASSET_CODE_GZ = "firmware/AAVMF_CODE.fd.gzp"
        private const val ASSET_VARS_GZ = "firmware/AAVMF_VARS.fd.gzp"
        private const val ASSET_CODE_RAW = "firmware/AAVMF_CODE.fd"
        private const val ASSET_VARS_RAW = "firmware/AAVMF_VARS.fd"

        /**
         * 内核最多跑多久就把控制权交回 loader（秒）。
         *
         * HakiOS 是「限时会话」设计：到点内核主动 `return to loader`，把日志带出来。
         * 手机上这个值是 900（15 分钟），QEMU 里官方用 1200。
         * 我们取 900 —— 到了这一步日志比多跑几分钟更有价值，而且 TCG 下 15 分钟足够看到
         * SpringBoard 起没起来（本机 60 秒内就看到了）。
         */
        const val LOADER_RETURN_SECONDS = 900

        /**
         * 核数上限 = 全开。
         *
         * HakiOS 的 `qemu-virt` 平台在 loader 里写死 `uint64_t cpu_mpidr[8]`，
         * 内核也就认到 8 个（官方板上 `cpus=8` 是实测过的档）。再多 loader 不填 mpidr，
         * 内核也不会去认。`small_cores = 0` 意味着这 8 个全按大核调度 —— 正好适合 TCG。
         */
        const val MAX_CPUS = 8

        /** 默认全开；机器上取到几个核就 trim 到几个（见 [Config.cpus] 的注释）。 */
        const val DEFAULT_CPUS = MAX_CPUS

        /**
         * 内核启动参数。前三个都有出处，缺一个就不是官方那条能跑通的路径：
         *
         *  - `loader_return_after=$SECS`：限时会话。没有它，内核出问题就永远卡在那儿，
         *    控制台一个字都不给 —— 真机上「点启动、没画面、没日志」有一半是它。
         *  - `epoch=`：loader 拿它校对系统时间，缺了会让系统时钟停在 1970，证书校验整片失败。
         *  - `virtio_input=1`：内核据此把 virtio-input 认成触摸屏，否则键鼠在 XNU 侧不枚举。
         *
         * `cpus=N` 是内核自己的 boot-arg，**和 QEMU 的 `-smp N` 是两回事**：只给 `-smp 8`
         * 不给它，日志里照样是 `cpus=1` / `mcache: 1 CPU(s)`，八个核只有一个在跑。
         * 一个都没设时才交给内核默认（BCM2837 单核），所以这里允许传 0 表示不加。
         *
         * 放 companion 里是为了能被单测直接调到 —— 它是纯字符串拼装，不依赖 Context。
         */
        fun kernelCmdline(
            cpus: Int = DEFAULT_CPUS,
            epochSeconds: Long = System.currentTimeMillis() / 1000,
        ): String {
            val base = "loader_return_after=$LOADER_RETURN_SECONDS epoch=$epochSeconds virtio_input=1"
            return if (cpus > 0) "$base cpus=$cpus" else base
        }

        /**
         * 镜像大小，十六进制 —— 即 payload 里的 `rdres`。
         *
         * 内核拿它校验「系统镜像在 guest 物理内存里的那段窗口」，loader 拿它判断镜像放不放得下。
         * APK 里的 payload.bin 是构建时按这个大小写死的，两边必须一致，所以这里从
         * [ImageInfo.RAW_SIZE] 现算，不在 assets 里另存一份。
         */
        fun rdresHex(): String = java.lang.Long.toHexString(ImageInfo.RAW_SIZE)

        /** 这一档内存该给 payload 写哪个 `physbase`：够大就锁窗口，小机器交给 loader 自己挑。 */
        fun physbaseFor(ramMb: Int): String =
            if (ramMb >= FORCE_PHYSBASE_FROM_MB) FORCED_PHYSBASE else AUTO_PHYSBASE

        /**
         * 固件 + 控制台参数。
         *
         * 抽成纯函数是为了能被单测直接盯住 —— 这里两个参数各踩过一个坑，都是「真机上一个字
         * 都不报」的那种：
         *
         *  · **`-bios` 和第一块 pflash 的 `-drive` 互斥。** 同时给，QEMU 8.2 干净地报错退出
         *    （"you cannot use both options at once"），安卓版是打过补丁的，同一个组合不给报错、
         *    直接 SIGSEGV —— 于是真机上就是「点启动，0.0 秒崩，四档内存崩得一模一样」。
         *    官方 `qemu/run.sh` 用的是纯 pflash 写法，这里照抄。
         *
         *  · **`-serial stdio` 不能省。** loader 和内核的全部文字（`== XNULOADER v3 ==`、
         *    `phys window ...`、`== KERNEL LOG ==`）都走 guest 串口；`-display none` 又关掉了
         *    图形控制台。不给这个参数，那些字直接丢进空气，日志里只剩我们自己打的 exec 和 cmdline。
         *
         * `-monitor none` 是为了别让 monitor 抢走 stdio。
         */
        fun firmwareConsoleArgs(codePath: String, varsPath: String): List<String> = listOf(
            "-drive", "if=pflash,format=raw,readonly=on,file=$codePath",
            "-drive", "if=pflash,format=raw,file=$varsPath",
            "-serial", "stdio",
            "-monitor", "none",
        )

        /**
         * 选内存后端。
         *
         * **小内存（≤6 GiB）：** 继续用 ram.img 当后端。镜像必须落在 guest 物理内存的
         * 3 GB 偏移处，而「让一段 RAM 等于某个文件的 mmap」是唯一能把镜像直接灌进去的办法。
         *
         * **大内存（>6 GiB）：** 换匿名内存（`memory-backend-ram`），代价是镜像不能再靠
         * 偏移落点，得在 QEMU 起来之后用 QMP 把镜像灌进去（见 [dev.hakios.vm.VmService] 的启动流程）。
         * 换来的是开机瞬间不 commit 上 GB 的匿名页——真机上 10 GB 的 file 后端直接 ENOMEM。
         */
    }

    data class Config(
        val ramMb: Int = OFFICIAL_RAM_MB,
        /**
         * guest 核数，同时喂给两处：QEMU 的 `-smp`，和 payload cmdline 的 `cpus=`。
         *
         * 两处必须一致 —— 只改 `-smp` 内核根本不会去枚举多出来的核。默认全开（8），
         * 但真机上会被 [effectiveCpus] 夹到宿主实际能跑的上限：TCG 的 MTTCG 是一个
         * vCPU 一条宿主线程，宿主只剩 4 个核时开 8 个只会互相抢。
         */
        val cpus: Int = DEFAULT_CPUS,
        val useKvm: Boolean = false,
        /** 是否给 guest 加 virtio-net（user-mode NAT）。见 [networkArgs]。 */
        val network: Boolean = false,
        /** TCG 翻译缓存（MB）。越大越省重复翻译，代价是常驻内存。 */
        val tbSizeMb: Int = 512,
        val vncPort: Int = DEFAULT_VNC_PORT,
        val qmpPort: Int = DEFAULT_QMP_PORT,
        /** 走 Gunyah 硬件虚拟化直启通道（见 [GunyahBoot]），而不是 pflash+ESP 那条。 */
        val gunyah: Boolean = false,
    ) {
        /** 实际交给 QEMU 的核数：`-smp` 和 `cpus=` 都取这个值。 */
        val effectiveCpus: Int = effectiveCpus(cpus)

        /**
         * 实际交给 QEMU 的内存：`-m` 和 payload 的 `physbase` 判断都取这个值。
         *
         * 两处必须一致 —— 一边算窗口、一边给地址空间，错开一档就会 claim 失败。
         */
        val effectiveRamMb: Int get() = if (gunyah) GunyahResources.ramMb(ramMb)
            else ramMb.coerceIn(MIN_RAM_MB, MAX_RAM_MB)

        companion object {
            /**
             * 把核数收进 [1, min(MAX_CPUS, 宿主核数)]。
             *
             * 宿主核数用 `Runtime` 取，读不到时按 MAX_CPUS 算 —— 宁可多开也别把 8 核机器
             * 误判成 2 核。用户想手动降到 2 核省电，走界面上的滑条，不经过这里。
             */
            /**
         * guest 网络的 QEMU 参数。
         *
         * 借鉴 DroidVM：它用 netbox/pbridge 做桥接，那套要 root + netlink；
         * 我们只需要「能上网」，用 QEMU 自带的 user-mode NAT（libslirp）就够：
         * 不用 root、不用 TUN，guest 拿 10.0.2.15，DNS 走 10.0.2.3。
         *
         * 设备名用 `virtio-net-device`（mmio）而不是 `virtio-net-pci`，
         * 和现有的 virtio-*-device 传输方式保持一致，避免内核只认 mmio 时枚举不到。
         */
        fun networkArgs(enabled: Boolean): List<String> = if (!enabled) {
            emptyList()
        } else {
            listOf(
                "-netdev", "user,id=net0",
                "-device", "virtio-net-device,netdev=net0",
            )
        }

        fun effectiveCpus(requested: Int): Int {
                val host = try {
                    Runtime.getRuntime().availableProcessors()
                } catch (e: Exception) {
                    MAX_CPUS
                }
                val cap = host.coerceIn(1, MAX_CPUS)
                return requested.coerceIn(1, cap)
            }
        }
    }

    interface Listener {
        fun onLog(line: String)
        fun onExit(code: Int)
        fun onBeat(cpuMs: Long, rssKb: Long) {}
        /** Full accelerator stderr, persisted before UI filtering. */
        fun onRawLog(line: String) {}
        /** A UI-only view of the already persisted accelerator line. */
        fun onQemuLog(line: String) = onLog(line)
        /** From the dedicated UART file, never guessed from stderr prefixes. */
        fun onSerial(line: String) = onLog(line)
    }

    private var process: Process? = null
    private var logThread: Thread? = null
    private var activeGunyah = false

    /**
     * 「正在停止」窗口期。
     *
     * 旧实现 stop() 里先 destroy() 就把 process 置空，紧接着用户点启动，
     * 新 QEMU 会和还没死透的旧 QEMU 同时开着同一个 ram.img
     * （memory-backend-file 是 share=off 的 MAP_PRIVATE），脏页回写会互相踩，
     * 表现是「停止后立刻重启，画面花掉 / 直接崩」。
     * 现在停止期间拒绝启动，等旧进程真的 waitFor 返回再放开。
     */
    @Volatile
    private var stopping = false

    /** SIGSTOP 之后为 true：QEMU 的 vCPU 线程全停，CPU 占用归零。 */
    @Volatile
    private var paused = false

    val isPaused: Boolean get() = paused

    /**
     * 暂停（SIGSTOP）。
     *
     * 不用 QMP 的 `stop`，是因为 QMP 是单客户端、由 VncView 占着；
     * 直接给进程发信号最简单，也不会和触摸那条连接打架。
     * 整个进程停住之后 VNC 自然没有新帧，恢复时从原地继续。
     */
    fun pause(): Boolean {
        val pid = processIdOf(process ?: return false)
        if (pid <= 0) return false
        return try {
            android.os.Process.sendSignal(pid.toInt(), 19)   // SIGSTOP
            paused = true
            Log.i(TAG, "qemu paused (pid=$pid)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "pause failed: ${e.message}")
            false
        }
    }

    /** 继续（SIGCONT）。 */
    fun resume(): Boolean {
        val pid = processIdOf(process ?: return false)
        if (pid <= 0) return false
        return try {
            android.os.Process.sendSignal(pid.toInt(), 18)   // SIGCONT
            paused = false
            Log.i(TAG, "qemu resumed (pid=$pid)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "resume failed: ${e.message}")
            false
        }
    }

    val isRunning: Boolean
        get() = !stopping && process?.isAlive == true

    // ------------------------------------------------------------ 路径

    fun qemuBinary(): File = File(context.applicationInfo.nativeLibraryDir, QEMU_BIN)

    fun firmwareDir() = File(context.filesDir, "qemu").apply { mkdirs() }
    fun shareDir() = File(firmwareDir(), "share").apply { mkdirs() }
    fun codeFd() = File(firmwareDir(), "AAVMF_CODE.fd")
    fun varsTemplate() = File(firmwareDir(), "AAVMF_VARS.fd")
    fun varsFd() = File(firmwareDir(), "vars.fd")
    fun espDir() = File(context.filesDir, "esp").apply { mkdirs() }
    fun loaderInEsp() = File(File(espDir(), "EFI/BOOT"), "BOOTAA64.EFI")
    fun payload() = File(File(context.filesDir, "hakios"), "payload.bin")

    /**
     * guest 物理内存的宿主文件。
     *
     * hakios 的内核约定 system.apfs 就在 guest 物理地址 0xFC000000 上（RAM 基址 0x40000000
     * 之后的 3 GB 处），并且由内核直接当 /dev/md0 挂载。QEMU 里没法把「一个文件映射到固定
     * 物理地址」，标准做法是：让 guest RAM 本身成为某个宿主文件的 mmap，
     * 再把镜像写进这个文件的对应偏移。内核看到的就是一段连续物理内存。
     *
     * 必须是稀疏文件：2.3 GiB 的镜像 + 3 GiB 的空洞，文件逻辑大小 6~12 GB，
     * 实际占用只有镜像那么大。
     */
    fun ramImage() = File(context.filesDir, "ram.img")

    /** ram.img 需要多大：装得下 guest RAM，也装得下 3 GB 偏移处的镜像。 */
    fun ramImageLength(ramMb: Int): Long {
        val ramBytes = ramMb.toLong() * 1024 * 1024
        return maxOf(
            ramBytes + 512L * 1024 * 1024,
            RAM_IMAGE_OFFSET + ImageInfo.RAW_SIZE + 64L * 1024 * 1024,
        )
    }

    /**
     * 影响内存镜像**内容**的参数摘要，参与「要不要重新解压」的判定。
     *
     * 注意这里**不含 ramMb**。ram.img 的长度随内存设置变化，但镜像始终落在同一个绝对偏移，
     * 内容一个字节都不会变。把内存带进来，只会让「把参数从 7 GB 改成 8 GB」变成
     * 一次 2.3 GB 的全量重解 —— 真机上就是这么白等两回的。
     */
    fun imageTag(): String = "v2:${ImageInfo.ID}"

    /**
     * 打一行「这台机器长什么样」到日志里。
     *
     * 为什么要这个：真机上崩一次，用户回传的日志里只有 `exec:` 和 `cmdline:` 两行 ——
     * 分不清是内存档的问题、页大小的问题、还是空间不够。把这几项固定打在
     * 启动第一行，下次出问题一眼就能排除掉一半可能。
     *
     * 尤其 `page`：Android 15 起有 16 KB 页的设备，QEMU 若按 4 KB 假设编译，
     * 起来就会在 TCG 里段错误 —— 而这个值和机型强相关，光看参数看不出来。
     */
    fun environmentSnapshot(): String {
        val pageKb = try {
            android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / 1024
        } catch (e: Throwable) {
            -1
        }
        val totalMb = try {
            val f = File("/proc/meminfo")
            f.readLines().firstOrNull { it.startsWith("MemTotal:") }
                ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLong()?.div(1024) ?: -1L
        } catch (e: Throwable) {
            -1L
        }
        val img = ramImage()
        val freeGb = (img.parentFile?.usableSpace ?: 0L) / 1024 / 1024 / 1024
        return "env  page=${pageKb}KB  abi=${android.os.Build.SUPPORTED_ABIS.firstOrNull()}  " +
            "sdk=${android.os.Build.VERSION.SDK_INT}  " +
            "device=${android.os.Build.MANUFACTURER}/${android.os.Build.MODEL}  " +
            "mem=${totalMb}MB  free=${freeGb}GB  " +
            "img=${img.length() / 1024 / 1024}MB  " +
            "cores=${Runtime.getRuntime().availableProcessors()}"
    }

    // ------------------------------------------------------------ 自检

    /**
     * 启动前检查静态资源，返回缺失项的人话描述。空列表表示可以启动。
     *
     * **调用前必须先跑过 [stageAssets]**，否则这里会误报「缺固件」——
     * 固件本来就躺在 APK 里，只是还没解出来。这个顺序错过一次，代价是第一次启动必然失败。
     */
    fun preflight(): List<String> {
        val problems = mutableListOf<String>()

        val bin = qemuBinary()
        if (!bin.exists()) {
            problems += "缺少 QEMU 可执行文件：${bin.absolutePath}\n" +
                "   这是打包问题，APK 里应该有 lib/arm64-v8a/$QEMU_BIN"
        } else if (!bin.canExecute()) {
            problems += "QEMU 不可执行：${bin.absolutePath}\n" +
                "   检查 build.gradle.kts 里 jniLibs.useLegacyPackaging = true"
        }

        if (!codeFd().exists()) problems += "缺少固件 AAVMF_CODE.fd（应从 APK assets 解压出来）"
        if (!varsTemplate().exists()) problems += "缺少固件 AAVMF_VARS.fd（应从 APK assets 解压出来）"
        if (!loaderInEsp().exists()) problems += "缺少 loader：EFI/BOOT/BOOTAA64.EFI"
        if (!payload().exists()) problems += "缺少 payload：hakios/payload.bin"

        return problems
    }

    /** 资源是否已经摊开过，可用来决定要不要在启动页显示「首次准备」的提示。 */
    fun assetsStaged(): Boolean =
        codeFd().exists() && varsTemplate().exists() &&
            loaderInEsp().exists() && payload().exists()

    /**
     * 把 assets 里的固件摊到 filesDir。幂等，按大小比对，只在变化时重做。
     *
     * 首次要在主线程外跑：128 MB 固件解压 + 21 MB payload，低端机上要几秒。
     */
    fun stageAssets(
        cpus: Int = DEFAULT_CPUS,
        ramMb: Int = OFFICIAL_RAM_MB,
        onProgress: ((String) -> Unit)? = null,
    ) {
        onProgress?.invoke("准备固件…")
        extractAsset(ASSET_CODE_GZ, ASSET_CODE_RAW, codeFd())
        extractAsset(ASSET_VARS_GZ, ASSET_VARS_RAW, varsTemplate())

        onProgress?.invoke("准备引导程序…")
        val loader = File(File(context.filesDir, "hakios"), "loader.efi")
        copyAsset("hakios/loader.efi", loader)
        if (loader.exists()) {
            loaderInEsp().parentFile?.mkdirs()
            if (!loaderInEsp().exists() || loaderInEsp().length() != loader.length()) {
                loader.copyTo(loaderInEsp(), overwrite = true)
            }
        }

        onProgress?.invoke("准备内核…")
        copyAsset("hakios/payload.bin", payload())
        writePayloadParams(cpus, ramMb)
        stageShareData()

        // vars.fd 每次启动都从模板重置。
        //
        // 这里踩过一次真实事故：以前只在「长度不一致」时才重置，于是 vars 里的
        // Boot0001 会一直指向旧的设备路径。打开「网络（实验）」后多了一块
        // virtio-net-device，PCI 枚举顺序变了，ESP 从 Pci(0x2,0x0) 挪到 Pci(0x1,0x0)，
        // 旧的 Boot0001 失效 → BDS 找不到启动项 → 直接掉进 EFI Shell，
        // 而 Shell 里还能看到 FS0（说明盘是好的），特别容易误判成 loader 坏了。
        //
        // vars 里只有 UEFI 的启动项/变量，没有任何我们需要的持久状态，
        // 每次覆盖的代价是 64 MB 顺序写（几百毫秒），换取「永远按当前设备拓扑重新枚举」。
        val tpl = varsTemplate()
        if (tpl.exists()) {
            tpl.copyTo(varsFd(), overwrite = true)
        }
    }

    /**
     * 把 payload 里的 `cmdline` 和 `physbase` 改成这一趟要用的值。
     *
     * **cmdline** —— `loader_return_after` 决定内核跑满 N 秒后**主动把日志交回 loader**，
     * `epoch` 决定系统时间对不对，`virtio_input=1` 决定触摸屏认不认得出，`cpus=N` 决定
     * 内核去枚举几个核（QEMU 的 `-smp` 只管把核摆出来，认不认是内核的事）。
     * 这几样都不在 QEMU 命令行上，只能改 payload。APK 里那份的 epoch 是构建那一刻的数，
     * 时间一长就偏了；而老版本的 payload 连 `loader_return_after` 都没有 ——
     * 那是「卡住时一个字都不给」的直接原因。
     *
     * **physbase** —— loader 默认去找**最大空闲物理块**当内核窗口。这条路在 6～8 GB 上
     * 恰好也能落到 `f4000000`（所以以前能跑），但窗口大小会随内存总量浮动：7 GB 是 4.09 GB、
     * 8 GB 只剩 3.28 GB，再小一档就装不下 2.31 GB 的系统镜像了。内存开到 10 GB 以上时
     * 窗口边界和镜像地址（`0xFC000000`）就错开了，loader 会报
     * `rdres … does not fit in the memory window` 然后**静默返回**（不 panic、没画面）。
     * 所以从 [FORCE_PHYSBASE_FROM_MB] 起改成显式锁定 `f4000000`，窗口恒为 6 GB；
     * 低内存档写全零，等价于「不强制」，保持原来的自动选择。
     *
     * 原地改不了（新值更长）时退回 assets 重新摊一份，再改一次；还不行就只记日志，
     * 让启动照常进行 —— 参数缺一个比不让开机好。
     */
    private fun writePayloadParams(cpus: Int, ramMb: Int) {
        val p = payload()
        if (!p.exists()) return
        val line = kernelCmdline(cpus)
        val hardwareBoot = GunyahBoot.supported()
        // Do not apply the legacy pflash/0xFC000000 window rule to Gunyah's
        // preloaded image at 0x108000000. Keep its existing automatic window.
        val phys = if (hardwareBoot) AUTO_PHYSBASE else physbaseFor(ramMb)
        try {
            if (!Payload.writeCmdline(p, line)) {
                Log.w(TAG, "payload cmdline 放不下（余 ${Payload.cmdlineRoom(p)} 字节），重新摊一份")
                p.delete()
                copyAsset("hakios/payload.bin", p)
                if (!Payload.writeCmdline(p, line)) {
                    if (hardwareBoot) throw IOException("客机 cpus 参数写入失败，不会用不一致的核心配置启动")
                    val fallback = kernelCmdline(cpus.coerceAtMost(4).coerceAtLeast(1))
                    if (Payload.writeCmdline(p, fallback)) {
                        // 镜像里那个槽位装不下 `cpus=8` 时退到 4 核：
                        // 比「QEMU 摆了 8 个核、内核只认 1 个」好得多。
                        Log.w(TAG, "payload 槽位只够 4 核，退回：$fallback")
                    } else {
                        Log.e(TAG, "payload cmdline 仍写不进去，沿用镜像里的：${Payload.text(p, "cmdline")}")
                    }
                }
            }
            if (hardwareBoot && Payload.text(p, "cmdline") != line) {
                throw IOException("客机参数回读不一致，未启动 Gunyah")
            }
            Log.i(TAG, "payload cmdline: ${Payload.text(p, "cmdline")}")

            // physbase 只有 payload 里有这个条目时才改得动；老 payload 没这条，
            // 那就是自动窗口，正好也是低内存档要的行为，不算错。
            when {
                Payload.writeText(p, "physbase", phys) ->
                    Log.i(TAG, "payload physbase: $phys  (ram=$ramMb MB)")
                Payload.text(p, "physbase") == null ->
                    Log.w(TAG, "payload 里没有 physbase 条目，窗口交给 loader 自动选")
                else -> Log.e(
                    TAG,
                    "physbase 改不动（当前 ${Payload.text(p, "physbase")}，想写 $phys）",
                )
            }
            if (hardwareBoot && Payload.text(p, "physbase")?.let { it != phys } == true) {
                throw IOException("Gunyah 自动物理窗口参数回读不一致，未启动 VM")
            }
        } catch (e: Exception) {
            Log.e(TAG, "payload 参数改写失败：${e.message}")
            if (hardwareBoot) throw IOException("Gunyah 客机资源参数未准备好", e)
        }
    }

    /**
     * QEMU 用 `-L` 指定的数据目录：keymaps（VNC 键盘）、option ROM。
     *
     * 1.2.4 补的一点：`-device virtio-tablet-device` / `virtio-keyboard-device` 会去找
     * `efi-virtio.rom`（PCI 设备的 option ROM）。找不到就报
     *     libqemu-system-aarch64.so: failed to find romfile "efi-virtio.rom"
     * 然后设备初始化失败 —— QEMU 在 main() 里就 exit(1)，串口都没打开，
     * 于是 1.2.3 之前在真机上看到的「一行都没输出、直接退出码 1」。
     *
     * 这里从 assets 摊一个 1 KB 的合法空 ROM 桩过去（assets/qemu-share/efi-virtio.rom，
     * 由同目录的 mk_efi_virtio_rom.c 生成）。这个 guest 不是 x86，没有任何 BIOS 会去
     * 执行它，QEMU 只检查头部格式，不跑代码。
     *
     * 注意这个函数以前遇到 keymaps 已存在就直接 return，所以补 ROM 的这段必须
     * 放在那个 return 之前，否则老用户升级上来永远补不到。
     */
    private fun stageShareData() {
        val dir = shareDir()

        // ① option ROM：每次启动都补一遍（1 KB，代价可以忽略），
        //    这样万一被删了也能自愈。
        val rom = File(dir, "efi-virtio.rom")
        if (!rom.exists() || rom.length() < 512) {
            try {
                context.assets.open("qemu-share/efi-virtio.rom").use { input ->
                    rom.outputStream().use { input.copyTo(it) }
                }
            } catch (e: IOException) {
                Log.w(TAG, "no efi-virtio.rom in assets: ${e.message}")
            }
        }

        // ② keymaps：只在缺失时摊一次（几十个文件，没必要每次重写）
        val km = File(dir, "keymaps")
        if (km.exists() && km.list()?.isNotEmpty() == true) return
        km.mkdirs()
        try {
            val names = context.assets.list("qemu-share/keymaps") ?: emptyArray()
            for (n in names) {
                context.assets.open("qemu-share/keymaps/$n").use { input ->
                    File(km, n).outputStream().use { input.copyTo(it, 1 shl 14) }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "no keymaps in assets: ${e.message}")
        }
    }

    /**
     * 从 assets 读一个文件，必要时解 gzip，写到 dst。
     *
     * 不用 AssetManager.openFd()：它只对「未压缩存放」的 asset 有效，
     * 而 64 MB 的固件不可能设成 noCompress（APK 会爆）。用 open() 流式读，
     * 无论 aapt 是否压缩过都能正确拿到原始字节。
     */
    private fun extractAsset(assetName: String, rawAssetName: String, dst: File) {
        dst.parentFile?.mkdirs()

        // 优先用 .gz；没有就退回未压缩版本
        val useGz = assetExists(assetName)
        val chosen = if (useGz) assetName else rawAssetName
        if (!assetExists(chosen)) {
            Log.w(TAG, "asset missing: $chosen")
            return
        }

        // 已解压且大小合理就跳过
        if (dst.exists() && dst.length() > 1_000_000L) return

        // 先写 .tmp 再 rename：中途被杀/断电只会留下一个不完整的 .tmp，
        // 下次启动会重新解，绝不会拿着半截固件去 qemu → ROM 校验失败的怪崩溃。
        val tmp = File(dst.path + ".tmp")
        try {
            context.assets.open(chosen).use { rawIn ->
                val input = if (useGz) GZIPInputStream(rawIn, 1 shl 16) else rawIn
                input.use { i ->
                    tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) }
                }
            }
            if (!tmp.renameTo(dst)) {
                dst.delete()
                tmp.renameTo(dst)
            }
            Log.i(TAG, "staged $chosen -> ${dst.name} (${dst.length()} bytes)")
        } catch (e: IOException) {
            tmp.delete()
            Log.e(TAG, "cannot stage $chosen: ${e.message}")
        }
    }

    private fun assetExists(path: String): Boolean = try {
        context.assets.open(path).use { true }
    } catch (e: IOException) {
        false
    }

    private fun copyAsset(assetPath: String, dst: File) {
        if (!assetExists(assetPath)) return
        dst.parentFile?.mkdirs()
        // 长度校验改成「戳记文件」：aapt 压缩过的 asset 用 openFd() 会抛异常，
        // 旧代码于是 expected = -1 直接 return —— 半截文件永远不修，QEMU 一启动就崩。
        // 现在长度在拷完并 rename 之后才写进 .len，长度对不上就重拷一次。
        val sidecar = File(dst.path + ".len")
        if (dst.exists() && dst.length() > 4096L && sidecar.exists() &&
            sidecar.readText().trim() == dst.length().toString()
        ) {
            return
        }
        val tmp = File(dst.path + ".tmp")
        try {
            context.assets.open(assetPath).use { input ->
                tmp.outputStream().use { out -> input.copyTo(out, 1 shl 16) }
            }
            if (!tmp.renameTo(dst)) {
                dst.delete()
                tmp.renameTo(dst)
            }
            java.io.RandomAccessFile(sidecar, "rwd").use {
                it.write(dst.length().toString().toByteArray())
                it.fd.sync()
            }
            Log.i(TAG, "staged $assetPath -> ${dst.name} (${dst.length()} bytes)")
        } catch (e: IOException) {
            tmp.delete()
            Log.w(TAG, "cannot stage $assetPath: ${e.message}")
        }
    }

    // ------------------------------------------------------------ 启动

    /**
     * 用 `-version` 探一下这个二进制在本机到底能不能跑。
     *
     * 真机上的现象是：`[+0.0s]` 就崩、24/16/12/8 四档内存崩得一模一样、stderr 一个字没有。
     * 这三条加起来只有一个解释 —— 进程根本没走到 main()，跟内存、跟设备参数都没关系。
     * 与其让用户一档一档试，不如先花二十毫秒问一句「你能跑吗」。
     *
     * @return null 表示能跑；否则是一句人话，说明卡在哪。
     */
    /**
     * 走 `su` 的探针。
     *
     * App 域的 seccomp 过滤器（untrusted_app）会把静态链接的 glibc 二进制直接杀成
     * SIGSYS（退出码 159，一个字都不输出）——它启动时用的系统调用不在白名单里。
     * 而 KernelSU 的 `su` 是从守护进程 fork 出来的，没有这层过滤，所以硬件虚拟化
     * 这条路必须在 su 里跑。探针也就跟着走 su，否则永远报 159。
     */
    fun probeBinaryViaSu(timeoutMs: Long = 8000): String? {
        val bin = qemuBinary()
        if (!bin.exists()) return "找不到 QEMU：${bin.absolutePath}"
        return try {
            val pb = ProcessBuilder("su", "-c", "exec " + bin.absolutePath + " -version")
                .redirectErrorStream(true)
                .directory(context.filesDir)
            val p = pb.start()
            val out = java.util.Collections.synchronizedList(mutableListOf<String>())
            Thread({
                runCatching {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        if (out.size < 40) out.add(line)
                    }
                }
            }, "qemu-probe-su").apply { isDaemon = true; start() }

            if (!p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
                return "su 探针 ${timeoutMs}ms 没退出"
            }
            val code = p.exitValue()
            if (code == 0) return null
            val detail = synchronized(out) { out.joinToString(" | ") }.trim().take(300)
            "su 探针退出码 $code" + if (detail.isEmpty()) "（没有任何输出）" else "：$detail"
        } catch (e: Exception) {
            "su 探针起不来：${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun probeBinary(timeoutMs: Long = 5000): String? {
        val bin = qemuBinary()
        if (!bin.exists()) return "找不到 QEMU：${bin.absolutePath}"
        if (!bin.canExecute()) return "QEMU 不可执行：${bin.absolutePath}"
        return try {
            val pb = ProcessBuilder(bin.absolutePath, "-version")
                .redirectErrorStream(true)
                .directory(context.filesDir)
            pb.environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
            pb.environment()["HOME"] = context.filesDir.absolutePath
            val p = pb.start()

            val out = java.util.Collections.synchronizedList(mutableListOf<String>())
            Thread({
                runCatching {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        if (out.size < 40) out.add(line)
                    }
                }
            }, "qemu-probe").apply { isDaemon = true; start() }

            if (!p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
                return "探针 ${timeoutMs}ms 没退出（进程挂住了）"
            }
            val code = p.exitValue()
            if (code == 0) return null
            val detail = synchronized(out) { out.joinToString(" | ") }.trim().take(300)
            "探针退出码 $code" + if (detail.isEmpty()) "（没有任何输出）" else "：$detail"
        } catch (e: Exception) {
            "探针起不来：${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun start(config: Config, listener: Listener) {
        paused = false
        if (stopping) {
            listener.onLog("正在停止上一个实例，请稍候再启动")
            return
        }
        if (isRunning) {
            listener.onLog("已经在运行")
            return
        }
        activeGunyah = config.gunyah
        if (config.gunyah) {
            startGunyah(config, listener)
            return
        }

        val cpus = config.effectiveCpus
        val guestRamMb = config.effectiveRamMb
        stageAssets(cpus, guestRamMb)

        val cmd = buildCommand(config)
        listener.onLog("exec: " + cmd.joinToString(" "))
        listener.onLog(
            "cmdline: " + kernelCmdline(cpus) + "  (rdres=" + rdresHex() +
                ", size=${guestRamMb}M, physbase=" + physbaseFor(guestRamMb) + ")"
        )

        val pb = ProcessBuilder(cmd)
            .directory(context.filesDir)
            .redirectErrorStream(true)

        // 依赖库与主二进制同在 nativeLibraryDir，rpath 已设为 $ORIGIN，
        // 这里再兜一层 LD_LIBRARY_PATH，兼容 rpath 被某些 linker 忽略的情况
        val env = pb.environment()
        env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
        env["HOME"] = context.filesDir.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
        // Termux 版 QEMU 编译时把 datadir 硬编码成 /data/data/com.termux/files/usr/share/qemu，
        // 用 -L 覆盖即可；这里再给个环境变量，双保险
        env["QEMU_DATADIR"] = shareDir().absolutePath
        // Experimental middle-SHARE layout is not enabled in a normal launch.
        env.remove("GH_SHARE_GPA")
        env.remove("GH_SHARE_LEN")

        val p = pb.start()
        process = p

        // 心跳线程：每 5 秒采一次样，进程没了就自己结束
        Thread({
            while (p.isAlive) {
                // Normal TCG/KVM launch owns this Process directly.
                val s = readProcStat(processIdOf(p))
                if (s != null) listener.onBeat(s.first, s.second)
                try {
                    Thread.sleep(5000)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "qemu-beat").apply { isDaemon = true; start() }

        logThread = Thread({
            try {
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { listener.onLog(it) }
                }
            } catch (e: IOException) {
                listener.onLog("日志流结束: ${e.message}")
            }
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            Log.i(TAG, "qemu exited with $code")
            listener.onExit(code)
        }, "qemu-log").apply { isDaemon = true; start() }
    }

    /**
     * Gunyah 直启：整个进程必须跑在 root 下（`/dev/gunyah` 只对 root 开放），
     * 所以这里不是直接 exec QEMU，而是把它摊成脚本交给 `su -c`：
     * 参数里带路径和逗号，自己拼 shell 引号很容易出错，脚本文件没有这个问题。
     */
    private fun startGunyah(config: Config, listener: Listener) {
        GunyahBoot.ensureFd(context)
        if (GunyahBoot.stopPrevious(context)) listener.onLog("已核实并结束上一次虚拟机")
        GunyahBoot.FaultFilter.reset()
        val serialFile = GunyahBoot.serialFile(context)
        serialFile.writeText("")
        val cmd = buildCommand(config)
        listener.onLog("gunyah exec: " + cmd.joinToString(" "))
        listener.onLog("gunyah display: 尚未启用共享帧缓冲，当前仅提供串口诊断，不连接 VNC")
        val script = GunyahBoot.scriptFile(context, cmd)
        val pb = ProcessBuilder(listOf("su", "-c", "sh '" + script.absolutePath.replace("'", "'\\''") + "'"))
            .directory(context.filesDir).redirectErrorStream(true)
        val env = pb.environment()
        env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
        env["HOME"] = context.filesDir.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
        env["QEMU_DATADIR"] = shareDir().absolutePath
        env.remove("GH_SHARE_GPA")
        env.remove("GH_SHARE_LEN")
        val p = try { pb.start() } catch (e: IOException) {
            listener.onLog("起不来 su: ${e.message}")
            listener.onExit(-1)
            return
        }
        process = p
        // No su PID fallback: a missing self-reported BEAT means metrics are unavailable.
        val serialThread = Thread({
            try {
                java.io.RandomAccessFile(serialFile, "r").use { input ->
                    val chunk = ByteArray(8192)
                    val pending = java.io.ByteArrayOutputStream()
                    fun emit() {
                        val line = pending.toString("UTF-8").trimEnd('\r')
                        pending.reset()
                        if (line.isNotBlank()) listener.onSerial(line)
                    }
                    while (true) {
                        val n = input.read(chunk)
                        if (n > 0) {
                            for (i in 0 until n) {
                                if (chunk[i] == 10.toByte()) emit()
                                else if (pending.size() < 256 * 1024) pending.write(chunk[i].toInt())
                            }
                            continue
                        }
                        if (!p.isAlive) { if (pending.size() > 0) emit(); break }
                        Thread.sleep(100)
                    }
                }
            } catch (e: Exception) {
                listener.onLog("串口文件读取结束：${e.message}")
            }
        }, "gunyah-serial").apply { isDaemon = true; start() }
        logThread = Thread({
            try {
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        Log.d(TAG, line)
                        listener.onRawLog(line)
                        GunyahBeat.parse(line)?.let { listener.onBeat(it.cpuMs, it.rssKb) }
                        val shown = GunyahBoot.FaultFilter.feed(line) ?: return@forEach
                        if (GunyahBoot.interesting(shown)) listener.onQemuLog(shown)
                    }
                }
            } catch (e: IOException) { listener.onLog("日志流结束: ${e.message}") }
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            serialThread.join(3000)
            listener.onLog("gunyah exited: code=$code；串口已收尾")
            listener.onExit(code)
        }, "qemu-log").apply { isDaemon = true; start() }
    }

    fun buildCommand(cfg: Config): List<String> {
        if (cfg.gunyah) {
            return GunyahBoot.command(
                ctx = context,
                qemu = qemuBinary().absolutePath,
                payload = payload(),
                share = shareDir().absolutePath,
                vncPort = cfg.vncPort,
                qmpPort = cfg.qmpPort,
                ramMb = cfg.effectiveRamMb,
                cpus = cfg.effectiveCpus,
            )
        }
        val cmd = mutableListOf<String>()
        cmd += qemuBinary().absolutePath

        // 夹一道上下限：界面上只给档位表里的值，这里兜住手改 prefs / 旧版本存档的情况。
        val guestRamMb = cfg.effectiveRamMb

        // memory-backend 必须作为**第二段** -machine 跟在 -object 后面。
        // 塞进第一段（`-machine virt,...,memory-backend=ram`）QEMU 不报错，但后端没挂上，
        // guest RAM 变成匿名内存 —— 于是镜像不在里面、显存也归错了位。
        // 这一条是拿官方 run-darwin.sh 逐字比对出来的。
        cmd += listOf("-machine", "virt,gic-version=3")
        cmd += memoryBackendArgs(guestRamMb)
        cmd += listOf("-machine", "memory-backend=ram")
        cmd += listOf(
            "-smp", cfg.effectiveCpus.toString(),
            "-m", "${guestRamMb}M",
        )

        if (cfg.useKvm) {
            cmd += listOf("-accel", "kvm", "-cpu", "host")
        } else {
            // tb-size 是 TCG 的翻译缓存：guest 跑起来之后，同一条指令不会重复翻译。
            // 256 MB 在 iOS 这种大二进制（SpringBoard + 一堆 framework）上很容易被冲掉，
            // 调到 512 MB 通常能明显减少「重复翻译 → 卡顿」，1024 适合 12 GB 以上的机器。
            cmd += listOf(
                "-accel", "tcg,tb-size=${cfg.tbSizeMb.coerceIn(128, 2048)}",
                "-cpu", "cortex-a76",
            )
        }

        // option ROM 兜底：virtio 的 PCI/MMIO 设备初始化时会去找 efi-virtio.rom，
        // 找不到就报 «failed to find romfile» 并让 QEMU exit(1)。正常路径下
        // stageShareData() 已经把它摊到 shareDir() 里了，这里再检查一次 ——
        // 因为代价（一次 exists）远小于「整台机器起不来」。
        if (!File(shareDir(), "efi-virtio.rom").exists()) {
            // 这里只记一行日志，不拦启动：preflight() 会把这条当问题报给用户，
            // 但真正致命与否取决于这次用到的 virtio 设备，不能一刀切拒绝启动。
            Log.w(TAG, "share 目录里没有 efi-virtio.rom，virtio 设备可能初始化失败")
        }

        cmd += listOf("-L", shareDir().absolutePath)
        cmd += firmwareConsoleArgs(codeFd().absolutePath, varsFd().absolutePath)
        cmd += listOf(
            "-drive", "file=fat:rw:${espDir().absolutePath},format=raw,if=virtio",
            "-device", "loader,file=${payload().absolutePath},addr=0xF0000000,force-raw=on",
            // 官方必需。不加的话 virtio-input 走 legacy MMIO 传输（内核日志会明确抱怨），
            // 触摸事件到了 guest 却无人认领 —— 画面出来了也点不动。
            "-global", "virtio-mmio.force-legacy=false",
            "-device", "ramfb",
            // 多点触摸。virtio-multitouch 报的是 Linux 多点协议 B（ABS_MT_SLOT /
            // TRACKING_ID / POSITION_X/Y），内核驱动按槽位分给十根手指。
            // 平板设备留着：它的单指绝对坐标是一条独立的回退路径，两者互不影响
            // （App 一次只用其中一条）。
            "-device", "virtio-multitouch-device",
            "-device", "virtio-tablet-device",
            "-device", "virtio-keyboard-device",
        )
        // 网络是可选的：镜像里的内核不认 virtio-net 时，加了也只是一条没人用的设备。
        cmd += Config.networkArgs(cfg.network)
        cmd += listOf(
            "-display", "none",
            // VNC 的端口 = 5900 + display 号
            // display 号必须 >= 0：旧版本存档里若有 5899 之类的手改值，
            // "127.0.0.1:-1" 会让 QEMU 直接报错退出，用户只看到「起不来」。
            "-vnc", "127.0.0.1:${(cfg.vncPort - 5900).coerceAtLeast(0)}",
            "-qmp", "tcp:127.0.0.1:${cfg.qmpPort},server,nowait",
            "-no-reboot",
        )
        return cmd
    }

    private fun memoryBackendArgs(guestRamMb: Int): List<String> {
        val size = guestRamMb.toLong() * 1024 * 1024
        // 镜像注入还没实现匿名后端这条路（见类注释），所以暂时只走 file 后端。
        // 阈值留着是为了等注入做完之后一行切换，不是死代码。
        if (guestRamMb <= SMALL_RAM_LIMIT_MB || !ANON_BACKEND_READY) {
            return listOf(
                "-object",
                "memory-backend-file,id=ram,size=$size," +
                    "mem-path=${ramImage().absolutePath},share=off",
            )
        }
        return listOf("-object", "memory-backend-ram,id=ram,size=$size")
    }

    /**
     * 读 /proc/<pid>/stat，返回 (CPU 毫秒, 常驻 KB)。
     *
     * 第 14/15 字段是 utime/stime（单位是 USER_HZ，安卓上恒为 100，即每格 10 ms），
     * 第 24 字段是 rss（单位是页）。进程名里可能有空格和括号，所以先定位最后一个 ')'。
     * 读不到返回 null —— 权限或进程已退，都不该抛。
     */
    private fun readProcStat(pid: Long): Pair<Long, Long>? = try {
        val text = File("/proc/$pid/stat").readText()
        val close = text.lastIndexOf(')')
        if (close < 0) {
            null
        } else {
            // 从 ")" 之后开始切，fields[0] 对应 stat 的第 3 字段（state）
            val fields = text.substring(close + 1).trim().split(' ')
            val ticks = fields[11].toLong() + fields[12].toLong()   // utime + stime
            val rssPages = fields[21].toLong()
            val pageKb = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / 1024
            Pair(ticks * 10L, rssPages * pageKb)
        }
    } catch (e: Exception) {
        null
    }

    /**
     * 拿 Linux 的 pid。
     *
     * 不用 `Process.pid()`：那是 Java 9 的 API，Android 上要到更高的 API level 才稳定存在，
     * 而这个工程编译目标是 Java 8。反射拿 `pid` 字段在所有版本上都成立 ——
     * Android 的实现类叫 `java.lang.UNIXProcess`，字段是 int 类型。
     */
    private fun processIdOf(p: Process): Long = try {
        val f = p.javaClass.getDeclaredField("pid")
        f.isAccessible = true
        (f.get(p) as Int).toLong()
    } catch (e: Exception) {
        Log.w(TAG, "拿不到 qemu pid：${e.message}")
        -1L
    }

    fun stop() {
        val p = process ?: run {
            stopping = false
            return
        }
        Log.i(TAG, "stopping qemu")
        stopping = true
        paused = false
        // gunyah 通道的 QEMU 是 su 的子进程，destroy() 只杀 su，得按 pid 收（没有 pid 文件时是空操作）
        if (activeGunyah) {
            if (!GunyahBoot.pidFile(context).exists() && p.isAlive) {
                throw IOException("QEMU 身份文件尚未可读，停止结果无法核实；不会只结束 su 留下孤儿 VM")
            }
            GunyahBoot.stopPrevious(context)
        }
        p.destroy()
        // 关键：process 只在进程**确实退出后**才置空。
        // 提前置空会让 isRunning 立刻变 false，界面以为已经停了，
        // 用户马上再点启动就会有两个 QEMU 同时写同一个 ram.img。
        Thread({
            try {
                if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    Log.w(TAG, "qemu did not exit, killing")
                    p.destroyForcibly()
                    p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                }
            } catch (_: InterruptedException) {
            } finally {
                if (process === p) process = null
                stopping = false
            }
        }, "qemu-reaper").start()
    }

    /** 设备是否暴露 KVM（少数设备/root 后可用，能大幅提速）。 */
    fun kvmAvailable(): Boolean {
        val f = File("/dev/kvm")
        return f.exists() && f.canRead() && f.canWrite()
    }
}
