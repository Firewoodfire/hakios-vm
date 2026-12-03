package dev.hakios.vm

import dev.hakios.vm.qemu.MemoryCleanupPolicy as Policy
import dev.hakios.vm.ui.AppSettings
import org.junit.Assert.*
import org.junit.Test

class MemoryCleanupPolicyTest {
    private fun app(name: String, uid: Int) = Policy.App(name, uid)
    @Test fun parserAcceptsOnlyCompleteSafePackageRows() {
        val rows = Policy.parse("package:com.example.reader uid:10321\n" +
            "package:com.example.bad;echo uid:10322\npackage:com.example.reader uid:10321\n" +
            "package:com.example.bad uid:-1\npackage:com.example.bad uid:999999999999")
        assertEquals(listOf(app("com.example.reader", 10321)), rows)
    }
    @Test fun systemNamesAndUidsAreExcluded() {
        val ordinary = listOf(app("com.example.good", 10321), app("com.example.system", 1000),
            app("com.example.shared", 10323))
        val system = listOf(app("com.example.system", 1000), app("com.vendor.service", 10323))
        assertEquals(listOf(ordinary[0]), Policy.plan(ordinary, system, 0, emptySet()))
    }
    @Test fun harnessOwnAppHomeAndImeAreExcludedTogetherWithSharedUid() {
        val ordinary = listOf(app("dev.hakios.vm",10909), app("dsh.android.client",10301),
            app("com.example.home",10323), app("com.example.ime",10324),
            app("com.example.shared",10301), app("com.example.good",10325))
        assertEquals(listOf(ordinary.last()), Policy.plan(ordinary, emptyList(), 0,
            setOf("com.example.home", "com.example.ime")))
    }
    @Test fun cleanupNeverTargetsAnotherUserOrIsolatedUid() {
        val ordinary = listOf(app("com.example.good",1010321), app("com.example.other",10322),
            app("com.example.isolated",1099001))
        assertEquals(listOf(ordinary[0]), Policy.plan(ordinary, emptyList(), 10, emptySet()))
    }
    @Test fun onlyExplicitCachedStatesAreAccepted() {
        assertTrue(Policy.isCachedUidState("16 (CACHED_ACTIVITY)"))
        assertTrue(Policy.isCachedUidState("19 (CACHED_EMPTY)"))
        listOf("2 (TOP)", "4 (FOREGROUND_SERVICE)", "20 (NONEXISTENT)", "unknown", "Error CACHED_EMPTY")
            .forEach { assertFalse(Policy.isCachedUidState(it)) }
    }
    @Test fun rootScriptRechecksClassUserAndStateBeforeSafeKill() {
        val script = Policy.actionScript(0, listOf(app("com.example.good",10321)))
        assertTrue(script.contains("pm list packages -3 -U"))
        assertTrue(script.contains("pm list packages -s -U"))
        assertTrue(script.contains("cmd activity get-uid-state"))
        assertTrue(script.contains("cmd activity get-current-user"))
        assertTrue(script.contains("am kill --user"))
        assertTrue(script.contains("CLEANUP_TIME_LIMIT"))
        assertFalse(script.contains("am force-stop")); assertFalse(script.contains("drop_caches"))
        assertFalse(script.contains("kill -9")); assertFalse(script.contains("killall"))
    }
    @Test fun snapshotSeparatesOrdinaryAndSystemInsteadOfGuessing() {
        val script = Policy.snapshotScript(0)
        assertTrue(script.contains("CLEANUP_ORDINARY_BEGIN")); assertTrue(script.contains("CLEANUP_SYSTEM_BEGIN"))
        assertTrue(script.contains("id -u")); assertTrue(script.contains("CLEANUP_USER_CHANGED"))
    }
    @Test fun mockShellOnlyRequestsCachedOrdinaryPackage() {
        val dir = java.nio.file.Files.createTempDirectory("hakios-cleanup-mock-").toFile()
        fun stub(name: String, body: String) {
            val f = java.io.File(dir, name)
            f.writeText("#!/bin/sh\n$body\n")
            assertTrue(f.setExecutable(true))
        }
        stub("id", "echo 0")
        stub("date", "echo 100")
        stub("cmd", """
            if [ "${'$'}2" = get-current-user ]; then echo 0; exit 0; fi
            case "${'$'}3" in
                10321) echo '19 (CACHED_EMPTY)' ;;
                10322) echo '2 (TOP)' ;;
                10323) echo '20 (NONEXISTENT)' ;;
                10324) echo '19 (CACHED_EMPTY)' ;;
            esac
        """.trimIndent())
        stub("pm", """
            for arg in "${'$'}@"; do pkg="${'$'}arg"; done
            case "${'$'}3" in
                -3)
                    case "${'$'}pkg" in
                        com.example.cached) uid=10321 ;;
                        com.example.foreground) uid=10322 ;;
                        com.example.gone) uid=10323 ;;
                        com.example.systemchanged) uid=10324 ;;
                    esac
                    echo "package:${'$'}pkg uid:${'$'}uid" ;;
                -s) [ "${'$'}pkg" != com.example.systemchanged ] || echo "package:${'$'}pkg uid:10324" ;;
            esac
            exit 0
        """.trimIndent())
        stub("am", "echo \"${'$'}@\" >> \"${'$'}CLEANUP_MOCK_LOG\"")
        val apps = listOf(app("com.example.cached",10321), app("com.example.foreground",10322),
            app("com.example.gone",10323), app("com.example.systemchanged",10324))
        val calls = java.io.File(dir,"calls.txt")
        val pb = ProcessBuilder("/bin/sh", "-c", Policy.actionScript(0, apps)).redirectErrorStream(true)
        pb.environment()["PATH"] = dir.absolutePath + ":/usr/bin:/bin"
        pb.environment()["CLEANUP_MOCK_LOG"] = calls.absolutePath
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out, 0, p.waitFor())
        assertEquals("kill --user 0 com.example.cached\n", calls.readText())
        assertTrue(out.contains("CLEANUP_FINISHED requested=1"))
    }
    @Test fun autoCleanupIsOffByDefault() { assertFalse(AppSettings.DEFAULT_AUTO_CLEAN_MEMORY) }
    @Test(expected = IllegalArgumentException::class)
    fun unsafePackageCannotBecomeShellCode() { Policy.actionScript(0, listOf(app("com.bad;id",10321))) }
    @Test(expected = IllegalArgumentException::class)
    fun protectedAppCannotBePassedDirectlyToActionScript() { Policy.actionScript(0, listOf(app("dev.hakios.vm",10909))) }
}
