package ru.local.shmel_tv

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsTabsTest {
    @Test
    fun settingsTabsContainAllRequiredSections() {
        assertEquals(
            listOf("Сеть", "Приложения"),
            SETTINGS_TABS
        )
        assertEquals(2, SETTINGS_TABS.size)
        assertEquals(false, SETTINGS_TABS.contains("Счетчики"))
    }
}
