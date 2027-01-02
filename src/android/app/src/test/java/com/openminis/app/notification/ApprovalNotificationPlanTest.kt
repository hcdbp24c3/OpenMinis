package com.openminis.app.notification

import com.openminis.app.config.confirm.ApprovalKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalNotificationPlanTest {

    @Test
    fun `posts only backgrounded enabled and once`() {
        assertTrue(ApprovalNotificationPlan.shouldPost(false, true, false))
        assertFalse(ApprovalNotificationPlan.shouldPost(true, true, false))
        assertFalse(ApprovalNotificationPlan.shouldPost(false, false, false))
        assertFalse(ApprovalNotificationPlan.shouldPost(false, true, true))
    }

    @Test
    fun `capability nudge throttles`() {
        assertTrue(ApprovalNotificationPlan.capabilityNudgeDue(null, 1_000))
        assertFalse(ApprovalNotificationPlan.capabilityNudgeDue(1_000, 2_000))
        assertTrue(
            ApprovalNotificationPlan.capabilityNudgeDue(
                1_000,
                1_000 + ApprovalNotificationPlan.CAPABILITY_NUDGE_COOLDOWN_MS,
            ),
        )
    }

    @Test
    fun `deep link lands on session or granting screen`() {
        assertEquals(
            "minis://session/abc",
            ApprovalNotificationPlan.deepLink(ApprovalKind.SHELL, "abc"),
        )
        assertEquals(
            "minis://settings/shizuku",
            ApprovalNotificationPlan.deepLink(ApprovalKind.SHIZUKU, "abc"),
        )
        assertEquals(
            "minis://settings/system-permissions",
            ApprovalNotificationPlan.deepLink(ApprovalKind.ACCESSIBILITY, null),
        )
        assertEquals(
            "minis://settings/ssh",
            ApprovalNotificationPlan.deepLink(ApprovalKind.SSH_TRUST, null),
        )
        assertEquals(
            "minis://settings/vault",
            ApprovalNotificationPlan.deepLink(ApprovalKind.VAULT_REQUEST, null),
        )
        assertNull(ApprovalNotificationPlan.deepLink(ApprovalKind.CONFIG, null))
        assertNull(ApprovalNotificationPlan.deepLink(ApprovalKind.SHELL, " "))
    }

    @Test
    fun `summary masks secrets and truncates`() {
        val s = ApprovalNotificationPlan.summary(
            "curl -H 'Authorization: Bearer abcdefghijklmnopqrstuvwxyz' " +
                "https://user:hunter2@example.com/x token=supersecretvalue",
        )
        assertFalse(s.contains("hunter2"))
        assertFalse(s.contains("supersecretvalue"))
        assertFalse(s.contains("abcdefghijklmnopqrstuvwxyz"))
        val long = ApprovalNotificationPlan.summary("rm -rf " + "x".repeat(500))
        assertTrue(long.length <= ApprovalNotificationPlan.SUMMARY_MAX_CHARS)
        assertEquals("", ApprovalNotificationPlan.summary(null))
        assertEquals("git push origin main", ApprovalNotificationPlan.summary(" git  push\norigin main "))
    }

    @Test
    fun `tag is per request`() {
        assertEquals("approval-gate-gate:1", ApprovalNotificationPlan.tag("gate", "gate:1"))
    }
}
