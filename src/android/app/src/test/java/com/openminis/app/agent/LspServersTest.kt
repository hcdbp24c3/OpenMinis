package com.openminis.app.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch3-lsp] Server picking, request shape, answer rendering. */
class LspServersTest {

    private val pluginPy = LspServers.Server(
        name = "my-py",
        command = "my-py-ls",
        extensions = setOf(".py"),
        languageIds = mapOf(".py" to "python"),
        source = "plugin:demo",
    )

    @Test
    fun `plugin server wins over the catalogue`() {
        assertEquals("my-py", LspServers.pick("/proj/a.py", listOf(pluginPy))?.name)
        assertEquals("pyright", LspServers.pick("/proj/a.py", emptyList())?.name)
        assertEquals("typescript", LspServers.pick("/proj/a.tsx", emptyList())?.name)
        assertNull(LspServers.pick("/proj/a.unknownext", emptyList()))
        assertNull(LspServers.pick("/proj/Makefile", emptyList()))
    }

    @Test
    fun `language ids`() {
        assertEquals("python", LspServers.languageIdFor("a.py"))
        assertEquals("typescriptreact", LspServers.languageIdFor("a.tsx"))
        assertEquals("kotlin", LspServers.languageIdFor("Main.kt"))
        assertEquals("plaintext", LspServers.languageIdFor("LICENSE"))
    }

    @Test
    fun `no server answer names the install command`() {
        val text = LspServers.noServerText("/proj/a.py", emptyList())
        assertTrue(text.contains("pyright"))
        assertTrue(text.contains("pip install pyright"))
        assertTrue(text.contains("Nothing was installed"))
        val unknown = LspServers.noServerText("/proj/a.zzz", emptyList())
        assertTrue(unknown.contains("No language server is known"))
    }

    @Test
    fun `request json carries command and 1-based position`() {
        val server = LspServers.BUILTIN.first { it.name == "pyright" }
        val json = JSONObject(
            LspServers.requestJson(
                server, LspServers.Action.DEFINITION, "/proj", "/proj/a.py", 10, 5,
            ),
        )
        assertEquals("pyright-langserver", json.getJSONArray("command").getString(0))
        assertEquals("--stdio", json.getJSONArray("command").getString(1))
        assertEquals("textDocument/definition", json.getString("method"))
        assertEquals(10, json.getInt("line"))
        assertEquals(5, json.getInt("character"))
        assertEquals("python", json.getString("languageId"))
        val diag = JSONObject(
            LspServers.requestJson(
                server, LspServers.Action.DIAGNOSTICS, "/proj", "/proj/a.py", 1, 1,
            ),
        )
        assertTrue(diag.isNull("method"))
    }

    @Test
    fun `shell command writes no file and quotes the request`() {
        val cmd = LspServers.shellCommand("""{"file":"/proj/it's.py"}""")
        assertTrue(cmd.startsWith("python3 - '"))
        assertTrue(cmd.contains("MINIS_LSP_CLIENT"))
        assertFalse(cmd.contains("> /"))
        assertFalse(cmd.contains("cat >"))
    }

    @Test
    fun `client is read-only by construction`() {
        val py = LspServers.CLIENT_PY
        assertTrue(py.contains("textDocument/didOpen"))
        assertFalse(py.contains("didChange"))
        assertTrue(py.contains("\"didSave\": False"))
        assertTrue(py.contains("\"applyEdit\": False"))
        assertTrue(py.contains("read-only client"))
        // No file writes in the client.
        assertFalse(py.contains("open(path, \"w\""))
        assertFalse(py.contains("os.remove"))
        assertFalse(py.contains("os.rename"))
    }

    @Test
    fun `render locations relative to the project`() {
        val server = LspServers.BUILTIN.first { it.name == "pyright" }
        val answer = """{"locations":[{"path":"/proj/pkg/mod.py","line":12,"character":5,"preview":"def f():"}]}"""
        val (text, ok) = LspServers.render(LspServers.Action.DEFINITION, server, "/proj", answer)
        assertTrue(ok)
        assertTrue(text.contains("pkg/mod.py:12:5"))
        assertTrue(text.contains("def f():"))
    }

    @Test
    fun `render diagnostics and hover and empty`() {
        val server = LspServers.BUILTIN.first { it.name == "pyright" }
        val diag = """{"diagnostics":[{"line":3,"character":9,"severity":1,"code":"reportUndefinedVariable","message":"x is not defined"}]}"""
        val (dText, dOk) = LspServers.render(LspServers.Action.DIAGNOSTICS, server, "/proj", diag)
        assertTrue(dOk)
        assertTrue(dText.contains("3:9 [error reportUndefinedVariable] x is not defined"))
        val (hText, _) = LspServers.render(
            LspServers.Action.HOVER, server, "/proj", """{"hover":"(function) f() -> int"}""",
        )
        assertTrue(hText.contains("(function) f() -> int"))
        val (eText, eOk) = LspServers.render(
            LspServers.Action.REFERENCES, server, "/proj", """{"locations":[]}""",
        )
        assertTrue(eOk)
        assertTrue(eText.contains("No references"))
    }

    @Test
    fun `not installed is a graceful answer, not a failure`() {
        val server = LspServers.BUILTIN.first { it.name == "gopls" }
        val (text, ok) = LspServers.render(
            LspServers.Action.DEFINITION, server, "/proj", """{"error":"not-found:gopls"}""",
        )
        assertTrue(ok)
        assertTrue(text.contains("not installed"))
        assertTrue(text.contains("go install"))
    }

    @Test
    fun `probe parsing`() {
        assertEquals(
            setOf("gopls", "clangd"),
            LspServers.installedFromProbe("gopls\n\nclangd\n"),
        )
    }
}
