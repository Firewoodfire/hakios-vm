package dev.hakios.vm.ui

/** Settings grouping only; never changes a saved VM configuration. */
enum class SettingsCategory(val label: String) {
    PERFORMANCE("性能"), DISPLAY("显示"), CONTROLS("操作"), ABOUT("关于");
    companion object {
        fun forSection(title: String): SettingsCategory = when {
            title.startsWith("画面") -> DISPLAY
            title.startsWith("触控") || title.startsWith("运行控制") -> CONTROLS
            title.startsWith("关于") -> ABOUT
            else -> PERFORMANCE
        }
    }
}
