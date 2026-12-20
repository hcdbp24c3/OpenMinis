package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch4-rewind] Checkpoint resolution, record codec, restore script. */
class MessageRewindTest {

    private fun cp(id: String, at: Long = 0L) = MessageRewind.Checkpoint(
        userMessageId = id,
        dir = "/var/minis/workspace/repo",
        commit = "c-$id",
        ref = MessageRewind.checkpointRef(id),
        atMs = at,
    )

    @Test
    fun `checkpoint refs are safe`() {
        assertEquals("refs/minis/checkpoints/abc-123", MessageRewind.checkpointRef("abc-123"))
        assertEquals("refs/minis/checkpoints/a_b_c", MessageRewind.checkpointRef("a/b c"))
        assertEquals("refs/minis/rewind-safety/42", MessageRewind.safetyRef(42))
    }

    @Test
    fun `resolution picks exact then next then current`() {
        val indexed = listOf(2 to cp("m2"), 6 to cp("m6"))
        val exact = MessageRewind.resolve(2, indexed)
        assertTrue(exact is MessageRewind.Resolution.Exact)
        assertEquals("m2", exact.checkpointOrNull?.userMessageId)

        // [audit-p0b] Next/current are inferences and need coverage
        // proving no turn in between mutated without a checkpoint.
        val next = MessageRewind.resolve(4, indexed, coverageIndex = 0)
        assertTrue(next is MessageRewind.Resolution.Next)
        assertEquals("m6", next.checkpointOrNull?.userMessageId)
        assertTrue(
            MessageRewind.resolve(0, indexed, coverageIndex = 0)
                is MessageRewind.Resolution.Next,
        )
        assertEquals(
            MessageRewind.Resolution.Current,
            MessageRewind.resolve(9, indexed, coverageIndex = 0),
        )
        // Without coverage the same targets are Unknown, never inferred.
        assertTrue(
            MessageRewind.resolve(4, indexed)
                is MessageRewind.Resolution.Unknown,
        )
        assertTrue(
            MessageRewind.resolve(9, indexed)
                is MessageRewind.Resolution.Unknown,
        )
        assertEquals(
            MessageRewind.Resolution.NoCheckpoint,
            MessageRewind.resolve(0, emptyList()),
        )
        // Checkpoints whose message vanished do not count.
        assertEquals(
            MessageRewind.Resolution.NoCheckpoint,
            MessageRewind.resolve(0, listOf(-1 to cp("gone"))),
        )
    }

    @Test
    fun `records round trip and prune`() {
        val list = listOf(cp("a", 1), cp("b", 2))
        assertEquals(list, MessageRewind.decode(MessageRewind.encode(list)))
        assertEquals(emptyList<MessageRewind.Checkpoint>(), MessageRewind.decode(null))
        assertEquals(emptyList<MessageRewind.Checkpoint>(), MessageRewind.decode("junk"))

        val many = (1..100).map { cp("m$it", it.toLong()) }
        val pruned = MessageRewind.prune(many)
        assertEquals(MessageRewind.MAX_CHECKPOINTS_PER_SESSION, pruned.size)
        assertEquals("m100", pruned.last().userMessageId)

        // One record per message, latest wins.
        val dup = MessageRewind.prune(listOf(cp("a", 1), cp("a", 2)))
        assertEquals(1, dup.size)
        assertEquals(2L, dup.single().atMs)
    }

    @Test
    fun `restore script pins safety before restoring`() {
        val script = MessageRewind.restoreScript(
            "sess", "/var/minis/workspace/repo",
            "refs/minis/checkpoints/m2", "refs/minis/rewind-safety/42",
        )
        val safetyAt = script.indexOf("rewind-safety/42")
        val restoreAt = script.indexOf("checkout-index")
        assertTrue(safetyAt in 0 until restoreAt)
        assertTrue(script.contains(MessageRewind.MARK_RESTORED))
        assertTrue(script.contains(MessageRewind.MARK_NO_CHECKPOINT))
        // Files created since the checkpoint are removed, like turn revert.
        assertTrue(script.contains("--diff-filter=A"))
    }

    @Test
    fun `restore outcomes parse`() {
        val ok = MessageRewind.parseRestore(
            "MINIS_REWIND_SAFETY refs/minis/rewind-safety/42 abc\nMINIS_REWIND_RESTORED\n"
        )
        assertTrue(ok.restored)
        assertEquals("refs/minis/rewind-safety/42", ok.safetyRef)

        val missing = MessageRewind.parseRestore("MINIS_REWIND_NO_CHECKPOINT\n")
        assertTrue(!missing.restored)

        val failed = MessageRewind.parseRestore("MINIS_REWIND_FAILED\n")
        assertTrue(!failed.restored)
    }

    @Test
    fun `shadow snapshot pins the checkpoint ref`() {
        val withRef = ShadowGit.snapshotScript("sess", "/repo", "refs/minis/checkpoints/m2")
        assertTrue(withRef.contains("update-ref 'refs/minis/checkpoints/m2'"))
        assertTrue(withRef.contains("update-ref ${ShadowGit.REF}"))
        val without = ShadowGit.snapshotScript("sess", "/repo")
        assertTrue(!without.contains("checkpoints"))
    }
}
