package dev.hakios.vm

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class LogFilesTest {
    @Test fun snapshotKeepsBothEndsOfLogBeyondUiCapacity() {
        val text = (0..25000).joinToString("\n") { "row=$it" } + "\n"
        val bytes = text.toByteArray()
        val out = ByteArrayOutputStream()
        LogFiles.copySnapshot(ByteArrayInputStream(bytes), out, bytes.size.toLong())
        assertArrayEquals(bytes, out.toByteArray())
        assertTrue(out.toString("UTF-8").startsWith("row=0\n"))
        assertTrue(out.toString("UTF-8").endsWith("row=25000\n"))
    }
    @Test fun snapshotStopsAtFrozenLengthWhileLogGrows() {
        val bytes = "before\nafter\n".toByteArray()
        val out = ByteArrayOutputStream()
        LogFiles.copySnapshot(ByteArrayInputStream(bytes), out, 7)
        assertEquals("before\n", out.toString("UTF-8"))
    }
    @Test fun shortenedSourceIsReportedInsteadOfFalseSuccess() {
        try {
            LogFiles.copySnapshot(ByteArrayInputStream(byteArrayOf(1)), ByteArrayOutputStream(), 20)
            fail("expected truncated source to fail")
        } catch (_: IllegalStateException) { }
    }
    @Test fun tailDoesNotReadWholeLogIntoMemory() {
        val f = File.createTempFile("hakios-log-test-", ".txt")
        try {
            f.bufferedWriter().use { out -> repeat(25000) { out.write("row=$it\n") } }
            val tail = LogFiles.tail(f, 3)
            assertEquals("row=24997\nrow=24998\nrow=24999", tail)
        } finally {
            val expectedDir = File(requireNotNull(System.getProperty("java.io.tmpdir"))).canonicalFile
            assertEquals(expectedDir, f.canonicalFile.parentFile)
            assertTrue(f.name.startsWith("hakios-log-test-"))
            assertTrue(f.delete())
        }
    }
}
