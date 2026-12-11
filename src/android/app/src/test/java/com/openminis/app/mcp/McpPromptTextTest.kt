package com.openminis.app.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m15-mcp-tokens] The MCP part of the system prompt. */
class McpPromptTextTest {

    @Test
    fun noServersNoText() {
        assertNull(McpPromptText.fragment(emptyList(), 20, 200))
    }

    @Test
    fun oneLinePerServerThenTheUsageParagraph() {
        val text = McpPromptText.fragment(listOf("github" to "Issues and PRs", "notion" to null, "x" to "  "), 20, 200)!!
        assertEquals(
            McpPromptText.HEADER + "\n- github: Issues and PRs\n- notion\n- x\n" + McpPromptText.USAGE,
            text,
        )
    }

    @Test
    fun namesTheThreeCheapCommandsAndTheSecretRule() {
        val usage = McpPromptText.USAGE
        assertTrue(usage.contains("minis-mcp-cli tools <server> [keyword]"))
        assertTrue(usage.contains("minis-mcp-cli schema <server> <tool>"))
        assertTrue(usage.contains("minis-mcp-cli call <server> <tool> key=value"))
        assertTrue(usage.contains("\$\$VARNAME"))
        assertTrue(McpPromptText.HEADER.contains("shell_execute"))
    }

    @Test
    fun fixedTextIsShorterThanTheOneItReplaces() {
        // The text this replaced was 475 characters before any server line.
        val fixed = McpPromptText.HEADER.length + 1 + McpPromptText.USAGE.length
        assertTrue("fixed MCP prompt text is $fixed characters", fixed <= 440)
    }

    @Test
    fun noteIsPutOnOneLineAndCut() {
        val text = McpPromptText.fragment(listOf("a" to "line one\n\n  line two", "b" to "x".repeat(300)), 20, 200)!!
        assertTrue(text.contains("- a: line one line two\n"))
        assertTrue(text.contains("- b: " + "x".repeat(200) + "…\n"))
        assertFalse(text.contains("x".repeat(201)))
    }

    @Test
    fun serverCountIsCappedInTheGivenOrder() {
        val servers = (1..30).map { "s$it" to null }
        val text = McpPromptText.fragment(servers, 20, 200)!!
        assertTrue(text.contains("- s20\n"))
        assertFalse(text.contains("- s21"))
        assertTrue(text.indexOf("- s1\n") < text.indexOf("- s2\n"))
    }

    @Test
    fun sameInputGivesTheSameBytes() {
        val servers = listOf("b" to "two", "a" to "one")
        assertEquals(McpPromptText.fragment(servers, 20, 200), McpPromptText.fragment(servers, 20, 200))
    }
}
