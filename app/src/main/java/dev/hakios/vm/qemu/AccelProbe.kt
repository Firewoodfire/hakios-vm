package dev.hakios.vm.qemu

import java.io.File

/**
 * 回答一个问题：**这台机器到底能不能让 guest 的指令跑在真 CPU 上？**
 *
 * 为什么不能只看 `/dev/kvm` 在不在：
 *
 * 骁龙 8 Gen 2 起的机型（含 8 Elite）由 **Gunyah** 占着 EL2，内核跑在 EL1。
 * Gunyah 只在 `/dev/gunyah` 暴露接口。这个接口确实能用 —— DroidVM（「骁龙虚拟机」）
 * 就是用自己 fork 的 QEMU 10.0 走 `-accel gunyah` 把 Windows/Linux 跑起来的 ——
 * 但**我们这套 QEMU 11.1.3 里没有 gunyah 加速器**（二进制里连 "gunyah" 三个字都没有）。
 * 也就是说：**芯片支持硬件虚拟化 ≠ 我们的 QEMU 能用上**。这两件事必须分开讲，
 * 否则用户会以为买台好手机就能几分钟进系统。
 *
 * 所以这里的产物是 [Accel]：一个枚举 + 一句人话 + 一句「为什么」。
 * 界面只负责展示，判断逻辑可以单测。
 */
object AccelProbe {

    enum class Kind {
        /** /dev/kvm 可读写，QEMU 能用 `-accel kvm`。 */
        KVM,

        /** 高通 Gunyah 在（8 Gen 2 以上），但我们这套 QEMU 没编进去。 */
        GUNYAH,

        /** 联发科 GenieZone（天玑 9000 以上），QEMU 同样接不上。 */
        GENIEZONE,

        /** AT_HWCAP 里有 HWCAP_CPUID：说明 CPU 确实支持虚拟化扩展，但 EL2 没给内核。 */
        HWCAP_EL2,

        /** 什么都没探到，只能 TCG。 */
        NONE,
    }

    data class Accel(
        val kind: Kind,
        /** 界面上那一行的值，短。 */
        val label: String,
        /** 展开说明，讲清「为什么不能更快」。 */
        val detail: String,
        /** 探测到的 SoC（可能为 null）。界面可以顺便显示型号。 */
        val soc: SocInfo? = null,
    ) {
        val qemuCanUseIt: Boolean get() = kind == Kind.KVM
    }

    /**
     * @param hasKvm      /dev/kvm 存在且可读写
     * @param hasGunyah   /dev/gunyah 存在（高通 8 Gen 2+）
     * @param hasGenieZone /dev/gzvm 存在（天玑 9000+）
     * @param hwcapEl2    AT_HWCAP 含 HWCAP_CPUID，间接说明 CPU 有虚拟化扩展
     */
    fun judge(
        hasKvm: Boolean,
        hasGunyah: Boolean,
        hasGenieZone: Boolean,
        hwcapEl2: Boolean,
        soc: SocInfo? = null,
    ): Accel = when {
        hasKvm -> Accel(
            Kind.KVM,
            "KVM 硬件加速",
            "guest 指令直接跑在真 CPU 上，启动时间从几十分钟降到几分钟。" +
                (soc?.let { "\n本机：${it.id}（${it.name}）。" } ?: ""),
            soc,
        )

        hasGunyah -> Accel(
            Kind.GUNYAH,
            "芯片支持" + (soc?.name?.let { "（$it）" } ?: "") + "，这套 QEMU 用不了",
            buildString {
                append("本机 SoC：")
                if (soc != null) {
                    append("${soc.id}（${soc.name}），")
                } else {
                    // 老版本系统上 Build.SOC_MODEL 可能为空，别把话说死
                    append("未知型号（骁龙 8 Gen 2 及以上的高通机型通常支持 Gunyah），")
                }
                append("硬件虚拟化由高通 Gunyah 提供（/dev/gunyah 存在）。\n")
                append(
                    "Gunyah 本身是能用的：DroidVM 就自带一个带 gunyah 加速器的 QEMU 分支" +
                        "（qemu-10.0.2 + gunyah-accel），配合 crosvm 和 edk2-gunyah 固件，" +
                        "可以让 Linux 客机接近原生速度。\n"
                )
                append(
                    "但本项目这份 QEMU 二进制里没有 gunyah 加速器（实测 grep 不到任何 gunyah 符号），" +
                        "只能走 TCG。要真正用上，得换一个带 gunyah 补丁的 QEMU 并重新验证 iOS 引导 —— " +
                        "属于大工程，不是改个参数就能开。"
                )
            },
            soc,
        )

        hasGenieZone -> Accel(
            Kind.GENIEZONE,
            "芯片支持" + (soc?.name?.let { "（$it）" } ?: "") + "，这套 QEMU 用不了",
            "本机 SoC：" + (soc?.let { "${it.id}（${it.name}）" } ?: "未知型号") + "，" +
                "硬件虚拟化由联发科 GenieZone 提供（/dev/gzvm 存在）。" +
                "这套 QEMU 没有 GenieZone 加速器，接不上，只能软件模拟。",
            soc,
        )

        hwcapEl2 -> Accel(
            Kind.HWCAP_EL2,
            "CPU 支持，内核未开放",
            "CPU 本身有虚拟化扩展，但内核没把 EL2 交给它，也没暴露 /dev/kvm，只能软件模拟。" +
                (soc?.let { "\n本机：${it.id}（${it.name}）。" } ?: ""),
            soc,
        )

        else -> Accel(
            Kind.NONE,
            "软件模拟（慢）",
            "这台机器没有可用的硬件虚拟化接口，全部指令由 TCG 翻译执行。" +
                when {
                    soc == null -> ""
                    // SoC 表说它支持，但节点没出现：是系统没开，不是芯片不行
                    soc.gunyah || soc.geniezone ->
                        "\n本机 ${soc.id}（${soc.name}）按规格是支持硬件虚拟化的，" +
                            "但系统没把 /dev/gunyah 或 /dev/gzvm 暴露给应用，所以这里也接不上。"
                    else -> "\n本机：${soc.id}（${soc.name}）。"
                },
            soc,
        )
    }

    /** 按真实文件系统探测。调用方负责放到后台线程 —— 读 /proc 会有一次 IO。 */
    fun probe(): Accel {
        fun rw(path: String): Boolean = File(path).let { it.exists() && it.canRead() && it.canWrite() }
        return judge(
            hasKvm = rw("/dev/kvm"),
            hasGunyah = File("/dev/gunyah").exists(),
            hasGenieZone = File("/dev/gzvm").exists(),
            hwcapEl2 = hwcapHasCpuid(),
            soc = SocCapabilities.detect(),
        )
    }

    /**
     * /proc/self/auxv 是「键、值、键、值」排列的 64 位字。
     * AT_HWCAP = 16，HWCAP_CPUID = 1<<19，有它就说明 CPU 报告了虚拟化/CPUID 相关扩展。
     * 读不到就返回 false —— 这只是个补充信号，不能因为读不到就报「支持」。
     */
    private fun hwcapHasCpuid(): Boolean = try {
        val raw = File("/proc/self/auxv").readBytes()
        val n = raw.size / 8
        var hwcap = 0L
        for (i in 0 until n - 1) {
            var key = 0L
            var value = 0L
            for (b in 0 until 8) {
                key = key or ((raw[i * 8 + b].toLong() and 0xFF) shl (8 * b))
                value = value or ((raw[(i + 1) * 8 + b].toLong() and 0xFF) shl (8 * b))
            }
            if (key == 16L) { hwcap = value; break }
        }
        (hwcap and (1L shl 19)) != 0L
    } catch (e: Exception) {
        false
    }
}
