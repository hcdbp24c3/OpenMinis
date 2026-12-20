package com.openminis.app.tools

import com.openminis.app.agent.PlanMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** [batch1-apply-patch] Atomicity, validation, move/delete, undo journal. */
class ApplyPatchToolTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun resolve(path: String): File =
        File(tmp.root, path.removePrefix("/work/"))

    private fun apply(patch: String, beforeWrite: (String, File) -> Unit = { _, _ -> }) =
        ApplyPatchTool.apply(ApplyPatchTool.parse(patch), ::resolve, beforeWrite)

    private fun write(rel: String, text: String): File =
        File(tmp.root, rel).apply { parentFile?.mkdirs(); writeText(text) }

    @Test
    fun `add update delete and move in one patch`() {
        write("a.txt", "one\ntwo\nthree\n")
        write("gone.txt", "bye\n")
        write("old.txt", "moved\n")
        val result = apply(
            """
            *** Begin Patch
            *** Add File: /work/new.txt
            +hello
            +world
            *** Update File: /work/a.txt
            @@
             one
            -two
            +TWO
             three
            *** Delete File: /work/gone.txt
            *** Move File: /work/old.txt -> /work/renamed.txt
            *** End Patch
            """.trimIndent(),
        )
        assertTrue(result.output, result.success)
        assertEquals("hello\nworld\n", File(tmp.root, "new.txt").readText())
        assertEquals("one\nTWO\nthree\n", File(tmp.root, "a.txt").readText())
        assertFalse(File(tmp.root, "gone.txt").exists())
        assertFalse(File(tmp.root, "old.txt").exists())
        assertEquals("moved\n", File(tmp.root, "renamed.txt").readText())
        assertTrue(result.output.contains("4 file(s), +3 -2"))
        assertTrue(result.output.contains("R +0 -0 /work/old.txt -> /work/renamed.txt"))
    }

    @Test
    fun `one bad hunk writes nothing at all`() {
        write("a.txt", "one\ntwo\n")
        val result = apply(
            """
            *** Begin Patch
            *** Add File: /work/new.txt
            +hello
            *** Update File: /work/a.txt
            @@
             one
            -missing
            +TWO
            *** End Patch
            """.trimIndent(),
        )
        assertFalse(result.success)
        assertTrue(result.output.contains("nothing was written"))
        assertFalse("the add must not land", File(tmp.root, "new.txt").exists())
        assertEquals("one\ntwo\n", File(tmp.root, "a.txt").readText())
    }

    @Test
    fun `validation refuses existing add target, missing update, ambiguous hunk, duplicate path`() {
        write("a.txt", "x\nx\n")
        assertFalse(apply("*** Begin Patch\n*** Add File: /work/a.txt\n+y\n*** End Patch").success)
        assertFalse(
            apply("*** Begin Patch\n*** Update File: /work/nope.txt\n@@\n-a\n+b\n*** End Patch").success,
        )
        val ambiguous = apply(
            "*** Begin Patch\n*** Update File: /work/a.txt\n@@\n-x\n+y\n*** End Patch",
        )
        assertFalse(ambiguous.success)
        assertTrue(ambiguous.output.contains("matches 2 places"))
        assertEquals("x\nx\n", File(tmp.root, "a.txt").readText())
        try {
            ApplyPatchTool.parse(
                "*** Begin Patch\n*** Delete File: /work/a.txt\n*** Delete File: /work/a.txt\n*** End Patch",
            )
            throw AssertionError("duplicate path must be refused")
        } catch (e: ApplyPatchTool.PatchError) {
            assertTrue(e.message!!.contains("more than once"))
        }
        try {
            ApplyPatchTool.parse("*** Begin Patch\n*** Update File: relative.txt\n@@\n-a\n+b\n*** End Patch")
            throw AssertionError("relative path must be refused")
        } catch (e: ApplyPatchTool.PatchError) {
            assertTrue(e.message!!.contains("absolute"))
        }
    }

    @Test
    fun `move with hunks renames and edits together`() {
        write("old.txt", "alpha\nbeta\n")
        val result = apply(
            """
            *** Begin Patch
            *** Move File: /work/old.txt -> /work/sub/new.txt
            @@
             alpha
            -beta
            +BETA
            *** End Patch
            """.trimIndent(),
        )
        assertTrue(result.output, result.success)
        assertEquals("alpha\nBETA\n", File(tmp.root, "sub/new.txt").readText())
        assertFalse(File(tmp.root, "old.txt").exists())
    }

    @Test
    fun `a write failure rolls back files already written`() {
        write("a.txt", "one\ntwo\n")
        write("blocker", "i am a file\n")
        val result = apply(
            """
            *** Begin Patch
            *** Update File: /work/a.txt
            @@
             one
            -two
            +TWO
            *** Add File: /work/blocker/child.txt
            +never
            *** End Patch
            """.trimIndent(),
        )
        assertFalse(result.output, result.success)
        assertTrue(result.output.contains("rolled back"))
        assertEquals("one\ntwo\n", File(tmp.root, "a.txt").readText())
    }

    @Test
    fun `journal entries let file_undo step back through the patch`() {
        write("a.txt", "one\n")
        val journal = File(tmp.root, "journal")
        val result = apply(
            """
            *** Begin Patch
            *** Add File: /work/new.txt
            +hello
            *** Update File: /work/a.txt
            @@
            -one
            +ONE
            *** End Patch
            """.trimIndent(),
        ) { linuxPath, hostFile -> FileJournal.record(journal, linuxPath, hostFile) }
        assertTrue(result.output, result.success)
        // LIFO: the update is undone first, then the add.
        assertTrue(FileJournal.undo(journal, null).success)
        assertEquals("one\n", File(tmp.root, "a.txt").readText())
        assertTrue(FileJournal.undo(journal, null).success)
        assertFalse(File(tmp.root, "new.txt").exists())
    }

    @Test
    fun `crlf and missing final newline survive an update`() {
        write("a.txt", "one\r\ntwo")
        val result = apply(
            "*** Begin Patch\n*** Update File: /work/a.txt\n@@\n one\n-two\n+TWO\n*** End Patch",
        )
        assertTrue(result.output, result.success)
        assertEquals("one\r\nTWO", File(tmp.root, "a.txt").readText())
    }

    @Test
    fun `tool is registered and plan mode refuses it`() {
        assertTrue(AgentTools.makeAgentTools().any { it.name == ApplyPatchTool.NAME })
        assertTrue(ApplyPatchTool.NAME in PlanMode.WRITE_TOOLS)
        assertTrue(PlanMode.refusalFor(ApplyPatchTool.NAME, "{}") != null)
        val planning = PlanMode.filter(AgentTools.makeAgentTools(), true).map { it.name }
        assertFalse(ApplyPatchTool.NAME in planning)
    }
}
