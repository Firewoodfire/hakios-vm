package dev.hakios.vm.qemu

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * XNUP 容器（`payload.bin`）的只读解析 + cmdline 原地改写。
 *
 * 为什么需要它：`loader_return_after` / `epoch` / `virtio_input` 这些**不属于 QEMU 命令行的参数**
 * 写在 payload 的 `cmdline` 条目里，由 loader 读出来再拼进内核的 boot-args。
 * APK 里带的是构建时那一条（`epoch` 是构建那一刻的时间戳），想改只能改这个文件。
 *
 * 格式（小端，与 `xnuloader/mkpayload.py` 逐字对应）：
 *
 * ```
 * 0   u32 magic "XNUP" (0x50554E58)   4   u32 size（头部之后的字节数）
 * 8   char name[16], u32 size, u32 reserved, data（补 0 到 16 字节对齐）
 * ... 空名字的条目表示结束
 * ```
 *
 * 改写的做法是「新值不比旧值长就在原位置换掉、把 size 和末尾的 0 一并调整」——
 * 容器没有全局偏移表，条目之间只靠 size 顺序推进，所以原地改长度是安全的，
 * 而且 21 MB 的内核镜像一个字节都不用动。值变长了就由调用方重新生成 payload。
 *
 * 纯 Kotlin 标准库，没有 android 依赖，可以在 JVM 单测里直接跑。
 */
object Payload {

    const val MAGIC = 0x50554E58
    const val NAME_FIELD = 16
    const val ENTRY_HEADER = 24      // name[16] + size + reserved
    const val ALIGN = 16

    data class Entry(val name: String, val dataOffset: Long, val size: Int)

    /** 解析条目表；不是合法 XNUP 就返回空列表。 */
    fun entries(file: File): List<Entry> {
        if (!file.exists() || file.length() < 8) return emptyList()
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(8)
            raf.readFully(head)
            val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.int != MAGIC) return emptyList()
            val listed = mutableListOf<Entry>()
            val total = file.length()
            var at = 8L
            // 头部那个 size 各家写法不一（mkpayload.py 写「大小 + 8」，有的版本不含末尾的
            // 结束标记），差不到一个条目头，所以一律以文件长度为准，读到不合规就停。
            while (at + ENTRY_HEADER <= total) {
                val raw = ByteArray(ENTRY_HEADER)
                raf.seek(at)
                raf.readFully(raw)
                val name = String(raw, 0, NAME_FIELD, Charsets.US_ASCII).substringBefore('\u0000')
                // 条目名只可能是 ASCII 字母数字加 . _；读到别的说明已经进了数据区，收手
                if (name.isEmpty() || name.any { !it.isLetterOrDigit() && it != '.' && it != '_' }) break
                val size = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt(NAME_FIELD)
                val dataAt = at + ENTRY_HEADER
                if (size < 0 || dataAt + size > total) break
                listed += Entry(name, dataAt, size)
                at = dataAt + size + ((ALIGN - size % ALIGN) % ALIGN)
            }
            return listed
        }
    }

    /** 读某个条目的文本内容（去掉末尾的 NUL），没有就返回 null。 */
    fun text(file: File, name: String): String? {
        val e = entries(file).firstOrNull { it.name == name } ?: return null
        if (e.size <= 0) return null
        val buf = ByteArray(e.size)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(e.dataOffset)
            raf.readFully(buf)
        }
        return String(buf, Charsets.US_ASCII).substringBefore('\u0000')
    }

    /**
     * 把 `cmdline` 条目改成 [cmdline]。
     *
     * 成功返回 true；条目不存在、或新值比原来的空间长（放不下且不能原地扩容）返回 false，
     * 由调用方决定要不要重新生成 payload。**只在真的不一致时才写盘**，
     * 所以每次启动都调一遍也不会多出 IO。
     */
    fun writeCmdline(file: File, cmdline: String): Boolean = writeText(file, "cmdline", cmdline)

    /**
     * 把任意文本条目改成 [value]（同一套「放不下就不动」的规矩）。
     *
     * 目前用到的是 `physbase`：loader 用它强制内核内存窗口的起点。值是个 8 位十六进制数，
     * `00000000` 等价于「不强制」（`loader.c` 里判断 `pi->forced_base != 0`），
     * 所以同一份 payload 靠改写这一个条目就能在「自动窗口」和「锁定窗口」之间切换。
     */
    fun writeText(file: File, name: String, value: String): Boolean {
        val e = entries(file).firstOrNull { it.name == name } ?: return false
        val current = text(file, name) ?: ""
        if (current == value) return true
        if (!fits(file, name, value)) return false

        val bytes = value.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        // 占位不涨才换得动，因为后面的条目一个字节都不挪 —— 容器靠 size 顺序推进，
        // 改了占位就会把后面的 rdres / kernel.ver 读花。fits 保证的正是这一点。
        val oldSlot = alignUp(e.size)

        // 结束标记（空名字的条目）紧跟最后一条条目的对齐末尾。loader 拿头部这个总长算遍历边界，
        // 所以它必须正好指向结束标记的起点：小了会把后面的条目关在门外，大了会读进补零区。
        val last = entries(file).last()
        val endMarkerAt = last.dataOffset + last.size + ((ALIGN - last.size % ALIGN) % ALIGN)

        // 只覆盖自己那一段，尾部剩下的 0 保留（读取方只认 size）
        val buf = ByteArray(oldSlot)
        System.arraycopy(bytes, 0, buf, 0, bytes.size)
        RandomAccessFile(file, "rwd").use { raf ->
            // 先写数据再改 size：中途掉电最多留下垃圾字节，不会让条目长度指向未知区域
            raf.seek(e.dataOffset)
            raf.write(buf)
            raf.seek(e.dataOffset - 4)   // 条目头 = name[16] + size(u32) + reserved(u32)
            raf.write(
                ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size).array()
            )
            // 头部那个总长也要跟着改成「结束标记为止」：loader 是拿它算遍历边界的
            // （p + size 就是它敢读的最远处），写小了等于把 cmdline 自己关在门外，
            // 写大了会读到结束标记之后的补零区。所以两头都要对。
            raf.seek(4)
            raf.write(
                ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt((endMarkerAt - 8).toInt()).array()
            )
        }
        return true
    }

    /**
     * cmdline 条目还能装多少字节（含末尾 NUL，按 16 字节对齐算）。
     * 用来判断「换一条更长的 cmdline 会不会撑破容器」，UI 用不上，诊断时用。
     */
    fun cmdlineRoom(file: File): Int {
        val e = entries(file).firstOrNull { it.name == "cmdline" } ?: return 0
        return e.size + ((ALIGN - e.size % ALIGN) % ALIGN)
    }

    /**
     * `cmdline` 能不能原地换成 [cmdline]：条目存在、且两者补齐后的占位一样大。
     *
     * 单独拎出来是因为「能不能改」和「改了写没写对」是两件事，
     * 前者能一眼看懂，也就能一条断言钉住（见 PayloadTest）。
     */
    fun cmdlineFits(file: File, cmdline: String): Boolean = fits(file, "cmdline", cmdline)

    /** 任意条目能不能原地换成 [value]。 */
    fun fits(file: File, name: String, value: String): Boolean {
        val e = entries(file).firstOrNull { it.name == name } ?: return false
        val need = value.toByteArray(Charsets.US_ASCII).size + 1      // + 末尾 NUL
        return alignUp(need) <= alignUp(e.size)
    }

    /** 按 16 字节对齐后的占位。 */
    fun alignUp(n: Int): Int = n + ((ALIGN - n % ALIGN) % ALIGN)

    /** payload 是否看起来可用（magic 对、至少含 kernel 条目）。 */
    fun looksValid(file: File): Boolean = try {
        val names = entries(file).map { it.name }
        names.contains("kernel")
    } catch (e: IOException) {
        false
    }
}
