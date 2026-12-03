package dev.hakios.vm.qemu

import android.os.Build

/**
 * 一颗 SoC 的硬件虚拟化能力。
 *
 * @param id   原始型号（`SM8750`、`MT6989` …）
 * @param name 营销名（「骁龙 8 Elite」「天玑 9300」…）
 * @param gunyah 高通 Gunyah（8 Gen 2 起，`/dev/gunyah`）
 * @param geniezone 联发科 GenieZone（天玑 9000 起，`/dev/gzvm`）
 * @param mthpSingle 支持单页大小的 MTHP（Gunyah 机型上才有意义）
 */
data class SocInfo(
    val id: String,
    val name: String,
    val gunyah: Boolean = false,
    val geniezone: Boolean = false,
    val mthpSingle: Boolean = false,
)

/**
 * SoC 能力表。
 *
 * 这张表的来源是把 DroidVM（`cn.classfun.droidvm`）里的 `assets/data/gunyah.yaml`
 * 与它自带的 crosvm/QEMU 二进制对照出来的：**哪些 SoC 有 Gunyah、哪些版本能跑**。
 *
 * 为什么 App 需要这张表：`/dev/gunyah` 在不在只有一半信息。
 * 有些机器系统层根本没把节点暴露给应用，有些 SoC 干脆没有 Gunyah。
 * 把型号映射成能力之后，界面才能说人话：
 * 「你这台是 SM8750（骁龙 8 Elite），芯片支持 Gunyah，但这套 QEMU 没编 gunyah 加速器」
 * 比一句「芯片支持，用不了」有用得多，也解释了为什么有的机型能硬件加速、有的不能。
 *
 * 表里只放能确认的型号；查不到就返回 null，由调用方按「未知」处理，不猜。
 */
object SocCapabilities {

    private val TABLE: List<SocInfo> = buildList {
        // ---- 高通：支持 Gunyah（骁龙 8 Gen 2 起）----
        add(SocInfo("SM8550", "骁龙 8 Gen 2", gunyah = true))
        add(SocInfo("SG8350P", "骁龙 8 Gen 3", gunyah = true))
        listOf("SM8650", "SM8650AA", "SM8650AB", "SM8650AC", "SM8650Q", "SM8650QAA", "SM8650QAB")
            .forEach { add(SocInfo(it, "骁龙 8 Gen 3", gunyah = true, mthpSingle = true)) }
        listOf("SM8735", "SM8735P").forEach {
            add(SocInfo(it, "骁龙 8s Gen 4", gunyah = true))
        }
        listOf("SM8750", "SM8750AB", "SM8750AC", "SM8750P", "SM87503AB").forEach {
            add(SocInfo(it, "骁龙 8 Elite", gunyah = true))
        }
        listOf("SM8845", "SM8850", "SM8850AC", "SM8850P").forEach {
            add(SocInfo(it, "骁龙 8 Elite Gen 5", gunyah = true))
        }

        // ---- 联发科：GenieZone（天玑 9000 起）----
        add(SocInfo("MT6983", "天玑 9000", geniezone = true))
        add(SocInfo("MT6985", "天玑 9200", geniezone = true))
        add(SocInfo("MT6989", "天玑 9300", geniezone = true))
        add(SocInfo("MT6991", "天玑 9400", geniezone = true))
    }

    /** 型号 → 能力。`raw` 可以是 `Build.SOC_MODEL`、`/proc/cpuinfo` 的 Hardware 整行。 */
    fun lookup(raw: String?): SocInfo? {
        if (raw.isNullOrBlank()) return null
        val normalized = normalize(raw)
        // 精确命中优先：/proc/cpuinfo 里常是「Qualcomm Technologies, Inc SM8750」这种整行
        TABLE.firstOrNull { normalized == it.id }?.let { return it }
        // 再做包含匹配，长 ID 先试，避免 SM8750 命中 SM87503AB 之类的子串
        return TABLE.sortedByDescending { it.id.length }
            .firstOrNull { normalized.contains(it.id) }
    }

    private fun normalize(raw: String): String =
        raw.uppercase().replace(",", " ").replace("-", " ").trim()

    /**
     * 探测本机 SoC。
     *
     * 顺序：`Build.SOC_MODEL`（API 31+，最准）→ `/sys/devices/soc0/machine` →
     * `/proc/cpuinfo` 的 Hardware 行。都读不到返回 null。
     * 只读文件，不执行命令，放在后台线程调用。
     */
    fun detect(): SocInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            lookup(Build.SOC_MODEL)?.let { return it }
        }
        lookup(readFirstLine("/sys/devices/soc0/machine"))?.let { return it }
        lookup(readProcCpuinfoHardware())?.let { return it }
        return null
    }

    private fun readFirstLine(path: String): String? = try {
        java.io.File(path).takeIf { it.exists() }?.readText()?.lineSequence()?.firstOrNull()
    } catch (e: Exception) {
        null
    }

    private fun readProcCpuinfoHardware(): String? = try {
        java.io.File("/proc/cpuinfo").takeIf { it.exists() }?.useLines { lines ->
            lines.firstOrNull { it.startsWith("Hardware", ignoreCase = true) }
        }
    } catch (e: Exception) {
        null
    }
}
