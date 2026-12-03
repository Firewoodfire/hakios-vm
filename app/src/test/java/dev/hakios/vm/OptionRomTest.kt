package dev.hakios.vm

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * option ROM 桩的格式校验。
 *
 * 真机现象（1.2.3）：probe 已经通过、QEMU 真的跑起来了，但每个内存档位都在 0.2 秒内
 * 退出码 1，日志只有一行
 *     libqemu-system-aarch64.so: failed to find romfile "efi-virtio.rom"
 * 但**没有任何一行说「哪个设备缺 ROM」**，QEMU 在 main() 里就退出了。
 *
 * 修法是给一份 1 KB 的合法空 ROM。这个 guest 不是 x86，没有 BIOS 会去执行它，
 * QEMU 只做头部格式检查（pc_system_parse_flat_binary），所以这里钉住的就是那个格式：
 *   ① 55 AA 签名
 *   ② size 字段 = 文件长度 / 512，必须是 2 的幂次块数（BIOS 规范）
 *   ③ PnP 结构 "PCIR"，位于 512 字节以内，长度字段自洽
 *   ④ 入口偏移落在文件内，第一条指令是 ret（0xC3）
 */
class OptionRomTest {

    private val rom = File(
        "src/main/assets/qemu-share/efi-virtio.rom",
    ).takeIf { it.exists() }
        ?: File("app/src/main/assets/qemu-share/efi-virtio.rom")

    @Test
    fun `文件存在且是 1 KB 的整数倍`() {
        assertTrue("找不到 efi-virtio.rom，路径试过两个：${rom.absolutePath}", rom.exists())
        val len = rom.length()
        assertEquals("大小应该是 512 的整数倍", 0L, len % 512)
        assertTrue("至少要 512 字节，现在是 $len", len >= 512)
    }

    @Test
    fun `传统头 55AA 与 size 字段自洽`() {
        val d = rom.readBytes()
        assertEquals("签名第一字节", 0x55, d[0].toInt() and 0xff)
        assertEquals("签名第二字节", 0xAA, d[1].toInt() and 0xff)

        val blocks = d[2].toInt() and 0xff
        assertEquals(
            "size 字段（$blocks 块）必须等于 文件长度/512（${d.size / 512} 块）",
            d.size / 512,
            blocks,
        )
        // BIOS 规范：块数必须是 2 的幂，否则某些实现在扫描时会跳过这块 ROM
        assertTrue("块数 $blocks 必须是 2 的幂", blocks and (blocks - 1) == 0)
    }

    @Test
    fun `入口跳转指向文件内的一条 ret`() {
        val d = rom.readBytes()
        // 0x03 起是入口，用 0xEB 短跳（EB rel8）
        assertEquals("入口应该是短跳 0xEB", 0xEB, d[3].toInt() and 0xff)
        val rel = d[4].toInt()          // 有符号
        val entry = 5 + rel             // 跳转基准是「下一条指令」
        assertTrue("入口 $entry 越界（文件 ${d.size} 字节）", entry in 0 until d.size)
        assertEquals(
            "入口 0x%02x 的第一条指令应该是 ret（0xC3）".format(entry),
            0xC3,
            d[entry].toInt() and 0xff,
        )
    }

    @Test
    fun `PnP 结构 PCIR 在前 512 字节内而且长度自洽`() {
        val d = rom.readBytes()
        val idx = (0 until minOf(512, d.size - 4))
            .firstOrNull {
                d[it] == 'P'.code.toByte() &&
                    d[it + 1] == 'C'.code.toByte() &&
                    d[it + 2] == 'I'.code.toByte() &&
                    d[it + 3] == 'R'.code.toByte()
            }
        assertTrue("前 512 字节里找不到 PCIR 结构", idx != null)
        val p = idx!!

        val structLen = (d[p + 10].toInt() and 0xff) or ((d[p + 11].toInt() and 0xff) shl 8)
        assertEquals("PnP 结构长度应该是 0x18", 0x18, structLen)
        assertEquals("结构类型应该是 0x03（PCI 数据）", 0x03, d[p + 12].toInt() and 0xff)
        assertTrue("结构必须完整落在文件内", p + structLen <= d.size)

        // 厂商 ID 0x1AF4（Red Hat / virtio）
        val vendor = (d[p + 4].toInt() and 0xff) or ((d[p + 5].toInt() and 0xff) shl 8)
        assertEquals("厂商 ID 应该是 0x1AF4（virtio）", 0x1AF4, vendor)
    }
}
