package dev.hakios.vm.qemu

/** Pure JVM state: serial activity is evidence of output, not proof of a healthy guest. */
class GunyahRun {
    enum class Stage(val label: String) {
        STARTING("等待虚拟机启动"), LOADER("Loader 已运行"),
        KERNEL("已见 Darwin 内核日志"), ROOT("已见根卷挂载日志"),
        USERSPACE("已见用户态启动日志"), DISPLAY("客机报告提交画面"),
    }

    data class Snapshot(
        val stage: Stage,
        val serialLines: Long,
        val lastSerialAt: Long,
        val serialTail: List<String>,
        val qemuLines: Long,
        val faultReports: Long,
        val faultAddresses: List<Long>,
        val problem: String?,
    ) {
        fun quietSeconds(now: Long): Long? =
            if (lastSerialAt == 0L) null else ((now - lastSerialAt).coerceAtLeast(0) / 1000)
    }

    private var stage = Stage.STARTING
    private var serialLines = 0L
    private var lastSerialAt = 0L
    private val serialTail = ArrayDeque<String>()
    private var qemuLines = 0L
    private var faultReports = 0L
    private val faultAddresses = linkedSetOf<Long>()
    private var problem: String? = null

    @Synchronized
    fun serial(line: String, at: Long) {
        if (line.isBlank()) return
        serialLines++
        lastSerialAt = at
        serialTail.addLast(line.take(320))
        while (serialTail.size > 12) serialTail.removeFirst()
        val next = when {
            line.contains("swap 1 layer") -> Stage.DISPLAY
            line.contains("Successfully spawned SpringBoard") -> Stage.USERSPACE
            line.contains("launchd logging initialized") || line.contains("[Subsystem: launchd]") -> Stage.USERSPACE
            line.contains("BSD root:") || line.contains("apfs: volume 0 \"System\"") -> Stage.ROOT
            line.contains("Darwin Kernel Version") -> Stage.KERNEL
            line.contains("XNULOADER") -> Stage.LOADER
            else -> stage
        }
        if (next.ordinal > stage.ordinal) stage = next
        if (line.contains("THE KERNEL HUNG", ignoreCase = true)) {
            problem = "Loader 报告内核停止响应；请保存日志。"
        }
    }

    @Synchronized
    fun qemu(line: String) {
        qemuLines++
        if (line.contains("PAGE_FAULT")) {
            faultReports++
            GunyahFaultFilter.address(line)?.let { if (faultAddresses.size < 8192) faultAddresses.add(it) }
            problem = if (line.contains("attempt=-12")) {
                "Gunyah 客机缺页失败（ENOMEM）；不能仅凭此断定是哪一层资源耗尽。"
            } else {
                "Gunyah 报告未解决的客机缺页；请保存完整日志。"
            }
        }
        if (line.contains("Failed to start VM", ignoreCase = true)) {
            problem = "Gunyah 拒绝启动 VM：${line.substringAfter("Failed to start VM").trim().take(180)}"
        }
        if (line.contains("SIGBUS") && !line.contains("handler")) {
            problem = "QEMU 报告 SIGBUS；宿主访问 LEND 内存是需要排查的原因之一。"
        }
        if (line.contains("HOST_ACCESS_BLOCKED")) {
            problem = "已在访问 LEND 私有 RAM 前主动停止；未伪造数据，请保存完整日志。"
        }
        if (line.contains("EXIT_PROTOCOL_ERROR")) {
            problem = "Gunyah 退出协议未匹配，已停止而未猜测 MMIO；请保存完整日志。"
        }
    }

    @Synchronized
    fun snapshot() = Snapshot(stage, serialLines, lastSerialAt, serialTail.toList(),
        qemuLines, faultReports, faultAddresses.toList(), problem)

    @Synchronized
    fun reset() {
        stage = Stage.STARTING
        serialLines = 0
        lastSerialAt = 0
        serialTail.clear()
        qemuLines = 0
        faultReports = 0
        faultAddresses.clear()
        problem = null
    }
}

/** Fold the UI only. The persisted file retains every original QEMU line. */
class GunyahFaultFilter(private val every: Long = 500) {
    private var reports = 0L
    private val addresses = linkedSetOf<Long>()

    @Synchronized
    fun feed(line: String): String? {
        if (!line.contains("PAGE_FAULT")) return line
        reports++
        val addr = address(line)
        val fresh = addr != null && addresses.size < 8192 && addresses.add(addr)
        // Keep the first report for EVERY address, including the four previously hidden GPAs.
        if (reports <= 3 || fresh) return line
        if (reports % every == 0L) {
            return "同类缺页报错已折叠：$reports 行，不同地址 ${addresses.size} 个；" +
                "地址=" + addresses.take(16).joinToString(",") { "0x${it.toString(16)}" } +
                "。完整原始行均保存在导出的日志文件中。"
        }
        return null
    }

    @Synchronized
    fun reset() { reports = 0; addresses.clear() }

    companion object {
        private val addressPattern = Regex("PAGE_FAULT at (?:0x)?([0-9a-fA-F]+)")
        fun address(line: String): Long? = addressPattern.find(line)?.groupValues?.get(1)?.toLongOrNull(16)
    }
}

/** Statistics emitted by QEMU itself; never substitute the su wrapper's statistics. */
object GunyahBeat {
    data class Sample(val pid: Long, val cpuMs: Long, val rssKb: Long)
    private val pattern = Regex("GH: BEAT pid=(\\d+) cpu_ms=(\\d+) rss_kb=(\\d+)")
    fun parse(line: String): Sample? {
        val groups = pattern.find(line)?.groupValues ?: return null
        val pid = groups[1].toLongOrNull() ?: return null
        val cpu = groups[2].toLongOrNull() ?: return null
        val rss = groups[3].toLongOrNull() ?: return null
        return if (pid > 1 && cpu >= 0 && rss > 0) Sample(pid, cpu, rss) else null
    }
}
