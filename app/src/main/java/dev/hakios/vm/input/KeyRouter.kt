package dev.hakios.vm.input

/** 一条要发给 guest（或 App 自己处理）的动作。 */
sealed interface KeyOut {
    /** 按下并保持。 */
    data class Down(val qcode: String) : KeyOut

    /** 抬起。 */
    data class Up(val qcode: String) : KeyOut

    /** 完整点按（按下 + 抬起）。 */
    data class Tap(val qcode: String) : KeyOut

    /** 不发给 guest，App 自己处理。 */
    data class App(val action: AppAction) : KeyOut
}

enum class AppAction {
    /** 显示 / 收起浮动控制条。 */
    TOGGLE_BAR,
}

/**
 * 真机按键的状态机。
 *
 * 只处理「怎么把物理事件翻译成 guest 事件」，不碰 KeyEvent、不碰 Socket，
 * 因此可以拿假时间在纯 JVM 里把边界情况全跑一遍。
 *
 * 三条规则：
 *  1. 单个音量键延迟 [chordWindowMs] 再发 —— 给「音量 + 与 − 同时按 = 锁屏」留判定窗口。
 *  2. 返回键按下时不动作，抬起时才算 Home；按住超过 [backHoldMs] 改成切控制条。
 *  3. 每个 Down 都必须有配对的 Up，否则 guest 会以为键一直卡着。
 */
class KeyRouter(
    private val chordWindowMs: Long = DeviceKeys.CHORD_WINDOW_MS,
    private val backHoldMs: Long = DeviceKeys.BACK_HOLD_MS,
) {

    /** 物理上正按着的键。 */
    private val held = LinkedHashSet<Int>()

    /** 已经向 guest 发过 Down、还欠一个 Up 的键。 */
    private val sent = HashSet<Int>()

    /** 处在组合判定窗口里的音量键。 */
    private var volPending: Int? = null
    private var volPendingAt = 0L

    /** 组合已经触发，等两根手指都抬起来再解除抑制。 */
    private var chordFired = false

    private var backAt = 0L
    private var backFired = false

    fun down(code: Int, now: Long): List<KeyOut> {
        if (!DeviceKeys.handled(code)) return emptyList()
        if (code in held) return emptyList() // 系统补发的 repeat，交给 repeat()
        held += code

        if (DeviceKeys.isVolume(code)) {
            val other = if (code == DeviceKeys.VOLUME_UP) DeviceKeys.VOLUME_DOWN else DeviceKeys.VOLUME_UP
            if (other in held) return fireChord()
            volPending = code
            volPendingAt = now
            return emptyList()
        }

        if (code == DeviceKeys.BACK) {
            backAt = now
            backFired = false
            return emptyList()
        }

        sent += code
        return listOf(KeyOut.Down(DeviceKeys.qcodeOf(code)!!))
    }

    /** 长按产生的 repeat。只有「已经落下去的音量键」才用它补一格。 */
    fun repeat(code: Int, now: Long): List<KeyOut> {
        if (!DeviceKeys.isVolume(code)) return emptyList()
        // 已经发过 Down、又被重复触发：先当作一次独立点按（Down+Up），
        // guest 那边的状态最终是「抬起」，所以随后的真 Up 不再发事件。
        if (sent.remove(code)) return listOf(KeyOut.Tap(DeviceKeys.qcodeOf(code)!!))
        return emptyList()
    }

    fun up(code: Int, now: Long): List<KeyOut> {
        if (code !in held) return emptyList()
        held -= code

        if (DeviceKeys.isVolume(code)) {
            if (chordFired) {
                if (held.none { DeviceKeys.isVolume(it) }) chordFired = false
                return emptyList()
            }
            if (volPending == code) {
                // 窗口内就松手：这是一次普通点按
                volPending = null
                return listOf(KeyOut.Tap(DeviceKeys.qcodeOf(code)!!))
            }
            if (sent.remove(code)) return listOf(KeyOut.Up(DeviceKeys.qcodeOf(code)!!))
            return emptyList()
        }

        if (code == DeviceKeys.BACK) {
            val wasLong = backFired
            backFired = false
            return if (wasLong) emptyList() else listOf(KeyOut.Tap(DeviceKeys.Q_HOME))
        }

        if (sent.remove(code)) return listOf(KeyOut.Up(DeviceKeys.qcodeOf(code)!!))
        return emptyList()
    }

    /**
     * 定时器回调：把到期的延迟动作放出去。
     * 调用方应在每次 down/up/repeat 之后按 [timeUntilNext] 设一次定时器。
     */
    fun flush(now: Long): List<KeyOut> {
        val outs = ArrayList<KeyOut>(2)

        val p = volPending
        if (p != null && now - volPendingAt >= chordWindowMs) {
            volPending = null
            sent += p
            outs += KeyOut.Down(DeviceKeys.qcodeOf(p)!!)
        }

        if (!backFired && DeviceKeys.BACK in held && now - backAt >= backHoldMs) {
            backFired = true
            outs += KeyOut.App(AppAction.TOGGLE_BAR)
        }
        return outs
    }

    /** 距离下一个到期动作还有多少毫秒；null 表示没有等待中的动作。 */
    fun timeUntilNext(now: Long): Long? {
        var best: Long? = null

        volPending?.let {
            best = (chordWindowMs - (now - volPendingAt)).coerceAtLeast(0L)
        }
        if (!backFired && DeviceKeys.BACK in held) {
            val d = (backHoldMs - (now - backAt)).coerceAtLeast(0L)
            best = if (best == null) d else minOf(best!!, d)
        }
        return best
    }

    /** 界面切走 / 连接重建时清空，避免把上一次的按下状态带到下一次。 */
    fun reset() {
        held.clear()
        sent.clear()
        volPending = null
        chordFired = false
        backFired = false
    }

    /**
     * 把还按着的键全部松开再清状态。
     *
     * 关闭「接管侧键」或停掉虚拟机时必须走这个，不能只 [reset]：
     * guest 那边只认 Down/Up，凭空丢掉一个 Up，iOS 会以为键一直按着。
     */
    fun releaseAll(): List<KeyOut> {
        val outs = ArrayList<KeyOut>(sent.size)
        for (c in sent) DeviceKeys.qcodeOf(c)?.let { outs += KeyOut.Up(it) }
        reset()
        return outs
    }

    /**
     * 组合成立：锁屏。
     *
     * 窗口内还没落下去的那个音量键直接作废；万一另一个已经落下去（按得很慢、
     * 超过窗口才凑齐），就先补一个 Up 再发电源，保证 guest 不会卡住一个音量键。
     */
    private fun fireChord(): List<KeyOut> {
        val outs = ArrayList<KeyOut>(3)
        volPending = null
        for (c in sent.toList()) {
            if (DeviceKeys.isVolume(c)) {
                sent -= c
                outs += KeyOut.Up(DeviceKeys.qcodeOf(c)!!)
            }
        }
        chordFired = true
        outs += KeyOut.Tap(DeviceKeys.Q_POWER)
        return outs
    }
}
