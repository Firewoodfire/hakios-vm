package dev.hakios.vm.input

/**
 * 真机侧键 → guest 按键的映射表。
 *
 * 这里刻意不 import `android.view.KeyEvent`：数值与 KeyEvent 常量一一对应，
 * 写成裸常量就能在纯 JVM 单测里跑状态机，不必拉 Robolectric 起一个 Activity。
 *
 * guest 那一端的语义来自 HakiOS 内核自带的键盘驱动：它把字母键拆成了设备按键，
 * 与项目原版 `qemu/touch.py` 的映射完全一致：
 *
 *     l → 电源 / 锁屏      h → Home      up → 音量 +      down → 音量 −
 *
 * 也就是说 App 不需要发明协议，只要把真机的物理动作翻译成这四个 qcode。
 */
object DeviceKeys {

    // ---- 与 android.view.KeyEvent 常量同值 ----
    const val VOLUME_UP = 24
    const val VOLUME_DOWN = 25
    const val POWER = 26
    const val BACK = 4
    const val MENU = 82
    const val HEADSETHOOK = 79
    const val CAMERA = 27

    // ---- guest 侧 qcode ----
    const val Q_POWER = "l"
    const val Q_HOME = "h"
    const val Q_VOL_UP = "up"
    const val Q_VOL_DOWN = "down"

    /**
     * 组合键的确认窗口。
     *
     * 音量 + 和音量 − 挨着，想按「锁屏」必然会先按到其中一个。所以单个音量键按下后
     * 不立刻发给 guest，等 160 ms：这段窗口内另一个也按下，就当作组合，一格音量都不漏；
     * 窗口过去还没有第二根手指，才把单键落下去。160 ms 在人手里是感觉不到的量级，
     * 但足以区分「按一下」和「两个一起按」。
     */
    const val CHORD_WINDOW_MS = 160L

    /** 返回键按住多久算长按（长按切控制条，不触发 Home）。 */
    const val BACK_HOLD_MS = 650L

    fun isVolume(code: Int): Boolean = code == VOLUME_UP || code == VOLUME_DOWN

    /** 该物理键对应的 guest 键；null 表示不接管。 */
    fun qcodeOf(code: Int): String? = when (code) {
        VOLUME_UP -> Q_VOL_UP
        VOLUME_DOWN -> Q_VOL_DOWN
        BACK, MENU -> Q_HOME
        else -> null
    }

    /**
     * 电源键不在这里 —— 它在 `PhoneWindowManager` 就被系统吃掉了，前台 App
     * 根本收不到 `KEYCODE_POWER`（除非有系统签名或无障碍服务）。与其写一条
     * 永远不会执行的映射，不如把「锁屏」交给音量 + / − 的组合。
     */
    fun handled(code: Int): Boolean = isVolume(code) || code == BACK || code == MENU
}
