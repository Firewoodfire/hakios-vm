package dev.hakios.vm.ui

/** iOS 画面的适配方式。只改变安卓端的显示区域，不改变 guest 的帧缓冲。 */
enum class ScaleMode(val id: String) {
    /**
     * 智能适配（默认）：比例接近就铺满，差得多就完整显示。
     *
     * 为什么需要这一档：刚引导时 ramfb 是 1136×2048（比手机屏宽得多），
     * 而 iOS 起来后是 1125×2436。统一「铺满」会在引导期裁掉上下两成，
     * 统一「完整显示」又会在正常使用时留下两条黑边。按比例自动选，
     * 才不会出现「有时候显示不全、有时候黑边」。
     */
    SMART("smart"),

    /** 等比铺满，比例不一致时裁掉少量边缘。 */
    FILL("fill"),

    /** 等比完整显示，比例不一致时保留黑边。 */
    FIT("fit");

    companion object {
        fun fromId(id: String?): ScaleMode = entries.firstOrNull { it.id == id } ?: SMART
    }
}

/**
 * VNC 传输像素格式。
 *
 * 这不是 iOS 内部渲染精度：guest 始终按原生分辨率工作。ECO 把每个像素从 4 字节
 * 降为 2 字节，原始画面传输量减半，代价是红蓝各 5 位、绿色 6 位，渐变更明显。
 */
enum class ColorQuality(val id: String, val bitsPerPixel: Int) {
    HIGH("high", 32),
    ECO("eco", 16);

    companion object {
        fun fromId(id: String?): ColorQuality = entries.firstOrNull { it.id == id } ?: HIGH
    }
}

/**
 * 显示画布的手动微调。
 *
 * guest 的分辨率写死在 iOS 的 WindowServer 里（1125×2436），QEMU 的 ramfb
 * 只是跟着 guest 走，命令行上没有任何能改它的参数 —— 所以「分辨率」在 App 侧
 * 能真正控制的是**画布**：把 guest 画面按指定宽高比与缩放放进来。
 *
 * 这不是假选项：改画布会真实改变画面占比、黑边位置和触摸映射，
 * 用来解决「上下被刘海挡住」「左右留白太多」这类具体问题。
 *
 * @param canvasW 画布宽（像素），0 表示跟随 guest 原生尺寸
 * @param canvasH 画布高（像素），0 表示跟随 guest 原生尺寸
 * @param scalePercent 在适配结果之上再缩放，50..200
 * @param offsetXPercent 水平偏移（占屏幕宽度的百分比），-30..30
 * @param offsetYPercent 垂直偏移（占屏幕高度的百分比），-30..30
 */
data class ScreenGeometry(
    val canvasW: Int = 0,
    val canvasH: Int = 0,
    val scalePercent: Int = 100,
    val offsetXPercent: Int = 0,
    val offsetYPercent: Int = 0,
) {
    val hasCanvas: Boolean get() = canvasW > 0 && canvasH > 0

    /** 画布宽高比；没有自定义画布时返回 0。 */
    val aspect: Float get() = if (hasCanvas) canvasW.toFloat() / canvasH else 0f

    companion object {
        val DEFAULT = ScreenGeometry()
    }
}

/** 画面缩放换算。单独拎出来，保证绘制、触摸和单测用的是同一套公式。 */
object DisplayGeometry {

    private const val SMART_TOLERANCE = 0.97f

    /** 返回等比缩放系数；参数不合法时返回 0，由调用方直接跳过这一帧。 */
    fun scaleFactor(mode: ScaleMode, viewW: Int, viewH: Int, frameW: Int, frameH: Int): Float {
        if (viewW <= 0 || viewH <= 0 || frameW <= 0 || frameH <= 0) return 0f
        return fitScale(mode, viewW.toFloat(), viewH.toFloat(), frameW, frameH)
    }

    private fun fitScale(mode: ScaleMode, areaW: Float, areaH: Float, frameW: Int, frameH: Int): Float {
        val sx = areaW / frameW
        val sy = areaH / frameH
        return when (mode) {
            ScaleMode.FILL -> maxOf(sx, sy)
            ScaleMode.FIT -> minOf(sx, sy)
            ScaleMode.SMART -> {
                // 铺满会裁掉 min/max 那部分内容；差 3% 以内看不出来，超过就退成完整显示。
                val ratio = minOf(sx, sy) / maxOf(sx, sy)
                if (ratio >= SMART_TOLERANCE) maxOf(sx, sy) else minOf(sx, sy)
            }
        }
    }

    /**
     * 计算两块矩形：画布区（[4..8)，裁剪与留黑边用）和画面区（[0..4)，绘制与触摸用）。
     *
     * 返回 8 个 float，避免在纯 JVM 单测里依赖 `android.graphics.RectF`：
     * `[left, top, right, bottom, areaLeft, areaTop, areaRight, areaBottom]`。
     * 参数不合法时全部返回 0。
     */
    fun destRects(
        viewW: Int,
        viewH: Int,
        frameW: Int,
        frameH: Int,
        mode: ScaleMode,
        geometry: ScreenGeometry = ScreenGeometry.DEFAULT,
    ): FloatArray {
        val empty = FloatArray(8)
        if (viewW <= 0 || viewH <= 0 || frameW <= 0 || frameH <= 0) return empty

        // 1) 画布区：自定义宽高比时按 contain 放进屏幕，余下留黑
        var areaW = viewW.toFloat()
        var areaH = viewH.toFloat()
        if (geometry.hasCanvas) {
            val a = geometry.canvasW.toFloat() / geometry.canvasH
            val viewA = viewW.toFloat() / viewH
            if (viewA > a) {
                areaH = viewH.toFloat()
                areaW = areaH * a
            } else {
                areaW = viewW.toFloat()
                areaH = areaW / a
            }
        }
        val areaLeft = (viewW - areaW) / 2f
        val areaTop = (viewH - areaH) / 2f

        // 2) 画面区：在画布区内适配，再叠加手动缩放与偏移
        val base = fitScale(mode, areaW, areaH, frameW, frameH)
        if (base <= 0f) return empty
        val scale = base * (geometry.scalePercent.coerceIn(50, 200) / 100f)
        val w = frameW * scale
        val h = frameH * scale
        val dx = viewW * (geometry.offsetXPercent.coerceIn(-30, 30) / 100f)
        val dy = viewH * (geometry.offsetYPercent.coerceIn(-30, 30) / 100f)
        val left = areaLeft + (areaW - w) / 2f + dx
        val top = areaTop + (areaH - h) / 2f + dy

        return floatArrayOf(left, top, left + w, top + h, areaLeft, areaTop, areaLeft + areaW, areaTop + areaH)
    }
}
