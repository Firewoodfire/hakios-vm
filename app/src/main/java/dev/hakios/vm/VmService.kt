package dev.hakios.vm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.hakios.vm.qemu.GunyahBoot
import dev.hakios.vm.qemu.GunyahResources
import dev.hakios.vm.qemu.MemoryCleaner
import dev.hakios.vm.image.ImageInstaller
import dev.hakios.vm.qemu.QemuDiagnostics
import dev.hakios.vm.qemu.QemuLauncher
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 让 QEMU 活在前台服务里，并承担**全部**准备工作。
 *
 * 为什么准备全放在这儿而不是 Activity：Activity 随时可能被系统回收（转屏、切后台、
 * 内存紧张），而首次解压 2.3 GB 镜像要几分钟。放在服务里，哪怕退到桌面，
 * 通知栏也在实时报进度，回来接着看。
 *
 * 交接给界面靠 [VmState]（同进程静态对象），不引入 Binder。
 */
class VmService : Service() {

    companion object {
        const val TAG = "VmService"
        const val CHANNEL_ID = "hakios-vm"
        const val NOTIF_ID = 1001

        const val ACTION_START = "dev.hakios.vm.START"
        const val ACTION_STOP = "dev.hakios.vm.STOP"
        const val ACTION_PAUSE = "dev.hakios.vm.PAUSE"
        const val ACTION_RESUME = "dev.hakios.vm.RESUME"
        const val EXTRA_RAM_MB = "ram_mb"
        const val EXTRA_CPUS = "cpus"
        const val EXTRA_KVM = "kvm"

        /** 供界面判断「是不是已经在跑了」。 */
        @Volatile
        var running: Boolean = false
            private set

        /** 准备阶段也算「占用」，否则连点两次启动会跑两个解压线程。 */
        @Volatile
        private var busy: Boolean = false

        fun start(context: Context, ramMb: Int, cpus: Int, useKvm: Boolean) {
            val i = Intent(context, VmService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RAM_MB, ramMb)
                putExtra(EXTRA_CPUS, cpus)
                putExtra(EXTRA_KVM, useKvm)
            }
            // 一定要走 startForegroundService：ACTION_STOP 也是从一个可能已经在后台的
            // 场景发出的，后台 startService 在 Android 8+ 直接抛 IllegalStateException。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        /**
         * 暂停 / 继续。
         *
         * 走前台服务而不是让界面直接给进程发信号：界面随时可能被系统回收，
         * 服务才是「虚拟机还活着」的那一方；顺带也能同步通知栏文字。
         */
        fun pause(context: Context) {
            val i = Intent(context, VmService::class.java).apply { action = ACTION_PAUSE }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }

        fun resume(context: Context) {
            val i = Intent(context, VmService::class.java).apply { action = ACTION_RESUME }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }

        fun stop(context: Context) {
            val i = Intent(context, VmService::class.java).apply { action = ACTION_STOP }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }
    }

    private lateinit var launcher: QemuLauncher
    private lateinit var installer: ImageInstaller

    @Volatile
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        launcher = QemuLauncher(this)
        installer = ImageInstaller(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // 从通知栏点「停止」时进程可能已在后台，这里必须先把前台通知挂上，
                // 否则 startForegroundService 之后没有 startForeground，Android 12+ 直接崩。
                startForeground(NOTIF_ID, buildNotification("正在停止…"))
                stopping = true
                Thread({
                    try {
                        launcher.stop()
                        running = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        LogSink.flush()
                        VmState.stopped()
                    } catch (e: Exception) {
                        stopping = false
                        VmState.fail("虚拟机停止结果未核实", e.message)
                        updateNotification("停止未核实；请保留日志，不启动第二个实例")
                    }
                }, "vm-stop").start()
                return START_NOT_STICKY
            }

            ACTION_PAUSE -> {
                startForeground(NOTIF_ID, buildNotification("已暂停"))
                if (launcher.pause()) {
                    VmState.note("已暂停：CPU 占用已归零，点「继续」恢复")
                    updateNotification("已暂停")
                } else {
                    VmState.note("暂停失败（虚拟机可能还没起来）")
                }
                return START_NOT_STICKY
            }

            ACTION_RESUME -> {
                startForeground(NOTIF_ID, buildNotification("运行中"))
                if (launcher.resume()) {
                    VmState.note("已继续")
                    updateNotification("运行中")
                } else {
                    VmState.note("继续失败（虚拟机可能已经退出）")
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                // 顺序很关键：Android 12+ 要求 startForegroundService 之后 5 秒内
                // 必须调 startForeground，任何早退都会触发
                // ForegroundServiceDidNotStartInTimeException（用户看到的是「闪退」）。
                startForeground(NOTIF_ID, buildNotification("正在准备…"))
                // 复位上一个停止留下的标记。服务实例可能还在（stopSelf 尚未生效），
                // 不复位的话 doPrepareAndRun 一进门就 return，状态永远卡在「准备中」。
                stopping = false
                if (running || busy) {
                    VmState.note("虚拟机已经在运行了")
                    return START_NOT_STICKY
                }
                // 夹到允许范围：这里兜住手改 prefs 或第三方 Intent 塞进来的怪值，
                // 否则 ramImageLength 会照着 99 GB 去设一个 ram.img 长度
                val ram = intent.getIntExtra(EXTRA_RAM_MB, QemuLauncher.OFFICIAL_RAM_MB)
                    .coerceIn(QemuLauncher.MIN_RAM_MB, QemuLauncher.MAX_RAM_MB)
                val cpus = intent.getIntExtra(EXTRA_CPUS, QemuLauncher.DEFAULT_CPUS)
                val kvm = intent.getBooleanExtra(EXTRA_KVM, false)

                busy = true
                // QEMU 会把 CPU 跑满：屏幕一关系统降频，guest 就卡成幻灯片。
                acquireWakeLock()
                VmState.beginPreparing("准备中…")

                // 全部准备工作扔到工作线程：解 128 MB 固件、解 2.3 GB 镜像都是重 IO，
                // 占主线程会被系统判 ANR 直接掐掉。
                Thread({ prepareAndRun(ram, cpus, kvm) }, "vm-boot").start()
            }
        }
        return START_STICKY
    }

    private fun prepareAndRun(ram: Int, cpus: Int, kvm: Boolean) {
        try {
            doPrepareAndRun(ram, cpus, kvm)
        } finally {
            busy = false
            // 停止和新启动撞在一起时，doPrepareAndRun 会提前 return，
            // 这时没人收尾：通知挂在通知栏、状态停在「准备中」，用户既停不掉也启不了。
            if (stopping) {
                VmState.stopped()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    /**
     * 一次启动尝试的结局。
     *
     * 分这三类是为了回答一个问题：**这次失败，降内存有没有用？**
     * 「没进内核就死」和「进了内核才死」完全是两回事 —— 前者多半是宿主侧
     * 不给这么大内存（真机上 24 GB 档 QEMU 直接 SIGSEGV），降一档往往就好了；
     * 后者是 guest 自己的事，降内存只会让下一次更早卡住。
     */
    private sealed class BootOutcome {
        /** 走完了：正常停止、进了内核、或者已经弹过错了。不需要再试。 */
        object Done : BootOutcome()

        /** 还没见到内核就退出，可以降一档再来。 */
        data class Early(val code: Int, val verdict: QemuDiagnostics.Verdict) : BootOutcome()

        /** 降档救不了的问题（缺文件、没空间、进程拉不起来），已经弹过窗。 */
        object Fatal : BootOutcome()
    }

    private fun doPrepareAndRun(ramRequested: Int, cpus: Int, kvm: Boolean) {
        val gunyah = GunyahBoot.supported()
        val selected = QemuLauncher.Config(ramMb = ramRequested, cpus = cpus, gunyah = gunyah)
        val minimumKb = GunyahResources.requiredAvailableKb(selected.effectiveRamMb, selected.effectiveCpus)
        // 每次启动开一个新日志文件，边跑边写：界面的环形缓冲会被刷屏冲掉，
        // 而崩溃证据恰恰在最后几千行里，所以必须落盘。
        VmState.prepareRun(GunyahBoot.supported())
        LogSink.open(this)
        VmState.markBoot()
        VmState.log("build: ${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE}; 本地编译，不使用麦块云接口")
        if (gunyah) VmState.log("gunyah resources: requested_ram_mb=$ramRequested requested_cpus=$cpus " +
            "effective_ram_mb=${selected.effectiveRamMb} effective_cpus=${selected.effectiveCpus} " +
            "required_available_kb=$minimumKb; no automatic downgrade")
        if (VmState.gunyahMode) {
            try {
                if (GunyahBoot.stopPrevious(this)) VmState.log("已核实并清理上次 VM；再检查内存闸门")
            } catch (e: Exception) {
                VmState.fail("不能确认上次虚拟机已结束", e.message)
                finishWithError()
                return
            }
            if (dev.hakios.vm.ui.AppSettings.autoCleanMemory(this)) {
                VmState.note("启动前请求回收缓存后台进程…")
                val cleaned = MemoryCleaner.clean(this, { VmState.log(it) }, { stopping })
                VmState.log("memory cleanup summary: ${cleaned.summary}")
                if (cleaned.executionUnknown) {
                    VmState.fail("自动清理结果未核实", cleaned.summary + "；请查看日志，不自动重放清理。")
                    finishWithError()
                    return
                }
                if (stopping) return
            } else {
                VmState.log("memory cleanup: disabled (default); no background requests")
            }
            val avail = GunyahBoot.availableKb()
            if (avail < minimumKb) {
                VmState.log("gunyah memory gate: available_kb=$avail minimum_kb=${minimumKb}; NOT STARTED")
                VmState.fail("未启动：内存检查未通过", if (avail < 0) "无法读取 MemAvailable，安全起见不启动。" else
                    "当前 ${avail / 1024} MiB MemAvailable，至少需要 ${minimumKb / 1024} MiB。\n" +
                    "自动回收仅处理缓存后台进程；请待内存恢复后再试，不会强制停止前台/服务或降低门槛。")
                finishWithError()
                return
            }
        }
        // 第一行就记下「这台机器长什么样」：页大小、ABI、总内存、可用空间、ram.img 长度。
        // 真机上崩一次，回传的日志常常只有 exec 一行；这一行能直接排掉一半可能。
        VmState.log(launcher.environmentSnapshot())

        // 第二行问一句「QEMU 在这台机器上跑得起来吗」。
        // 真机上四档内存全是 [+0.0s] 崩、stderr 一个字没有，说明进程没进 main() ——
        // 这种情况再怎么降档也是白试，先把结论摆出来。
        // Gunyah 直启必须在 su 里跑：App 域的 seccomp 会把静态 glibc 二进制杀成 SIGSYS(159)，
        // 所以这里用 su 探针；没走 Gunyah 的老通道仍然用 App 域探针。
        val probe = if (GunyahBoot.supported()) launcher.probeBinaryViaSu() else launcher.probeBinary()
        if (probe != null) {
            VmState.log("probe: $probe")
            if (GunyahBoot.supported()) {
                VmState.fail("Gunyah root 探针未通过", "$probe\n\n请检查 HakiOS VM 自身的超级用户授权。本次不继续启动或重放请求。")
                finishWithError()
                return
            } else {
            VmState.fail(
                "QEMU 在这台设备上起不来",
                "$probe\n\n" +
                    "注意：连 `qemu -version` 都没跑完 —— 说明这个模拟器二进制本身在这台机器上" +
                    "无法启动，不是内存设置的问题，降档也不会好。\n\n" +
                    "常见原因只有两个：\n" +
                    "  · Android 16 + ARMv9（骁龙 8 Elite / 天玑 9400）默认启用了 MTE 内存标记，\n" +
                    "    老二进制一碰堆就 SIGSEGV，而且崩在第一毫秒；\n" +
                    "  · 系统对 app 私有目录里的可执行文件限制更严。\n\n" +
                    "把这段和日志第一行的 env 一起发我。",
            )
            finishWithError()
            return
            }
        } else {
            VmState.log("probe: ok（qemu -version 正常）")
        }

        // 24 GB 起不来就退 16，再不行退 12、8 —— 与其让用户一档一档手试，
        // 不如让程序自己退。用户看到的只是「这次启动慢了几十秒」，而不是一个错误弹窗。
        // Gunyah respects the selected configuration; no automatic layout retry.
        if (gunyah) {
            val avail = GunyahBoot.availableKb()
            VmState.log("gunyah: /dev/gunyah 在，走硬件虚拟化直启；可用内存 ${avail / 1024} MB")
            if (avail < minimumKb) {
                VmState.fail("未启动：内存复检未通过",
                    "MemAvailable=${avail / 1024} MiB；最低 ${minimumKb / 1024} MiB。请待可用内存恢复后再试。")
                finishWithError()
                return
            }
        }
        val ladder = if (gunyah) listOf(selected.effectiveRamMb) else QemuLauncher.downgradeLadder(ramRequested)
        var lastCode = Int.MIN_VALUE
        var lastRam = ladder.first()
        var lastVerdict: QemuDiagnostics.Verdict? = null

        for ((i, ram) in ladder.withIndex()) {
            if (stopping) return
            if (i > 0) {
                val prev = ladder[i - 1]
                VmState.log(
                    "---- ${prev / 1024} GB 没起来（退出码 $lastCode），" +
                        "自动降到 ${ram / 1024} GB 重试（${i}/${ladder.size - 1}）----"
                )
                VmState.setProgress(0.05f, "${prev / 1024} GB 起不来，降到 ${ram / 1024} GB 重试…")
                updateNotification("降到 ${ram / 1024} GB 重试…")
            }
            lastRam = ram
            when (val outcome = bootOnce(ram, cpus, kvm)) {
                is BootOutcome.Done, is BootOutcome.Fatal -> return
                is BootOutcome.Early -> {
                    lastCode = outcome.code
                    lastVerdict = outcome.verdict
                }
            }
        }

        // 整条阶梯都试完了。到这一步才轮到「怀疑 QEMU 二进制 / 设备环境」。
        val verdict = lastVerdict ?: return
        val tried = ladder.joinToString(" / ") { "${it / 1024} GB" }
        Log.e(TAG, "all ram tiers failed, last=${lastRam}MB code=$lastCode")
        VmState.fail(
            verdict.title,
            buildString {
                append(verdict.detail)
                append("\n\n建议：")
                append(verdict.hint)
                append("\n\n已自动试过：$tried，都没能进内核。")
                append("\n\n—— 参数 ——\n")
                val eff = QemuLauncher.Config.effectiveCpus(cpus)
                append("-m ${lastRam}M  -smp $eff  cpus=$eff  ${if (kvm) "KVM" else "TCG"}")
                append("  physbase=${QemuLauncher.physbaseFor(lastRam)}")
                val tail = VmState.importantLines()
                    .lastOrNull { it.contains("qemu", ignoreCase = true) }
                if (tail != null) {
                    append("\n\n—— QEMU 最后说的话 ——\n")
                    append(tail.trim().take(600))
                }
            },
        )
        finishWithError()
    }

    /** 用指定内存档完整跑一次：摊资源 → 备镜像 → 起 QEMU → 等它退出。 */
    private fun bootOnce(ram: Int, cpus: Int, kvm: Boolean): BootOutcome {
        // Freeze the effective CPU count once; stage cpus= and -smp from this
        // same configuration so a later host-affinity change cannot desync them.
        val runConfig = QemuLauncher.Config(ramMb = ram, cpus = cpus, useKvm = kvm,
            network = dev.hakios.vm.ui.AppSettings.network(this),
            tbSizeMb = dev.hakios.vm.ui.AppSettings.tbMb(this), gunyah = GunyahBoot.supported())
        val cpusEff = runConfig.effectiveCpus
        val minimumKb = GunyahResources.requiredAvailableKb(runConfig.effectiveRamMb, cpusEff)
        // 1. 固件 / loader / payload —— 必须先摊开，否则下面的 preflight 会误报缺失。
        //    顺序反过一次：自检跑在前面，第一次启动必然弹「缺少 AAVMF_CODE.fd」。
        VmState.setProgress(0.02f, "解压固件…")
        updateNotification("解压固件…")
        try {
            launcher.stageAssets(cpusEff, runConfig.effectiveRamMb) { text ->
                VmState.setProgress(0.04f, text)
            }
        } catch (e: Exception) {
            VmState.log("resource staging failed: ${e.message}; NOT STARTED")
            VmState.fail("客机资源参数准备失败", e.message)
            finishWithError()
            return BootOutcome.Fatal
        }

        // 2. 静态资源齐不齐（和内存无关，降档也不会变好）
        val problems = launcher.preflight()
        if (problems.isNotEmpty()) {
            problems.forEach { Log.e(TAG, "preflight: $it") }
            VmState.log("preflight 失败: " + problems.joinToString(" | "))
            VmState.fail("运行文件不完整", problems.joinToString("\n\n"))
            finishWithError()
            return BootOutcome.Fatal
        }

        // 3. 系统镜像：APK 里带着，解到 ram.img 的 3 GB 偏移处
        if (GunyahBoot.supported()) {
            // Gunyah 这条路镜像必须是**裸文件**：stream loader 按需从它里面取页，
            // 不能再往 ram.img 的 3 GB 偏移里提前写（LEND 之后宿主写不进去）。
            VmState.setProgress(0.5f, "准备系统镜像（裸文件）…")
            updateNotification("准备系统镜像…")
            val ok = GunyahBoot.ensureRaw(this) { written, total ->
                val p = if (total > 0) written.toFloat() / total else 0f
                VmState.setProgress(
                    0.04f + p * 0.88f,
                    "准备系统镜像 ${written / 1048576} / ${total / 1048576} MB",
                )
            }
            if (!ok) {
                VmState.fail("镜像准备失败", "system.apfs 没能写出来（空间不足或被中断）")
                finishWithError()
                return BootOutcome.Fatal
            }
        } else {
            val need = launcher.ramImageLength(ram)
            val result = installer.ensure(
                dst = launcher.ramImage(),
                offset = QemuLauncher.RAM_IMAGE_OFFSET,
                need = need,
                tag = launcher.imageTag(),
            ) { p, text ->
                // 准备阶段占进度条的 0~92%，剩下留给「QEMU 起来了」
                VmState.setProgress(0.04f + p * 0.88f, text)
                updateNotification(text)
            }

            if (stopping) return BootOutcome.Done
            when (result) {
                is ImageInstaller.Result.Failed -> {
                    VmState.fail(
                        if (result.shortOfSpace) "存储空间不足" else "镜像准备失败",
                        result.message,
                    )
                    finishWithError()
                    return BootOutcome.Fatal
                }
                else -> Unit
            }
        }

        // Recheck after staging: copying/decompressing the image may take minutes.
        if (GunyahBoot.supported()) {
            val current = GunyahBoot.availableKb()
            if (current < minimumKb) {
                VmState.log("gunyah final memory gate: available_kb=$current; NOT STARTED")
                VmState.fail("启动前内存复检未通过", "当前 ${current / 1024} MiB，最低 ${minimumKb / 1024} MiB。未启动 VM，请待内存恢复。")
                finishWithError()
                return BootOutcome.Fatal
            }
        }
        // 4. 起 QEMU
        VmState.setProgress(0.96f, "启动虚拟机…")
        updateNotification("启动虚拟机…")

        // 记下「是否已进入内核」，用来区分「压根没起来」和「启动后被杀」——
        // 两种情况的内存处理完全不同（前者参数问题，后者不够用）
        val booted = java.util.concurrent.atomic.AtomicBoolean(false)
        val latch = java.util.concurrent.CountDownLatch(1)
        val exitCode = java.util.concurrent.atomic.AtomicInteger(Int.MIN_VALUE)

        try {
            launcher.start(
                runConfig,
                object : QemuLauncher.Listener {
                    override fun onLog(line: String) {
                        VmState.log(line)
                        if (!VmState.gunyahMode && line.contains("Darwin Kernel Version")) {
                            booted.set(true)
                            VmState.booting("已见内核日志，等待画面…")
                        }
                    }
                    override fun onRawLog(line: String) = VmState.rawQemuLog(line)
                    override fun onQemuLog(line: String) = VmState.log("[QEMU] " + line, persist = false)
                    override fun onSerial(line: String) {
                        VmState.serial(line)
                        when {
                            line.contains("Darwin Kernel Version") -> {
                                booted.set(true)
                                VmState.note("已见 Darwin 内核日志；当前为串口诊断模式")
                            }
                            line.contains("XNULOADER") -> VmState.note("Loader 已运行；尚未证明内核接管")
                            line.contains("THE KERNEL HUNG") -> VmState.note("Loader 报告内核停止响应，请保存日志")
                            line.contains("Successfully spawned SpringBoard") ->
                                VmState.note("客机报告 SpringBoard 启动；共享显示通道尚未接通")
                        }
                    }
                    override fun onBeat(cpuMs: Long, rssKb: Long) {
                        VmState.beat(cpuMs, rssKb)
                    }

                    override fun onExit(code: Int) {
                        running = false
                        exitCode.set(code)
                        latch.countDown()
                    }
                },
            )
        } catch (e: Exception) {
            // pb.start() 抛 IOException 时，原来的写法会让 vm-boot 线程直接崩掉，
            // 界面永远停在「启动虚拟机…」，连日志都不给一行。
            Log.e(TAG, "qemu 拉不起来", e)
            VmState.log("qemu 拉不起来: ${e.javaClass.simpleName}: ${e.message}")
            VmState.fail(
                "QEMU 起不来",
                "无法执行 ${QemuLauncher.QEMU_BIN}：${e.message}\n\n" +
                    "大概率是安装包解压后 native 库丢了文件，重装一次 APK 试试。",
            )
            finishWithError()
            return BootOutcome.Fatal
        }

        running = launcher.isRunning && latch.count > 0
        VmState.booting(if (VmState.gunyahMode) "Gunyah 限时串口诊断（显示尚未接通）" else "虚拟机已启动，等待画面…")
        // 通知栏也挂上 CPU 时间：切出去看进度时，数字在涨就说明还在跑
        val notifThread = Thread({
            while (running) {
                updateNotification(if (VmState.gunyahMode) {
                    val snap = VmState.gunyahSnapshot()
                    "${snap.stage.label} · 串口 ${snap.serialLines} 行 · 缺页报错 ${snap.faultReports} 行"
                } else "运行中 · $ram MB · ${VmState.cpuMs / 1000}s CPU · ${VmState.rssKb / 1024} MB")
                try {
                    Thread.sleep(15_000)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "vm-notif").apply { isDaemon = true; start() }

        // Gunyah diagnostic builds are bounded to three minutes, even if output continues.
        // A time limit is not evidence of a hang. Normal TCG/KVM runs are not cut off for staying alive.
        val completed = if (VmState.gunyahMode) latch.await(3, TimeUnit.MINUTES) else {
            latch.await(); true
        }
        if (!completed) {
            VmState.log("---- Gunyah 测试达到 3 分钟上限；执行核实停机，不等同于无响应 ----")
            try { launcher.stop() } catch (e: Exception) {
                VmState.fail("停止结果未核实", e.message)
                return BootOutcome.Done
            }
            running = false
            notifThread.interrupt()
            latch.await(5, TimeUnit.SECONDS)
            LogSink.flush()
            VmState.stopped("3 分钟限时诊断已结束，请保存日志文件")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return BootOutcome.Done
        }
        notifThread.interrupt()

        if (stopping) {
            VmState.stopped()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return BootOutcome.Done
        }

        val code = exitCode.get()
        val reachedKernel = booted.get()
        val verdict = QemuDiagnostics.diagnose(
            exitCode = code,
            log = VmState.importantLines() + VmState.logText().lines().takeLast(200),
            guestRamMb = ram,
            booted = reachedKernel,
        )
        Log.e(TAG, "qemu died: ram=$ram code=$code booted=$reachedKernel · ${verdict.title}")
        VmState.log("---- ${ram / 1024} GB 退出，退出码 $code · ${verdict.title} ----")

        // 进了内核、或 QEMU 自己正常收场 —— 降内存救不回来，直接说清楚
        if (reachedKernel || code == 0) {
            VmState.fail(
                verdict.title,
                buildString {
                    append(verdict.detail)
                    append("\n\n建议：")
                    append(verdict.hint)
                    append("\n\n—— 参数 ——\n")
                    val eff = QemuLauncher.Config.effectiveCpus(cpus)
                    append("-m ${ram}M  -smp $eff  cpus=$eff  ${if (kvm) "KVM" else "TCG"}")
                    append("  physbase=${QemuLauncher.physbaseFor(ram)}")
                    // 把最后一条「能证明出了什么事」的日志行直接摆上来，
                    // 省得用户还得自己去翻 2 万行
                    val tail = VmState.importantLines()
                        .lastOrNull { it.contains("qemu", ignoreCase = true) }
                    if (tail != null) {
                        append("\n\n—— QEMU 最后说的话 ——\n")
                        append(tail.trim().take(600))
                    }
                },
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return BootOutcome.Done
        }

        return BootOutcome.Early(code, verdict)
    }

    private fun finishWithError() {
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { launcher.stop() }.onFailure { Log.e(TAG, "stop not verified", it) }
        LogSink.flush()
        releaseWakeLock()
        running = false
        if (VmState.phase != VmState.Phase.ERROR) VmState.stopped()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------ 唤醒锁
    //
    // 清单里早就声明了 WAKE_LOCK 却从没获取过：QEMU 纯软件模拟 CPU 占着满核时，
    // 屏幕一关系统就可能把 CPU 压到低频，guest 里表现为「放一夜之后卡成幻灯片」。
    // 只在运行期持锁，停止/销毁时立刻释放。
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(android.os.PowerManager::class.java)
            wakeLock = pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,
                "hakios:vm",
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Log.w(TAG, "拿不到唤醒锁：${it.message}") }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        // 通知是常驻的（setOngoing(true)），旧版本却没有「停止」按钮：
        // 用户从桌面下拉时只能点进 App 再关，VR 用的设备上尤其难受。
        val stop = PendingIntent.getForegroundService(
            this, 2,
            Intent(this, VmService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }
}
