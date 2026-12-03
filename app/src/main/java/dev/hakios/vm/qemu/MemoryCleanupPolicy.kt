package dev.hakios.vm.qemu

/** Only ordinary apps in the current Android user, with protected UIDs excluded. */
object MemoryCleanupPolicy {
    data class App(val packageName: String, val uid: Int)
    private val row = Regex("^package:([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+) uid:([0-9]+)$")
    private val cached = Regex("\\bCACHED_(?:ACTIVITY|ACTIVITY_CLIENT|RECENT|EMPTY)\\b")
    val ALWAYS_PROTECTED = setOf("dev.hakios.vm", "dsh.android.client",
        "com.topjohnwu.magisk", "me.weishu.kernelsu", "me.bmax.apatch")

    fun parse(text: String): List<App> = text.lineSequence().mapNotNull { line ->
        val m = row.matchEntire(line.trim()) ?: return@mapNotNull null
        val uid = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        App(m.groupValues[1], uid)
    }.distinct().toList()

    fun plan(ordinary: List<App>, system: List<App>, androidUser: Int,
             protectedPackages: Set<String>): List<App> {
        val protected = protectedPackages + ALWAYS_PROTECTED
        val protectedUids = (system + ordinary.filter { it.packageName in protected })
            .map { it.uid }.toSet()
        val systemNames = system.map { it.packageName }.toSet()
        return ordinary.filter {
            it.uid / 100000 == androidUser && it.uid % 100000 in 10000..98999 &&
                it.packageName !in protected && it.packageName !in systemNames &&
                it.uid !in protectedUids && row.matches("package:${it.packageName} uid:${it.uid}")
        }.distinctBy { it.packageName }
    }

    fun isCachedUidState(text: String): Boolean = cached.containsMatchIn(text) &&
        !text.contains("NONEXISTENT") && !text.contains("Error", ignoreCase = true)

    private fun rootGuard(user: Int): String {
        require(user >= 0)
        return """
            [ "${'$'}(id -u)" = 0 ] || { echo CLEANUP_ROOT_UNAVAILABLE; exit 70; }
            user=${'$'}(cmd activity get-current-user) || exit 71
            [ "${'$'}user" = "$user" ] || { echo CLEANUP_USER_CHANGED; exit 72; }
        """.trimIndent()
    }

    fun snapshotScript(user: Int): String = rootGuard(user) + "\n" + """
        echo CLEANUP_ORDINARY_BEGIN
        pm list packages -3 -U --user ${'$'}user || exit 73
        echo CLEANUP_SYSTEM_BEGIN
        pm list packages -s -U --user ${'$'}user || exit 73
        echo CLEANUP_SNAPSHOT_END
    """.trimIndent()

    /** Recheck package class and cached UID state immediately before every
     * request. am kill is the system's safe-background API, not force-stop. */
    fun actionScript(user: Int, apps: List<App>): String {
        apps.forEach {
            require(row.matches("package:${it.packageName} uid:${it.uid}"))
            require(it.uid / 100000 == user && it.uid % 100000 in 10000..98999)
            require(it.packageName !in ALWAYS_PROTECTED)
        }
        val entries = apps.joinToString(" ") { "'${it.packageName}:${it.uid}'" }
        return rootGuard(user) + "\n" + """
            started=${'$'}(date +%s)
            requested=0
            for entry in $entries; do
                elapsed=${'$'}(( ${'$'}(date +%s) - started ))
                [ ${'$'}elapsed -lt 12 ] || { echo CLEANUP_TIME_LIMIT; break; }
                [ "${'$'}(cmd activity get-current-user)" = "${'$'}user" ] || exit 72
                pkg=${'$'}{entry%:*}
                uid=${'$'}{entry##*:}
                ordinary=${'$'}(pm list packages -3 -U --user ${'$'}user "${'$'}pkg") || exit 73
                [ "${'$'}ordinary" = "package:${'$'}pkg uid:${'$'}uid" ] || continue
                system=${'$'}(pm list packages -s -U --user ${'$'}user "${'$'}pkg") || exit 73
                [ -z "${'$'}system" ] || continue
                state=${'$'}(cmd activity get-uid-state "${'$'}uid") || exit 74
                case "${'$'}state" in
                    *"(CACHED_ACTIVITY)"*|*"(CACHED_ACTIVITY_CLIENT)"*|*"(CACHED_RECENT)"*|*"(CACHED_EMPTY)"*) ;;
                    *) continue ;;
                esac
                am kill --user ${'$'}user "${'$'}pkg" || exit 75
                requested=${'$'}((requested+1))
                echo "CLEANUP_REQUESTED package=${'$'}pkg uid=${'$'}uid"
            done
            echo "CLEANUP_FINISHED requested=${'$'}requested"
        """.trimIndent()
    }
}
