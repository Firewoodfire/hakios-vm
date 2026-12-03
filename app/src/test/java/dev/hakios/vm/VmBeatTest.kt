package dev.hakios.vm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 心跳的两个用途都得测：
 *  1. `/proc/<pid>/stat` 解析对不对（字段偏移很容易差一位）
 *  2. 「CPU 时间多久没涨」这个判定会不会误报
 *
 * 起因：真机上只回了一行 `exec:`，之后什么都没有。界面显示「正在引导…」持续半小时，
 * 分不清是在算还是卡死 —— 而这两种情况的处理方式完全相反。
 */
class VmBeatTest {

    @After
    fun tearDown() = VmState.reset()

    @Test
    fun `解析 proc stat 两个时间字段与 rss`() {
        // 真实格式；进程名里带空格和括号是最坑的情况
        // 字段对齐（从 state 起算）：0=state … 11=utime 12=stime … 21=rss
        val fields = MutableList(22) { "0" }
        fields[0] = "S"
        fields[11] = "150"    // utime
        fields[12] = "50"     // stime
        fields[21] = "2097152"
        val line = "12345 (qemu system aarch64) " + fields.joinToString(" ")
        val (cpu, rssPages) = parse(line)
        // 150 + 50 = 200 个 tick，USER_HZ=100 → 2000 ms
        assertEquals(2000L, cpu)
        assertEquals(2097152L, rssPages)
    }

    @Test
    fun `第一次心跳不算推进失败`() {
        VmState.reset()
        // lastCpuGrowthAt 初始为 0，此时不该报「卡住」
        assertEquals(0L, VmState.sinceCpuGrowth())
    }

    @Test
    fun `CPU 时间上涨被认作推进`() {
        VmState.reset()
        assertTrue(VmState.beat(1000, 1024))
        assertTrue(VmState.beat(3000, 1024))
        // 原地不动（抖动小于 100ms）不算推进
        assertFalse(VmState.beat(3000, 1024))
        assertFalse(VmState.beat(3050, 1024))
    }

    @Test
    fun `回归 未推进时可以算出静默时长`() {
        VmState.reset()
        VmState.beat(5000, 2048)
        // 刚刚涨过，静默时长应该是 0 附近而不是负数或巨大值
        val quiet = VmState.sinceCpuGrowth()
        assertTrue("静默时长异常：$quiet", quiet in 0..2000)
    }

    private fun parse(line: String): Pair<Long, Long> {
        val close = line.lastIndexOf(')')
        val fields = line.substring(close + 1).trim().split(' ')
        val ticks = fields[11].toLong() + fields[12].toLong()
        return Pair(ticks * 10L, fields[21].toLong())
    }
}
