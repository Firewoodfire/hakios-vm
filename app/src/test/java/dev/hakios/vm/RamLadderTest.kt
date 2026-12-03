package dev.hakios.vm

import dev.hakios.vm.qemu.QemuLauncher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 自动降档 + 日志时间戳。
 *
 * 这两块都是「真机上 24 GB 档起不来」逼出来的：用户不想研究内存档，
 * 程序得自己退；回传的日志只有 exec 一行，得能看出崩在第几秒。
 */
class RamLadderTest {

    @Before
    fun reset() = VmState.reset()

    // ------------------------------------------------------------ 降档阶梯

    @Test
    fun `24 GB 一次退到 16 再到 12 8`() {
        assertEquals(
            listOf(24576, 16384, 12288, 8192),
            QemuLauncher.downgradeLadder(24576),
        )
    }

    @Test
    fun `16 GB 起步退到 12 8 6`() {
        assertEquals(
            listOf(16384, 12288, 8192, 6144),
            QemuLauncher.downgradeLadder(16384),
        )
    }

    @Test
    fun `最小档退无可退`() {
        assertEquals(listOf(6144), QemuLauncher.downgradeLadder(6144))
    }

    @Test
    fun `每一级都更小且都在档位表里`() {
        for (start in QemuLauncher.RAM_CHOICES) {
            val ladder = QemuLauncher.downgradeLadder(start)
            assertEquals("起点必须是第一级", start, ladder.first())
            for (i in 1 until ladder.size) {
                assertTrue("第 $i 级要更小：$ladder", ladder[i] < ladder[i - 1])
                assertTrue(
                    "${ladder[i]} 不在档位表里",
                    QemuLauncher.RAM_CHOICES.contains(ladder[i]),
                )
            }
        }
    }

    @Test
    fun `阶梯长度受 maxSteps 约束`() {
        assertEquals(1, QemuLauncher.downgradeLadder(24576, maxSteps = 0).size)
        assertEquals(2, QemuLauncher.downgradeLadder(24576, maxSteps = 1).size)
    }

    @Test
    fun `越界的输入会被夹回档位表`() {
        // 手改 prefs 塞 99 GB：不能让它照原样去撑 ram.img
        assertEquals(24576, QemuLauncher.downgradeLadder(99 * 1024).first())
        assertEquals(6144, QemuLauncher.downgradeLadder(1024).first())
    }

    // ------------------------------------------------------------ 默认档

    @Test
    fun `24 GB 机型默认 16 GB 而不是 20 GB`() {
        assertEquals(16384, QemuLauncher.defaultRamFor(24 * 1024))
    }

    @Test
    fun `16 GB 机型默认 12 GB`() {
        assertEquals(12288, QemuLauncher.defaultRamFor(16 * 1024))
    }

    @Test
    fun `小内存机型落到下限`() {
        assertEquals(6144, QemuLauncher.defaultRamFor(8 * 1024))
        assertEquals(6144, QemuLauncher.defaultRamFor(6 * 1024))
    }

    @Test
    fun `默认档永远不高于安全上限`() {
        for (total in intArrayOf(6144, 8192, 12288, 16384, 20480, 24576, 32768)) {
            val ram = QemuLauncher.defaultRamFor(total)
            assertTrue("$total MB 机型默认 $ram 超过了安全线", ram <= QemuLauncher.SAFE_DEFAULT_RAM_MB)
        }
    }

    // ------------------------------------------------------------ 日志时间戳

    @Test
    fun `日志带相对秒数`() {
        VmState.markBoot(1_700_000_000_000L)
        VmState.log("exec: qemu-system-aarch64 ...")
        val line = VmState.logText().lines().first()
        assertTrue("行首要带 [+秒数]：$line", line.startsWith("[+"))
        assertTrue("时间戳之后才是原文：$line", line.endsWith("exec: qemu-system-aarch64 ..."))
    }

    @Test
    fun `标记启动时间之前不打戳`() {
        VmState.log("no stamp yet")
        assertEquals("no stamp yet", VmState.logText().lines().first())
    }

    @Test
    fun `带时间戳之后关键行仍然被留住`() {
        VmState.markBoot()
        repeat(1500) { VmState.log("failed lookup: name = com.apple.sleepd.sleepserver") }
        VmState.log("qemu-system-aarch64: cannot allocate memory")
        val pinned = VmState.importantLines()
        assertTrue("关键行被噪声冲掉了", pinned.any { it.contains("cannot allocate memory") })
        assertTrue("噪声不该进关键行", pinned.none { it.contains("failed lookup") })
    }

    @Test
    fun `env 行会被钉住`() {
        VmState.markBoot()
        repeat(900) { VmState.log("failed lookup: name = com.apple.sleepd.sleepserver") }
        VmState.log("env  page=4KB  abi=arm64-v8a  sdk=34")
        assertTrue(
            "环境快照应该留在关键行里",
            VmState.importantLines().any { it.contains("page=4KB") },
        )
    }
}
