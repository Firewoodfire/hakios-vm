package dev.hakios.vm.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import kotlin.math.hypot
import kotlin.math.max

/**
 * 悬浮球 + 一键展开的侧键条。
 *
 * 原来是一条横条贴在画面底部，6 个键常驻，等于永远盖住 iOS 底部一条边；
 * 收起后只剩左下角一个看不见的 44 dp 空 View，用户根本不知道能点。
 * 改成球之后：默认只有一个 52 dp 的圆，点开是竖排按钮，再点收起，球可以拖着走。
 *
 * 布局约定（写死在 XML 里，这个 ViewGroup 只认位置）：
 *   - 第 0 个子 View 是球；
 *   - 第 1..n 个是展开后的按钮，顺序即从上到下的视觉顺序的**逆序**（第一个离球最近）。
 *
 * 它必须占满父容器：拖动要能落到屏幕任何位置。为此它自己**不能消费触摸** ——
 * 空白区域的 onTouchEvent 返回 false，事件会继续传给下层的 VncView，
 * 否则整个 iOS 画面就点不动了。
 */
class FloatingPad @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    private companion object {
        const val ANIM_MS = 190L
        const val SNAP_MS = 160L

        /** 每个按钮比前一个晚出现的比例，做出「依次弹出」的感觉。 */
        const val STAGGER = 0.07f
    }

    private val ballSize = dp(52)
    private val gap = dp(10)
    private val edge = dp(8)

    private var ballLeft = 0
    private var ballTop = 0
    private var placed = false

    private var expanded = false
    private var progress = 0f

    private var expandAnim: ValueAnimator? = null
    private var snapAnim: ValueAnimator? = null

    private var btnW = 0
    private var btnH = 0

    /** 拖动前记录的按下点，用 raw 坐标算位移，容器自己的位置变化不影响。 */
    private var downRawX = 0f
    private var downRawY = 0f
    private var startLeft = 0
    private var startTop = 0
    private var dragging = false

    /**
     * 归一化锚点（0..1），小于 0 表示没设置过。
     * 存比例而不是像素，是为了换分辨率、转屏之后球还在原来的相对位置。
     */
    var anchorX = -1f
    var anchorY = -1f

    val isExpanded: Boolean get() = expanded

    /** 当前球位置的归一化坐标，给界面保存用。 */
    val currentAnchorX: Float
        get() = if (width > ballSize) ballLeft.toFloat() / (width - ballSize) else 0f
    val currentAnchorY: Float
        get() = if (height > ballSize) ballTop.toFloat() / (height - ballSize) else 0f

    private val ball: View get() = getChildAt(0)

    private val keys: List<View>
        get() = (1 until childCount).map { getChildAt(it) }

    init {
        // 关键：容器本身不接收点击，空白处的事件要漏给下面的画面
        isClickable = false
        isFocusable = false
        // 球要画在按钮上面，否则展开时按钮会压住它
        setChildrenDrawingOrderEnabled(true)
    }

    protected override fun getChildDrawingOrder(childCount: Int, i: Int): Int =
        if (i == childCount - 1) 0 else i + 1

    override fun onFinishInflate() {
        super.onFinishInflate()
        if (childCount == 0) return
        ball.setOnTouchListener(BallTouch())
        // TalkBack / 无障碍：球本身没有文字，不给描述的话读屏只会念「按钮」，
        // 双击也不会展开（触摸事件被 BallTouch 吃掉了，走的不是 OnClickListener）。
        ball.contentDescription = "虚拟机控制面板"
        ball.isClickable = true
        ball.accessibilityDelegate = object : AccessibilityDelegate() {
            override fun performAccessibilityAction(
                host: View,
                action: Int,
                args: Bundle?,
            ): Boolean {
                if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                    toggle()
                    return true
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
        // INVISIBLE 而不是 GONE：还要参与布局，只是不显示、也不接收触摸
        keys.forEach { it.visibility = View.INVISIBLE }
    }

    // ------------------------------------------------------------ 展开 / 收起

    fun toggle() = if (expanded) collapse() else expand()

    fun expand(animate: Boolean = true) {
        if (expanded) return
        expanded = true
        keys.forEach { it.visibility = View.VISIBLE }
        if (animate) animateTo(1f) else applyProgress(1f)
    }

    fun collapse(animate: Boolean = true) {
        if (!expanded) return
        expanded = false
        if (animate) animateTo(0f) else {
            applyProgress(0f)
            keys.forEach { it.visibility = View.INVISIBLE }
        }
    }

    private fun animateTo(target: Float) {
        expandAnim?.cancel()
        val a = ValueAnimator.ofFloat(progress, target)
        a.duration = ANIM_MS
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener { applyProgress(it.animatedValue as Float) }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                // 中途被反方向动画 cancel 时，以最新状态为准
                if (!expanded) keys.forEach { it.visibility = View.INVISIBLE }
            }
        })
        expandAnim = a
        a.start()
    }

    /**
     * 把 0..1 的进度落到每个按钮上。
     *
     * 位置是 layout 算好的，动画只动 translation / scale / alpha，
     * 所以不会触发 requestLayout，慢速设备上也只是一帧几个属性。
     */
    private fun applyProgress(p: Float) {
        progress = p
        if (childCount == 0) return

        val bcx = ballLeft + ballSize / 2f
        val bcy = ballTop + ballSize / 2f

        keys.forEachIndexed { i, k ->
            val start = i * STAGGER
            val local = ((p - start) / (1f - start)).coerceIn(0f, 1f)
            k.alpha = local
            k.scaleX = 0.55f + 0.45f * local
            k.scaleY = 0.55f + 0.45f * local
            // 从球心飞出来
            k.translationX = (1f - local) * (bcx - (k.left + k.width / 2f))
            k.translationY = (1f - local) * (bcy - (k.top + k.height / 2f))
        }
        ball.rotation = 90f * p
    }

    // ------------------------------------------------------------ 拖动

    private inner class BallTouch : OnTouchListener {
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startLeft = ballLeft
                    startTop = ballTop
                    dragging = false
                    snapAnim?.cancel()
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (!dragging &&
                        hypot(dx, dy) > ViewConfiguration.get(context).scaledTouchSlop
                    ) {
                        dragging = true
                        if (expanded) collapse()
                    }
                    if (dragging) {
                        ballLeft = (startLeft + dx).toInt()
                        ballTop = (startTop + dy).toInt()
                        clampBall()
                        requestLayout()
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (dragging) snapToEdge() else toggle()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) snapToEdge()
                    return true
                }
            }
            return false
        }
    }

    private fun clampBall() {
        if (width == 0 || height == 0) return
        ballLeft = ballLeft.coerceIn(edge, max(edge, width - ballSize - edge))
        ballTop = ballTop.coerceIn(edge, max(edge, height - ballSize - edge))
    }

    /** 松手后水平吸到最近的一边，球不会悬在画面正中间挡内容。 */
    private fun snapToEdge() {
        val target = if (ballLeft + ballSize / 2f < width / 2f) edge else width - ballSize - edge
        if (target == ballLeft) return

        snapAnim?.cancel()
        val a = ValueAnimator.ofInt(ballLeft, target)
        a.duration = SNAP_MS
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            ballLeft = it.animatedValue as Int
            requestLayout()
        }
        snapAnim = a
        a.start()
    }

    // ------------------------------------------------------------ 布局

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        if (childCount == 0) return

        ball.measure(
            MeasureSpec.makeMeasureSpec(ballSize, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(ballSize, MeasureSpec.EXACTLY),
        )

        // 按钮文字长短不一，先量一遍取最大值，再统一宽度 —— 参差不齐的一列很难看
        var mw = 0
        var mh = 0
        for (k in keys) {
            k.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST),
            )
            mw = max(mw, k.measuredWidth)
            mh = max(mh, k.measuredHeight)
        }
        btnW = max(mw, dp(68))
        btnH = mh

        for (k in keys) {
            k.measure(
                MeasureSpec.makeMeasureSpec(btnW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(btnH, MeasureSpec.EXACTLY),
            )
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (childCount == 0) return

        if (!placed) {
            val x = if (anchorX in 0f..1f) (width - ballSize) * anchorX else Float.NaN
            val y = if (anchorY in 0f..1f) (height - ballSize) * anchorY else Float.NaN
            // 默认停在右下：单手拇指够得到，又不压住 iOS 底部的 Dock
            ballLeft = if (x.isNaN()) width - ballSize - dp(12) else x.toInt()
            ballTop = if (y.isNaN()) height - ballSize - dp(104) else y.toInt()
            placed = true
        }
        clampBall()
        ball.layout(ballLeft, ballTop, ballLeft + ballSize, ballTop + ballSize)

        if (btnW > 0 && btnH > 0) {
            val step = btnH + gap
            val total = step * keys.size - gap
            // 上方够就向上长，不够就往下长 —— 球拖到顶部时不能长到屏幕外面去
            val upward = ballTop - gap - total >= edge
            var y = if (upward) ballTop - gap - btnH else ballTop + ballSize + gap

            // 向下也可能放不下（球在正中间、上下都不够），整体上移兜底
            if (!upward && keys.isNotEmpty()) {
                val lastBottom = y + (keys.size - 1) * step + btnH
                val overflow = lastBottom - (height - edge)
                if (overflow > 0) y -= overflow
                // 整体上移之后还要兜住上边界：屏幕太矮时列会被推到状态栏下面去，
                // 用户看到的是「展开后少了一半按钮」。
                y = max(edge, y)
            }

            // 按钮比球宽：球贴着边时列会超出屏幕，这里把列拉回来。
            // 代价是列中心和球心错开几个 dp，肉眼看不出来，总比右边被裁掉强。
            val x = (ballLeft + ballSize / 2 - btnW / 2)
                .coerceIn(edge, max(edge, width - btnW - edge))

            for (k in keys) {
                k.layout(x, y, x + btnW, y + btnH)
                y += if (upward) -step else step
            }
        }

        // 位置变了，飞行中的动画要按新位置重算位移
        applyProgress(progress)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
