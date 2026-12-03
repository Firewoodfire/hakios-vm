package dev.hakios.vm

import dev.hakios.vm.ui.SettingsCategory
import org.junit.Assert.*
import org.junit.Test

class SettingsCategoryTest {
    @Test fun performanceIsTheDefaultAndFirstCategory() {
        assertEquals(SettingsCategory.PERFORMANCE, SettingsCategory.entries.first())
    }
    @Test fun displayControlsStayTogether() {
        assertEquals(SettingsCategory.DISPLAY, SettingsCategory.forSection("画面"))
    }
    @Test fun inputAndRuntimeControlsStayTogether() {
        assertEquals(SettingsCategory.CONTROLS, SettingsCategory.forSection("触控"))
        assertEquals(SettingsCategory.CONTROLS, SettingsCategory.forSection("运行控制"))
    }
    @Test fun networkAndResourceChoicesRemainAvailable() {
        assertEquals(SettingsCategory.PERFORMANCE, SettingsCategory.forSection("网络 · 下次启动生效"))
        assertEquals(SettingsCategory.PERFORMANCE, SettingsCategory.forSection("性能 · 下次启动生效"))
    }
    @Test fun aboutAndResetHaveTheirOwnPage() {
        assertEquals(SettingsCategory.ABOUT, SettingsCategory.forSection("关于"))
        assertEquals(4, SettingsCategory.entries.size)
    }
}
