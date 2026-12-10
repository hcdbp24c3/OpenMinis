package com.openminis.app.agent

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m13-commands] */
class CustomCommandsTest {

    private fun parsed(file: String, text: String): CustomCommands.Command {
        val c = CustomCommands.parse(file, text, CustomCommands.Source.PROJECT)
        assertNotNull(file, c)
        return c!!
    }

    @Test
    fun `the file name is the command name`() {
        assertEquals("release", CustomCommands.nameFromFile("release.md"))
        assertEquals("release-notes", CustomCommands.nameFromFile("Release-Notes.MD"))
        assertEquals("fix_lint2", CustomCommands.nameFromFile("fix_lint2.md"))
        assertNull(CustomCommands.nameFromFile("release.txt"))
        assertNull(CustomCommands.nameFromFile(".md"))
        assertNull(CustomCommands.nameFromFile("my command.md"))
        assertNull(CustomCommands.nameFromFile("-x.md"))
        assertNull(CustomCommands.nameFromFile("a/b.md"))
        assertNull(CustomCommands.nameFromFile("x".repeat(CustomCommands.MAX_NAME_CHARS + 1) + ".md"))
    }

    @Test
    fun `a plain file is its own prompt and its first line is the description`() {
        val c = parsed("deploy.md", "# Deploy the app\n\nRun the deploy script and report.\n")
        assertEquals("deploy", c.name)
        assertEquals("cmd:deploy", c.id)
        assertEquals("Deploy the app", c.description)
        assertEquals("", c.argumentHint)
        assertEquals("# Deploy the app\n\nRun the deploy script and report.", c.prompt)
    }

    @Test
    fun `front matter gives the description and the argument hint`() {
        val text = "---\r\ndescription: \"Cut a release\"\r\nargument-hint: <version>\r\nallowed-tools: Bash(git:*)\r\n---\r\n\r\nBump to \$ARGUMENTS.\r\n"
        val c = parsed("release.md", text)
        assertEquals("Cut a release", c.description)
        assertEquals("<version>", c.argumentHint)
        assertEquals("Bump to \$ARGUMENTS.", c.prompt)
        assertFalse("front matter never reaches the prompt", c.prompt.contains("allowed-tools"))
    }

    @Test
    fun `an unterminated front matter block is treated as text`() {
        val c = parsed("odd.md", "---\ndescription: x\nno closing line\n")
        assertTrue(c.prompt.startsWith("---"))
        assertTrue(c.prompt.contains("no closing line"))
    }

    @Test
    fun `empty binary and badly named files are refused`() {
        assertNull(CustomCommands.parse("a.md", "", CustomCommands.Source.SHARED))
        assertNull(CustomCommands.parse("a.md", "   \n\n", CustomCommands.Source.SHARED))
        assertNull(CustomCommands.parse("a.md", "---\ndescription: only\n---\n", CustomCommands.Source.SHARED))
        assertNull(CustomCommands.parse("a.md", "abc\u0000def", CustomCommands.Source.SHARED))
        assertNull(CustomCommands.parse("a b.md", "text", CustomCommands.Source.SHARED))
    }

    @Test
    fun `a long description is cut`() {
        val c = parsed("long.md", "x".repeat(500))
        assertTrue(c.description.length <= CustomCommands.MAX_DESCRIPTION_CHARS)
        assertTrue(c.description.endsWith("…"))
        assertEquals(500, c.prompt.length)
    }

    @Test
    fun `what was typed fills the placeholder or follows the prompt`() {
        val withPlaceholder = parsed("release.md", "Bump to \$ARGUMENTS and tag v\$ARGUMENTS.")
        assertEquals("Bump to 1.2 and tag v1.2.", CustomCommands.composerText(withPlaceholder, "  1.2 "))
        assertEquals("Bump to  and tag v.", CustomCommands.composerText(withPlaceholder, null))
        val plain = parsed("lint.md", "Run the linter.")
        assertEquals("Run the linter.", CustomCommands.composerText(plain, ""))
        assertEquals("Run the linter.\n\nonly src/", CustomCommands.composerText(plain, "only src/"))
        val literal = CustomCommands.composerText(withPlaceholder, "\$1 \\n")
        assertEquals("typed text is inserted literally", "Bump to \$1 \\n and tag v\$1 \\n.", literal)
    }

    @Test
    fun `the subtitle says where the command comes from`() {
        val project = parsed("release.md", "---\ndescription: Cut a release\nargument-hint: <version>\n---\nGo.")
        assertEquals("Cut a release · project command <version>", CustomCommands.subtitle(project))
        val shared = CustomCommands.parse("note.md", "Take a note.", CustomCommands.Source.SHARED)!!
        assertEquals("Take a note. · my command", CustomCommands.subtitle(shared))
    }

    @Test
    fun `project commands win and built-in names are refused`() {
        val p1 = CustomCommands.parse("release.md", "project release", CustomCommands.Source.PROJECT)!!
        val p2 = CustomCommands.parse("compact.md", "shadow a built-in", CustomCommands.Source.PROJECT)!!
        val s1 = CustomCommands.parse("release.md", "shared release", CustomCommands.Source.SHARED)!!
        val s2 = CustomCommands.parse("note.md", "shared note", CustomCommands.Source.SHARED)!!
        val s3 = CustomCommands.parse("plan.md", "shadow plan", CustomCommands.Source.SHARED)!!
        val merged = CustomCommands.merge(listOf(p2, p1), listOf(s2, s1, s3), setOf("compact", "plan", "clear"))
        assertEquals(listOf("release", "note"), merged.map { it.name })
        assertEquals("project release", merged[0].prompt)
        assertEquals(CustomCommands.Source.SHARED, merged[1].source)
    }

    @Test
    fun `the menu and the tap are wired without disturbing the pinned rows`() {
        val ext = ProductionSources.read("ui/chat/ChatViewModelSlashExt.kt")
        assertTrue(ext.contains("val all = base + customRows + skillRows + mcpRows"))
        val custom = ext.indexOf("val customRows:")
        val skills = ext.indexOf("val skillRows:")
        val mcp = ext.indexOf("val mcpRows:")
        assertTrue(custom > 0 && custom < skills && skills < mcp)
        assertTrue(ext.contains("availableSlashCommands.map { it.title.lowercase() }.toSet()"))

        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val fn = vm.substringAfter("fun executeSlashCommand(cmd: SlashCommand, currentInput: String = \"\"): String {")
            .substringBefore("/** Toggle memory writes on/off")
        val customHook = fn.indexOf("com.openminis.app.agent.CustomCommands.composerTextFor(")
        val skillGuard = fn.indexOf("if (cmd.isSkill || cmd.isMcp) {")
        val builtIn = fn.indexOf("com.openminis.app.agent.CodingCommands.composerText(cmd.id, saved)")
        assertTrue("a custom command only fills the message box", customHook > skillGuard && customHook < builtIn)
    }
}
