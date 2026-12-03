package dev.hakios.vm

import dev.hakios.vm.qemu.QemuDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 诊断表必须覆盖真机上真实发生过的两种死法，否则等于没写。
 *
 * 这两个用例的参数就是从用户贴回来的 `exec:` 行抄的：10 GB 和 7 GB。
 */
class QemuDiagnosticsTest {
    @Test fun hostGuardFailureTakesPriorityOverOldPageFaults() {
        val log = listOf("GH: PAGE_FAULT at 0x1000 attempt=-12",
            "GH: HOST_ACCESS_BLOCKED reason=LEND_RAM first_private_gpa=0xa101d2b8; exit=86")
        val v = QemuDiagnostics.diagnose(86, log, 5120, booted = false)
        assertEquals("已阻止宿主访问私有内存", v.title)
        assertTrue(v.detail.contains("未返回伪造"))
        assertTrue(v.hint.contains("HOST_ACCESS_CONTEXT"))
    }
    @Test fun unsupportedExitHasProtocolSpecificVerdict() {
        val v = QemuDiagnostics.diagnose(87,
            listOf("GH: EXIT_PROTOCOL_ERROR reason=UNKNOWN_EXIT exit_reason=99"),
            5120, booted = false)
        assertEquals("Gunyah 退出协议不匹配", v.title)
        assertTrue(v.hint.contains("UAPI"))
    }
    @Test fun realSigbusStillRetainsItsDistinctVerdict() {
        val v = QemuDiagnostics.diagnose(135,
            listOf("Signal: 7 (SIGBUS)"), 5120, booted = false)
        assertEquals("QEMU 总线异常（SIGBUS）", v.title)
    }

    @Test
    fun `10GB 内存申请失败 EOMEM 归到内存类`() {
        val log = listOf(
            "qemu-system-aarch64: -object memory-backend-file,id=ram,size=10737418240," +
                "mem-path=/data/user/0/dev.hakios.vm/files/ram.img,share=off: " +
                "cannot allocate memory",
        )
        val v = QemuDiagnostics.diagnose(1, log, 10240, booted = false)
        assertEquals("内存申请失败", v.title)
        // 建议里必须给一个能立刻执行的动作
        assertTrue(v.hint.contains("6 GB"))
    }

    @Test
    fun `7GB 被 SIGKILL 时归到回收类`() {
        val v = QemuDiagnostics.diagnose(137, emptyList(), 7168, booted = false)
        assertEquals("被强制结束", v.title)
    }

    @Test
    fun `进入内核之后再死 说明是内存不够而不是参数问题`() {
        val v = QemuDiagnostics.diagnose(1, emptyList(), 7168, booted = true)
        assertEquals("虚拟机中途退出", v.title)
        assertTrue(v.detail.contains("7168"))
    }

    @Test
    fun `没有线索且没进内核 走兜底文案而不是空诊断`() {
        val v = QemuDiagnostics.diagnose(1, emptyList(), 6144, booted = false)
        assertEquals("虚拟机启动失败", v.title)
        assertTrue(v.hint.isNotBlank())
    }
}
