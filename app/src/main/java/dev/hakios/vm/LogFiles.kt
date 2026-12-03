package dev.hakios.vm

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Chronological bounded-memory log operations; they do not depend on Android. */
object LogFiles {
    fun copySnapshot(input: InputStream, output: OutputStream, bytes: Long) {
        require(bytes >= 0)
        var remaining = bytes
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            check(n > 0) { "日志源在导出过程中变短" }
            output.write(buffer, 0, n)
            remaining -= n
        }
    }

    fun tail(file: File, n: Int): String {
        require(n > 0)
        val rows = ArrayDeque<String>(n)
        file.bufferedReader().use { reader ->
            reader.lineSequence().forEach { line ->
                rows.addLast(line)
                while (rows.size > n) rows.removeFirst()
            }
        }
        return rows.joinToString("\n")
    }
}
