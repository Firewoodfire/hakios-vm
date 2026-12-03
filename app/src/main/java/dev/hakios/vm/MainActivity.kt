package dev.hakios.vm

import android.Manifest
import android.animation.ObjectAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.hakios.vm.image.ImageInfo
import dev.hakios.vm.input.AppAction
import dev.hakios.vm.input.DeviceKeys
import dev.hakios.vm.input.KeyOut
import dev.hakios.vm.input.KeyRouter
import dev.hakios.vm.qemu.AccelProbe
import dev.hakios.vm.qemu.QemuLauncher
import dev.hakios.vm.qemu.GunyahBoot
import dev.hakios.vm.qemu.RootProbe
import dev.hakios.vm.ui.AppSettings
import dev.hakios.vm.ui.FloatingPad
import dev.hakios.vm.ui.UiAppearance
import dev.hakios.vm.vnc.VncView
import java.util.Locale

/**
 * 两层界面：启动页（规格 / 进度 / 启动）与 guest 画面（VNC + 浮动控制条）。
 *
 * 用同一 Activity 内切换而不是两个页面，是因为 QEMU 进程与 VNC 连接都要跨越这个边界活着；
 * 换 Activity 只会让「退出去看了眼微信」变成一次重连。
 */
class MainActivity : AppCompatActivity() {

    private companion object {
        // 键名和默认值统一在 AppSettings，主界面只做「读出来用」，
        // 不再各写一份字符串 —— 设置页独立出去之后，两份 key 迟早会漂。
        const val PREFS = AppSettings.PREFS
        const val KEY_RAM = AppSettings.KEY_RAM
        const val KEY_CPUS = AppSettings.KEY_CPUS
        const val KEY_CAPTURE = AppSettings.KEY_CAPTURE
        const val KEY_PAD_X = AppSettings.KEY_PAD_X
        const val KEY_PAD_Y = AppSettings.KEY_PAD_Y

        /** iOS 16.5 用户态 + 2.3 GiB 镜像落在 3 GB 偏移处，低于这个数基本起不来。 */
        const val MIN_RAM_MB = AppSettings.MIN_RAM_MB

        /** 日志预览只显示最后这么多行；全量在日志文件里。 */
        const val PREVIEW_LINES = 250

        /**
         * 可选的档位。
         *
         * 表本身放在 [QemuLauncher.RAM_CHOICES] —— 服务层要根据它算自动降档阶梯，
         * 两处各写一份迟早对不上。
         */
        val RAM_CHOICES = AppSettings.RAM_CHOICES

        /** 上限：档位表最后一档，也等于 QemuLauncher 那边的硬上限。 */
        const val MAX_RAM_MB = AppSettings.MAX_RAM_MB

        /**
         * 默认档：总内存减 4 GB 留给安卓，再封顶到 16 GB，最后吸附到档位表。
         *
         * 24 GB 机型按减法会得到 20 GB，但 20/24 GB 在真机上大概率起不来
         * （QEMU 建内存后端时直接段错误），16 GB 才是稳态。
         * 12 GB 机型 → 8 GB；8 GB 机型 → 6 GB（夹到下限）。
         *
         * 注意内核只认 6 GB 窗口（loader 里 `MAX_MEM_SIZE` 写死），
         * 所以 16 GB 和 8 GB 对 guest 是**一样**的，多给只是让 mmap 更从容。
         */
        fun defaultRamMb(totalMb: Int): Int = AppSettings.defaultRamMb(totalMb)

        /**
         * 核数上限 = 全开。
         *
         * 滑条最大值不是 8 而是「本机真有几个核」：TCG 下每个 vCPU 是宿主一条线程，
         * 4 核机器上硬开 8 个只会互相抢，还捎带抢安卓自己的。8 核机器上就是 8 核全开。
         */
        val MAX_CPUS: Int = AppSettings.MAX_CPUS

        @ColorInt const val DOT_IDLE = 0xFF6B7A99.toInt()
        @ColorInt const val DOT_WORK = 0xFF3D9BFF.toInt()
        @ColorInt const val DOT_OK = 0xFF4ADE80.toInt()
        @ColorInt const val DOT_BAD = 0xFFFF6B6B.toInt()
    }

    private lateinit var launcher: QemuLauncher

    private lateinit var stage: ScrollView
    private lateinit var screen: View
    private lateinit var vnc: VncView
    private lateinit var btnStart: Button
    private lateinit var status: TextView
    private lateinit var dot: View
    private lateinit var progressBox: View
    private lateinit var progress: ProgressBar
    private lateinit var progressLabel: TextView
    private lateinit var progressPct: TextView
    private lateinit var progressText: TextView
    private lateinit var pill: TextView
    private lateinit var pad: FloatingPad
    private lateinit var gunyahConsole: View
    private lateinit var gunyahStatus: TextView
    private lateinit var gunyahStats: TextView
    private lateinit var gunyahSerialTail: TextView

    private lateinit var vSystem: TextView
    private lateinit var vDisplay: TextView
    private lateinit var vMemory: TextView
    private lateinit var vCpu: TextView
    private lateinit var vAccel: TextView

    /** 加速能力探测结果。探测要读 /proc，放在后台线程跑，界面先显示「检测中」。 */
    @Volatile
    private var accel: AccelProbe.Accel = AccelProbe.Accel(
        AccelProbe.Kind.NONE, "检测中…", "",
    )

    /** 上一次看到的阶段，用来判断要不要切屏。 */
    private var lastPhase: VmState.Phase? = null

    // ------------------------------------------------------------ 真机侧键

    /**
     * 侧键状态机。
     *
     * 音量键不能「按下就发」：音量 + 和 − 挨着，想同时按必然先碰到一个，
     * 立刻发就会先漏出一格音量。这里让它等 160 ms，凑齐组合就改发锁屏。
     */
    private val keyRouter = KeyRouter()
    private val keyHandler = Handler(Looper.getMainLooper())
    private var keyCapture = true

    /** 到期动作（音量键的延迟落键、返回键的长按）由这个 tick 放出去。 */
    private val keyFlush = Runnable {
        emitKeys(keyRouter.flush(SystemClock.uptimeMillis()))
        scheduleKeyFlush()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launcher = QemuLauncher(this)
        keyCapture = AppSettings.captureKeys(this)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        bind()
        UiAppearance.systemBars(this)
        UiAppearance.widgets(window.decorView, this)
        applyFonts(window.decorView, this)
        fillSpecs()
        probeAccel()
        wireActions()
        applyStageInsets()
        requestNotificationPermission()

        // 服务可能已经在跑（从通知点回来、或者转屏重建），直接接上
        VmState.attach { phase -> render(phase) }
    }

    // ------------------------------------------------------------ 绑定

    private fun bind() {
        stage = findViewById(R.id.stage)
        screen = findViewById(R.id.screen)
        vnc = findViewById(R.id.vnc)
        btnStart = findViewById(R.id.btn_start)
        status = findViewById(R.id.status)
        dot = findViewById(R.id.dot)
        progressBox = findViewById(R.id.progress_box)
        progress = findViewById(R.id.progress)
        progressLabel = findViewById(R.id.progress_label)
        progressPct = findViewById(R.id.progress_pct)
        progressText = findViewById(R.id.progress_text)
        pill = findViewById(R.id.pill)
        pad = findViewById(R.id.pad)
        gunyahConsole = findViewById(R.id.gunyah_console)
        gunyahStatus = findViewById(R.id.gunyah_status)
        gunyahStats = findViewById(R.id.gunyah_stats)
        gunyahSerialTail = findViewById(R.id.gunyah_serial_tail)
        // 上次拖到哪儿，这次还在哪儿（存的是比例，换分辨率也不会跑偏）
        pad.anchorX = prefs().getFloat(KEY_PAD_X, -1f)
        pad.anchorY = prefs().getFloat(KEY_PAD_Y, -1f)
        vSystem = findViewById(R.id.v_system)
        vDisplay = findViewById(R.id.v_display)
        vMemory = findViewById(R.id.v_memory)
        vCpu = findViewById(R.id.v_cpu)
        vAccel = findViewById(R.id.v_accel)

        // 画面设置从持久化恢复；颜色不同只影响下一次 VNC 握手。
        applyDisplaySettings()

        vnc.statusListener = object : VncView.StatusListener {
            override fun onStatus(text: String) {
                if (VmState.phase == VmState.Phase.RUNNING) {
                    pill.text = text
                    pillStickyUntil = SystemClock.uptimeMillis() + 5000
                }
            }

            override fun onReady(width: Int, height: Int) {
                VmState.setGuestSize(width, height)
                pill.text = getString(R.string.pill_ready, width, height)
                pillStickyUntil = SystemClock.uptimeMillis() + 5000
                VmState.running()
            }
        }
    }

    /** 后台探测一次，回主线程刷新。读 /proc/self/auxv 不会失败得太难看，但也不该占主线程。 */
    private fun probeAccel() {
        Thread({
            val a = AccelProbe.probe()
            runOnUiThread {
                accel = a
                fillSpecs()
            }
        }, "accel-probe").start()
    }

    /** 点「加速」那一行看详细解释：为什么芯片支持却用不上。 */
    private fun showAccelInfo() {
        val a = accel
        AlertDialog.Builder(this)
            .setTitle(a.label)
            .setMessage(a.detail.ifBlank { "正在检测…" })
            .setPositiveButton(R.string.btn_ok, null)
            .show()
    }

    private fun fillSpecs() {
        vSystem.text = getString(R.string.value_embedded)
        vDisplay.text = displaySummary()
        vMemory.text = "${ramMb() / 1024} GiB"
        vCpu.text = "${cpus()} 核"
        // 只认「QEMU 真的能用」这一种加速。芯片支持 Gunyah/GenieZone 但对 QEMU 无意义，
        // 那种情况写「芯片支持，这套 QEMU 用不了」，免得用户以为已经开了硬件加速。
        vAccel.text = if (GunyahBoot.supported()) "Gunyah · root 测试" else accel.label
        vAccel.setOnClickListener { showAccelInfo() }
    }

    /**
     * 规格行里的「显示」。
     *
     * 有自定义画布时把画布也写出来，否则用户改完设置回到启动页看不到任何反馈，
     * 会以为设置没保存。
     */
    private fun displaySummary(): String {
        if (GunyahBoot.supported()) return "串口诊断 · 显示尚未接通"
        val g = AppSettings.geometry(this)
        val native = getString(R.string.value_display)
        return if (g.hasCanvas) "$native · 画布 ${g.canvasW}×${g.canvasH}" else native
    }

    private fun wireActions() {
        btnStart.setOnClickListener {
            // 防抖：busy 在 beginPreparing 之后立刻为 true，解压还没真正开始，
            // 用户连点两下就会「启动 → 立刻停止」，表现是刚点完就自己停了。
            val now = SystemClock.uptimeMillis()
            if (now - lastToggleAt < 800) return@setOnClickListener
            lastToggleAt = now
            if (VmState.busy || VmService.running) stopVm() else startVm()
        }
        findViewById<Button>(R.id.btn_tune).setOnClickListener { openSettings() }
        findViewById<Button>(R.id.btn_log).setOnClickListener { showLog() }
        val save = findViewById<Button>(R.id.gunyah_save)
        save.setOnClickListener { saveLogFile(save, findViewById(R.id.gunyah_export_tip)) }
        findViewById<Button>(R.id.gunyah_stop).setOnClickListener { stopVm() }

        findViewById<View>(R.id.c_home).setOnClickListener { vnc.pressHome() }
        findViewById<View>(R.id.c_power).setOnClickListener { vnc.pressPower() }
        findViewById<View>(R.id.c_vup).setOnClickListener { vnc.pressVolumeUp() }
        findViewById<View>(R.id.c_vdown).setOnClickListener { vnc.pressVolumeDown() }
        findViewById<View>(R.id.c_hide).setOnClickListener { setCtrlVisible(false) }
        findViewById<View>(R.id.c_keys).setOnClickListener { showKeyMap() }
        findViewById<View>(R.id.c_settings).setOnClickListener { openSettings() }
    }

    // ------------------------------------------------------------ 渲染

    private fun render(phase: VmState.Phase) {
        when (phase) {
            VmState.Phase.IDLE -> {
                toStage()
                showStage(getString(R.string.status_idle), DOT_IDLE, busy = false, showProgress = false)
            }

            VmState.Phase.STOPPED -> {
                toStage()
                showStage(VmState.message.ifBlank { getString(R.string.status_stopped) }, DOT_IDLE, busy = false, showProgress = false)
            }

            VmState.Phase.PREPARING -> {
                toStage()
                showStage(
                    getString(R.string.status_preparing),
                    DOT_WORK, busy = true, showProgress = true,
                )
                val pct = (VmState.progress * 100).toInt()
                progress.progress = pct * 10
                progressLabel.text = VmState.message
                progressPct.text = "$pct%"
                // 解压阶段进度和镜像字节数是对应的，直接算出来给用户一个量感
                val doneMb = (ImageInfo.RAW_SIZE * VmState.progress / 1024f / 1024f).toInt()
                val totalMb = (ImageInfo.RAW_SIZE / 1024 / 1024).toInt()
                progressText.text = if (VmState.progress > 0.06f) {
                    String.format(Locale.US, "%d / %d MB · 首次约 1–3 分钟", doneMb, totalMb)
                } else {
                    "准备运行环境…"
                }
            }

            VmState.Phase.BOOTING -> {
                toScreen()
                connectVncIfNeeded()
                // 引导阶段屏幕可能长时间没有新内容，光看 VNC 分不清「在算」和「卡死」。
                // 这里每秒刷一次心跳：CPU 时间在涨就是真的在翻译指令。
                startBeatUi()
            }

            VmState.Phase.RUNNING -> {
                toScreen()
                connectVncIfNeeded()
            }

            VmState.Phase.ERROR -> {
                toStage()
                showStage(VmState.message, DOT_BAD, busy = false, showProgress = false)
                VmState.lastError?.let { detail -> showError(detail) }
            }
        }
        lastPhase = phase
    }

    /** 每秒刷新运行态的状态胶囊；离开 BOOTING/RUNNING 或界面销毁时自动停。 */
    private fun startBeatUi() {
        if (beatRunning) return
        beatRunning = true
        val tick = object : Runnable {
            override fun run() {
                val ph = VmState.phase
                if (ph != VmState.Phase.BOOTING && ph != VmState.Phase.RUNNING) {
                    beatRunning = false
                    return
                }
                if (VmState.gunyahMode) refreshGunyahConsole()
                if (SystemClock.uptimeMillis() >= pillStickyUntil) pill.text = beatText()
                pill.postDelayed(this, 1000)
            }
        }
        pill.post(tick)
    }

    private var beatRunning = false

    /**
     * 一行心跳文字。
     *
     * 正常情况下只需要知道「在动」；连续 90 秒 CPU 时间不涨，才是真的值得报警 ——
     * 软件模拟跑 iOS 时会出现长时间只在一两个核上工作的阶段，用「没画面」判断卡死会误报。
     */
    private fun beatText(): String {
        if (VmState.gunyahMode) {
            val snap = VmState.gunyahSnapshot()
            return "${snap.stage.label} · 串口 ${snap.serialLines} 行 · 缺页报错 ${snap.faultReports} 行"
        }
        if (!VmState.metricsAvailable) return "引导中 · 进程统计暂不可读"
        val cpu = VmState.cpuMs / 1000
        val rss = VmState.rssKb / 1024
        return if (VmState.sinceCpuGrowth() > 90_000) "CPU ${cpu}s · ${rss}MB · CPU 统计长期未增长"
            else "引导中 · CPU ${cpu}s · ${rss}MB"
    }

    private fun refreshGunyahConsole() {
        val snap = VmState.gunyahSnapshot()
        gunyahStatus.text = snap.problem ?: snap.stage.label
        gunyahStatus.setTextColor(UiAppearance.color(this@MainActivity, if (snap.problem != null) R.color.app_danger else R.color.app_accent))
        val quiet = snap.quietSeconds(System.currentTimeMillis())?.let { "串口静默 ${it}s" } ?: "尚无串口输出"
        val metrics = if (VmState.metricsAvailable) "QEMU CPU ${VmState.cpuMs / 1000}s · RSS ${VmState.rssKb / 1024} MiB"
            else "QEMU CPU / RSS 暂不可读（不以 su 的统计代替）"
        val addrs = snap.faultAddresses.take(12).joinToString(", ") { "0x${it.toString(16)}" }
        gunyahStats.text = "版本 ${BuildConfig.VERSION_NAME}\n${snap.stage.label}\n" +
            "串口 ${snap.serialLines} 行 · $quiet\n$metrics\n" +
            "QEMU 日志 ${snap.qemuLines} 行 · 缺页报错 ${snap.faultReports} 行 / ${snap.faultAddresses.size} 个地址\n" +
            (if (addrs.isNotEmpty()) "地址：$addrs\n" else "") + "日志增长或 CPU 消耗均不等于客机健康。"
        gunyahSerialTail.text = if (snap.serialTail.isEmpty()) "等待独立 UART 文件输出…" else
            "最近串口输出：\n" + snap.serialTail.joinToString("\n")
    }

    private fun showStage(message: String, @ColorInt dotColor: Int, busy: Boolean, showProgress: Boolean) {
        status.text = message
        dot.background?.setTint(dotColor)
        btnStart.text = getString(if (busy || VmService.running) R.string.btn_stop else R.string.btn_start)
        progressBox.visibility = if (showProgress) View.VISIBLE else View.GONE
    }

    private fun toStage() {
        if (screen.visibility == View.GONE && stage.alpha == 1f) return
        screen.animate().alpha(0f).setDuration(200).withEndAction {
            if (VmState.phase != VmState.Phase.BOOTING && VmState.phase != VmState.Phase.RUNNING) {
                screen.visibility = View.GONE
            }
        }.start()
        stage.animate().alpha(1f).setDuration(220).start()
    }

    private fun toScreen() {
        if (screen.visibility == View.VISIBLE && screen.alpha == 1f) return
        screen.visibility = View.VISIBLE
        screen.alpha = 0f
        screen.animate().alpha(1f).setDuration(260).start()
        stage.animate().alpha(0f).setDuration(240).start()
    }

    private var vncConnected = false

    /** 启动/停止按钮防抖时间戳。 */
    private var lastToggleAt = 0L

    /**
     * 状态文字「压住」心跳的时间点。到点之前心跳不去改胶囊，
     * 否则 VNC/QMP 刚报的「已连接」「画面中断」一秒后就被 CPU 数字盖掉了。
     */
    private var pillStickyUntil = 0L

    private fun setCtrlVisible(visible: Boolean) {
        if (visible) pad.expand() else pad.collapse()
    }

    private fun connectVncIfNeeded() {
        if (VmState.gunyahMode) {
            vnc.visibility = View.GONE
            gunyahConsole.visibility = View.VISIBLE
            pad.visibility = View.GONE
            refreshGunyahConsole()
            return
        }
        vnc.visibility = View.VISIBLE
        gunyahConsole.visibility = View.GONE
        pad.visibility = View.VISIBLE
        if (vncConnected) return
        vncConnected = true
        pill.text = getString(R.string.pill_connecting)
        vnc.connect("127.0.0.1", QemuLauncher.DEFAULT_VNC_PORT, QemuLauncher.DEFAULT_QMP_PORT)
    }

    // ------------------------------------------------------------ 真机侧键

    /**
     * 在 View 分发之前截住音量键和返回键。
     *
     * 返回 true 等于「这个键我用了」，系统的音量调节和返回退出都不会再发生 ——
     * 所以只在 guest 画面真正盖在启动页上、虚拟机在跑、开关打开时才接管。
     *
     * 电源键不用考虑：它在 `PhoneWindowManager` 就被系统吃掉，前台 App 收不到，
     * 所以「锁屏」做成音量 + / − 同时按。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!keysLive() || !DeviceKeys.handled(event.keyCode)) return super.dispatchKeyEvent(event)

        val now = SystemClock.uptimeMillis()
        when (event.action) {
            KeyEvent.ACTION_DOWN -> emitKeys(
                if (event.repeatCount == 0) keyRouter.down(event.keyCode, now)
                else keyRouter.repeat(event.keyCode, now)
            )

            KeyEvent.ACTION_UP -> emitKeys(keyRouter.up(event.keyCode, now))
            else -> return super.dispatchKeyEvent(event)
        }
        scheduleKeyFlush()
        return true
    }

    /** 极少数 ROM 上返回不走 KeyEvent，走这里兜底（正常情况上面已经消费掉了）。 */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (keysLive()) {
            vnc.pressHome()
            return
        }
        super.onBackPressed()
    }

    private fun keysLive(): Boolean {
        if (VmState.gunyahMode) return false
        if (!keyCapture) return false
        if (screen.visibility != View.VISIBLE) return false
        val ph = VmState.phase
        return ph == VmState.Phase.RUNNING || ph == VmState.Phase.BOOTING
    }

    private fun emitKeys(outs: List<KeyOut>) {
        for (o in outs) {
            when (o) {
                is KeyOut.Down -> vnc.keyDown(o.qcode)
                is KeyOut.Up -> vnc.keyUp(o.qcode)
                is KeyOut.Tap -> vnc.pressKey(o.qcode)
                is KeyOut.App -> when (o.action) {
                    AppAction.TOGGLE_BAR -> setCtrlVisible(!pad.isExpanded)
                }
            }
        }
    }

    /** 按状态机给出的下一个到期时间，安排唯一一个 tick。 */
    private fun scheduleKeyFlush() {
        keyHandler.removeCallbacks(keyFlush)
        val delay = keyRouter.timeUntilNext(SystemClock.uptimeMillis()) ?: return
        keyHandler.postDelayed(keyFlush, delay.coerceAtLeast(1L))
    }

    // ------------------------------------------------------------ 动作

    private fun startVm() {
        // 先做一次内存体检：12 GB 以下跑完整 iOS 是物理上不行，早说比晚崩好
        val totalGb = totalRamMb() / 1024
        if (totalRamMb() < 11 * 1024) {
            AlertDialog.Builder(this)
                .setTitle("内存可能不够")
                .setMessage(
                    getString(R.string.status_not_enough_ram, totalGb) +
                        "\n\n仍然可以试，但很可能在引导阶段被系统杀掉。",
                )
                .setPositiveButton("仍然启动") { _, _ -> launchVm() }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
            return
        }
        launchVm()
    }

    private fun launchVm() {
        vncConnected = false
        errorShownFor = null
        VmState.beginPreparing("准备中…")
        VmService.start(this, ramMb(), cpus(), launcher.kvmAvailable())
    }

    private fun stopVm() {
        emitKeys(keyRouter.releaseAll())
        keyHandler.removeCallbacks(keyFlush)
        VmService.stop(this)
        vncConnected = false
        vnc.disconnect()
        VmState.note("正在核实虚拟机停机结果…")
    }

    // ------------------------------------------------------------ 对话框

    /**
     * 按键映射说明 + 接管开关。
     *
     * 做成对话框而不是设置页，是因为它能从控制条一键打开 —— 用户在 iOS 里
     * 按了没反应，第一反应是「这键没绑上」，得能立刻看到绑的是什么。
     */
    private fun showKeyMap() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), 0)
        }

        val body = TextView(this).apply {
            text = getString(R.string.keymap_body)
            textSize = 13f
            setTextColor(UiAppearance.color(this@MainActivity, R.color.app_text))
            setLineSpacing(dp(3).toFloat(), 1f)
        }

        val sw = Switch(this).apply {
            text = getString(R.string.keymap_capture)
            textSize = 13f
            isChecked = keyCapture
            setTextColor(UiAppearance.color(this@MainActivity, R.color.app_text_secondary))
            setPadding(0, dp(14), 0, dp(6))
            setOnCheckedChangeListener { _, on ->
                keyCapture = on
                prefs().edit().putBoolean(KEY_CAPTURE, on).apply()
                if (!on) {
                    // 交给系统之前先把 guest 那边的键松开，否则会卡住一个「按下」
                    emitKeys(keyRouter.releaseAll())
                    keyHandler.removeCallbacks(keyFlush)
                }
            }
        }

        val tip = TextView(this).apply {
            text = getString(R.string.keymap_tip)
            textSize = 11f
            alpha = 0.62f
            setTextColor(UiAppearance.color(this@MainActivity, R.color.app_text_secondary))
            setPadding(0, 0, 0, dp(6))
        }

        box.addView(body)
        box.addView(sw)
        box.addView(tip)

        AlertDialog.Builder(this)
            .setTitle(R.string.keymap_title)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.btn_ok, null)
            .setNeutralButton(R.string.keymap_stop) { _, _ -> stopVm() }
            .show()
    }

    private fun saveLogFile(button: Button, tip: TextView) {
        button.isEnabled = false
        button.text = "保存中…"
        val fallback = VmState.logText()
        Thread({
            val path = LogSink.exportToDownloads(applicationContext, fallback)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                button.isEnabled = true
                button.text = if (path != null) "已保存 · 点击可再存一份" else "保存失败 · 重试"
                tip.text = if (path != null) "已保存：\n$path\n发送这一个 txt 文件即可。" else
                    "保存失败；活动文件仍在：\n${LogSink.file()?.absolutePath ?: "未创建"}"
            }
        }, "log-export").start()
    }

    private fun showLog() {
        // 界面里只放最近的几千行：一行 10sp 的 TextView 塞两万行会卡住滚动，
        // 而且用户本来也不靠肉眼翻，他要么点「保存日志文件」，要么直接看文件。
        // 完整日志在 [LogSink] 里，边跑边落盘，不受这里的行数限制。
        val preview = LogSink.tail(PREVIEW_LINES).ifEmpty {
            VmState.logText().lines().takeLast(PREVIEW_LINES).joinToString("\n")
        }.ifEmpty { getString(R.string.log_empty) }

        val tv = TextView(this).apply {
            text = preview
            setTextIsSelectable(true)
            textSize = 10f
            setTextColor(0xFFB9C7E6.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(0xFF0A0D14.toInt())
        }
        val scroll = ScrollView(this).apply { addView(tv) }

        val where = LogSink.file()?.absolutePath ?: (VmState.logText().let { "（本次还没落盘）" })
        val btnCopy = Button(this).apply {
            setText("保存日志文件")
            textSize = 12f
            isAllCaps = false
        }
        // QEMU 是被 exec 出去的独立进程，它崩了以后的证据只有两处：
        // `logcat -b crash` 和 `/data/tombstones/`。普通 app 两处都读不到，
        // 所以这个按钮必须借 root。点了以后会**主动复现一次崩溃**，这是正常的。
        val btnRoot = Button(this).apply {
            setText("抓崩溃现场（root）")
            textSize = 12f
            isAllCaps = false
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(8), dp(12), 0)
            addView(btnCopy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnRoot, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val pathTip = TextView(this).apply {
            text = "日志文件（边跑边写，全量）：\n$where"
            textSize = 10f
            setTextColor(UiAppearance.color(this@MainActivity, R.color.app_text_secondary))
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(pathTip)
            addView(
                scroll,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(400)),
            )
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.log_title)
            .setView(panel)
            .setPositiveButton(R.string.btn_ok, null)
            .show()

        btnCopy.setOnClickListener { saveLogFile(btnCopy, pathTip) }

        btnRoot.setOnClickListener {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("抓崩溃现场")
                .setMessage(
                    "要 root，会做六件事（约 1 分钟，期间别退出）：\n\n" +
                        "1. 读内核日志 dmesg —— 崩溃的第一现场\n" +
                        "2. 故意让一个 shell 崩一次，测这台机器崩了到底留不留 tombstone\n" +
                        "3. 把 QEMU 整个复制到 /data/local/tmp 再跑（排除路径问题）\n" +
                        "4. 用 linker64 显式加载一次\n" +
                        "5. 收 tombstone / crash buffer\n" +
                        "6. 核对 ELF 头\n\n" +
                        "过程中 QEMU 会崩 2 次，是故意的，不是新故障。\n" +
                        "点开始后如果弹出超级用户请求，选「允许」。"
                )
                .setPositiveButton("开始") { _, _ -> runRootProbe(btnRoot, tv, scroll) }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun runRootProbe(btnRoot: Button, tv: TextView, scroll: ScrollView) {
        btnRoot.isEnabled = false
        btnRoot.text = "抓取中…"
        Thread({
            val report = RootProbe.collect(this@MainActivity)
            VmState.log("===== root 诊断 =====")
            report.lineSequence().forEach { VmState.log(it) }
            VmState.log("===== root 诊断结束 =====")
            runOnUiThread {
                tv.text = VmState.logText()
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                btnRoot.isEnabled = true
                btnRoot.text = "已抓取 · 点左边复制"
            }
        }, "root-probe").start()
    }

    /** 已经为主线程弹过框的那条错误原文；同样的错误不再叠第二个框。 */
    private var errorShownFor: String? = null

    private fun showError(detail: String) {
        // render() 会随任意状态变化重放，ERROR 阶段每次都调到这里。
        // 不加这道闸，一个失败能叠出两三个一模一样的对话框。
        if (errorShownFor == detail) return
        errorShownFor = detail
        val tv = TextView(this).apply {
            text = detail
            textSize = 12f
            setTextColor(UiAppearance.color(this@MainActivity, R.color.app_text))
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.preflight_title)
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton(R.string.btn_ok, null)
            .setNeutralButton(R.string.log_title) { _, _ -> showLog() }
            .show()
    }

    // ------------------------------------------------------------ 环境

    private fun prefs() = AppSettings.prefs(this)

    private fun ramMb(): Int = AppSettings.ramMb(this)

    /**
     * 核数。默认全开（到 8），上限跟着宿主的实际核数走。
     *
     * 注意这个值要喂给两处：QEMU 的 `-smp`，以及 payload cmdline 的 `cpus=`
     * （见 [QemuLauncher.kernelCmdline]）。只改前者的话内核还是只认 1 个核。
     */
    private fun cpus(): Int = AppSettings.cpus(this)

    private fun totalRamMb(): Int = AppSettings.totalRamMb(this)

    /** 打开独立设置页。设置项都存在 AppSettings 里，回来时 onResume 统一回读。 */
    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    /**
     * 把设置页写的值应用到当前界面。
     *
     * 设置页是独立 Activity，主界面不会被重建，所以每次回到前台都要重新读一遍，
     * 否则「改了画面适配、返回后没变化」。
     */
    private fun applyDisplaySettings() {
        vnc.scaleMode = AppSettings.scaleMode(this)
        vnc.geometry = AppSettings.geometry(this)
        vnc.touchFeedback = AppSettings.touchFeedback(this)
        vnc.multiTouch = AppSettings.multiTouch(this)
        pill.visibility = if (AppSettings.statusPill(this)) View.VISIBLE else View.GONE
        keyCapture = AppSettings.captureKeys(this)
        applyImmersive(AppSettings.immersive(this))
        fillSpecs()
    }

    /**
     * 沉浸全屏。guest 是 19.5:9，状态栏和导航栏各占一条，
     * 在全屏显示时会被裁进画面里 —— 看起来就是「显示不全」。
     */
    private fun applyImmersive(on: Boolean) {
        UiAppearance.systemBars(this, darkCanvas = !VmState.gunyahMode && screen.visibility == View.VISIBLE)
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (on) {
            c.hide(WindowInsetsCompat.Type.systemBars())
            window.decorView.setBackgroundColor(Color.BLACK)
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    /**
     * 启动页的 inset 处理。
     *
     * 关闭沉浸全屏时状态栏会回来，标题和底部按钮必须让开，
     * 否则就是「设置/启动按钮被导航条挡住」的那种显示不全。
     */
    private fun applyStageInsets() {
        val stageView = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(stageView) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            stage.setPadding(bars.left, maxOf(bars.top, cut.top), bars.right, maxOf(bars.bottom, cut.bottom))
            gunyahConsole.setPadding(dp(20) + bars.left, dp(20) + maxOf(bars.top, cut.top),
                dp(20) + bars.right, dp(16) + maxOf(bars.bottom, cut.bottom))
            insets
        }
        ViewCompat.requestApplyInsets(stageView)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------ 生命周期

    override fun onResume() {
        super.onResume()
        // 全屏只在启动页需要；进了画面之后要保持沉浸，但允许下拉出状态栏
        // 从设置页回来要重新应用一遍（那边改的是 SharedPreferences）
        applyDisplaySettings()
        VmState.attach { phase -> render(phase) }
        if (VmState.phase == VmState.Phase.RUNNING || VmState.phase == VmState.Phase.BOOTING) {
            toScreen()
            connectVncIfNeeded()
        }
    }

    override fun onPause() {
        super.onPause()
        // 不解绑 VNC，也不停 QEMU：切后台继续跑
        // 球的位置存成比例：下次进来、或者换了分辨率，它还在同一个相对位置
        if (pad.width > 0) {
            prefs().edit()
                .putFloat(KEY_PAD_X, pad.currentAnchorX)
                .putFloat(KEY_PAD_Y, pad.currentAnchorY)
                .apply()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        keyHandler.removeCallbacks(keyFlush)
        keyRouter.reset()
        // 先断画面再解绑：旧实例不断开，重建后的 Activity 会和它一起抢同一条 VNC 画面；
        // QMP 是单客户端，留着旧 socket 会让新实例的触摸全部失效。
        runCatching { vnc.disconnect() }
        vncConnected = false
        VmState.detach()
    }
}
