package dev.hakios.vm

import dev.hakios.vm.input.AppAction
import dev.hakios.vm.input.DeviceKeys
import dev.hakios.vm.input.KeyOut
import dev.hakios.vm.input.KeyRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机侧键映射的状态机测试。
 *
 * 全部用假时间（`now` 是参数，不走时钟），所以窗口边界、长按阈值都能精确到毫秒地钉住。
 * 这几个用例对应的都是「一次写错就只有一个后果：guest 端按键卡住或者音量莫名其妙掉一格」。
 */
class KeyRouterTest {

    private val r = KeyRouter()

    private fun kinds(outs: List<KeyOut>) = outs.map {
        when (it) {
            is KeyOut.Down -> "down:${it.qcode}"
            is KeyOut.Up -> "up:${it.qcode}"
            is KeyOut.Tap -> "tap:${it.qcode}"
            is KeyOut.App -> "app:${it.action}"
        }
    }

    @Test
    fun `单按音量加：窗口内不发，超时后落键，抬手配对`() {
        assertEquals(emptyList<String>(), kinds(r.down(DeviceKeys.VOLUME_UP, 0)))

        // 159 ms 还没到窗口，不能动
        assertEquals(emptyList<String>(), kinds(r.flush(159)))
        assertEquals(1L, r.timeUntilNext(159))

        assertEquals(listOf("down:up"), kinds(r.flush(160)))
        assertEquals(listOf("up:up"), kinds(r.up(DeviceKeys.VOLUME_UP, 300)))
    }

    @Test
    fun `窗口内抬手算一次点按`() {
        assertEquals(emptyList<String>(), kinds(r.down(DeviceKeys.VOLUME_DOWN, 0)))
        assertEquals(listOf("tap:down"), kinds(r.up(DeviceKeys.VOLUME_DOWN, 80)))
        // 已经 tap 过了，后面的 flush 不能再补一个 down
        assertEquals(emptyList<String>(), kinds(r.flush(500)))
        assertNull(r.timeUntilNext(500))
    }

    @Test
    fun `两个音量键同时按变成锁屏，一格音量都不漏`() {
        assertEquals(emptyList<String>(), kinds(r.down(DeviceKeys.VOLUME_UP, 0)))
        assertEquals(listOf("tap:l"), kinds(r.down(DeviceKeys.VOLUME_DOWN, 90)))

        // 两根手指抬起都不该再发事件
        assertEquals(emptyList<String>(), kinds(r.up(DeviceKeys.VOLUME_UP, 200)))
        assertEquals(emptyList<String>(), kinds(r.up(DeviceKeys.VOLUME_DOWN, 260)))
        assertEquals(emptyList<String>(), kinds(r.flush(1000)))
    }

    @Test
    fun `超过窗口才凑齐组合：补一个 up 再锁屏`() {
        r.down(DeviceKeys.VOLUME_UP, 0)
        assertEquals(listOf("down:up"), kinds(r.flush(200)))

        // 音量 + 已经发出去了，组合成立时必须先收回来
        assertEquals(listOf("up:up", "tap:l"), kinds(r.down(DeviceKeys.VOLUME_DOWN, 400)))
        assertEquals(emptyList<String>(), kinds(r.up(DeviceKeys.VOLUME_UP, 500)))
        assertEquals(emptyList<String>(), kinds(r.up(DeviceKeys.VOLUME_DOWN, 520)))
    }

    @Test
    fun `按住音量键产生的 repeat 补一格`() {
        r.down(DeviceKeys.VOLUME_UP, 0)
        assertEquals(listOf("down:up"), kinds(r.flush(160)))

        // 系统 repeat：先当成一次完整点按
        assertEquals(listOf("tap:up"), kinds(r.repeat(DeviceKeys.VOLUME_UP, 600)))
        // 真正抬手时 guest 已经是抬起状态，不能再发 up
        assertEquals(emptyList<String>(), kinds(r.up(DeviceKeys.VOLUME_UP, 900)))
    }

    @Test
    fun `返回单击在抬手时发 Home`() {
        assertEquals(emptyList<String>(), kinds(r.down(DeviceKeys.BACK, 0)))
        assertEquals(listOf("tap:h"), kinds(r.up(DeviceKeys.BACK, 120)))
    }

    @Test
    fun `长按返回切控制条，不触发 Home`() {
        r.down(DeviceKeys.BACK, 0)
        assertEquals(emptyList<String>(), kinds(r.flush(649)))
        assertEquals(listOf("app:${AppAction.TOGGLE_BAR}"), kinds(r.flush(650)))

        // 长按已经生效，抬手不能再补一个 Home
        assertEquals(emptyList<String>(), kinds(r.up(DeviceKeys.BACK, 800)))
        assertEquals(emptyList<String>(), kinds(r.flush(900)))
    }

    @Test
    fun `菜单键直接按下抬起`() {
        assertEquals(listOf("down:h"), kinds(r.down(DeviceKeys.MENU, 0)))
        assertEquals(listOf("up:h"), kinds(r.up(DeviceKeys.MENU, 50)))
    }

    @Test
    fun `重复 DOWN 被忽略`() {
        r.down(DeviceKeys.MENU, 0)
        assertEquals(emptyList<String>(), kinds(r.down(DeviceKeys.MENU, 10)))
    }

    @Test
    fun `未映射的键不动`() {
        assertEquals(emptyList<String>(), kinds(r.down(DeviceKeys.POWER, 0)))
        assertNull(r.timeUntilNext(0))
    }

    @Test
    fun `关闭接管时把所有按住的键松开`() {
        r.down(DeviceKeys.VOLUME_UP, 0)
        r.flush(200)
        val outs = kinds(r.releaseAll())
        assertEquals(listOf("up:up"), outs)

        // 状态清干净了，抬手不会再发第二次
        assertEquals(emptyList<String>(), kinds(r.up(DeviceKeys.VOLUME_UP, 300)))
        assertTrue(outs.isNotEmpty())
    }

    @Test
    fun `映射表覆盖 guest 的四个 qcode`() {
        assertEquals("up", DeviceKeys.qcodeOf(DeviceKeys.VOLUME_UP))
        assertEquals("down", DeviceKeys.qcodeOf(DeviceKeys.VOLUME_DOWN))
        assertEquals("h", DeviceKeys.qcodeOf(DeviceKeys.BACK))
        assertEquals("l", DeviceKeys.Q_POWER)
        // 电源键明确不接管：系统不会把它交给前台 App
        assertNull(DeviceKeys.qcodeOf(DeviceKeys.POWER))
    }
}
