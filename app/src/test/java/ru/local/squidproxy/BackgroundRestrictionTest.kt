package ru.local.squidproxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundRestrictionTest {
    @Test
    fun warnsOnlyWhenAndroidRestrictsBackgroundAndBatteryIsNotIgnored() {
        assertTrue(shouldWarnAboutBackgroundRestriction(
            isBackgroundRestricted = true,
            isIgnoringBatteryOptimizations = false
        ))
        assertFalse(shouldWarnAboutBackgroundRestriction(
            isBackgroundRestricted = false,
            isIgnoringBatteryOptimizations = false
        ))
        assertFalse(shouldWarnAboutBackgroundRestriction(
            isBackgroundRestricted = true,
            isIgnoringBatteryOptimizations = true
        ))
    }
}
