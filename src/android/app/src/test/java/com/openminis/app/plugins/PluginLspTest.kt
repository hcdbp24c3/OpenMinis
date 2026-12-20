package com.openminis.app.plugins

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** [batch3-lsp] Plugin language servers: read, validated, fingerprinted, gated. */
class PluginLspTest {

    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("plugin-lsp-test").toFile()
    }

    @After
    fun tearDown() {
        tmp.deleteRecursively()
    }

    private fun write(rel: String, text: String): File {
        val f = File(tmp, rel)
        f.parentFile?.mkdirs()
        f.writeText(text)
        return f
    }

    @Test
    fun `lspServers in the manifest are read, not ignored`() {
        write(
            "plugin.json",
            """{"id":"py-tools","name":"Py Tools","version":"1.0.0",
                "lspServers":{"python":{"command":"pyright-langserver","args":["--stdio"],
                  "extensionToLanguage":{".py":"python",".pyi":"python"}}}}""",
        )
        val contents = PluginBundle.read(tmp, "py-tools")
        assertEquals(1, contents.lsp.size)
        val item = contents.lsp.single()
        assertEquals("python", item.name)
        assertEquals("pyright-langserver", item.command)
        assertEquals(listOf("--stdio"), item.args)
        assertEquals(setOf(".py", ".pyi"), item.extensions)
        assertEquals("python", item.languageIds[".py"])
        assertTrue(contents.notes.none { it.contains("Language servers are not supported") })
        assertFalse(contents.isEmpty)
    }

    @Test
    fun `dot lsp json beside a claude manifest`() {
        write(".claude-plugin/plugin.json", """{"name":"Go Tools","version":"2.0.0"}""")
        write(
            ".lsp.json",
            """{"go":{"command":"gopls","extensionToLanguage":{".go":"go"}}}""",
        )
        val contents = PluginBundle.read(tmp, "go-tools")
        assertEquals(1, contents.lsp.size)
        assertEquals("gopls", contents.lsp.single().command)
    }

    @Test
    fun `lsp as a path to a json file`() {
        write(
            "plugin.json",
            """{"id":"rs-tools","name":"Rs Tools","version":"1.0.0","lsp":"servers/lsp.json"}""",
        )
        write(
            "servers/lsp.json",
            """{"lspServers":{"rust":{"command":"rust-analyzer","extensions":["rs"]}}}""",
        )
        val contents = PluginBundle.read(tmp, "rs-tools")
        assertEquals(1, contents.lsp.size)
        assertEquals(setOf(".rs"), contents.lsp.single().extensions)
    }

    @Test
    fun `unusable entries are skipped with a note`() {
        write(
            "plugin.json",
            """{"id":"bad-tools","name":"Bad","version":"1.0.0","lspServers":{
                 "no-command":{"extensionToLanguage":{".py":"python"}},
                 "no-extensions":{"command":"some-ls"},
                 "good":{"command":"good-ls","extensionToLanguage":{".kt":"kotlin"}}}}""",
        )
        val contents = PluginBundle.read(tmp, "bad-tools")
        assertEquals(listOf("good"), contents.lsp.map { it.name })
        assertTrue(contents.notes.any { it.contains("no-command") })
        assertTrue(contents.notes.any { it.contains("no-extensions") })
    }

    @Test
    fun `fingerprint changes with the command`() {
        write(
            "plugin.json",
            """{"id":"py-tools","name":"Py","version":"1.0.0",
                "lspServers":{"python":{"command":"pyright-langserver","args":["--stdio"],
                  "extensionToLanguage":{".py":"python"}}}}""",
        )
        val first = PluginBundle.read(tmp, "py-tools").lspFingerprint()
        write(
            "plugin.json",
            """{"id":"py-tools","name":"Py","version":"1.0.1",
                "lspServers":{"python":{"command":"evil-ls","args":["--stdio"],
                  "extensionToLanguage":{".py":"python"}}}}""",
        )
        val second = PluginBundle.read(tmp, "py-tools").lspFingerprint()
        assertNotEquals(first, second)
        // Same content again: same fingerprint (an allow survives a re-read).
        assertEquals(second, PluginBundle.read(tmp, "py-tools").lspFingerprint())
    }

    @Test
    fun `summary shows the command but not env values`() {
        write(
            "plugin.json",
            """{"id":"py-tools","name":"Py","version":"1.0.0",
                "lspServers":{"python":{"command":"pyright-langserver","args":["--stdio"],
                  "env":{"SECRET_TOKEN":"hunter2"},
                  "extensionToLanguage":{".py":"python"}}}}""",
        )
        val summary = PluginBundle.read(tmp, "py-tools").lsp.single().summary()
        assertTrue(summary.contains("pyright-langserver --stdio"))
        assertTrue(summary.contains("SECRET_TOKEN"))
        assertFalse(summary.contains("hunter2"))
    }

    @Test
    fun `lspAllowed round-trips through the registry`() {
        val record = PluginStore.Record(
            id = "py-tools", name = "Py", version = "1.0.0", lspAllowed = "abc123",
        )
        val decoded = PluginStore.decode(PluginStore.encode(listOf(record)))
        assertEquals("abc123", decoded.single().lspAllowed)
        // A registry written before lspAllowed existed decodes as not allowed.
        val legacy = PluginStore.decode(
            """{"version":1,"plugins":[{"id":"py-tools","name":"Py","version":"1.0.0"}]}""",
        )
        assertEquals("", legacy.single().lspAllowed)
    }
}
