package ru.local.shmel_tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelStateTest {
    @Test
    fun errorMessageSurvivesSuccessfulStatusUpdate() {
        val previousStatus = TunnelState.status.value
        val previousError = TunnelState.lastErrorMessage.value
        try {
            TunnelState.lastErrorMessage.value = null
            TunnelState.updateStatus(StatusState("Ошибка запуска VPN", "Причина сбоя"))
            TunnelState.updateStatus(StatusState("Подключено", ""))

            assertEquals(
                "Ошибка запуска VPN: Причина сбоя",
                TunnelState.lastErrorMessage.value
            )
        } finally {
            TunnelState.status.value = previousStatus
            TunnelState.lastErrorMessage.value = previousError
        }
    }

    @Test
    fun errorMessageCanBeReadPageByPageWithoutLosingText() {
        val message = List(20) { "подробная-ошибка" }.joinToString(" ")

        val pages = paginateErrorMessage(message, maxCharacters = 100)

        assertEquals(message, pages.joinToString(" "))
        assertTrue(pages.size > 1)
        assertTrue(pages.all { it.length <= 100 })
    }
}
