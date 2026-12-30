package com.openminis.app.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-design-d] The avatar identity colour and letter are pure
 * functions of the chat title: same title, same colour, on every device
 * and after every restart.
 */
class DesignDTest {

    @Test
    fun `avatar index is deterministic and in palette range`() {
        for (seed in listOf("Xem phim", "Clone repo", "", "a", "Đồng bộ repo, sửa hoạt ảnh")) {
            val first = DesignD.avatarIndex(seed)
            assertEquals(first, DesignD.avatarIndex(seed))
            assertTrue(first in DesignD.AvatarPalette.indices)
        }
    }

    @Test
    fun `different titles spread across the palette`() {
        val used = (1..40).map { DesignD.avatarIndex("Chat number $it") }.toSet()
        assertTrue("expected a spread, got $used", used.size >= 4)
    }

    @Test
    fun `avatar initial takes the first letter or digit, upper-cased`() {
        assertEquals("X", DesignD.avatarInitial("Xem phim CloudStream"))
        assertEquals("Đ", DesignD.avatarInitial("Đồng bộ repo"))
        assertEquals("7", DesignD.avatarInitial("  7zip build"))
        assertEquals("C", DesignD.avatarInitial("…clone repo"))
    }

    @Test
    fun `avatar initial falls back for blank or symbol-only titles`() {
        assertEquals("?", DesignD.avatarInitial(null))
        assertEquals("?", DesignD.avatarInitial(""))
        assertEquals("?", DesignD.avatarInitial("   "))
        assertEquals("?", DesignD.avatarInitial("***"))
    }

    @Test
    fun `grouped radius and motion tokens match design D`() {
        assertEquals(28f, DesignD.GroupedRadius.value, 0.001f)
        assertTrue(DesignD.MotionShortMs < DesignD.MotionMediumMs)
        assertTrue(DesignD.MotionMediumMs < DesignD.MotionLongMs)
    }
}
