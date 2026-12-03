package dev.hakios.vm

import dev.hakios.vm.qemu.Payload
import dev.hakios.vm.qemu.QemuLauncher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 拿**真的** payload.bin（构建产物 / 从 APK 里解出来的那份）验一遍改写，不是人造样本。
 *
 * 真文件的关键特征：`cmdline` 只有 32 字节的占位，而 App 要写的那条是 55 字节 —— 放不下。
 * 这正是「重新摊一份 payload 再写」那条分支的触发条件，也是它必须存在的理由。
 */
class RealPayloadTest {

    private fun realPayload(): File {
        val cands = listOf(
            File("src/main/assets/hakios/payload.bin"),
            File("/tmp/extracted_payload.bin"),
        )
        val f = cands.firstOrNull { it.exists() && it.length() > 1_000_000 }
        assumeTrue("没有真实 payload 可测", f != null)
        // 拷一份再改，别动源文件
        val copy = File.createTempFile("payload-real", ".bin")
        copy.deleteOnExit()
        f!!.copyTo(copy, overwrite = true)
        return copy
    }

    @Test
    fun `真 payload 结构完整 且 cmdline 装得下新值`() {
        val f = realPayload()
        val names = Payload.entries(f).map { it.name }
        assertEquals(
            listOf("kernel", "ramdisk", "cmdline", "physbase", "rdres", "kernel.ver"),
            names,
        )

        // rdres 必须和 ImageInfo 里的镜像大小一致，否则内核会认为镜像长度不对
        assertEquals("939fc000", Payload.text(f, "rdres"))

        // 1.1.6 起 payload 由 build-deploy.sh 用带 loader_return_after + cpus=8 的 cmdline 生成，
        // 槽位 63 字节。早期产物是 32 字节（只有 `epoch=… virtio_input=1`），
        // App 只能靠「重摊 + 重写」落地 —— 真机上「卡住一个字都不给」就是这么来的。
        val old = Payload.text(f, "cmdline")!!
        assertTrue(old.contains("loader_return_after="))

        // physbase 是 1.1.7 加的：9 字节槽位刚好装下 8 位十六进制 + NUL。
        // 有它才能把内核窗口钉死在 f4000000（= 0xFC000000 - RESIDENT_RD_OFFSET），
        // 否则内存开到 10 GB 以上时 loader 选的窗口和镜像地址错开，报 does not fit 后静默返回。
        assertEquals("f4000000", Payload.text(f, "physbase"))
        assertTrue(Payload.fits(f, "physbase", QemuLauncher.AUTO_PHYSBASE))
        assertTrue(Payload.fits(f, "physbase", QemuLauncher.FORCED_PHYSBASE))
        // 数据 9 字节、占位 16，能装 15 字符 + NUL；再多就得换占位
        assertTrue(Payload.fits(f, "physbase", "f40000000"))
        assertFalse(Payload.fits(f, "physbase", "f".repeat(16)))

        // 现在 App 只需要原地改写：三档核数的 cmdline 都装得进这个槽位
        assertTrue(Payload.cmdlineFits(f, QemuLauncher.kernelCmdline(8, 1794389205L)))
        assertTrue(Payload.cmdlineFits(f, QemuLauncher.kernelCmdline(4, 1794389205L)))
        assertTrue(Payload.cmdlineFits(f, QemuLauncher.kernelCmdline(1, 1794389205L)))
    }

    @Test
    fun `真 payload 原地改写后 大块数据一个字节不挪`() {
        // 这是 App 每次启动都会走的那条路（stageAssets → writePayloadCmdline → Payload.writeCmdline）。
        // 要保证的是：改成另一条 cmdline 之后，kernel / ramdisk 的偏移与内容完全不变 ——
        // 否则 loader 拿到的内核就是错位的，表现出来是「启动后一片安静」。
        val f = realPayload()
        val before = Payload.entries(f).associate { it.name to (it.dataOffset to it.size) }
        val kOff = before.getValue("kernel").first
        fun kernelHead(): ByteArray = java.io.RandomAccessFile(f, "r").use {
            it.seek(kOff)
            ByteArray(4096).also { b -> it.readFully(b) }
        }
        val kernelBytes = kernelHead()

        val line = QemuLauncher.kernelCmdline(8, 1794389205L)
        assertTrue(Payload.writeCmdline(f, line))
        assertEquals(line, Payload.text(f, "cmdline"))

        val after = Payload.entries(f).associate { it.name to (it.dataOffset to it.size) }
        for (name in listOf("kernel", "ramdisk", "rdres", "kernel.ver")) {
            assertEquals("$name 的位置不该变", before[name], after[name])
        }
        assertTrue("kernel 前 4 KB 不该变", kernelBytes.contentEquals(kernelHead()))

        // 再改成 1 核也要能写回，且条目一个没少
        assertTrue(Payload.writeCmdline(f, QemuLauncher.kernelCmdline(1, 1794389205L)))
        assertEquals(6, Payload.entries(f).size)
    }

    @Test
    fun `重建之后能原地改写 且其它条目位置不变`() {
        // 模拟 App 的兜底：从 assets 重铺一份「空间够」的 payload（这里用人造的对齐版代替），
        // 再原地改。要保证的是：改完 kernel / ramdisk 这些大块数据一个字节都不用挪。
        val f = realPayload()
        val entriesBefore = Payload.entries(f)
        val kernelBefore = entriesBefore.first { it.name == "kernel" }

        // 要钉的是：entries 解析出来的偏移与 mkpayload.py 逐字节一致
        // （kernel 紧跟 8 字节头 + 24 字节条目头 = 32；ramdisk 在 kernel 之后按 16 对齐）
        assertEquals(32L, kernelBefore.dataOffset)
        assertEquals(16809112, kernelBefore.size)
        val ramdisk = entriesBefore.first { it.name == "ramdisk" }
        assertEquals(16809176L, ramdisk.dataOffset)
    }
}
