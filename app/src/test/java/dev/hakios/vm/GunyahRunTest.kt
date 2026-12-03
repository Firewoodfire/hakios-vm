package dev.hakios.vm

import dev.hakios.vm.qemu.GunyahRun
import dev.hakios.vm.qemu.GunyahBeat
import dev.hakios.vm.qemu.GunyahFaultFilter
import org.junit.Assert.*
import org.junit.Test

class GunyahRunTest {
    @Test fun loaderIsNotEvidenceOfKernelEntry() {
        val run = GunyahRun()
        run.serial("== XNULOADER v3 ==", 1000)
        assertEquals(GunyahRun.Stage.LOADER, run.snapshot().stage)
        run.serial("Darwin Kernel Version 22.5.0", 2000)
        assertEquals(GunyahRun.Stage.KERNEL, run.snapshot().stage)
    }
    @Test fun plistWithSpringBoardNameIsNotSuccessfulDisplay() {
        val run = GunyahRun()
        run.serial("(com.apple.SpringBoard) <Error>: Unknown key", 1000)
        assertEquals(GunyahRun.Stage.STARTING, run.snapshot().stage)
    }
    @Test fun repeatedKernelDumpDoesNotMoveStageBackwards() {
        val run = GunyahRun()
        run.serial("BSD root: md0", 1000)
        run.serial("== XNULOADER v3 ==", 2000)
        assertEquals(GunyahRun.Stage.ROOT, run.snapshot().stage)
    }
    @Test fun acceleratorReportsAreNotGuestSerialActivity() {
        val run = GunyahRun()
        run.qemu("qemu: GH: CPU#0 PAGE_FAULT at 0x1b1901000 attempt=-12 (ENOMEM)")
        val snap = run.snapshot()
        assertEquals(0L, snap.serialLines)
        assertEquals(1L, snap.faultReports)
        assertEquals(listOf(0x1b1901000L), snap.faultAddresses)
        assertTrue(snap.problem!!.contains("不能仅凭"))
    }
    @Test fun serialSilenceAndTailAreBounded() {
        val run = GunyahRun()
        repeat(30) { run.serial("row=$it", 1000L + it) }
        assertEquals(30L, run.snapshot().serialLines)
        assertEquals(12, run.snapshot().serialTail.size)
        assertEquals(60L, run.snapshot().quietSeconds(61_029))
    }
    @Test fun everyNewFaultAddressIsKeptBeyondFirstThree() {
        val filter = GunyahFaultFilter()
        repeat(6) { i -> assertNotNull(filter.feed("GH: PAGE_FAULT at 0x${(0x1b1901000L+i*4096).toString(16)} attempt=-12")) }
    }
    @Test fun foldedUiCountIsReportLinesNotKernelFaultCount() {
        val filter = GunyahFaultFilter(5)
        var last: String? = null
        repeat(5) { last = filter.feed("GH: PAGE_FAULT at 0x1b1901000 attempt=-12") }
        assertTrue(last!!.contains("5 行"))
        assertTrue(last!!.contains("1b1901000"))
    }
    @Test fun selfReportedBeatParses64BitValues() {
        val sample = GunyahBeat.parse("qemu: GH: BEAT pid=17242 cpu_ms=123456 rss_kb=5178188")!!
        assertEquals(17242L, sample.pid)
        assertEquals(123456L, sample.cpuMs)
        assertEquals(5178188L, sample.rssKb)
        assertNull(GunyahBeat.parse("GH: BEAT pid=0 cpu_ms=0 rss_kb=0"))
    }
    @Test fun hostGuardDoesNotPretendKernelOrDisplaySuccess() {
        val run = GunyahRun()
        run.serial("== XNULOADER v3 ==", 1000)
        run.qemu("GH: HOST_ACCESS_BLOCKED reason=LEND_RAM first_private_gpa=0xa101d2b8; exit=86")
        assertEquals(GunyahRun.Stage.LOADER, run.snapshot().stage)
        assertEquals(1L, run.snapshot().serialLines)
        assertEquals(0L, run.snapshot().faultReports)
        assertTrue(run.snapshot().problem!!.contains("未伪造"))
    }
    @Test fun unknownExitIsNotInterpretedAsGuestOutput() {
        val run = GunyahRun()
        run.qemu("GH: EXIT_PROTOCOL_ERROR reason=UNKNOWN_EXIT exit_reason=99; exit=87")
        assertEquals(GunyahRun.Stage.STARTING, run.snapshot().stage)
        assertEquals(0L, run.snapshot().serialLines)
        assertTrue(run.snapshot().problem!!.contains("协议"))
    }
    @Test fun startReinitializesAllEvidence() {
        val run = GunyahRun()
        run.serial("Darwin Kernel Version", 1000)
        run.qemu("GH: PAGE_FAULT at 0x1234 attempt=-12")
        run.reset()
        assertEquals(0L, run.snapshot().serialLines)
        assertEquals(0L, run.snapshot().faultReports)
        assertNull(run.snapshot().problem)
    }
}
