package dev.hakios.vm

import dev.hakios.vm.ui.ColorQuality
import dev.hakios.vm.ui.DisplayGeometry
import dev.hakios.vm.ui.ScaleMode
import dev.hakios.vm.ui.ScreenGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 画面适配与画质枚举的纯逻辑。 */
class DisplayOptionsTest {

    private val vw = 1080
    private val vh = 2340
    private val fw = 1125
    private val fh = 2436

    @Test
    fun `铺满取较大比例 完整显示取较小比例`() {
        val fill = DisplayGeometry.scaleFactor(ScaleMode.FILL, vw, vh, fw, fh)
        val fit = DisplayGeometry.scaleFactor(ScaleMode.FIT, vw, vh, fw, fh)
        assertTrue("铺满应该覆盖整个 View：$fill < $fit", fill >= fit)
        assertTrue("完整显示不能裁边：${fw * fit} > $vw", fw * fit <= vw + 0.01f)
        assertTrue("完整显示不能裁边：${fh * fit} > $vh", fh * fit <= vh + 0.01f)
    }

    @Test
    fun `两种模式的裁切都很小`() {
        val fill = DisplayGeometry.scaleFactor(ScaleMode.FILL, vw, vh, fw, fh)
        val visibleWidth = vw / fill
        val cropped = (fw - visibleWidth) / fw
        assertTrue("铺满裁掉的内容应该小于 2%，实际 ${cropped * 100}%", cropped < 0.02f)
    }

    @Test
    fun `尺寸非法时返回零 不崩`() {
        assertEquals(0f, DisplayGeometry.scaleFactor(ScaleMode.FILL, 0, 2340, fw, fh), 0f)
        assertEquals(0f, DisplayGeometry.scaleFactor(ScaleMode.FIT, 1080, 2340, 0, fh), 0f)
        assertEquals(0f, DisplayGeometry.scaleFactor(ScaleMode.FILL, -1, 2340, fw, fh), 0f)
    }

    @Test
    fun `旧存档或脏值回落到默认`() {
        assertEquals(ScaleMode.SMART, ScaleMode.fromId(null))
        assertEquals(ScaleMode.SMART, ScaleMode.fromId("nonsense"))
        assertEquals(ScaleMode.FIT, ScaleMode.fromId("fit"))

        assertEquals(ColorQuality.HIGH, ColorQuality.fromId(null))
        assertEquals(ColorQuality.HIGH, ColorQuality.fromId("nonsense"))
        assertEquals(ColorQuality.ECO, ColorQuality.fromId("eco"))
    }

    @Test
    fun `智能适配 比例接近才铺满 差得多就完整显示`() {
        // 19.5:9 的 guest 放进 20:9 的手机：差不到 3%，铺满
        val close = DisplayGeometry.scaleFactor(ScaleMode.SMART, 1080, 2400, 1125, 2436)
        val fill = DisplayGeometry.scaleFactor(ScaleMode.FILL, 1080, 2400, 1125, 2436)
        assertEquals(fill, close, 0.0001f)

        // 引导期的 1136×2048（4:3 附近）放进手机：比例差得多，必须完整显示，
        // 否则就是「iOS 画面显示不全」——这正是用户报的那个现象。
        val wide = DisplayGeometry.scaleFactor(ScaleMode.SMART, 1080, 2400, 1136, 2048)
        val fit = DisplayGeometry.scaleFactor(ScaleMode.FIT, 1080, 2400, 1136, 2048)
        assertEquals(fit, wide, 0.0001f)
        assertTrue("完整显示不能让画面超出屏幕", 1136 * wide <= 1080 + 0.01f)
    }

    @Test
    fun `自定义画布决定画面落点 且不越出画布`() {
        val g = ScreenGeometry(canvasW = 1080, canvasH = 1920)
        val r = DisplayGeometry.destRects(1080, 2400, 1125, 2436, ScaleMode.FIT, g)
        // 画布 1080x1920 塞进 1080x2400 的屏幕：上下各留 240
        assertEquals(0f, r[4], 0.5f)
        assertEquals(240f, r[5], 0.5f)
        assertEquals(1080f, r[6], 0.5f)
        assertEquals(2160f, r[7], 0.5f)
        assertTrue("画面不能越出画布下沿", r[3] <= r[7] + 0.01f)
    }

    @Test
    fun `手动缩放与偏移会真实移动画面`() {
        val base = DisplayGeometry.destRects(1080, 2400, 1125, 2436, ScaleMode.FIT, ScreenGeometry())
        val zoom = DisplayGeometry.destRects(
            1080, 2400, 1125, 2436, ScaleMode.FIT, ScreenGeometry(scalePercent = 150),
        )
        assertTrue("150% 应该比 100% 大", (zoom[2] - zoom[0]) > (base[2] - base[0]))

        val shift = DisplayGeometry.destRects(
            1080, 2400, 1125, 2436, ScaleMode.FIT, ScreenGeometry(offsetYPercent = 10),
        )
        assertTrue("下移 10% 后 top 应该更靠下", shift[1] > base[1] + 100f)
    }

    @Test
    fun `省资源模式确实是十六位`() {
        assertEquals(32, ColorQuality.HIGH.bitsPerPixel)
        assertEquals(16, ColorQuality.ECO.bitsPerPixel)
    }
}
