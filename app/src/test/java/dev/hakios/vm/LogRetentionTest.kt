package dev.hakios.vm

import dev.hakios.vm.qemu.QemuDiagnostics
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 日志留存 + 诊断取词。
 *
 * 起因是一次真机报障：用户贴回来的只有 `exec:` 和 `cmdline:` 两行，界面弹的是
 * 「虚拟机启动失败 / 日志里没有明确错误」。查下去发现两个问题叠在一起：
 *
 *  1. `VmState` 只留 500 行，而内核一接管就刷 launchd 的 `failed lookup: name =
 *     com.apple.sleepd.sleepserver`，一秒几十条 —— 500 行的窗口十几秒就滚干净了；
 *  2. `QemuDiagnostics` 吃的正是这份被冲掉的日志，自然判不出东西。
 *
 * 这几条测试钉的就是「不管刷多少噪声，关键行都得还在」。
 */
class LogRetentionTest {

    @Before
    fun setUp() = VmState.reset()

    @After
    fun tearDown() = VmState.reset()

    private fun noise(n: Int) {
        repeat(n) {
            VmState.log(
                "com.apple.xpc.launchd|2026-11-12 04:24:08.021324 (user/501) <Warning>: " +
                    "failed lookup: name = com.apple.sleepd.sleepserver, requestor = SpringBoard[7], error = 3"
            )
        }
    }

    @Test
    fun `刷两千条噪声之后 QEMU 的报错还在`() {
        VmState.log("qemu-system-aarch64: -object memory-backend-file,id=ram,size=25769803776: File too large")
        noise(2000)
        val important = VmState.importantLines()
        assertTrue(
            "关键行被噪声冲掉了：$important",
            important.any { it.contains("File too large") },
        )
        // 环形缓冲里最新的那条应该是噪声（说明确实在滚动）
        assertTrue(VmState.logText().contains("sleepd"))
    }

    @Test
    fun `诊断能凭关键行认出 File too large`() {
        VmState.log("qemu-system-aarch64: -object memory-backend-file,id=ram,size=25769803776: File too large")
        noise(3000)
        val v = QemuDiagnostics.diagnose(
            exitCode = 1,
            log = VmState.importantLines() + VmState.logText().lines().takeLast(200),
            guestRamMb = 24576,
            booted = false,
        )
        assertEquals("内存文件建不出来", v.title)
        assertTrue("建议里应该让人降档：${v.hint}", v.hint.contains("10 GB"))
    }

    @Test
    fun `关键行里不含 sleepd 轮询`() {
        noise(10)
        assertTrue(VmState.importantLines().none { it.contains("sleepd") })
    }

    @Test
    fun `导出文本把关键行摆在前面`() {
        VmState.log("qemu-system-aarch64: some fatal thing")
        noise(5)
        val out = VmState.exportText()
        val firstFatal = out.indexOf("qemu-system-aarch64")
        assertTrue("关键行应在最前", firstFatal in 0..200)
        assertTrue(out.contains("关键行"))
    }

    @Test
    fun `容量够放两万行 不再被十几秒冲光`() {
        noise(3000)
        // 3000 行噪声应该全部还在（上限 20000）
        assertEquals(3000, VmState.logText().lines().size)
    }
}
