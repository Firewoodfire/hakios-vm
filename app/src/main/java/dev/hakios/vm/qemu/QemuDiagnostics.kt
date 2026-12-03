package dev.hakios.vm.qemu

/**
 * 把 QEMU 的退出码 + 日志尾巴翻译成人能看懂的一句话。
 *
 * 为什么需要它：真机上能看到的只有应用自己的日志，拿回来的是两条 `exec: ...` 之后就没了。
 * 「进程没了」这个信息量等于零——是内存没申请到？是被系统 OOM killer 拉走？还是
 * 我们的参数根本不被这个版本的 QEMU 认？这三种情况的处理方式完全不同，
 * 所以判定必须发生在进程死掉的那一瞬间，并且尽量只依赖我们手上有证据的东西。
 *
 * 判定顺序：先看 QEMU 自己打印的错误签名（最准），再看退出信号，最后按 RAM 大小给推断。
 */
object QemuDiagnostics {

    /** 一条诊断结果：给用户看的标题 + 细节 + 可以试的办法。 */
    data class Verdict(
        val title: String,
        val detail: String,
        val hint: String,
    )

    /**
     * @param exitCode 进程退出码；被信号杀掉时 QEMU/Java 会给出 128+signal 或负数
     * @param log      最近若干行日志（我们抓的是 stderr，QEMU 的错误都在里面）
     * @param guestRamMb 本次申请的 guest RAM
     * @param booted   是否已经看到内核接管的标记
     */
    fun diagnose(exitCode: Int, log: List<String>, guestRamMb: Int, booted: Boolean): Verdict {
        // 这里**不能**再 takeLast —— 调用方传进来的是「关键行（在最前）+ 最近 200 行」，
        // 一 takeLast 就把关键行全裁掉了，等于白做。
        // 上限 1500 行只是为了别把整份 2 万行拼成字符串：日志洪水时字符串拼接本身也是开销。
        val tail = if (log.size <= 1500) {
            log.joinToString("\n")
        } else {
            // take(300) 保头部关键行 + takeLast(1200) 保尾部真实报错。
            // 原来的 take(1300) 只取最早的 1300 行，QEMU 最后那句报错永远进不来。
            (log.take(300) + log.takeLast(1200)).joinToString("\n")
        }
        // QEMU 实际打的是小写 "cannot allocate memory"，而 error_setg 系列有的地方是大写开头。
        // 这里统一小写比较，别再踩一次「写对了文案、匹配漏了大写」。
        val low = tail.lowercase()

        // This is an intentional failed test, never successful MMIO emulation.
        if (low.contains("host_access_blocked")) {
            return Verdict("已阻止宿主访问私有内存",
                "QEMU 在读写 LEND 私有 RAM 前主动停止，未返回伪造数据。退出码 $exitCode。",
                "保存完整日志中的 HOST_ACCESS_BLOCKED、HOST_ACCESS_CONTEXT 和 CODE_ANCHOR；据此区分直接 MMIO 与设备 DMA。无需重复运行同一版。")
        }
        if (low.contains("exit_protocol_error")) {
            return Verdict("Gunyah 退出协议不匹配",
                "收到未知退出原因或无效 MMIO 参数；未把未知数据当作 MMIO 继续执行。退出码 $exitCode。",
                "保存完整日志中的 EXIT_PROTOCOL_ERROR，需要核对真实设备 UAPI。不要切换内存或返回零值掩盖错误。")
        }
        // Gunyah-specific evidence takes precedence over generic host RAM guesses.
        if (low.contains("page_fault") && low.contains("attempt=-12")) {
            return Verdict("Gunyah 客机缺页失败",
                "内核转交了 ENOMEM 缺页错误；这不证明宿主可用内存不足，也不能据此确定页表池容量。退出码 $exitCode。",
                "保存完整日志文件，核对故障 GPA、LEND 覆盖范围及 SIGBUS 记录；不要自动降低内存或开启 VNC 读私有内存。")
        }
        if (low.contains("failed to start vm")) {
            return Verdict("Gunyah 拒绝启动 VM",
                "VM_START 返回错误。注册内存成功不代表 VM 能启动；请看日志中的 errno。退出码 $exitCode。",
                "发送完整日志。优先核对内存区域与 DTB/共享区配置，不把 ENODEV 直接解释成缺少 ramfb。")
        }
        if (exitCode == 135 || low.contains("signal: 7 (sigbus)")) {
            return Verdict("QEMU 总线异常（SIGBUS）",
                "QEMU 发生总线异常；新版不会把故障地址偷偷换成零页继续运行。退出码 $exitCode。",
                "保存日志中的 HVA/GPA 与 LEND 区域；需要区分受保护内存访问与其他映射故障。")
        }

        // ---- 1. QEMU 自己说的话，优先级最高 ----
        if (low.contains("cannot allocate memory") || low.contains("enomem") ||
            low.contains("not enough memory") || low.contains("out of memory")
        ) {
            return Verdict(
                "内存申请失败",
                "QEMU 要申请 ${guestRamMb} MB 的 guest 内存，系统没给。\n" +
                    "退出码 $exitCode。",
                "把内存调小（先试 6 GB），或者在后台把其他大应用清掉再来。",
            )
        }
        if (low.contains("killed by the oom killer")) {
            return Verdict(
                "被系统回收",
                "进程被系统的内存管理杀掉了（不是 QEMU 自己退出的）。",
                "把内存调小一档；安卓自己也要活，给 guest 的内存不能超过总内存减 2 GB。",
            )
        }
        // 大内存档最常见的死法：ram.img 要按 -m 撑到 24.5 GiB，
        // /data 若是 f2fs 或用户分区被切过，可能根本建不出这么大的文件。
        // 这两个签名来自 fallocate / ftruncate 失败：QEMU 说的是 "You can use 'qemu-img resize'"
        // 或 "Failed to resize ... Invalid argument"，ext4 上则是 "File too large"。
        if (low.contains("file too large") || low.contains("efbig") ||
            low.contains("failed to resize") || low.contains("could not resize") ||
            low.contains("invalid argument") && low.contains("ram.img")
        ) {
            return Verdict(
                "内存文件建不出来",
                "QEMU 要把 ram.img 撑到 ${guestRamMb + 512} MB（guest 内存 + 512 MB），" +
                    "这个文件系统拒绝了。\n退出码 $exitCode。\n\n" +
                    "常见原因：/data 是 f2fs（单文件上限 3.94 TB 但稀疏区上的 fallocate 行为不同），" +
                    "或者 ROM 限制了单个文件的大小。",
                "把内存降到 10 GB 再试 —— 6～10 GB 档用的是 loader 自动窗口，" +
                    "ram.img 也只要 6.5～10.5 GB，不会碰到这个上限。",
            )
        }
        if (low.contains("no space left") || low.contains("enospc")) {
            return Verdict(
                "存储空间不足",
                "撑大 ram.img 时把 /data 写满了。\n退出码 $exitCode。",
                "清理出 ${(guestRamMb / 1024) + 3} GB 以上自由空间，或者把内存降到 6 GB 再试。",
            )
        }
        if (low.contains("shm_open") || low.contains("/dev/shm")) {
            return Verdict(
                "共享内存不可用",
                "系统没有给 /dev/shm 或相关的共享内存支持，QEMU 起不来。\n退出码 $exitCode。",
                "这是 ROM 的限制。请把日志发我，我换个内存后端。",
            )
        }
        if (low.contains("unable to find a suitable device") || low.contains("no such device")) {
            return Verdict(
                "虚拟设备缺失",
                "QEMU 找不到要模拟的设备。\n退出码 $exitCode。",
                "多半是这台设备缺少某个 QEMU 后端（ramfb / virtio-input），日志发我看具体是哪一个。",
            )
        }
        if (low.contains("could not open") || low.contains("permission denied")) {
            return Verdict(
                "文件读不了",
                "QEMU 打不开某个磁盘或固件文件。\n退出码 $exitCode。",
                "把日志发我，里面会写清是哪个路径。",
            )
        }
        if (low.contains("invalid parameter") || low.contains("invalid option") ||
            low.contains("unrecognized")
        ) {
            return Verdict(
                "参数不被支持",
                "这个 QEMU 版本不认识我们传的参数。\n退出码 $exitCode。",
                "把日志发我，这是版本不匹配，改参数就行。",
            )
        }

        // ---- 2. 信号 ----
        val signal = when {
            exitCode == 9 || exitCode == -9 || exitCode == 137 -> 9      // SIGKILL
            exitCode == 11 || exitCode == -11 || exitCode == 139 -> 11   // SIGSEGV
            exitCode == 6 || exitCode == -6 || exitCode == 134 -> 6      // SIGABRT
            else -> 0
        }
        when (signal) {
            9 -> return Verdict(
                "被强制结束",
                "进程收到 SIGKILL，是系统或我们主动杀的。启动用的内存是 ${guestRamMb} MB，"
                    + "这个量在多数手机上已经接近上限。",
                "把内存调小到 6 GB 再试一次。",
            )
            11 -> return Verdict(
                "模拟器崩溃（SIGSEGV）",
                "QEMU 段错误退出了（SIGSEGV），退出码 $exitCode。\n" +
                    if (guestRamMb > 12288)
                        "这次给的是 ${guestRamMb} MB —— 大内存确实可能踩到宿主限制；" +
                            "但如果它连一行输出都没有就崩，那就是二进制或某个依赖库在加载阶段" +
                            "就失败了，跟 guest 无关。"
                    else
                        "如果它连一行输出都没有就崩，说明问题不在 guest 内核、也不在内存，" +
                            "而在二进制本身或它依赖的某个库。",
                "点「抓崩溃现场（root）」→ 复制日志发我。dmesg 里那行 segfault 会直接指出" +
                    "是哪个文件、哪个地址出的错。",
            )
            6 -> return Verdict(
                "模拟器异常退出",
                "QEMU 触发断言中止（SIGABRT）。",
                "日志尾部会写是哪条断言，发我看看。",
            )
        }

        // ---- 3. 没有线索时，按「走到哪一步」说 ----
        if (!booted) {
            return Verdict(
                "虚拟机启动失败",
                "QEMU 在还没进入内核之前就退出了，退出码 $exitCode，日志里没有明确错误。",
                "可能是内存不够或设备缺少支持。把日志（右上角「日志」）复制发我。",
            )
        }
        return Verdict(
            "虚拟机中途退出",
            "内核已经接管，但在 ${guestRamMb} MB 内存下又退出了，退出码 $exitCode。",
            "这种多半是内存不够被系统掐断，调小内存或清理后台再试。",
        )
    }
}
