package dev.hakios.vm.vnc

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import dev.hakios.vm.input.DeviceKeys
import dev.hakios.vm.qemu.QmpClient
import dev.hakios.vm.ui.ColorQuality
import dev.hakios.vm.ui.DisplayGeometry
import dev.hakios.vm.ui.ScaleMode
import dev.hakios.vm.ui.ScreenGeometry

/**
 * 画面 + 触摸。
 *
 * 画面来自 VncClient（QEMU 的 -vnc 输出），触摸交给 QmpClient（input-send-event）。
 * 两者分开是有意的：VNC 协议只有单指针，而 QMP 能做绝对坐标和多点，
 * 将来要把双指缩放接上，只需要在这里加事件，不必动传输层。
 */
class VncView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface StatusListener {
        fun onStatus(text: String)
        fun onReady(width: Int, height: Int) {}
    }

    var statusListener: StatusListener? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val dest = RectF()

    /** 画布区：自定义分辨率时画面只画在这里，其余留黑。 */
    private val area = RectF()
    private val bgPaint = Paint().apply { color = Color.BLACK }

    private var frame: Bitmap? = null
    private var fbW = 0
    private var fbH = 0

    private var client: VncClient? = null
    private var thread: Thread? = null

    /** connect() 时重建：内置模式走 127.0.0.1，远程模式指向 Termux 或局域网里的 QEMU。 */
    var qmp = QmpClient()

    /** guest 侧同时追踪的手指数量，与内核驱动的 MAX_FINGERS 一致。 */
    private val MAX_FINGERS = 10

    /**
     * 多点触控。1.2.10 起默认开：包里的内核已按 Linux 多点协议 B 解析
     * `ABS_MT_SLOT` / `TRACKING_ID` / `POSITION_X/Y`（补丁见 docs/patches/）。
     * 设置里仍可关掉，退回 `virtio-tablet` 的单指路径；万一真机上多点表现不对，
     * 关掉即可恢复点击。
     */
    var multiTouch = true
        set(value) {
            if (field == value) return
            // 从多点切到单指：先把 guest 里按着的手指全部抬掉。
            // 否则 iOS 会一直以为有一根手指按在屏幕上，之后所有点击都变成拖拽。
            if (!value) liftAll()
            field = value
        }

    // 单指路径的状态（默认走这条）
    private var singleTouching = false
    private var singleX = 0f
    private var singleY = 0f
    private var singleSentAt = 0L

    private var vncHost = "127.0.0.1"
    private var vncPort = 5900
    private var qmpPort = 4445

    /** 每次重建 VNC 连接加一，用来丢弃旧连接排队中的最后一帧。 */
    private var vncGeneration = 0

    /** 以下三项都能在运行中修改，不需要重启 iOS。 */
    var scaleMode: ScaleMode = ScaleMode.FILL
        set(value) {
            field = value
            invalidate()
        }

    var colorQuality: ColorQuality = ColorQuality.HIGH
        set(value) {
            if (field == value) return
            field = value
            // 像素格式只在 VNC 握手时协商，改色彩需要重连，但不动 QEMU 和 QMP。
            if (client != null) reconnectForPixelFormat()
        }

    /**
     * 显示画布 / 缩放 / 偏移。改完 invalidate 即可，不需要重连，
     * 因为 guest 的帧缓冲没变，变的只是「把它画在哪儿」。
     */
    var geometry: ScreenGeometry = ScreenGeometry.DEFAULT
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var touchFeedback: Boolean = true
        set(value) {
            field = value
            if (!value) dotVisible = false
            invalidate()
        }

    // 触摸状态：每一根按下的手指占 guest 的一个槽位。
    // android 的 pointerId 和 guest 的 slot 不是一回事，两边用下面两张表对上；
    // 抬起就把槽位还回去，否则连续点几十次之后就没有槽位可用了。
    private val slotOf = android.util.SparseIntArray()   // pointerId -> slot
    private val idOf = android.util.SparseIntArray()     // pointerId -> tracking id
    private val freeSlots = ArrayDeque<Int>().apply { for (i in 0 until MAX_FINGERS) addLast(i) }
    private var nextId = 1
    private var lastSentAt = 0L

    // 手指落点：画一个圈，让「App 到底有没有收到触摸」一眼可见。
    // guest 慢的时候这就是唯一能区分「没收到」和「收到了但排队」的东西。
    private var dotX = 0f
    private var dotY = 0f
    private var dotVisible = false
    private fun dp(v: Int): Float = v * resources.displayMetrics.density

    // 半径和线宽都按 dp 算：写死像素在高密度屏上几乎看不见，
    // 而这个圈存在的意义就是「让用户一眼看出 App 收到触摸了」。
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(2)
    }

    // ------------------------------------------------------------ 连接

    fun connect(host: String = "127.0.0.1", vncPort: Int = 5900, qmpPort: Int = 4445) {
        vncHost = host
        this.vncPort = vncPort
        this.qmpPort = qmpPort

        startVncClient()
        runCatching { qmp.close() }
        qmp = QmpClient(host = host, port = qmpPort)

        // QMP 要等 QEMU 起来才可用。QmpClient 每次发事件前都会惰性重连（永不放弃、失败节流），
        // 这里只先探一次，顺便把连接状态写进运行日志——用户导出日志时就能看出触摸通没通。
        qmp.onState = { ok ->
            post {
                statusListener?.onStatus(if (ok) "触摸已就绪" else "触摸：等待 QEMU")
                dev.hakios.vm.VmState.log(
                    if (ok) "qmp: 触摸通道已连接（127.0.0.1:$qmpPort）"
                    else "qmp: 触摸通道没连上，点屏幕会自动重连"
                )
            }
        }
        qmp.connect()
    }

    /** 新建 VNC 连接。改色彩深度也走这里，QMP/触摸通道保持不动。 */
    private fun startVncClient() {
        // 先抬手指再清表：旧连接上的手指若不显式抬起，guest 会认为它一直按着。
        liftAll()
        resetFingers()
        client?.disconnect()
        thread?.interrupt()
        val generation = ++vncGeneration
        val c = VncClient(
            host = vncHost,
            port = vncPort,
            quality = colorQuality,
            listener = object : VncClient.Listener {
                override fun onReady(width: Int, height: Int) {
                    post {
                        fbW = width
                        fbH = height
                        statusListener?.onReady(width, height)
                        statusListener?.onStatus("已连接 ${width}x$height")
                    }
                }

                override fun onFramebuffer(bitmap: Bitmap, width: Int, height: Int) {
                    post {
                        // 旧连接的最后一条回调可能已经排在主线程队列里，不能盖到新连接的画面上。
                        if (generation != vncGeneration) return@post
                        frame = bitmap
                        fbW = width
                        fbH = height
                        invalidate()
                    }
                }

                override fun onError(message: String) {
                    post { statusListener?.onStatus("画面中断：$message，重试中…") }
                }
            },
        )
        client = c
        thread = Thread({
            statusListener?.let { post { it.onStatus("连接画面 :$vncPort …") } }
            c.run()
        }, "vnc-view").apply { isDaemon = true; start() }
    }

    private fun reconnectForPixelFormat() {
        statusListener?.onStatus(if (colorQuality == ColorQuality.ECO) "切换为 16 位省资源画质…" else "切换为 32 位高画质…")
        startVncClient()
    }

    fun disconnect() {
        // 必须在 qmp.close() 之前抬手指：关了通道就再也发不出去，
        // guest 里会留下按着不放的手指，下次连上直接是「拖拽态」。
        liftAll()
        client?.disconnect()
        client = null
        thread?.interrupt()
        thread = null
        qmp.close()
    }

    override fun onDetachedFromWindow() {
        // 兜底：Activity 被销毁/重建时 View 不一定收到显式 disconnect()，
        // 这里不关就会留着一条 VNC 线程 + 一个 QMP socket，旧实例还在抢画面。
        runCatching { disconnect() }
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------ 绘制

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val bmp = frame ?: return
        if (bmp.isRecycled) return

        // guest 原生为 1125x2436（19.5:9）。这里同时算两块矩形：
        //   area —— 画布区（自定义分辨率时比屏幕小，其余留黑）
        //   dest —— 画面实际落点（适配模式 + 手动缩放/偏移后的结果）
        // 触摸换算用的是 dest，所以任何模式/偏移下点击都不会偏。
        val r = DisplayGeometry.destRects(
            width, height, bmp.width, bmp.height, scaleMode, geometry,
        )
        if (r[2] <= r[0] || r[3] <= r[1]) return
        dest.set(r[0], r[1], r[2], r[3])
        area.set(r[4], r[5], r[6], r[7])

        // 画面可能大于画布（铺满 / 放大），必须裁到画布内，
        // 否则会比「完整显示」多出一块，看起来像是画布设置没生效。
        val needClip = !area.isEmpty && (dest.left < area.left || dest.top < area.top ||
            dest.right > area.right || dest.bottom > area.bottom)
        if (needClip) {
            val save = canvas.save()
            canvas.clipRect(area)
            canvas.drawBitmap(bmp, null, dest, paint)
            canvas.restoreToCount(save)
        } else {
            canvas.drawBitmap(bmp, null, dest, paint)
        }

        if (dotVisible && touchFeedback) canvas.drawCircle(dotX, dotY, dp(16), dotPaint)
    }

    // ------------------------------------------------------------ 触摸

    /** 屏幕坐标 → guest 归一化坐标。返回 null 表示点在黑边上。 */
    private fun mapToGuest(x: Float, y: Float): Pair<Float, Float>? {
        if (fbW == 0 || fbH == 0) return null
        if (dest.isEmpty) return null
        if (x < dest.left || x > dest.right || y < dest.top || y > dest.bottom) return null
        val nx = (x - dest.left) / dest.width()
        val ny = (y - dest.top) / dest.height()
        return nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
    }

    /**
     * 按下时用：点在黑边上也夹到最近的边缘。
     *
     * 多点路径里槽位是按 DOWN 分配的，如果 DOWN 落在黑边上直接丢弃，
     * 这根手指后面的 MOVE 就永远找不到槽位 —— 用户看到的是「一根手指完全失效」。
     * 夹到边缘至少能点到它本来想点的方向。
     */
    private fun mapToGuestClamped(x: Float, y: Float): Pair<Float, Float>? {
        if (fbW == 0 || fbH == 0) return null
        if (dest.isEmpty) return null
        val nx = ((x - dest.left) / dest.width()).coerceIn(0f, 1f)
        val ny = ((y - dest.top) / dest.height()).coerceIn(0f, 1f)
        return nx to ny
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 先更新落点提示：即便这一点落在黑边上、不往 guest 发，也要让手指有反馈。
        // 多点时只画第一根，画十个圈反而看不清哪根是哪根。
        if (touchFeedback) when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE -> {
                dotX = event.x
                dotY = event.y
                dotVisible = true
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                dotVisible = event.pointerCount > 1
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dotVisible = false
                invalidate()
            }
        }

        if (!multiTouch) {
            singleTouch(event)
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                val p = mapToGuestClamped(event.getX(i), event.getY(i)) ?: return true
                val pid = event.getPointerId(i)
                if (slotOf.get(pid, -1) >= 0) return true        // 已经按着，重复的下发忽略
                val slot = freeSlots.removeFirstOrNull() ?: return true
                // tracking id 只要在下一次按下时不同即可；到顶就回绕，别溢出成负数
                if (nextId >= 0x4000) nextId = 1
                val id = nextId++
                slotOf.put(pid, slot)
                idOf.put(pid, id)
                qmp.fingerDown(QmpClient.Finger(slot, id, p.first, p.second))
                if (event.actionMasked == MotionEvent.ACTION_DOWN) performClick()
            }

            MotionEvent.ACTION_MOVE -> {
                if (slotOf.size() == 0) return true
                // 限流：guest 在 TCG 下每帧要好几秒，发太密只会在 QMP 里堆成山，
                // 后面真正的点击全被这些历史坐标淹掉。45 ms 已经远细于 guest 的反应。
                // 注意别在 DOWN 时重置这个时间戳：那样「按下 → 立刻移动」会被一起吞掉，
                // 拖拽的第一段永远是跳变的。
                val now = System.currentTimeMillis()
                if (now - lastSentAt < 45) return true

                val fingers = ArrayList<QmpClient.Finger>(event.pointerCount)
                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    val slot = slotOf.get(pid, -1)
                    if (slot < 0) continue
                    val p = mapToGuest(event.getX(i), event.getY(i)) ?: continue
                    fingers += QmpClient.Finger(slot, idOf.get(pid, 0), p.first, p.second)
                }
                if (fingers.isEmpty()) return true
                lastSentAt = now
                qmp.fingersMove(fingers)
            }

            MotionEvent.ACTION_POINTER_UP -> lift(event.getPointerId(event.actionIndex))

            MotionEvent.ACTION_UP -> lift(event.getPointerId(event.actionIndex))

            MotionEvent.ACTION_CANCEL -> {
                // 手势被系统收走（来电话、切后台）：把每根手指都显式抬起来，
                // 漏一根就会让 guest 以为它一直按着，之后所有点击都变成拖拽
                liftAll()
            }
        }
        return true
    }

    /** 单指：virtio-tablet 的绝对坐标 + 左键，和 1.2.9 之前完全一样。 */
    private fun singleTouch(event: MotionEvent) {
        val action = event.actionMasked
        // UP / CANCEL 必须先处理：旧实现在函数开头就 mapToGuest，手指滑到黑边上再抬起，
        // 就永远发不出那一次「松开」，guest 会一直按着 —— 之后所有点击变拖拽。
        when (action) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!singleTouching) return
                singleTouching = false
                qmp.touch(singleX, singleY, false)
                return
            }
        }

        val p = mapToGuest(event.x, event.y) ?: return
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                singleTouching = true
                singleX = p.first
                singleY = p.second
                singleSentAt = System.currentTimeMillis()
                qmp.touch(p.first, p.second, true)
                performClick()
            }

            MotionEvent.ACTION_MOVE -> {
                if (!singleTouching) return
                // 限流：guest 在 TCG 下每帧要好几秒，发太密只会在 QMP 里堆成山
                val now = System.currentTimeMillis()
                if (now - singleSentAt < 50) return
                singleSentAt = now
                singleX = p.first
                singleY = p.second
                qmp.touch(p.first, p.second, true)
            }
        }
    }

    /** 一根手指离开：告诉 guest 这个槽位空了，再把槽位还回去。 */
    private fun lift(pid: Int) {
        val slot = slotOf.get(pid, -1)
        if (slot < 0) return
        qmp.fingerUp(QmpClient.Finger(slot, idOf.get(pid, 0), 0f, 0f))
        slotOf.delete(pid)
        idOf.delete(pid)
        freeSlots.addLast(slot)
    }

    /** 把所有按着的手指逐根抬起（槽位表由 lift 自己回收）。 */
    private fun liftAll() {
        while (slotOf.size() > 0) lift(slotOf.keyAt(0))
    }

    /** 连接重建时清空：旧连接上的手指不会在新连接上抬起。 */
    private fun resetFingers() {
        slotOf.clear()
        idOf.clear()
        freeSlots.clear()
        for (i in 0 until MAX_FINGERS) freeSlots.addLast(i)
        nextId = 1
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // ------------------------------------------------------------ 按键

    // HakiOS 内核把这些字母键解释成设备按键，与项目自带 qemu/touch.py 的映射一致
    fun pressPower() = qmp.pressKey(DeviceKeys.Q_POWER)
    fun pressHome() = qmp.pressKey(DeviceKeys.Q_HOME)
    fun pressVolumeUp() = qmp.pressKey(DeviceKeys.Q_VOL_UP)
    fun pressVolumeDown() = qmp.pressKey(DeviceKeys.Q_VOL_DOWN)

    /** 按下并保持（真机音量键要能按住，不能只会点一下）。 */
    fun keyDown(qcode: String) = qmp.key(qcode, true)

    /** 抬起，与 [keyDown] 配对。 */
    fun keyUp(qcode: String) = qmp.key(qcode, false)

    /** 一次完整的点按。 */
    fun pressKey(qcode: String) = qmp.pressKey(qcode)
}
