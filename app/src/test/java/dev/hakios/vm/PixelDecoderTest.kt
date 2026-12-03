package dev.hakios.vm

import dev.hakios.vm.vnc.PixelDecoder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * VNC 原始像素解码。
 *
 * 16 位模式最容易犯的错是「5 位左移 3 位」就完事：31 会变成 248 而不是 255，
 * 白色发灰、纯色发暗。这里把三个纯色和黑白都钉死。
 */
class PixelDecoderTest {

    private fun decode16(vararg rgb565: Int): IntArray {
        val src = ByteArray(rgb565.size * 2)
        rgb565.forEachIndexed { i, v ->
            src[i * 2] = (v and 0xFF).toByte()
            src[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        val dst = IntArray(rgb565.size)
        PixelDecoder.rgb565(src, 0, dst, 0, rgb565.size)
        return dst
    }

    @Test
    fun `RGB565 三原色与黑白都展开到满量程`() {
        val out = decode16(0xF800, 0x07E0, 0x001F, 0xFFFF, 0x0000)
        assertEquals(0xFFFF0000.toInt(), out[0]) // 红
        assertEquals(0xFF00FF00.toInt(), out[1]) // 绿
        assertEquals(0xFF0000FF.toInt(), out[2]) // 蓝
        assertEquals(0xFFFFFFFF.toInt(), out[3]) // 白
        assertEquals(0xFF000000.toInt(), out[4]) // 黑
    }

    @Test
    fun `RGB565 各通道按各自位宽还原`() {
        // 0x8410 = R16/G32/B16 → 132/130/132（不是简单左移得到的 128/128/128）
        assertEquals(0xFF848284.toInt(), decode16(0x8410)[0])
        // 0x39E7 = R7/G15/B7 → 57/60/57
        assertEquals(0xFF393C39.toInt(), decode16(0x39E7)[0])
    }

    @Test
    fun `32 位按小端 BGRX 解码`() {
        val src = byteArrayOf(
            0x11, 0x22, 0x33, 0x00,
            0xFF.toByte(), 0x00, 0x00, 0x00,
        )
        val dst = IntArray(2)
        PixelDecoder.xrgb8888(src, 0, dst, 0, 2)
        assertEquals(0xFF332211.toInt(), dst[0])
        assertEquals(0xFF0000FF.toInt(), dst[1])
    }

    @Test
    fun `从指定偏移解码 不碰相邻像素`() {
        val src = byteArrayOf(0, 0, 0, 0, 0x1F, 0x00)
        val dst = intArrayOf(0x11223344, 0, 0)
        PixelDecoder.rgb565(src, 4, dst, 1, 1)
        assertEquals(0x11223344, dst[0])
        assertEquals(0xFF0000FF.toInt(), dst[1])
        assertEquals(0, dst[2])
    }
}
