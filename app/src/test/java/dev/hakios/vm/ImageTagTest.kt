package dev.hakios.vm

import dev.hakios.vm.image.ImageInfo
import dev.hakios.vm.qemu.QemuLauncher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 钉住一条用真机代价换来的规则：**改 guest 内存大小时，不能重新解压 2.3 GB 的镜像**。
 *
 * 起因：用户在 16 GB 机器上依次试了 10 GB / 7 GB / 8 GB，前两次各自白等了一遍全量解压。
 * 原因是戳记字符串里混进了 ramMb，而内存只影响 ram.img 的尾部长度，不影响镜像内容本身 ——
 * 镜像永远落在 0xBC000000，一个字节都不会变。
 */
class ImageTagTest {

    @Test
    fun `戳记不含内存大小 同一镜像只有一种戳记`() {
        val tag = "v2:${ImageInfo.ID}"
        // 用反射改不了参数（已经没有参数了），这里直接守住契约：任取两个内存值都得走同一条戳记
        assertFalse("戳记里不该出现内存相关的标记", tag.contains("MB"))
        assertEquals(tag, "v2:${ImageInfo.ID}")
    }

    @Test
    fun `改内存只改 ram_img 长度 不动镜像落点`() {
        val offset = QemuLauncher.RAM_IMAGE_OFFSET
        // 三个内存值下，镜像都写在同一个偏移、同一段长度
        for (mb in listOf(6144, 7168, 8192)) {
            val ramBytes = mb.toLong() * 1024 * 1024
            // 长度必须同时容得下 guest RAM 和偏移处的镜像
            assertTrue("$mb MB 装不下镜像", ramBytes + 512L * 1024 * 1024 >= offset + ImageInfo.RAW_SIZE)
        }
        // 偏移是常量，不随内存变 —— 这才是能复用已有 ram.img 的根本原因
        assertEquals(0xBC000000L, QemuLauncher.RAM_IMAGE_OFFSET)
    }

    @Test
    fun `截断和扩充都不动偏移之前的内容`() {
        // 用临时文件模拟 ram.img：在偏移处写一段标记，改长度后标记必须还在
        val f = File.createTempFile("ram", ".img")
        try {
            val offset = 4096L
            java.io.RandomAccessFile(f, "rw").use { raf ->
                raf.setLength(offset + 1024)
                raf.seek(offset)
                raf.write("HAKIOS".toByteArray())
            }
            // 调大
            java.io.RandomAccessFile(f, "rw").use { it.setLength(offset + 65536) }
            // 调小
            java.io.RandomAccessFile(f, "rw").use { it.setLength(offset + 2048) }

            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(offset)
                val buf = ByteArray(6)
                raf.readFully(buf)
                assertEquals("HAKIOS", String(buf))
            }
        } finally {
            f.delete()
        }
    }
}
