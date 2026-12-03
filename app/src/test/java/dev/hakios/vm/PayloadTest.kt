package dev.hakios.vm

import dev.hakios.vm.qemu.Payload
import dev.hakios.vm.qemu.QemuLauncher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * payload cmdline 的改写。
 *
 * 这一段是真机上「点了启动、什么都没有」的第二个原因：APK 里的 payload 只有
 * `epoch=… virtio_input=1`，没有 `loader_return_after`。内核卡住时不会主动交日志，
 * 于是控制台一个字都不给。参数本身在 QEMU 命令行上，改不了，只能改进 payload。
 */
class PayloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 照 mkpayload.py 的格式造一个假 payload：kernel + cmdline + rdres + 结束。 */
    private fun makePayload(cmdline: String?, physbase: String? = null): File {
        var body = ByteArray(0)
        fun add(name: String, data: ByteArray) {
            body += ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .put(name.toByteArray(Charsets.US_ASCII).copyOf(16))
                .putInt(data.size)
                .putInt(0)
                .array()
            // 补齐只按**数据长度**算，与 mkpayload.py 的 `b'\0' * (-len(data) % 16)` 一致。
            // （写成「带头部总长」会多补 8 字节，模拟文件就和真镜像对不上了 —— 这个错让
            //   这几条测试自己先红了一次，值得留一行注释。）
            body += data
            body += ByteArray((16 - data.size % 16) % 16)
        }
        add("kernel", ByteArray(100) { it.toByte() })
        if (cmdline != null) add("cmdline", cmdline.toByteArray(Charsets.US_ASCII) + byteArrayOf(0))
        if (physbase != null) add("physbase", physbase.toByteArray(Charsets.US_ASCII) + byteArrayOf(0))
        add("rdres", "939fc000".toByteArray() + byteArrayOf(0))
        body += ByteArray(24)
        val f = File(tmp.root, "payload.bin")
        java.io.FileOutputStream(f).use { out ->
            out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(Payload.MAGIC).putInt(body.size).array())
            out.write(body)
        }
        return f
    }

    @Test
    fun `解析出条目与偏移`() {
        val f = makePayload("epoch=1 virtio_input=1")
        val names = Payload.entries(f).map { it.name }
        assertEquals(listOf("kernel", "cmdline", "rdres"), names)
        assertEquals("939fc000", Payload.text(f, "rdres"))
        assertTrue(Payload.looksValid(f))
    }

    @Test
    fun `补齐按 16 字节算 同占位才算放得下`() {
        // 单条 cmdline 占位 = alignUp(size + 1)。真机 APK 里那条是 32 字节（占位 32），
        // 换成 50 字节的值（占位 64）就放不下 —— 这是 writeCmdline 唯一的拒绝条件。
        val f = makePayload("epoch=1 virtio_input=1")     // 21 + NUL = 22 → 占位 32
        assertFalse(Payload.cmdlineFits(f, "loader_return_after=900 epoch=12 virtio_input=1")) // 50 → 64
        assertTrue(Payload.cmdlineFits(f, "x".repeat(30)))   // 31 + NUL = 32，正好卡满
        assertTrue(Payload.cmdlineFits(f, "x".repeat(31)))   // 32 → 32，也放得下
        assertFalse(Payload.cmdlineFits(f, "x".repeat(32)))  // 34 → 48，超了
    }

    @Test
    fun `改写后头部总长正好指向结束标记`() {
        // loader 用头部的 size 算遍历边界（pend = p + size）。原来的 payload 里这个值是
        // 「内容 + 8」，比真正的结束标记靠后一点点 —— 那是构建脚本的写法，正好还够用；
        // 但如果哪个版本的结束标记更早，就会把 cmdline 关在门外。所以改写时顺手把它校准。
        val f = makePayload("epoch=1 virtio_input=1")
        assertTrue(Payload.writeCmdline(f, "x".repeat(20)))

        val b = f.readBytes()
        val declared = ByteBuffer.wrap(b, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong()
        val last = Payload.entries(f).last()
        val endMarkerAt = last.dataOffset + last.size + ((16 - last.size % 16) % 16)
        assertEquals(endMarkerAt - 8, declared)

        // 而且这个边界之后确实是一个空名字条目
        val marker = b.copyOfRange(endMarkerAt.toInt(), endMarkerAt.toInt() + 16)
        assertTrue(marker.all { it.toInt() == 0 })
    }

    @Test
    fun `不存在的 cmdline 条目一律不成`() {
        val f = makePayload(null)
        assertFalse(Payload.cmdlineFits(f, "epoch=1"))
        assertFalse(Payload.writeCmdline(f, "epoch=1"))
    }

    @Test
    fun `放不下就返回 false 而不是写坏文件`() {
        val f = makePayload("epoch=1")
        val before = f.readBytes().copyOf()
        val tooLong = "loader_return_after=900 epoch=1794387976 virtio_input=1 " + "x".repeat(48)

        assertFalse(Payload.writeCmdline(f, tooLong))
        assertTrue(before.contentEquals(f.readBytes()))
    }

    @Test
    fun `同一个值重复判断结果一致 且 占位恰好卡边`() {
        val f = makePayload("epoch=1")            // 8 → 占位 16
        // 15 字节 + NUL = 16，正好填满 16 的占位：这是「不改长度也放得下」的边界
        assertTrue(Payload.cmdlineFits(f, "x".repeat(15)))
        assertFalse(Payload.cmdlineFits(f, "x".repeat(16)))   // 17 → 32，超了
        // 幂等：同一份文件判两次，答案必须一样（writeCmdline 第二次会走「已经相等」的早退）
        assertEquals(Payload.cmdlineFits(f, "x".repeat(15)), Payload.cmdlineFits(f, "x".repeat(15)))
    }

    @Test
    fun `magic 不对就当没解析到`() {
        val f = File(tmp.root, "junk.bin")
        f.writeBytes(ByteArray(64))
        assertTrue(Payload.entries(f).isEmpty())
        assertFalse(Payload.looksValid(f))
        assertFalse(Payload.writeCmdline(f, "x"))
    }

    @Test
    fun `cmdline 里三个参数都在`() {
        // 不是格式测试，是「别再漏」的测试：三条都有出处，缺一条就不是官方能跑通的那条路径。
        // 这里是纯字符串拼装，不碰 Context，所以能直接调：kernelCmdline 不读任何字段。
        val line = QemuLauncher.kernelCmdline(4, 1794387976L)
        assertTrue(line.contains("loader_return_after="))
        assertTrue(line.contains("epoch=1794387976"))
        assertTrue(line.contains("virtio_input=1"))
    }

    @Test
    fun `cmdline 带上核数`() {
        // cpus= 是内核 boot-arg，跟 QEMU 的 -smp 不是一回事：只给 -smp 8 时日志里仍是
        // `mcache: 1 CPU(s)`。这一条守住「核数真的写进了 payload」。
        assertTrue(QemuLauncher.kernelCmdline(8, 1L).endsWith(" cpus=8"))
        assertTrue(QemuLauncher.kernelCmdline(1, 1L).endsWith(" cpus=1"))
    }

    @Test
    fun `cpus 为 0 时不写这条`() {
        val line = QemuLauncher.kernelCmdline(0, 1L)
        assertFalse(line.contains("cpus="))
        assertTrue(line.endsWith("virtio_input=1"))
    }

    @Test
    fun `核数被夹进 1 到上限`() {
        assertTrue(QemuLauncher.Config.effectiveCpus(0) >= 1)
        assertTrue(QemuLauncher.Config.effectiveCpus(999) <= QemuLauncher.MAX_CPUS)
        // 宿主核数够时，8 核原样保留 —— 这是「全开」的含义
        val host = Runtime.getRuntime().availableProcessors()
        if (host >= QemuLauncher.MAX_CPUS) {
            assertEquals(QemuLauncher.MAX_CPUS, QemuLauncher.Config.effectiveCpus(8))
        } else {
            assertEquals(host, QemuLauncher.Config.effectiveCpus(8))
        }
        assertEquals(2, QemuLauncher.Config.effectiveCpus(2))
    }

    @Test
    fun `physbase 能在锁定与自动之间来回写`() {
        // 这是「24 GB 自选」的实现方式：同一份 payload，靠改这一个 9 字节字段，
        // 在「loader 自己挑窗口」和「钉死在 f4000000」之间切换。
        // `00000000` 等价于不强制（loader 判断 forced_base != 0）。
        val f = makePayload("epoch=1", physbase = "f4000000")
        assertEquals("f4000000", Payload.text(f, "physbase"))

        assertTrue(Payload.writeText(f, "physbase", "00000000"))
        assertEquals("00000000", Payload.text(f, "physbase"))
        // 改完别的条目位置不动
        assertEquals("939fc000", Payload.text(f, "rdres"))
        assertEquals(4, Payload.entries(f).size)

        assertTrue(Payload.writeText(f, "physbase", "f4000000"))
        assertEquals("f4000000", Payload.text(f, "physbase"))
    }

    @Test
    fun `physbase 写太长要拒绝`() {
        // 数据 9 字节，占位 alignUp(9) = 16，所以实际能装 15 个字符 + NUL。
        // 超过就得换占位 -> 必须报 false，而不是把后面 rdres 的位置顶歪。
        // （10 个字符是放得下的，别拿它当反例 —— 第一版就这么写错了。）
        val f = makePayload("epoch=1", physbase = "f4000000")
        assertTrue(Payload.writeText(f, "physbase", "f40000000"))     // 9 字符，装得下
        assertEquals("f40000000", Payload.text(f, "physbase"))
        assertFalse(Payload.writeText(f, "physbase", "f".repeat(16)))  // 17 字节 > 16，放不下
        assertEquals("f40000000", Payload.text(f, "physbase"))
        assertEquals("939fc000", Payload.text(f, "rdres"))
    }

    @Test
    fun `没有 physbase 条目时改写返回 false`() {
        val f = makePayload("epoch=1")
        assertNull(Payload.text(f, "physbase"))
        assertFalse(Payload.writeText(f, "physbase", "f4000000"))
        // 不存在的条目不该被创建出来（容器是顺序结构，没法凭空插一条）
        assertEquals(listOf("kernel", "cmdline", "rdres"), Payload.entries(f).map { it.name })
    }

    @Test
    fun `内存档位决定 physbase`() {
        // 6/7/8 GB 走自动窗口；10 GB 起锁定 —— 边界是「9.81 GB 地址空间」，
        // 9 GB 只剩 0.19 GB 余量，所以阈值取 10 GB。
        assertEquals(QemuLauncher.AUTO_PHYSBASE, QemuLauncher.physbaseFor(6144))
        assertEquals(QemuLauncher.AUTO_PHYSBASE, QemuLauncher.physbaseFor(7168))
        assertEquals(QemuLauncher.AUTO_PHYSBASE, QemuLauncher.physbaseFor(8192))
        assertEquals(QemuLauncher.FORCED_PHYSBASE, QemuLauncher.physbaseFor(10240))
        assertEquals(QemuLauncher.FORCED_PHYSBASE, QemuLauncher.physbaseFor(24576))
    }

    @Test
    fun `内存被夹进 6 到 24 GB`() {
        assertEquals(6144, QemuLauncher.Config(ramMb = 100).effectiveRamMb)
        assertEquals(24576, QemuLauncher.Config(ramMb = 999999).effectiveRamMb)
        assertEquals(12288, QemuLauncher.Config(ramMb = 12288).effectiveRamMb)
    }
}
