package dev.hakios.vm

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One chronological raw log; the UI ring buffer and fault folding are not the export source. */
object LogSink {
    private const val TAG = "LogSink"
    private const val KEEP_FILES = 6
    private var writer: BufferedWriter? = null
    @Volatile private var current: File? = null
    @Volatile private var dir: File? = null
    private var lines = 0

    fun file(): File? = current
    fun directory(): File? = dir
    private fun timestamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())

    @Synchronized
    fun open(ctx: Context) {
        close()
        current = null
        val target = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "logs")
        try {
            check(target.isDirectory || target.mkdirs()) { "无法创建日志目录" }
            val f = File(target, "hakios-${timestamp()}.log")
            writer = BufferedWriter(OutputStreamWriter(FileOutputStream(f), Charsets.UTF_8), 8192)
            current = f
            dir = target
            lines = 0
            append("===== HakiOS VM ${BuildConfig.VERSION_NAME} 原始日志 ${Date()} =====")
            append("来源：[QEMU] 为完整加速器输出；[串口] 为独立 UART 文件；界面过滤不影响此文件。")
            prune(target)
        } catch (e: Exception) {
            Log.w(TAG, "open: ${e.message}")
            writer = null
            current = null
        }
    }

    @Synchronized
    fun append(line: String) {
        val w = writer ?: return
        try {
            w.write(line)
            w.newLine()
            lines++
            if (lines % 64 == 0 || line.contains("PAGE_FAULT") || line.contains("Signal:") ||
                line.contains("VM_START") || line.contains("GH: BEAT") || line.contains("exited:")) w.flush()
        } catch (e: Exception) { Log.w(TAG, "append: ${e.message}") }
    }

    @Synchronized
    fun flush() { try { writer?.flush() } catch (e: Exception) { Log.w(TAG, "flush: ${e.message}") } }

    @Synchronized
    fun close() {
        try { writer?.flush(); writer?.close() } catch (e: Exception) { Log.w(TAG, "close: ${e.message}") }
        writer = null
        lines = 0
    }

    @Synchronized
    private fun snapshot(): Pair<File, Long>? {
        writer?.flush()
        return current?.takeIf { it.isFile }?.let { it to it.length() }
    }

    /** Freeze a byte count, then stream it without holding the logging lock or allocating the full log. */
    fun exportToDownloads(ctx: Context, fallbackText: String): String? {
        val saved = try { snapshot() } catch (e: Exception) { Log.w(TAG, "snapshot: ${e.message}"); null }
        val name = "hakios-log-${timestamp()}.txt"
        fun copyTo(output: OutputStream) {
            if (saved != null) saved.first.inputStream().use { LogFiles.copySnapshot(it, output, saved.second) }
            else output.write(("注意：活动文件不可用，以下仅为界面缓冲日志。\n" + fallbackText).toByteArray(Charsets.UTF_8))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            var created: android.net.Uri? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HakiOS")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                created = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw java.io.IOException("MediaStore 未创建文件")
                val uri = created
                val output = resolver.openOutputStream(uri)
                    ?: throw java.io.IOException("MediaStore 未打开输出流")
                output.use { copyTo(it) }
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) > 0)
                return "下载/HakiOS/$name"
            } catch (e: Exception) {
                Log.w(TAG, "mediastore: ${e.message}")
                // Only the newly created, incomplete export is removed, never an existing user file.
                created?.let { runCatching { resolver.delete(it, null, null) } }
            }
        }
        return try {
            val target = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "logs")
            check(target.isDirectory || target.mkdirs())
            val f = File(target, name)
            f.outputStream().use { copyTo(it) }
            f.absolutePath
        } catch (e: Exception) { Log.w(TAG, "export: ${e.message}"); null }
    }

    fun tail(n: Int): String = try {
        flush()
        current?.let { LogFiles.tail(it, n) } ?: ""
    } catch (_: Exception) { "" }

    private fun prune(d: File) {
        d.listFiles { f -> f.isFile && f.name.startsWith("hakios-") && f.extension == "log" }
            ?.sortedByDescending { it.lastModified() }?.drop(KEEP_FILES)?.forEach { it.delete() }
    }
}
