package dev.hakios.vm.vnc

/** VNC Raw 像素解码。无 Android 依赖，便于把字节序和位扩展钉进 JVM 单测。 */
internal object PixelDecoder {

    /** 小端 B,G,R,X → ARGB_8888。 */
    fun xrgb8888(src: ByteArray, srcOffset: Int, dst: IntArray, dstOffset: Int, count: Int) {
        var si = srcOffset
        var di = dstOffset
        repeat(count) {
            val b = src[si].toInt() and 0xFF
            val g = src[si + 1].toInt() and 0xFF
            val r = src[si + 2].toInt() and 0xFF
            dst[di++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            si += 4
        }
    }

    /**
     * 小端 RGB565 → ARGB_8888。
     * 5/6 位颜色不是简单补零，而是把最高位复制到最低位：31 才能展开成 255，63 也一样。
     */
    fun rgb565(src: ByteArray, srcOffset: Int, dst: IntArray, dstOffset: Int, count: Int) {
        var si = srcOffset
        var di = dstOffset
        repeat(count) {
            val v = (src[si].toInt() and 0xFF) or ((src[si + 1].toInt() and 0xFF) shl 8)
            val r5 = (v ushr 11) and 31
            val g6 = (v ushr 5) and 63
            val b5 = v and 31
            val r = (r5 shl 3) or (r5 ushr 2)
            val g = (g6 shl 2) or (g6 ushr 4)
            val b = (b5 shl 3) or (b5 ushr 2)
            dst[di++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            si += 2
        }
    }
}
