package dev.hakios.vm.qemu

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 借 root 把「QEMU 为什么起不来」这件事问清楚。
 *
 * 普通 app 进程看不到别的东西：`/data/tombstones/` 读不了、`logcat -b crash` 里
 * 属于别的进程的记录也拿不全。而 QEMU 是被 exec 出去的**独立进程**，它崩了以后
 * 留下的唯一证据就在这几处。
 *
 * 真机上的历史（1.2.2 实测）：
 *   - `probe: 探针退出码 139（没有任何输出）`
 *   - 手动跑 `-version` 同样 139
 *   - **但 crash buffer 是空的，tombstone 里最新一份是四天前相机 HAL 的**
 *
 * 也就是说：崩得比 debuggerd 还早，或者 ksu 域的崩溃根本不被 dump。
 * 1.2.3 起按「谁先能说话」排序取证：
 *
 *   1. `dmesg` —— 内核在用户态 SIGSEGV 时一定会记一行 `segfault at ... ip ...`。
 *      这一行绕不过去，SELinux 也改不了它，是最硬的第一现场。
 *   2. dump 能力自检 —— 故意让一个 sh 崩一次，看 tombstone 是否新增。
 *      新增 = 这台机器会 dump，那么 QEMU 没有 tombstone 就意味着它崩在更早的地方；
 *      不新增 = ksu 域不给 dump，后续所有「没有 tombstone」都不再是证据。
 *   3. 复制到 `/data/local/tmp` 再跑 —— 排除 nativeLibraryDir / APK 内 mmap /
 *      挂载属性这一整类路径问题。
 *   4. `linker64` 显式加载 —— 绕过内核的 PT_INTERP 处理，直接看动态链接器的报错。
 *
 * 设计上只做这几件事：命令都是只读的，唯一的副作用是
 * `logcat -c -b crash`（清崩溃缓冲，为了拿到干净现场）和**故意崩两次**
 * （一次是 sh 自检，一次是 QEMU 复现）。这两次崩溃都是设计好的，不是新故障。
 */
object RootProbe {

    /** dmesg/tombstone 都很能刷屏，截一下；关键信息都在前面。 */
    private const val MAX_CHARS = 160_000

    /** 拷贝整个 lib 目录 + 跑两次 QEMU，给足时间。 */
    private const val TIMEOUT_SEC = 120L

    private const val TMP_DIR = "/data/local/tmp/hakios-qemu"

    fun collect(context: Context, timeoutSec: Long = TIMEOUT_SEC): String {
        val libDir = context.applicationInfo.nativeLibraryDir
        val qemu = File(libDir, "libqemu-system-aarch64.so")
        if (!qemu.exists()) {
            return "找不到 QEMU：${qemu.absolutePath}\n（nativeLibraryDir 里没有主二进制，装包可能不完整）"
        }

        val d = '\$'

        val script = """
            echo '### 0. 身份'
            id 2>&1
            echo "libDir=$libDir"
            echo "libSize=${d}(du -sh $libDir 2>/dev/null | cut -f1)"

            echo
            echo '### 1. 内核环缓里的 segfault（第一现场，绕不过去）'
            echo "dmesg_restrict=${d}(cat /proc/sys/kernel/dmesg_restrict 2>&1)"
            dmesg 2>&1 | grep -iE 'segfault|libqemu|tombstone|crash_dump' | tail -30
            echo '--- dmesg 尾部 ---'
            dmesg 2>&1 | tail -12

            echo
            echo '### 2. dump 能力自检：我会故意让一个 sh 崩一次'
            A=${d}(ls /data/tombstones 2>/dev/null | wc -l)
            logcat -c -b crash 2>/dev/null
            sh -c 'kill -SEGV ${d}${d}' 2>/dev/null
            sleep 3
            B=${d}(ls /data/tombstones 2>/dev/null | wc -l)
            echo "tombstone 数量：崩前=${d}A 崩后=${d}B"
            if [ "${d}A" = "${d}B" ]; then
              echo '>>> 结论：这台机器在 ksu 域下崩溃不留 tombstone。'
              echo '>>> 所以 1.2.2 里「QEMU 没有 tombstone」不能作为证据，看第 1 节的 dmesg。'
            else
              echo '>>> 结论：ksu 域下崩溃会留 tombstone。'
              echo '>>> 那么 QEMU 没有 tombstone 就意味着它崩在 debuggerd 接管之前（linker 阶段）。'
            fi
            echo '--- 自检产生的 crash buffer ---'
            logcat -d -b crash -t 60 2>&1

            echo
            echo '### 3. 复制到 /data/local/tmp 再跑（排除路径 / APK 内 mmap / 挂载属性）'
            rm -rf $TMP_DIR 2>&1
            mkdir -p $TMP_DIR 2>&1
            cp -a $libDir/. $TMP_DIR/ 2>&1 | tail -3
            chmod -R 755 $TMP_DIR 2>&1 | tail -3
            echo "拷贝完成：${d}(ls $TMP_DIR | wc -l) 个文件，${d}(du -sh $TMP_DIR 2>/dev/null | cut -f1)"
            cd $TMP_DIR 2>&1
            LD_LIBRARY_PATH=$TMP_DIR ./libqemu-system-aarch64.so -version > $TMP_DIR/q3.txt 2>&1
            echo "exit=${d}?   ← 这才是 QEMU 的退出码"
            head -25 $TMP_DIR/q3.txt
            sleep 3

            echo
            echo '### 4. 用 linker64 显式加载（绕过内核 PT_INTERP）'
            /system/bin/linker64 $TMP_DIR/libqemu-system-aarch64.so -version > $TMP_DIR/q4.txt 2>&1
            echo "exit=${d}?   ← linker64 的退出码"
            head -25 $TMP_DIR/q4.txt
            sleep 2

            echo
            echo '### 5. 终局：dmesg 新增 + tombstone 列表'
            dmesg 2>&1 | grep -iE 'segfault|libqemu' | tail -10
            echo '--- 最近 tombstone（按时间）---'
            ls -lt /data/tombstones 2>/dev/null | head -6
            T=${d}(ls -t /data/tombstones/tombstone_* 2>/dev/null | head -1)
            if [ -n "${d}T" ]; then
              echo "file=${d}T"
              head -40 "${d}T"
            fi
            echo '--- 本次 crash buffer ---'
            logcat -d -b crash -t 80 2>&1

            echo
            echo '### 6. ELF 头（确认手机上读到的和 APK 里的一致）'
            od -A d -t x1 -N 64 $TMP_DIR/libqemu-system-aarch64.so 2>&1
            echo "size=${d}(stat -c %s $TMP_DIR/libqemu-system-aarch64.so 2>/dev/null)"
        """.trimIndent()

        return exec(arrayOf("su", "-c", script), timeoutSec)
    }

    /** 只想知道能不能提权，不执行任何有副作用的命令。 */
    fun checkRoot(timeoutSec: Long = 6): String {
        return exec(arrayOf("su", "-c", "id"), timeoutSec).trim()
    }

    private fun exec(cmd: Array<String>, timeoutSec: Long): String {
        val out = StringBuilder()
        return try {
            val p = ProcessBuilder(*cmd)
                .redirectErrorStream(true)
                .start()

            // 必须一边跑一边读：输出超过管道缓冲（64 KB）时，
            // 子进程会阻塞在 write 上，waitFor 永远等不到。
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        if (out.length < MAX_CHARS) {
                            out.append(line).append('\n')
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!done) {
                p.destroyForcibly()
                reader.join(2000)
                out.append("\n[超时 ").append(timeoutSec).append("s，已强制结束]\n")
            } else {
                reader.join(3000)
            }
            out.toString().ifBlank {
                "su 没有任何输出（退出码 ${runCatching { p.exitValue() }.getOrDefault(-1)}）\n" +
                    "—— 可能是 root 授权被拒，或者这台机器用的不是 su 而是别的提权方式。"
            }
        } catch (e: Exception) {
            "提权失败：${e.javaClass.simpleName}: ${e.message}\n" +
                "—— 如果提示 Permission denied，去 Magisk / KernelSU 里给这个应用授权。"
        }
    }
}
