package dev.hakios.vm.qemu

import android.content.Context
import android.util.Log
import dev.hakios.vm.image.ImageContainer
import dev.hakios.vm.image.ImageInfo
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Hardware boot with a preloaded image. Private LEND RAM must not be read by the host. */
object GunyahBoot {
    private const val TAG = "GunyahBoot"
    // Keep the layout with existing boot evidence; other layouts are not proven impossible.
    const val RAM_MB = 5120
    const val PAYLOAD_PA = 0xF0000000L
    const val IMAGE_PA = 0x108000000L
    // Restore the original safety gate. Do not lower it to make a test run.
    const val MIN_AVAIL_KB = 10035200L
    private const val RAW_NAME = "system.apfs.raw"
    private const val FD_ASSET = "firmware/gunyah-boot.fd"
    private const val FD_NAME = "gunyah-boot.fd"
    private const val FD_SHA256 = "1749d904ca07bd965b74d8bfc76a049d02de651f0dea9beb67d93bf82f0e6596"

    fun supported(): Boolean = File("/dev/gunyah").exists()
    fun availableKb(): Long = try {
        File("/proc/meminfo").useLines { lines ->
            lines.firstOrNull { it.startsWith("MemAvailable:") }
                ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: -1L
        }
    } catch (_: Exception) { -1L }

    fun fd(ctx: Context): File = File(File(ctx.filesDir, "qemu"), FD_NAME)
    fun raw(ctx: Context): File = File(ctx.filesDir, RAW_NAME)
    fun serialFile(ctx: Context): File = File(ctx.filesDir, "qemu-gunyah-serial.log")
    fun pidFile(ctx: Context): File = File(ctx.filesDir, "qemu-gunyah.pid")

    /** Check content, not merely size: an APK upgrade may replace a same-size firmware. */
    fun ensureFd(ctx: Context) {
        val dst = fd(ctx)
        fun digest(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val b = ByteArray(64 * 1024)
                while (true) { val n = input.read(b); if (n < 0) break; md.update(b, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
        if (dst.isFile && runCatching { digest(dst) == FD_SHA256 }.getOrDefault(false)) return
        dst.parentFile?.mkdirs()
        val tmp = File(dst.path + ".tmp")
        ctx.assets.open(FD_ASSET).use { i -> tmp.outputStream().use { i.copyTo(it, 64 * 1024) } }
        if (digest(tmp) != FD_SHA256) throw IOException("固件 SHA-256 不匹配")
        if (dst.exists() && !dst.delete()) throw IOException("无法替换旧固件")
        if (!tmp.renameTo(dst)) throw IOException("无法完成固件准备")
        Log.i(TAG, "firmware staged: ${dst.length()} bytes sha256=$FD_SHA256")
    }

    /** A writable staged copy; never modify the original embedded image. */
    fun ensureRaw(ctx: Context, onProgress: ((Long, Long) -> Unit)?): Boolean {
        val dst = raw(ctx)
        if (dst.exists() && dst.length() == ImageInfo.RAW_SIZE) return true
        dst.delete()
        val ram = File(ctx.filesDir, "ram.img")
        val off = QemuLauncher.RAM_IMAGE_OFFSET
        if (ram.exists() && ram.length() >= off + ImageInfo.RAW_SIZE && copyRange(ram, off, dst, onProgress)) return true
        dst.delete()
        val ok = try { ImageContainer.open(ctx.assets).extractTo(dst, 0L, onProgress) }
            catch (e: IOException) { Log.w(TAG, "extract: ${e.message}"); false }
        return ok && dst.length() == ImageInfo.RAW_SIZE
    }

    private fun copyRange(src: File, off: Long, dst: File, onProgress: ((Long, Long) -> Unit)?): Boolean = try {
        RandomAccessFile(src, "r").use { input ->
            RandomAccessFile(dst, "rw").use { out ->
                input.seek(off)
                val buf = ByteArray(4 shl 20)
                var done = 0L
                var mark = 0L
                while (done < ImageInfo.RAW_SIZE) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), ImageInfo.RAW_SIZE - done).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (done - mark >= (64L shl 20)) { mark = done; onProgress?.invoke(done, ImageInfo.RAW_SIZE) }
                }
                onProgress?.invoke(done, ImageInfo.RAW_SIZE)
                done == ImageInfo.RAW_SIZE
            }
        }
    } catch (e: IOException) { Log.w(TAG, "copyRange: ${e.message}"); dst.delete(); false }

    @Suppress("UNUSED_PARAMETER")
    fun command(ctx: Context, qemu: String, payload: File, share: String,
                vncPort: Int, qmpPort: Int, ramMb: Int = RAM_MB, cpus: Int = 1): List<String> =
        GunyahResources.command(qemu, fd(ctx).absolutePath, payload.absolutePath,
            raw(ctx).absolutePath, share, serialFile(ctx).absolutePath, ramMb, cpus)

    private val NOISE = listOf(
        "GH-DBG:", "non-UART MMIO", "mTHP-chunk", "add_mem label=", "add_mem_slot OK",
        "skipping region", "set_phys_mem", "pre-VM_START slot", "fw_cfg_write", "GH: BEAT",
        "IRQFD bell-", "gh_fn_desc", "gh_fn_vcpu_arg", "gh_fn_irqfd_arg", "slot content",
        "DTB content at HVA", "DTB first 64 bytes", "VMA:", "VmFlags", "MemFree",
        "1024KB:", "host-global memory policy", "mlock: OK", "THP-aware",
        "GIC registered", "creating ", "created", "SET_DTB_CONFIG", "SET_BOOT_CONTEXT",
        "DTB /", "DTB magic", "DTB reserved-memory", "DTB PCI", "DTB platform-bus",
        "DTB falls in slot", "Minimal DTB", "set_dtb", "Gunyah VM state", "End Gunyah VM state",
        "slot[", "gunyah-vm-config", "installed SIGSEGV", "SIGSEGV=0", "IRQFDs",
        "virtio IRQFDs", "Injected boot stub", "skipping X0", "WARNING: kernel_entry", "qmp:",
    )
    fun interesting(line: String): Boolean = line.isNotBlank() && !NOISE.any { line.contains(it) }
    object FaultFilter {
        private val filter = GunyahFaultFilter()
        fun feed(line: String): String? = filter.feed(line)
        fun reset() = filter.reset()
    }

    /** Stop only the exact owned QEMU instance. Verify identity inside su, not an app-denied /proc read. */
    fun stopPrevious(ctx: Context): Boolean {
        val pf = pidFile(ctx)
        if (!pf.exists()) return false
        val fields = pf.readText().trim().split(Regex("\\s+"))
        val pid = fields.firstOrNull()?.toLongOrNull() ?: -1
        if (pid <= 1) { pf.delete(); return false }
        val start = fields.getOrNull(1)?.toLongOrNull()
        val expectedStart = start?.toString() ?: ""
        val cwd = quote(ctx.filesDir.canonicalPath)
        val script = """
            pid=$pid
            expected_start=${quote(expectedStart)}
            owned() {
              [ -d /proc/${'$'}pid ] || return 1
              cmd=${'$'}(tr '\000' '\n' < /proc/${'$'}pid/cmdline | head -n 1)
              [ "${'$'}{cmd##*/}" = "libqemu-system-aarch64.so" ] || return 1
              [ "${'$'}(readlink /proc/${'$'}pid/cwd)" = $cwd ] || return 1
              current_start=${'$'}(awk '{print ${'$'}22}' /proc/${'$'}pid/stat)
              [ -z "${'$'}expected_start" ] || [ "${'$'}current_start" = "${'$'}expected_start" ] || return 1
            }
            if [ ! -d /proc/${'$'}pid ]; then exit 0; fi
            owned || { echo 'PID identity not verified'; exit 3; }
            original_start=${'$'}current_start
            kill -TERM ${'$'}pid || exit 4
            for n in 1 2 3 4 5; do
              [ -d /proc/${'$'}pid ] || exit 0
              sleep 0.2
            done
            owned || exit 0
            [ "${'$'}current_start" = "${'$'}original_start" ] || exit 0
            kill -KILL ${'$'}pid || exit 5
            for n in 1 2 3 4 5; do
              [ -d /proc/${'$'}pid ] || exit 0
              sleep 0.2
            done
            exit 6
        """.trimIndent()
        val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        if (!p.waitFor(6, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            throw IOException("无法确认上次虚拟机是否已停止；本次不会启动第二个实例")
        }
        if (p.exitValue() != 0) throw IOException("上次 VM 的身份或停止结果未核实（code=${p.exitValue()}）")
        pf.delete()
        return true
    }

    fun scriptFile(ctx: Context, cmd: List<String>): File {
        val f = File(ctx.filesDir, "run-gunyah.sh")
        f.writeText("#!/system/bin/sh\n" +
            "cd ${quote(ctx.filesDir.canonicalPath)} || exit 97\n" +
            "printf '%s %s\\n' \"\$\$\" \"\$(awk '{print \$22}' /proc/\$\$/stat)\" > ${quote(pidFile(ctx).absolutePath)} || exit 98\n" +
            "exec ${cmd.joinToString(" ") { quote(it) }}\n")
        return f
    }
    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
