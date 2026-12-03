package dev.hakios.vm

import dev.hakios.vm.image.ImageContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32

/**
 * 验证「把镜像写到指定偏移」这一步。
 *
 * 用 /tmp/small 下的小容器（9 MiB，3 块）跑，偏移量取真实值 0xBC000000，
 * 确认稀疏文件 + seek 写入的行为和 QEMU 的 mem-path 预期一致。
 *
 * 小容器由：
 *   python3 tools/embed-image.py /tmp/small/fake.apfs /tmp/small/fake.hki --workers 2 --volume-mb 4
 * 生成；没有就跳过。
 */
class ImageExtractTest {

    private val dir = File("/tmp/small")

    @Test
    fun extractToOffset() {
        val vols = dir.listFiles { f -> f.name.startsWith("fake.hki.") }?.sortedBy { it.name }
        if (vols.isNullOrEmpty()) {
            println("没有小容器，跳过")
            return
        }

        val offset = 0xBC000000L
        val out = File("/tmp/small/ram-test.img")
        out.delete()

        val container = ImageContainer.open(vols.map { it.name }) { name ->
            File(dir, name).inputStream()
        }
        assertEquals(9_437_184L, container.rawSize)

        val progress = ArrayList<Long>()
        val ok = container.extractTo(out, offset) { done, _ -> progress += done }
        assertTrue("解压返回失败", ok)

        // 逻辑长度应该是 偏移 + 镜像大小（稀疏，不真占这么多盘）
        assertTrue(out.length() >= offset + 9_437_184L)

        // 偏移之前应该全是 0（稀疏洞），偏移之后应该和源文件一致
        val crcIn = CRC32()
        val buf = ByteArray(1 shl 20)
        File(dir, "fake.apfs").inputStream().use { f ->
            while (true) {
                val n = f.read(buf)
                if (n <= 0) break
                crcIn.update(buf, 0, n)
            }
        }

        val crcOut = CRC32()
        RandomAccessFile(out, "r").use { raf ->
            raf.seek(offset)
            var left = 9_437_184L
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                crcOut.update(buf, 0, n)
                left -= n
            }
        }

        println("源 CRC %08x / 落到偏移后的 CRC %08x".format(crcIn.value, crcOut.value))
        assertEquals(crcIn.value, crcOut.value)
        assertTrue("进度回调太少", progress.size >= 2)
        assertEquals("最后一次进度应等于总长", 9_437_184L, progress.last())
    }
}
