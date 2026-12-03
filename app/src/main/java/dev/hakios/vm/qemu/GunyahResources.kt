package dev.hakios.vm.qemu

/** Pure resource/command policy. Resource selection is not proof of guest support. */
object GunyahResources {
    const val BASELINE_RAM_MB = 5120
    const val MAX_RAM_MB = 24576
    const val MAX_CPUS = 8
    const val BASELINE_AVAILABLE_KB = 10035200L // 9800 MiB; never lower this gate.
    private const val EXTRA_CORE_RESERVE_MB = 64L
    val RAM_CHOICES = intArrayOf(5120, 6144, 7168, 8192, 10240, 12288, 16384, 20480, 24576)

    fun ramMb(requested: Int): Int = requested.coerceIn(BASELINE_RAM_MB, MAX_RAM_MB)
    fun cpus(requested: Int, hostCores: Int): Int =
        requested.coerceIn(1, hostCores.coerceIn(1, MAX_CPUS))
    fun nearestRam(requested: Int): Int {
        val clamped = ramMb(requested)
        return RAM_CHOICES.minByOrNull { kotlin.math.abs(it - clamped) } ?: BASELINE_RAM_MB
    }
    /** Keep the prior reserve plus extra RAM and per-vCPU overhead. This is a
     * conservative start gate, not a guarantee against Android memory pressure. */
    fun requiredAvailableKb(requestedRamMb: Int, requestedCpus: Int): Long =
        BASELINE_AVAILABLE_KB + (ramMb(requestedRamMb) - BASELINE_RAM_MB).toLong() * 1024L +
            (requestedCpus.coerceIn(1, MAX_CPUS) - 1) * EXTRA_CORE_RESERVE_MB * 1024L

    fun command(qemu: String, firmware: String, payload: String, image: String,
                share: String, serial: String, ramMb: Int, cpus: Int): List<String> {
        require(ramMb in BASELINE_RAM_MB..MAX_RAM_MB)
        require(cpus in 1..MAX_CPUS)
        return listOf(qemu, "-M", "virt,gic-version=3", "-cpu", "cortex-a76",
            "-m", "${ramMb}M", "-smp", cpus.toString(),
            "-accel", "gunyah,protected=on", "-no-reboot", "-bios", firmware,
            "-device", "loader,file=$payload,addr=0xf0000000,force-raw=on",
            "-device", "loader,file=$image,addr=0x108000000,force-raw=on",
            "-device", "ramfb", "-nic", "none", "-L", share, "-display", "none",
            "-serial", "file:$serial", "-monitor", "none")
    }
}
