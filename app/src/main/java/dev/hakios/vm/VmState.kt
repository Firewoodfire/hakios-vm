package dev.hakios.vm

import android.os.Handler
import android.os.Looper
import dev.hakios.vm.qemu.GunyahRun

/**
 * 虚拟机的一处共享状态，给 Activity、前台服务、通知三方看。
 *
 * 为什么用进程内单例而不是 Binder / LiveData / 广播：
 * 这个 App 只有一个 Activity 和一个 Service，永远同进程，生命周期也几乎重合。
 * 引入 Binder 或 DataStore 的成本远大于收益，而静态对象在「QEMU 还在跑、Activity 被销毁重开」
 * 这种最常见的场景下反而是最省事的 —— 状态天然还在。
 *
 * 只保证单次写入的可见性（@Volatile）；需要整体一致的地方由调用方自己加锁。
 */
object VmState {

    enum class Phase {
        /** 什么都没做。 */
        IDLE,

        /** 首次启动的准备：解固件、解镜像。这段时间没法和用户交互。 */
        PREPARING,

        /** QEMU 已拉起，guest 在自检 / 引导。 */
        BOOTING,

        /** guest 已经出画面。 */
        RUNNING,

        /** 用户主动停止，或 QEMU 正常退出。 */
        STOPPED,

        /** 出错。 */
        ERROR,
    }

    @Volatile var phase: Phase = Phase.IDLE
        private set

    /** 0f..1f，只在 PREPARING 有意义。 */
    @Volatile var progress: Float = 0f
        private set

    @Volatile var message: String = ""
        private set

    /** 出错时的完整说明，给弹窗用。 */
    @Volatile var lastError: String? = null
        private set

    @Volatile var guestWidth: Int = 0
        private set

    @Volatile var guestHeight: Int = 0
        private set

    // ------------------------------------------------------------ 心跳

    /** QEMU 累计 CPU 时间（ms）、常驻内存（KB），以及最近一次心跳的时刻。 */
    @Volatile var cpuMs: Long = 0
        private set
    @Volatile var rssKb: Long = 0
        private set
    @Volatile var lastBeatAt: Long = 0
        private set

    /** CPU 时间上一次变化（说明真的在翻译指令）是什么时候。 */
    @Volatile var lastCpuGrowthAt: Long = 0

    @Volatile var gunyahMode: Boolean = false
        private set
    @Volatile var metricsAvailable: Boolean = false
        private set
    private val gunyahRun = GunyahRun()
    fun gunyahSnapshot(): GunyahRun.Snapshot = gunyahRun.snapshot()

    /** Reset a new attempt without detaching Activity observers. */
    fun prepareRun(gunyah: Boolean) {
        gunyahMode = gunyah
        metricsAvailable = false
        cpuMs = 0; rssKb = 0; lastBeatAt = 0; lastCpuGrowthAt = 0
        guestLines = 0; guestTail = ""; guestWidth = 0; guestHeight = 0
        gunyahRun.reset()
        synchronized(lock) { lines.clear(); pinned.clear() }
    }

    @Volatile var guestLines: Int = 0
        private set
    @Volatile var guestTail: String = ""
        private set

    /** CPU consumption is activity, not proof that guest boot is healthy. */
    fun beat(cpu: Long, rss: Long): Boolean {
        val now = System.currentTimeMillis()
        val grew = cpu > cpuMs + 100
        metricsAvailable = cpu >= 0 && rss > 0
        cpuMs = cpu
        rssKb = rss
        lastBeatAt = now
        if (grew) lastCpuGrowthAt = now
        return grew
    }

    /** 距离上次 CPU 时间增长过了多久（ms）。界面用它判断是不是卡住了。 */
    fun sinceCpuGrowth(): Long =
        if (lastCpuGrowthAt == 0L) 0L else System.currentTimeMillis() - lastCpuGrowthAt

    /**
     * 日志容量。
     *
     * 这里从 500 提到 2 万，是被真机教训出来的：内核一接管就开始刷 launchd 的
     * `failed lookup: name = com.apple.sleepd.sleepserver` —— 每秒几十条，500 行的窗口
     * 十几秒就被冲干净了。于是用户点「运行日志」看到的全是轮询噪声，
     * **真正的那条错误早就滚出去了**，而 `QemuDiagnostics` 也是拿这同一份日志判死因的，
     * 判不出来就只能给一句「日志里没有明确错误」。
     *
     * 2 万行 × 平均 120 字节 ≈ 2.4 MB，对现代手机可以忽略；`logText()` 只在点开日志时调一次。
     */
    private const val LOG_CAPACITY = 20000
    private val lines = ArrayDeque<String>()
    private val lock = Any()

    /**
     * 值得一直留着的那几行（错误 / 内核里程碑），不受环形缓冲滚动影响。
     *
     * 判死因靠的就是这些：一条 `qemu-system-aarch64: ...` 比两千条 launchd 噪声有用得多。
     */
    private val pinned = ArrayDeque<String>()
    private const val PINNED_CAPACITY = 400

    /** 这行是不是「必须留着」的：QEMU 自己的报错、内核里程碑、loader 的收场。 */
    private fun isPinned(line: String): Boolean {
        val l = line.lowercase()
        return l.startsWith("env ") || l.contains("qemu-system") || l.contains("qemu:") ||
            l.contains("xnuloader") || l.contains("the kernel hung") ||
            l.contains("== kernel log ==") || l.contains("does not fit") ||
            l.contains("panic") || l.contains("error") && !l.contains("failed lookup") ||
            l.contains("successfully spawned springboard") ||
            l.contains("startwindowserver") || l.contains("cannot allocate") ||
            l.contains("enomem") || l.contains("killed") || l.contains("abort")
    }

    /**
     * 懒加载：类被加载时不碰 Android 运行时。
     * 早先写成 `private val main = Handler(...)`，结果是任何在纯 JVM 里引用 VmState 的测试
     * 都会在类初始化阶段就抛 ExceptionInInitializerError —— 心跳逻辑因此一行都测不了。
     */
    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** 观察者：一定在主线程被调用。 */
    var observer: ((Phase) -> Unit)? = null

    fun beginPreparing(text: String) {
        progress = 0f
        publish(Phase.PREPARING, text)
    }

    fun setProgress(value: Float, text: String) {
        progress = value.coerceIn(0f, 1f)
        publish(Phase.PREPARING, text)
    }

    fun booting(text: String = "正在引导…") = publish(Phase.BOOTING, text)

    fun running() = publish(Phase.RUNNING, "运行中")

    /** 引导过程中更新一行状态文字，但不改变阶段（避免界面来回闪）。 */
    fun note(text: String) {
        message = text
        observer?.let { main.post { it(phase) } }
    }

    fun stopped(text: String = "已停止") {
        guestWidth = 0
        guestHeight = 0
        publish(Phase.STOPPED, text)
    }

    fun fail(text: String, detail: String? = null) {
        lastError = detail ?: text
        publish(Phase.ERROR, text)
    }

    fun setGuestSize(w: Int, h: Int) {
        guestWidth = w
        guestHeight = h
        observer?.let { main.post { it(phase) } }
    }

    private fun publish(next: Phase, text: String) {
        phase = next
        message = text
        if (next != Phase.ERROR) lastError = null
        observer?.let { main.post { it(next) } }
    }

    /**
     * Activity 重建时调用：把已有的日志和状态接上，不重头开始。
     * 返回 true 表示虚拟机正在跑（或正在准备），界面应直接进入「运行」形态。
     */
    fun attach(callback: (Phase) -> Unit) {
        observer = callback
        main.post { callback(phase) }
    }

    fun detach() {
        observer = null
    }

    val busy: Boolean
        get() = phase == Phase.PREPARING || phase == Phase.BOOTING || phase == Phase.RUNNING

    // ------------------------------------------------------------ 日志

    /**
     * 本次启动的起点（wall clock，ms）。0 表示还没开始计时。
     *
     * 真机上「点启动 → 报错」不带时间戳就完全看不出死在哪个阶段：
     * 3 秒内退出 = QEMU 连 UEFI 都没跑到（内存 / 环境问题）；
     * 40 秒退出 = 已经在引导里了（镜像 / 内核问题）。两者的排查方向完全相反。
     */
    @Volatile
    private var startedAt: Long = 0

    fun markBoot(at: Long = System.currentTimeMillis()) {
        startedAt = at
    }

    /** `[+12.3s] `；没计时就是空串。手写拼串，不走 String.format（每行都调，太贵）。 */
    private fun stamp(): String {
        val since = startedAt
        if (since == 0L) return ""
        val ms = (System.currentTimeMillis() - since).coerceAtLeast(0)
        return "[+" + ms / 1000 + "." + (ms % 1000) / 100 + "s] "
    }

    fun rawQemuLog(line: String) {
        gunyahRun.qemu(line)
        LogSink.append(stamp() + "[QEMU] " + line)
    }

    fun serial(line: String) {
        if (line.isBlank()) return
        gunyahRun.serial(line, System.currentTimeMillis())
        guestLines++
        guestTail = line.trim()
        log("[串口] " + line)
    }

    fun log(line: String, persist: Boolean = true) {
        val pinnedLine = isPinned(line)
        val shown = stamp() + line
        if (persist) LogSink.append(shown)
        synchronized(lock) {
            lines.addLast(shown)
            while (lines.size > LOG_CAPACITY) lines.removeFirst()
            // 关键行另存一份：环形缓冲会被刷屏冲掉，这些不会
            if (pinnedLine) {
                pinned.addLast(shown)
                while (pinned.size > PINNED_CAPACITY) pinned.removeFirst()
            }
        }
    }

    /**
     * 只取「关键行」，给诊断用。
     *
     * 和 [logText] 的区别：那个是给人从上往下读的全景，这个是给 [QemuDiagnostics]
     * 判死因用的，已经滤掉了 launchd 轮询那种噪声。
     */
    fun importantLines(): List<String> = synchronized(lock) { pinned.toList() }

    /** 回到初始态。给界面测试用（同一 JVM 里静态状态会跨测试方法残留）。 */
    fun reset() {
        phase = Phase.IDLE
        progress = 0f
        message = ""
        lastError = null
        guestWidth = 0
        guestHeight = 0
        cpuMs = 0
        rssKb = 0
        lastBeatAt = 0
        lastCpuGrowthAt = 0
        startedAt = 0
        guestLines = 0
        guestTail = ""
        gunyahMode = false
        metricsAvailable = false
        gunyahRun.reset()
        synchronized(lock) {
            lines.clear()
            pinned.clear()
        }
    }

    fun logText(): String = synchronized(lock) {
        if (lines.isEmpty()) "" else lines.joinToString("\n")
    }

    /**
     * 导出的全文：关键行在前、最近的日志在后。
     *
     * 「一键复制」给的是这个 —— 只给最近的 2 万行，用户还得自己往下翻找错误；
     * 把关键行提到最前面，一贴出来第一屏就是答案。
     */
    fun exportText(): String = synchronized(lock) {
        buildString {
            if (pinned.isNotEmpty()) {
                append("===== 关键行（错误 / 内核里程碑）=====\n")
                pinned.forEach { append(it).append('\n') }
                append("\n===== 最近日志 =====\n")
            }
            lines.forEach { append(it).append('\n') }
        }
    }
}
