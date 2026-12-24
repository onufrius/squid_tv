package ru.local.squidproxy

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsTabsTest {
    @Test
    fun settingsTabsContainAllRequiredSections() {
        assertEquals(
            listOf("Сеть", "Приложения", "DNS", "Счетчики"),
            SETTINGS_TABS
        )
        assertEquals(4, SETTINGS_TABS.size)
        assertEquals("DNS", SETTINGS_TABS[2])
    }
}
