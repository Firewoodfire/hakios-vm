package dev.hakios.vm.ui

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import dev.hakios.vm.qemu.QemuLauncher
import dev.hakios.vm.qemu.GunyahBoot
import dev.hakios.vm.qemu.GunyahResources

/**
 * 全部设置项的**唯一来源**：键名、默认值、档位换算都在这儿。
 *
 * 以前这些只长在 MainActivity 的 companion 里，设置单独开页之后两边各写一份
 * 字符串，改一个忘一个的后果就是「保存了但没生效」，而且极难查。
 * 所以设置页只负责写，主界面和 Service 只负责按这里的默认值读。
 */
object AppSettings {

    const val PREFS = "vm"

    const val KEY_RAM = "ram_mb"
    const val KEY_CPUS = "cpus"
    const val KEY_AUTO_CLEAN_MEMORY = "auto_clean_memory"
    const val DEFAULT_AUTO_CLEAN_MEMORY = false
    const val KEY_SCALE_PERCENT = "scale_percent"
    const val KEY_OFFSET_X = "offset_x"
    const val KEY_OFFSET_Y = "offset_y"
    const val KEY_SCALE_MODE = "scale_mode"
    const val KEY_COLOR_QUALITY = "color_quality"
    const val KEY_TOUCH_FEEDBACK = "touch_feedback"
    const val KEY_STATUS_PILL = "status_pill"
    const val KEY_MULTI_TOUCH = "multi_touch"
    const val KEY_CAPTURE = "key_capture"
    const val KEY_IMMERSIVE = "immersive"

    /** guest 网络（user-mode NAT）。实验性：只有镜像里的内核认 virtio-net 才有用。 */
    const val KEY_NETWORK = "network"

    /** TCG 翻译缓存（MB）。越大越省重复翻译，但吃内存；默认 512。 */
    const val KEY_TB_MB = "tb_mb"
    const val KEY_CANVAS = "canvas"
    const val KEY_PAD_X = "pad_x"
    const val KEY_PAD_Y = "pad_y"

    const val MIN_RAM_MB = QemuLauncher.MIN_RAM_MB
    const val MAX_RAM_MB = QemuLauncher.MAX_RAM_MB
    val RAM_CHOICES = QemuLauncher.RAM_CHOICES

    /** 核数上限跟宿主实际核数走（TCG 下每个 vCPU 都是宿主一条线程）。 */
    val MAX_CPUS: Int = QemuLauncher.Config.effectiveCpus(QemuLauncher.MAX_CPUS)

    // ---- 默认值 ----
    //
    // 画面适配默认「智能」而不是「铺满」：铺满在比例不一致时会裁掉边缘，
    // 而 guest 刚引导时 ramfb 是 1136×2048（比手机屏宽得多），铺满会直接
    // 裁掉上下两成 —— 用户看到的就是「iOS 画面显示不全」。
    val DEFAULT_SCALE_MODE = ScaleMode.SMART
    val DEFAULT_COLOR_QUALITY = ColorQuality.HIGH
    const val DEFAULT_TOUCH_FEEDBACK = true
    const val DEFAULT_STATUS_PILL = true
    const val DEFAULT_MULTI_TOUCH = true
    const val DEFAULT_CAPTURE = true
    const val DEFAULT_IMMERSIVE = true
    const val DEFAULT_NETWORK = false
    const val DEFAULT_TB_MB = 512

    /** 可选的 TB 大小。256 是老默认值，1024 适合大内存机器。 */
    val TB_CHOICES = intArrayOf(256, 512, 1024)

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------ 读取

    fun scaleMode(context: Context): ScaleMode = ScaleMode.fromId(
        prefs(context).getString(KEY_SCALE_MODE, DEFAULT_SCALE_MODE.id)
    )

    fun colorQuality(context: Context): ColorQuality = ColorQuality.fromId(
        prefs(context).getString(KEY_COLOR_QUALITY, DEFAULT_COLOR_QUALITY.id)
    )

    fun touchFeedback(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TOUCH_FEEDBACK, DEFAULT_TOUCH_FEEDBACK)

    fun statusPill(context: Context): Boolean =
        prefs(context).getBoolean(KEY_STATUS_PILL, DEFAULT_STATUS_PILL)

    fun multiTouch(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MULTI_TOUCH, DEFAULT_MULTI_TOUCH)

    fun captureKeys(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CAPTURE, DEFAULT_CAPTURE)

    /** 隐藏系统栏（状态栏 / 导航栏）。默认开：guest 是 19.5:9，系统栏一占就更不够看。 */
    fun immersive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IMMERSIVE, DEFAULT_IMMERSIVE)

    /**
     * 给 guest 加一块 virtio-net。
     *
     * 默认关：镜像里的内核不一定带 virtio-net 驱动，加了也只是多一条设备。
     * 打开之后 QEMU 用 user-mode NAT（libslirp），iOS 里能直接上网，不需要 root。
     */
    fun network(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NETWORK, DEFAULT_NETWORK)

    /** TCG 翻译缓存大小（MB），夹在 128..2048。 */
    fun tbMb(context: Context): Int =
        prefs(context).getInt(KEY_TB_MB, DEFAULT_TB_MB).coerceIn(128, 2048)

    /**
     * 画布尺寸选项。
     *
     * guest 自己固定 1125×2436；这里列的是**显示画布**，用来控制画面占比、
     * 黑边位置和手指映射范围。第一项 0×0 = 跟随 guest 原生比例。
     */
    val CANVAS_PRESETS: List<Pair<String, Pair<Int, Int>>> = listOf(
        "跟随画面（不设画布）" to (0 to 0),
        "1125 × 2436 · iOS 原生" to (1125 to 2436),
        "1080 × 2340 · 19.5:9" to (1080 to 2340),
        "1080 × 2400 · 20:9" to (1080 to 2400),
        "1080 × 1920 · 16:9" to (1080 to 1920),
        "1440 × 3200 · 20:9 2K" to (1440 to 3200),
        "720 × 1560 · 省电" to (720 to 1560),
    )

    fun geometry(context: Context): ScreenGeometry {
        val p = prefs(context)
        val canvas = p.getString(KEY_CANVAS, "") ?: ""
        val (w, h) = parseCanvas(canvas)
        return ScreenGeometry(
            canvasW = w,
            canvasH = h,
            scalePercent = p.getInt(KEY_SCALE_PERCENT, 100).coerceIn(50, 200),
            offsetXPercent = p.getInt(KEY_OFFSET_X, 0).coerceIn(-30, 30),
            offsetYPercent = p.getInt(KEY_OFFSET_Y, 0).coerceIn(-30, 30),
        )
    }

    /** 画布字符串格式 `宽x高`（小写 x），空串或 0x0 表示跟随 guest。 */
    fun parseCanvas(text: String): Pair<Int, Int> {
        if (text.isBlank()) return 0 to 0
        val parts = text.lowercase().split('x')
        if (parts.size != 2) return 0 to 0
        val w = parts[0].trim().toIntOrNull() ?: return 0 to 0
        val h = parts[1].trim().toIntOrNull() ?: return 0 to 0
        // 取值收在合理范围：太小没法看，太大没有意义（只影响比例，不影响 guest）
        if (w !in 240..7680 || h !in 240..7680) return 0 to 0
        return w to h
    }

    fun canvasText(g: ScreenGeometry): String = if (g.hasCanvas) "${g.canvasW}x${g.canvasH}" else ""

    fun setGeometry(context: Context, g: ScreenGeometry) = prefs(context).edit()
        .putString(KEY_CANVAS, canvasText(g))
        .putInt(KEY_SCALE_PERCENT, g.scalePercent.coerceIn(50, 200))
        .putInt(KEY_OFFSET_X, g.offsetXPercent.coerceIn(-30, 30))
        .putInt(KEY_OFFSET_Y, g.offsetYPercent.coerceIn(-30, 30))
        .apply()

    // ------------------------------------------------------------ 内存 / 核数

    fun totalRamMb(context: Context): Int {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return (info.totalMem / (1024 * 1024)).toInt()
    }

    fun defaultRamMb(totalMb: Int): Int = QemuLauncher.defaultRamFor(totalMb)

    /** 把任意 MB 吸附到档位表里最近的一档（旧版本存过 7 / 10 GB 之类的值）。 */
    fun nearestRam(mb: Int, gunyah: Boolean = false): Int {
        if (gunyah) return GunyahResources.nearestRam(mb)
        val clamped = mb.coerceIn(MIN_RAM_MB, MAX_RAM_MB)
        return RAM_CHOICES.minByOrNull { kotlin.math.abs(it - clamped) } ?: MIN_RAM_MB
    }

    fun ramChoices(context: Context): IntArray = if (GunyahBoot.supported())
        GunyahResources.RAM_CHOICES else RAM_CHOICES

    fun ramMb(context: Context): Int {
        val gunyah = GunyahBoot.supported()
        val saved = prefs(context).getInt(KEY_RAM, 0)
        if (saved > 0) return nearestRam(saved, gunyah)
        return if (gunyah) GunyahResources.BASELINE_RAM_MB else defaultRamMb(totalRamMb(context))
    }

    fun autoCleanMemory(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_CLEAN_MEMORY, DEFAULT_AUTO_CLEAN_MEMORY)

    fun setAutoCleanMemory(context: Context, enabled: Boolean) = prefs(context).edit()
        .putBoolean(KEY_AUTO_CLEAN_MEMORY, enabled).apply()

    fun cpus(context: Context): Int = QemuLauncher.Config.effectiveCpus(
        prefs(context).getInt(KEY_CPUS, MAX_CPUS)
    )

    /** 内存档位文案；超过安全线的档位要明说「实验」，别让用户以为越大越好。 */
    fun ramLabel(mb: Int, gunyah: Boolean = false): String = if (gunyah) {
        "内存  ${mb / 1024} GiB" + if (mb != GunyahResources.BASELINE_RAM_MB) "（实验配置 · 不自动降档）" else ""
    } else {
        "内存  ${mb / 1024} GB" +
            if (mb > QemuLauncher.SAFE_DEFAULT_RAM_MB) "（实验档 · 起不来会自动降档）" else ""
    }

    // ------------------------------------------------------------ 写入

    fun setScaleMode(context: Context, mode: ScaleMode) =
        prefs(context).edit().putString(KEY_SCALE_MODE, mode.id).apply()

    fun setColorQuality(context: Context, quality: ColorQuality) =
        prefs(context).edit().putString(KEY_COLOR_QUALITY, quality.id).apply()

    fun setRamMb(context: Context, mb: Int) = prefs(context).edit()
        .putInt(KEY_RAM, mb.coerceIn(if (GunyahBoot.supported()) GunyahResources.BASELINE_RAM_MB else MIN_RAM_MB,
            MAX_RAM_MB)).apply()

    fun setCpus(context: Context, cpus: Int) = prefs(context).edit()
        .putInt(KEY_CPUS, cpus.coerceIn(1, MAX_CPUS)).apply()

    /** 恢复默认：只清设置项，悬浮球位置这类手势状态不动。 */
    fun reset(context: Context) {
        prefs(context).edit()
            .remove(KEY_SCALE_MODE)
            .remove(KEY_COLOR_QUALITY)
            .remove(KEY_TOUCH_FEEDBACK)
            .remove(KEY_STATUS_PILL)
            .remove(KEY_MULTI_TOUCH)
            .remove(KEY_CAPTURE)
            .remove(KEY_IMMERSIVE)
            .remove(KEY_NETWORK)
            .remove(KEY_TB_MB)
            .remove(KEY_RAM)
            .remove(KEY_CPUS)
            .remove(KEY_AUTO_CLEAN_MEMORY)
            .apply()
    }
}
