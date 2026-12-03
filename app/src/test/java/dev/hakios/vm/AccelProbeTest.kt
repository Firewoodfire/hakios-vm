package dev.hakios.vm

import dev.hakios.vm.qemu.AccelProbe
import dev.hakios.vm.qemu.AccelProbe.Kind
import dev.hakios.vm.qemu.SocCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 加速判定的唯一标准是「QEMU 能不能真的用上」。
 *
 * 最容易搞错的一类：骁龙 8 Gen 2 以上有 /dev/gunyah、天玑 9000 以上有 /dev/gzvm，
 * 芯片确实有硬件虚拟化，但 QEMU 接不进去 —— 这时**不能**显示成「硬件加速」。
 */
class AccelProbeTest {

    @Test
    fun `骁龙 8 Elite 只有 gunyah 时 不能算硬件加速`() {
        val a = AccelProbe.judge(hasKvm = false, hasGunyah = true, hasGenieZone = false, hwcapEl2 = true)
        assertEquals(Kind.GUNYAH, a.kind)
        assertFalse(a.qemuCanUseIt)
        assertTrue(a.label.contains("用不了"))
        // 说明里要讲清「仍然比老机器快」，否则用户会觉得白买了
        assertTrue(a.detail.contains("8 Elite") || a.detail.contains("骁龙"))
    }

    @Test
    fun `有 dev kvm 就是真加速`() {
        val a = AccelProbe.judge(hasKvm = true, hasGunyah = true, hasGenieZone = false, hwcapEl2 = true)
        assertEquals(Kind.KVM, a.kind)
        assertTrue(a.qemuCanUseIt)
    }

    @Test
    fun `天玑走 GenieZone 分支且 qemu 用不上`() {
        val a = AccelProbe.judge(hasKvm = false, hasGunyah = false, hasGenieZone = true, hwcapEl2 = false)
        assertEquals(Kind.GENIEZONE, a.kind)
        assertFalse(a.qemuCanUseIt)
    }

    @Test
    fun `裸 CPU 有扩展但没有任何设备节点 只提示到 HWCAP 一层`() {
        val a = AccelProbe.judge(hasKvm = false, hasGunyah = false, hasGenieZone = false, hwcapEl2 = true)
        assertEquals(Kind.HWCAP_EL2, a.kind)
        assertFalse(a.qemuCanUseIt)
    }

    @Test
    fun `什么都没有就是纯 TCG`() {
        val a = AccelProbe.judge(hasKvm = false, hasGunyah = false, hasGenieZone = false, hwcapEl2 = false)
        assertEquals(Kind.NONE, a.kind)
        assertFalse(a.qemuCanUseIt)
    }

    @Test
    fun `SoC 型号能映射到营销名与能力`() {
        val elite = SocCapabilities.lookup("SM8750")
        assertEquals("SM8750", elite?.id)
        assertEquals("骁龙 8 Elite", elite?.name)
        assertTrue("8 Elite 应该标成支持 Gunyah", elite?.gunyah == true)

        // /proc/cpuinfo 的 Hardware 整行也要能认出来
        val gen3 = SocCapabilities.lookup("Qualcomm Technologies, Inc SM8650")
        assertEquals("SM8650", gen3?.id)
        assertEquals("骁龙 8 Gen 3", gen3?.name)

        val dimensity = SocCapabilities.lookup("MT6989")
        assertEquals("天玑 9300", dimensity?.name)
        assertTrue(dimensity?.geniezone == true)

        // 不认识的型号不能瞎猜
        assertEquals(null, SocCapabilities.lookup("SDM845"))
        assertEquals(null, SocCapabilities.lookup(null))
    }

    @Test
    fun `有 SoC 信息时 说明里要写清是哪颗芯片`() {
        val soc = SocCapabilities.lookup("SM8750")
        val a = AccelProbe.judge(false, true, false, true, soc)
        assertEquals(Kind.GUNYAH, a.kind)
        assertTrue("标签要带芯片名：${a.label}", a.label.contains("骁龙 8 Elite"))
        assertTrue("说明里要有型号", a.detail.contains("SM8750"))
        // 必须说清「这套 QEMU 没有 gunyah 加速器」，而不是让用户以为换个设置就能开
        assertTrue("要解释为什么用不上", a.detail.contains("gunyah") || a.detail.contains("Gunyah"))
    }
}
