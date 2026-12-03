package dev.hakios.vm

import dev.hakios.vm.qemu.GunyahResources
import dev.hakios.vm.qemu.QemuLauncher
import org.junit.Assert.*
import org.junit.Test

class GunyahResourcesTest {
    private fun command(ram: Int, cpus: Int) = GunyahResources.command(
        "qemu", "boot.fd", "payload.bin", "system.raw", "share", "serial.log", ram, cpus)
    private fun value(args: List<String>, key: String) = args[args.indexOf(key) + 1]

    @Test fun selectedRamAndCoreCountReachCommand() {
        for (ram in GunyahResources.RAM_CHOICES) for (cpu in 1..8) {
            val args = command(ram, cpu)
            assertEquals("${ram}M", value(args, "-m"))
            assertEquals(cpu.toString(), value(args, "-smp"))
        }
    }
    @Test fun resourceUnlockKeepsHardwareProtectionAndNoRootNetworkMonitor() {
        val args = command(16384, 8)
        assertEquals("gunyah,protected=on", value(args, "-accel"))
        assertFalse(args.contains("-vnc")); assertFalse(args.contains("-qmp"))
        assertTrue(args.any { it.contains("addr=0x108000000") })
    }
    @Test fun baselineGateIsNotLowered() {
        assertEquals(10035200L, GunyahResources.requiredAvailableKb(5120, 1))
        assertEquals(10035200L, GunyahResources.requiredAvailableKb(1, 0))
    }
    @Test fun largerRamRaisesGateOneForOne() {
        assertEquals(10824L * 1024, GunyahResources.requiredAvailableKb(6144, 1))
        assertEquals(21064L * 1024, GunyahResources.requiredAvailableKb(16384, 1))
    }
    @Test fun moreCoresKeepAdditionalHeadroom() {
        assertEquals(10248L * 1024, GunyahResources.requiredAvailableKb(5120, 8))
        assertTrue(GunyahResources.requiredAvailableKb(8192, 8) >
            GunyahResources.requiredAvailableKb(8192, 1))
    }
    @Test fun memoryAndCpuCapsAreSafeForInvalidInputs() {
        assertEquals(5120, GunyahResources.ramMb(Int.MIN_VALUE))
        assertEquals(24576, GunyahResources.ramMb(Int.MAX_VALUE))
        assertEquals(1, GunyahResources.cpus(8, 0))
        assertEquals(4, GunyahResources.cpus(8, 4))
        assertEquals(8, GunyahResources.cpus(Int.MAX_VALUE, 128))
    }
    @Test fun gunyahCanUseFiveGiBWhileLegacyKeepsSixGiBMinimum() {
        assertEquals(5120, QemuLauncher.Config(ramMb = 5120, gunyah = true).effectiveRamMb)
        assertEquals(6144, QemuLauncher.Config(ramMb = 5120, gunyah = false).effectiveRamMb)
        assertEquals(5120, GunyahResources.nearestRam(5120))
    }
    @Test fun frozenCpuCountMatchesCommandAndKernelArgument() {
        val cfg = QemuLauncher.Config(ramMb = 7168, cpus = 8, gunyah = true)
        val cpu = cfg.effectiveCpus
        assertEquals(cpu.toString(), value(command(cfg.effectiveRamMb, cpu), "-smp"))
        assertTrue(QemuLauncher.kernelCmdline(cpu).contains("cpus=$cpu"))
    }
    @Test(expected = IllegalArgumentException::class)
    fun invalidCommandCoreCountIsRejectedRatherThanPretendingSuccess() { command(5120, 9) }
    @Test(expected = IllegalArgumentException::class)
    fun tooSmallCommandMemoryIsRejected() { command(4096, 1) }
}
