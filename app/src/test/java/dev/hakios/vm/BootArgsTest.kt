package dev.hakios.vm

import dev.hakios.vm.qemu.QemuLauncher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 启动命令里那两个「一个字都不报」的坑。
 *
 * 真机现象：点启动 → `[+0.0s]` 就已经退出码 139，24/16/12/8 四档内存崩得一模一样，
 * stderr 一条都没有。两处都对照官方 `qemu/run.sh` 改过，这里把它们钉死。
 */
class BootArgsTest {

    private val args = QemuLauncher.firmwareConsoleArgs("/f/AAVMF_CODE.fd", "/f/vars.fd")

    @Test
    fun `绝对不能带 bios 参数`() {
        // -bios 和第一块 pflash 的 -drive 互斥。同时给，QEMU 8.2 报错退出，
        // 安卓版补丁版则直接段错误 —— 真机上 0.0 秒崩就是这么来的。
        assertFalse("命令里出现了 -bios：$args", args.contains("-bios"))
    }

    @Test
    fun `正好两块 pflash，第一块只读`() {
        val pflash = args.filter { it.startsWith("if=pflash") }
        assertEquals("pflash 应该正好两块：$pflash", 2, pflash.size)
        assertTrue("第一块必须 readonly", pflash[0].contains("readonly=on"))
        assertTrue("第一块是 code", pflash[0].endsWith("AAVMF_CODE.fd"))
        assertTrue("第二块是 vars", pflash[1].endsWith("vars.fd"))
        assertFalse("vars 不能只读", pflash[1].contains("readonly"))
    }

    @Test
    fun `串口接到 stdio`() {
        // 不给这个，loader / 内核的串口输出全丢，日志里只剩 exec 和 cmdline
        val i = args.indexOf("-serial")
        assertTrue("缺少 -serial", i >= 0)
        assertEquals("stdio", args[i + 1])
    }

    @Test
    fun `monitor 不占 stdio`() {
        val i = args.indexOf("-monitor")
        assertTrue("缺少 -monitor", i >= 0)
        assertEquals("none", args[i + 1])
    }

    @Test
    fun `固件路径原样进命令`() {
        // 参数是纯函数拼的，路径原样带着，不会被 shell 之类再解释一遍
        assertTrue(args.any { it.endsWith("file=/f/AAVMF_CODE.fd") })
        assertTrue(args.any { it.endsWith("file=/f/vars.fd") })
    }

    @Test
    fun `网络默认关闭 打开后才加 virtio-net`() {
        // 默认什么都不加：镜像里的内核不一定认 virtio-net，多一条设备等于多一个变量。
        assertTrue("默认不能带网卡", QemuLauncher.Config.networkArgs(false).isEmpty())

        val args = QemuLauncher.Config.networkArgs(true)
        val i = args.indexOf("-netdev")
        assertTrue("开了网络必须有 -netdev：$args", i >= 0)
        assertEquals("user,id=net0", args[i + 1])
        // 设备名要和现有 virtio-*-device 一样走 mmio，不能换成 pci
        assertTrue("网络设备应该走 mmio：$args", args.contains("virtio-net-device,netdev=net0"))
    }
}
