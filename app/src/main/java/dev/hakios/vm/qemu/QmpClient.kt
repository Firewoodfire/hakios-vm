package dev.hakios.vm.qemu

import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * QEMU Machine Protocol 的最小客户端。
 *
 * 只做一件事：把触摸/按键事件注入 guest。
 * 选 QMP 而不是 VNC 的 PointerEvent，是因为：
 *  - virtio-tablet 是绝对定位设备，QMP 的 abs 事件能直接映射到屏幕坐标；
 *  - 想加多点触控时，QMP 可以一次发多个 abs 事件，VNC 协议做不到。
 *
 * abs 轴取值范围是 QEMU 的 INPUT_EVENT_ABS_MIN..MAX，即 0..0x7FFF。
 *
 * 所有网络操作都跑在自己的 io 线程上，对外方法一律立即返回。
 * 这一点不是洁癖：onTouchEvent 在 UI 线程被调用，而 targetSdk >= 11 之后
 * 主线程碰 Socket 会抛 NetworkOnMainThreadException —— 抛出来被下面的 catch
 * 吞掉，表现就是「点屏幕完全没反应」，一句日志都没有。
 * 同一类问题还有第二个：QEMU 冷启动要摊镜像、建内存，QMP 往往十几秒后才监听，
 * 早先的重试线程只试 20 次就放弃，之后再也没有重连路径。
 * 现在改成「每次操作前惰性重连，永不放弃，失败后节流」。
 */
class QmpClient(
    private val host: String = "127.0.0.1",
    private val port: Int = 4445,
) {

    private companion object {
        const val TAG = "QmpClient"
        const val ABS_MAX = 0x7FFF
        const val RETRY_GAP_MS = 700L
    }

    /** 连接状态变化回调。回调在 io 线程，调用方自行切线程。 */
    @Volatile
    var onState: ((Boolean) -> Unit)? = null

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "qmp-io").apply { isDaemon = true }
    }

    private var socket: Socket? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null
    private val lastTryAt = AtomicLong(0)

    @Volatile
    var connected = false
        private set

    /** 让 io 线程去连，立即返回。 */
    fun connect() {
        submit { ensure() }
    }

    // ------------------------------------------------------------ 触摸

    /**
     * 绝对坐标触摸。[nx]/[ny] 是 0..1 的归一化屏幕坐标。
     * [down] 为 true 表示按下，false 表示抬起。
     */
    fun touch(nx: Float, ny: Float, down: Boolean) {
        val ax = (nx.coerceIn(0f, 1f) * ABS_MAX).toInt()
        val ay = (ny.coerceIn(0f, 1f) * ABS_MAX).toInt()
        submit {
            if (!ensure()) return@submit
            val events = if (down) {
                """[{"type":"abs","data":{"axis":"x","value":$ax}},""" +
                    """{"type":"abs","data":{"axis":"y","value":$ay}},""" +
                    """{"type":"btn","data":{"down":true,"button":"left"}}]"""
            } else {
                """[{"type":"btn","data":{"down":false,"button":"left"}}]"""
            }
            val r = call("""{"execute":"input-send-event","arguments":{"events":$events}}""")
            if (r == null || !r.contains("\"return\"")) Log.w(TAG, "input-send-event: $r")
        }
    }

    // ------------------------------------------------------------ 多点

    /**
     * 一根手指。`slot` 是 guest 侧的槽位（0..9），`id` 是 tracking id：
     * 同一个 id 从按下到抬起代表同一根手指，换手指必须换 id，
     * 否则驱动会把它当成「同一根手指跳了个位置」，画出中间那条线。
     */
    data class Finger(val slot: Int, val id: Int, val x: Float, val y: Float)

    private fun mtt(type: String, slot: Int, id: Int, axis: String = "x", value: Int = 0) =
        """{"type":"mtt","data":{"type":"$type","slot":$slot,""" +
            """"tracking-id":$id,"axis":"$axis","value":$value}}"""

    private fun ax(nx: Float) = (nx.coerceIn(0f, 1f) * ABS_MAX).toInt()

    /**
     * 一根手指落下。
     *
     * 先 `begin`（QEMU 发 ABS_MT_SLOT + TRACKING_ID），再两个 `data` 送坐标。
     * 每次 QMP 调用的末尾 QEMU 会自动补一个 SYN_REPORT，所以一帧只能有一次调用 ——
     * 多根手指必须拼在同一个 events 数组里，分开调会把一帧拆成几帧。
     */
    fun fingerDown(f: Finger) {
        val events = mtt("begin", f.slot, f.id) +
            "," + mtt("data", f.slot, f.id, "x", ax(f.x)) +
            "," + mtt("data", f.slot, f.id, "y", ax(f.y))
        submit {
            if (!ensure()) return@submit
            val r = call("""{"execute":"input-send-event","arguments":{"events":[$events]}}""")
            if (r == null || !r.contains("\"return\"")) Log.w(TAG, "mt down: $r")
        }
    }

    /**
     * 这一帧所有手指的新位置，一次发完。
     *
     * 每根手指前面都补一个 `update`：QEMU 只在非 `data` 的事件里发 ABS_MT_SLOT，
     * 不加的话第二根手指的坐标会被算到第一根的槽位上。
     */
    fun fingersMove(fingers: List<Finger>) {
        if (fingers.isEmpty()) return
        val sb = StringBuilder()
        for (f in fingers) {
            if (sb.isNotEmpty()) sb.append(',')
            sb.append(mtt("update", f.slot, f.id))
            sb.append(',').append(mtt("data", f.slot, f.id, "x", ax(f.x)))
            sb.append(',').append(mtt("data", f.slot, f.id, "y", ax(f.y)))
        }
        val events = sb.toString()
        submit {
            if (!ensure()) return@submit
            val r = call("""{"execute":"input-send-event","arguments":{"events":[$events]}}""")
            if (r == null || !r.contains("\"return\"")) Log.w(TAG, "mt move: $r")
        }
    }

    /** 一根手指抬起。`end` 带 -1 的 tracking id，驱动据此认为该槽位空了。 */
    fun fingerUp(f: Finger) {
        val events = mtt("end", f.slot, -1)
        submit {
            if (!ensure()) return@submit
            call("""{"execute":"input-send-event","arguments":{"events":[$events]}}""")
        }
    }

    /** 一次完整的点按（按下 + 抬起）。 */
    fun tap(nx: Float, ny: Float) {
        touch(nx, ny, true)
        touch(nx, ny, false)
    }

    /** 按下并保持，用于拖拽。 */
    fun down(nx: Float, ny: Float) = touch(nx, ny, true)

    /** 抬起。 */
    fun up() = touch(0f, 0f, false)

    // ------------------------------------------------------------ 按键

    /**
     * 按键。[qcode] 是 QEMU 的 QKeyCode 名称（字符串），不是 Linux 扫描码。
     *
     * HakiOS 内核把键盘上的 L / H / ↑ / ↓ 分别当作电源锁、Home、音量加减，
     * 所以这里传的也是这四个字母键——和项目自己的 qemu/touch.py 完全一致：
     *   KEYS = {'lock':'l', 'home':'h', 'volup':'up', 'voldown':'down'}
     */
    fun key(qcode: String, down: Boolean) {
        submit {
            if (!ensure()) return@submit
            val json = """{"execute":"input-send-event","arguments":{"events":[""" +
                """{"type":"key","data":{"down":$down,"key":{"type":"qcode","data":"$qcode"}}}]}}"""
            call(json)
        }
    }

    fun pressKey(qcode: String) {
        key(qcode, true)
        key(qcode, false)
    }

    /** 优雅关机（QEMU 会向 guest 发 ACPI powerdown，XNU 上多半没反应，兜底用 kill）。 */
    fun quit() {
        submit { call("""{"execute":"quit"}""") }
    }

    fun close() {
        submit { closeQuietly() }
        runCatching { io.shutdown() }
    }

    // ------------------------------------------------------------ 内部

    private fun submit(task: () -> Unit) {
        try {
            io.execute { runCatching(task) }
        } catch (e: Exception) {
            // executor 已关闭（close 之后又来了一次触摸），忽略即可
        }
    }

    /** 只在 io 线程上调用。连不上就返回 false，不抛异常、不等 UI。 */
    private fun ensure(): Boolean {
        if (connected) return true
        val now = System.currentTimeMillis()
        val last = lastTryAt.get()
        if (last != 0L && now - last < RETRY_GAP_MS) return false
        lastTryAt.set(now)

        closeQuietly()
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 1200)
            socket = s
            reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))

            // 服务端先发 greeting
            val greeting = reader?.readLine()
            if (greeting == null || !greeting.contains("\"QMP\"")) {
                Log.w(TAG, "unexpected greeting: $greeting")
                closeQuietly()
                return false
            }

            val reply = call("""{"execute":"qmp_capabilities"}""")
            connected = reply != null && reply.contains("\"return\"")
            if (!connected) {
                Log.w(TAG, "qmp_capabilities failed: $reply")
                closeQuietly()
            } else {
                Log.i(TAG, "QMP 已连接 $host:$port")
            }
            onState?.invoke(connected)
            connected
        } catch (e: Exception) {
            // 连不上是常态（QEMU 还没起），不刷日志
            closeQuietly()
            false
        }
    }

    /**
     * 发送一个事件列表，返回服务端的一行回复。
     * 只在 io 线程上使用，所以不需要额外加锁；QEMU 会插入异步 event，这里跳过它们。
     */
    private fun call(json: String): String? {
        val w = writer ?: return null
        val r = reader ?: return null
        return try {
            w.write(json)
            w.write("\n")
            w.flush()

            var guard = 0
            while (guard++ < 64) {
                val line = r.readLine() ?: return null
                if (line.contains("\"return\"") || line.contains("\"error\"")) return line
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "call failed: ${e.message}")
            closeQuietly()
            null
        }
    }

    private fun closeQuietly() {
        connected = false
        runCatching { socket?.close() }
        socket = null
        reader = null
        writer = null
    }
}
