package com.openminis.app.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** [T-coding-m15-mcp-tokens] The per-tool switches file shared with minis-mcp-cli. */
class McpToolPrefsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(): File = File(tmp.root, "mcp-servers/" + McpToolPrefs.FILE_NAME)

    @Test
    fun everythingIsOnByDefault() {
        val prefs = McpToolPrefs(file())
        assertTrue(prefs.isEnabled("github", "get_issue"))
        assertTrue(prefs.disabled("github").isEmpty())
        assertFalse("reading must not create the file", file().exists())
    }

    @Test
    fun switchingOffIsWrittenInTheShapeTheCliReads() {
        val prefs = McpToolPrefs(file())
        prefs.setEnabled("github", "delete_file", false)
        prefs.setEnabled("github", "create_branch", false)
        prefs.setEnabled("notion", "search", false)
        assertEquals(
            "{\"disabled\":{\"github\":[\"create_branch\",\"delete_file\"],\"notion\":[\"search\"]}}",
            file().readText(),
        )
        assertFalse(prefs.isEnabled("github", "delete_file"))
        assertTrue(prefs.isEnabled("github", "get_issue"))
        assertTrue(prefs.isEnabled("other", "delete_file"))
    }

    @Test
    fun aNewInstanceReadsWhatWasSaved() {
        McpToolPrefs(file()).setEnabled("github", "delete_file", false)
        assertEquals(setOf("delete_file"), McpToolPrefs(file()).disabled("github"))
    }

    @Test
    fun switchingBackOnRemovesTheEntry() {
        val prefs = McpToolPrefs(file())
        prefs.setEnabled("github", "delete_file", false)
        prefs.setEnabled("github", "delete_file", true)
        assertTrue(prefs.isEnabled("github", "delete_file"))
        assertEquals("{\"disabled\":{}}", file().readText())
    }

    @Test
    fun forgetDropsOnlyThatServer() {
        val prefs = McpToolPrefs(file())
        prefs.setEnabled("github", "a", false)
        prefs.setEnabled("notion", "b", false)
        prefs.forget("github")
        prefs.forget("never-there")
        assertTrue(prefs.isEnabled("github", "a"))
        assertFalse(prefs.isEnabled("notion", "b"))
        assertEquals(setOf("b"), McpToolPrefs(file()).disabled("notion"))
    }

    @Test
    fun unreadableContentMeansNothingIsOff() {
        for (text in listOf("", "   ", "{broken", "[]", "{\"disabled\":[]}", "{\"disabled\":{\"s\":\"a\"}}", "{\"other\":1}")) {
            assertTrue(text, McpToolPrefs.parse(text).isEmpty())
        }
        val parsed = McpToolPrefs.parse("{\"disabled\":{\"s\":[\"a\",5,\"\",\"b\"],\"empty\":[]},\"extra\":true}")
        assertEquals(mapOf("s" to setOf("a", "b")), parsed)
    }

    @Test
    fun aBrokenFileIsReplacedOnTheNextChange() {
        file().parentFile!!.mkdirs()
        file().writeText("{broken")
        val prefs = McpToolPrefs(file())
        assertTrue(prefs.isEnabled("s", "a"))
        prefs.setEnabled("s", "a", false)
        assertEquals(setOf("a"), McpToolPrefs.parse(file().readText())["s"])
    }

    @Test
    fun renderIsSortedAndRoundTrips() {
        val map = mapOf("b" to setOf("z", "a"), "a" to setOf("m"), "none" to emptySet())
        val text = McpToolPrefs.render(map)
        assertEquals("{\"disabled\":{\"a\":[\"m\"],\"b\":[\"a\",\"z\"]}}", text)
        assertEquals(mapOf("a" to setOf("m"), "b" to setOf("a", "z")), McpToolPrefs.parse(text))
        assertTrue(JSONObject(text).has("disabled"))
    }
}
