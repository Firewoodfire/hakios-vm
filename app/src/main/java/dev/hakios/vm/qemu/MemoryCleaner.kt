package dev.hakios.vm.qemu

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import java.util.concurrent.TimeUnit

/** Optional, bounded cached-process reclamation. Never force-stops an app. */
object MemoryCleaner {
    data class Result(val executionUnknown: Boolean, val summary: String)
    private data class Shell(val code: Int?, val lines: List<String>)

    private fun root(script: String, limitSeconds: Long): Shell {
        val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        val output = mutableListOf<String>()
        val reader = Thread({
            runCatching {
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { synchronized(output) {
                        if (output.size < 4096) output.add(it.take(600))
                    } }
                }
            }
        }, "memory-clean-log").apply { isDaemon = true; start() }
        if (!p.waitFor(limitSeconds, TimeUnit.SECONDS)) {
            // A lost/late response is not proof that prior am kill requests did
            // not run. Do not retry and do not launch a VM concurrently.
            p.destroy()
            return Shell(null, synchronized(output) { output.toList() })
        }
        reader.join(1000)
        return Shell(p.exitValue(), synchronized(output) { output.toList() })
    }

    fun clean(context: Context, log: (String) -> Unit, shouldStop: () -> Boolean): Result {
        if (shouldStop()) return Result(false, "已取消清理")
        val before = GunyahBoot.availableKb()
        val user = Process.myUid() / 100000
        val protected = MemoryCleanupPolicy.ALWAYS_PROTECTED.toMutableSet()
        protected.add(context.packageName)
        val homeIdentified = runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val homes = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            homes.forEach { protected.add(it.activityInfo.packageName) }
            val home = context.packageManager.resolveActivity(intent,
                PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            if (home != null) protected.add(home)
            homes.isNotEmpty() || home != null
        }.getOrDefault(false)
        if (!homeIdentified) {
            log("memory cleanup skipped: home-app exclusion unavailable")
            return Result(false, "无法识别桌面保护项，安全起见未清理")
        }
        val imeIdentified = runCatching {
            val manager = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            manager.inputMethodList.forEach { protected.add(it.packageName) }
            val ime = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            if (!ime.isNullOrBlank()) protected.add(ime.substringBefore('/'))
            true
        }.getOrDefault(false)
        if (!imeIdentified) {
            log("memory cleanup skipped: input-method exclusions unavailable")
            return Result(false, "无法识别输入法保护项，安全起见未清理")
        }
        try {
            val snapshot = root(MemoryCleanupPolicy.snapshotScript(user), 8)
            if (snapshot.code == null) {
                log("memory cleanup: snapshot timed out; NOT REPLAYED")
                return Result(true, "清理分类请求结果未核实，未启动 VM")
            }
            if (snapshot.code != 0) {
                log("memory cleanup skipped: root/classification code=${snapshot.code}; ${snapshot.lines.takeLast(2)}")
                return Result(false, "Root 或应用分类不可用，跳过自动清理")
            }
            val a = snapshot.lines.indexOf("CLEANUP_ORDINARY_BEGIN")
            val b = snapshot.lines.indexOf("CLEANUP_SYSTEM_BEGIN")
            val end = snapshot.lines.indexOf("CLEANUP_SNAPSHOT_END")
            if (a < 0 || b <= a || end <= b) {
                log("memory cleanup skipped: incomplete classification")
                return Result(false, "应用分类不完整，未清理")
            }
            val ordinary = MemoryCleanupPolicy.parse(snapshot.lines.subList(a + 1, b).joinToString("\n"))
            val system = MemoryCleanupPolicy.parse(snapshot.lines.subList(b + 1, end).joinToString("\n"))
            val plan = MemoryCleanupPolicy.plan(ordinary, system, user, protected)
            log("memory cleanup classification: user=$user ordinary=${ordinary.size} system=${system.size} candidates=${plan.size}; cached-only, no force-stop")
            if (shouldStop() || plan.isEmpty()) return Result(false, "没有可清理候选或已取消")
            val action = root(MemoryCleanupPolicy.actionScript(user, plan), 20)
            action.lines.filter { it.startsWith("CLEANUP_") }.forEach { log("memory cleanup: $it") }
            if (action.code == null) {
                log("memory cleanup: execution UNKNOWN; NOT REPLAYED; NOT STARTED")
                return Result(true, "清理执行结果未核实，不重放也不启动 VM")
            }
            val after = GunyahBoot.availableKb()
            log("memory cleanup ended: code=${action.code} available_before_kb=$before available_after_kb=$after; command acceptance is not verified process termination")
            val requests = action.lines.count { it.startsWith("CLEANUP_REQUESTED ") }
            return Result(false, "后台回收请求 $requests 个；继续检查内存，不保证已释放或足够")
        } catch (e: Exception) {
            log("memory cleanup error: ${e.javaClass.simpleName}: ${e.message}; no retry")
            return Result(true, "清理出现异常，结果未核实，未启动 VM")
        }
    }
}
