package com.openminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch3-nav] Filtering the prompt list keeps the original numbering. */
class MessageNavTest {

    private val markers = listOf(
        ChatProgressRailModel.Marker("m1", "fix the login crash"),
        ChatProgressRailModel.Marker("m2", "add dark mode"),
        ChatProgressRailModel.Marker("m3", "login page looks broken on mobile"),
        ChatProgressRailModel.Marker("m4", "run the tests"),
    )

    @Test
    fun `empty filter shows all, numbered from one`() {
        val shown = MessageNav.filter(markers, "")
        assertEquals(4, shown.size)
        assertEquals(listOf(0, 1, 2, 3), shown.map { it.index })
    }

    @Test
    fun `filter is case-insensitive and keeps original numbers`() {
        val shown = MessageNav.filter(markers, "LOGIN")
        assertEquals(listOf("m1", "m3"), shown.map { it.value.messageId })
        assertEquals(listOf(0, 2), shown.map { it.index })
    }

    @Test
    fun `every term must match`() {
        assertEquals(
            listOf("m3"),
            MessageNav.filter(markers, "login mobile").map { it.value.messageId },
        )
        assertTrue(MessageNav.filter(markers, "login tests").isEmpty())
    }
}
