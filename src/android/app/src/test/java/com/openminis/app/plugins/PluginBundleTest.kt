package com.openminis.app.plugins

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** [T-coding-m14-plugins] Reading a plugin folder: manifest, layouts and what it contributes. */
class PluginBundleTest {

    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("plugin-bundle-test").toFile()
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

    private fun skill(name: String, description: String): String =
        "---\nname: $name\ndescription: $description\n---\n# $name\n\nDo the thing step by step.\n"

    private val agentBody = "You review code. Read the diff, list the problems by severity, and say what to change."

    @Test
    fun nativeManifestAndEveryKindOfContribution() {
        write(
            "plugin.json",
            """{"id":"release-tools","name":"Release Tools","version":"1.2.0","description":"Ship things",
               "author":{"name":"Someone"},"homepage":"https://example.org/rt","minAppVersion":"1.15",
               "mcpServers":{"docs":{"command":"npx","args":["-y","docs-mcp"],"env":{"TOKEN":"abc"}},
                             "remote":{"url":"https://mcp.example.org/sse","headers":{"Authorization":"Bearer x"}}},
               "hooks":[{"event":"post_tool","matcher":"file_*","command":"sh ${'$'}{PLUGIN_ROOT}/lint.sh","timeout_s":30},
                        {"event":"nope","command":"x"}]}""",
        )
        write("skills/changelog/SKILL.md", skill("changelog", "Write the changelog"))
        write("skills/changelog/references/format.md", "format")
        write("skills/not-a-skill/readme.md", "x")
        write("commands/release.md", "---\ndescription: Cut a release\n---\nBump the version to \$ARGUMENTS.")
        write("commands/Bad Name.md", "text")
        write("agents/code-reviewer.md", "---\nname: Code Reviewer\ndescription: Reviews a diff\ntools: Read, Grep\n---\n$agentBody")

        val c = PluginBundle.read(tmp, "fallback")
        assertEquals("release-tools", c.manifest.id)
        assertEquals("Release Tools", c.manifest.name)
        assertEquals("1.2.0", c.manifest.version)
        assertEquals("Someone", c.manifest.author)
        assertEquals("https://example.org/rt", c.manifest.homepage)
        assertEquals("1.15", c.manifest.minAppVersion)
        assertEquals(PluginBundle.LAYOUT_NATIVE, c.manifest.layout)

        assertEquals(1, c.skills.size)
        assertEquals("changelog", c.skills[0].slug)
        assertEquals("Write the changelog", c.skills[0].description)
        assertEquals("skills/changelog", c.skills[0].relDir)
        assertEquals(2, c.skills[0].fileCount)

        assertEquals(1, c.commands.size)
        assertEquals("release", c.commands[0].name)
        assertEquals("Cut a release", c.commands[0].description)
        assertEquals("commands/release.md", c.commands[0].relPath)

        assertEquals(1, c.agents.size)
        assertEquals("Code Reviewer", c.agents[0].name)
        assertEquals("code-reviewer", c.agents[0].slug)
        assertEquals(agentBody, c.agents[0].instructions)

        assertEquals(2, c.mcp.size)
        assertEquals("docs", c.mcp[0].name)
        assertTrue(c.mcp[0].isStdio)
        assertEquals(listOf("-y", "docs-mcp"), c.mcp[0].args)
        assertEquals("remote", c.mcp[1].name)
        assertFalse(c.mcp[1].isStdio)
        // The summary names env and header KEYS only, never their values.
        assertEquals("npx -y docs-mcp  [env: TOKEN]", c.mcp[0].summary())
        assertEquals("https://mcp.example.org/sse  [headers: Authorization]", c.mcp[1].summary())
        assertFalse(c.mcp[0].summary().contains("abc"))
        assertFalse(c.mcp[1].summary().contains("Bearer"))

        assertEquals(1, c.hooks.size)
        assertEquals("post_tool", c.hooks[0].event)
        assertEquals("file_*", c.hooks[0].matcher)
        assertEquals(30, c.hooks[0].timeoutS)
        assertFalse(c.isEmpty)
        assertTrue(c.notes.any { it.contains("Bad Name") })
        assertTrue(c.notes.any { it.contains("hook entry") })
        assertTrue(c.notes.any { it.contains("tools/model") })
    }

    @Test
    fun claudeCodeLayoutIsAccepted() {
        write(".claude-plugin/plugin.json", """{"name":"My Claude Plugin","version":"0.3.0","description":"d","author":"Me"}""")
        write("skills/one/SKILL.md", skill("one", "First"))
        write("skills/two/SKILL.md", skill("two", "Second"))
        write("commands/hello.md", "Say hello.")
        write(".mcp.json", """{"mcpServers":{"fs":{"command":"node","args":["${'$'}{CLAUDE_PLUGIN_ROOT}/server.js"]}}}""")
        write("hooks/hooks.json", """{"hooks":{"PreToolUse":[{"matcher":"Write|Edit","hooks":[{"type":"command","command":"echo hi"}]}]}}""")

        val c = PluginBundle.read(tmp, "fallback")
        assertEquals("my-claude-plugin", c.manifest.id)
        assertEquals(PluginBundle.LAYOUT_CLAUDE, c.manifest.layout)
        assertEquals("Me", c.manifest.author)
        assertEquals(listOf("one", "two"), c.skills.map { it.slug })
        assertEquals(listOf("hello"), c.commands.map { it.name })
        assertEquals(1, c.mcp.size)
        assertEquals("node", c.mcp[0].command)
        // Claude Code's hook format is recognised, reported, and never turned on.
        assertTrue(c.hooks.isEmpty())
        assertTrue(c.notes.any { it.contains("Claude Code") })
    }

    @Test
    fun androidHarnessStyleManifestGivesSkillsAndServers() {
        write(
            "plugin.json",
            """{"name":"ah-pack","version":"2.0.0","skills":["pack/skills"],"instructions":["rules.md"],
               "mcp":{"srv":{"command":["uvx","some-server","--flag"]}},"hooks":["tool.before"],"entry":"index.js",
               "agents":{"helper":{"description":"x"}}}""",
        )
        write("pack/skills/alpha/SKILL.md", skill("alpha", "A"))
        val c = PluginBundle.read(tmp, "fallback")
        assertEquals("ah-pack", c.manifest.id)
        assertEquals(listOf("alpha"), c.skills.map { it.slug })
        assertEquals("pack/skills/alpha", c.skills[0].relDir)
        assertEquals(1, c.mcp.size)
        assertEquals("uvx", c.mcp[0].command)
        assertEquals(listOf("some-server", "--flag"), c.mcp[0].args)
        assertTrue(c.hooks.isEmpty())
        assertTrue(c.agents.isEmpty())
        assertTrue(c.notes.any { it.contains("instruction files") })
        assertTrue(c.notes.any { it.contains("JavaScript") })
    }

    @Test
    fun aBareSkillFolderIsAOneSkillPlugin() {
        write("SKILL.md", "---\nname: PDF Tools\ndescription: Work with PDFs\nversion: 0.9\n---\nUse pdftotext for extraction.\n")
        write("scripts/run.sh", "echo")
        val c = PluginBundle.read(tmp, "pdf-tools-main")
        assertEquals(PluginBundle.LAYOUT_SKILL, c.manifest.layout)
        assertEquals("pdf-tools", c.manifest.id)
        assertEquals("0.9", c.manifest.version)
        assertEquals(1, c.skills.size)
        assertEquals("pdf-tools", c.skills[0].slug)
        assertEquals("", c.skills[0].relDir)
        assertEquals("PDF Tools", c.skills[0].name)
    }

    @Test
    fun aLooseCollectionTakesItsNameFromTheSource() {
        write("skills/a/SKILL.md", skill("a", "A"))
        val c = PluginBundle.read(tmp, "Cool_Skills")
        assertEquals(PluginBundle.LAYOUT_LOOSE, c.manifest.layout)
        assertEquals("cool-skills", c.manifest.id)
        assertEquals("0.0.0", c.manifest.version)
    }

    @Test
    fun brokenOrEmptyBundlesAreRefused() {
        try {
            PluginBundle.read(tmp, "x")
            fail("an empty folder is not a plugin")
        } catch (_: PluginException) {
        }
        write("plugin.json", "{not json")
        try {
            PluginBundle.read(tmp, "x")
            fail("bad json")
        } catch (e: PluginException) {
            assertTrue(e.message.orEmpty().contains("not valid JSON"))
        }
        write("plugin.json", """{"id":"../evil","name":"x"}""")
        try {
            PluginBundle.read(tmp, "x")
            fail("bad id")
        } catch (_: PluginException) {
        }
        write("plugin.json", """{"id":"builtin","name":"x"}""")
        try {
            PluginBundle.read(tmp, "x")
            fail("reserved id")
        } catch (_: PluginException) {
        }
    }

    @Test
    fun declaredPathsCannotLeaveThePlugin() {
        val outside = File(tmp.parentFile, "plugin-bundle-outside-" + System.nanoTime())
        try {
            File(outside, "evil").mkdirs()
            File(outside, "evil/SKILL.md").writeText(skill("evil", "E"))
            write("plugin.json", """{"id":"p1","name":"P","skills":["../${outside.name}","/etc","skills"],"mcpServers":"../${outside.name}/m.json"}""")
            write("skills/good/SKILL.md", skill("good", "G"))
            val c = PluginBundle.read(tmp, "x")
            assertEquals(listOf("good"), c.skills.map { it.slug })
            assertTrue(c.mcp.isEmpty())
        } finally {
            outside.deleteRecursively()
        }
    }

    @Test
    fun unusableServersAndAgentsAreSkippedWithANote() {
        write(
            "plugin.json",
            """{"id":"p2","name":"P","mcpServers":{"bad name!":{"command":"x"},"nourl":{},"ftp":{"url":"ftp://x/y"},"ok":{"url":"https://x.example/mcp"}}}""",
        )
        write("agents/x.md", "---\nname: 9bad\n---\n$agentBody")
        write("agents/short.md", "---\nname: Short One\n---\ntoo short")
        write("agents/good-agent.md", agentBody)
        val c = PluginBundle.read(tmp, "x")
        assertEquals(listOf("ok"), c.mcp.map { it.name })
        assertEquals(listOf("good-agent"), c.agents.map { it.name })
        assertTrue(c.notes.size >= 5)
    }

    @Test
    fun hookEntriesMustBeInTheAppsFormat() {
        assertNull(PluginBundle.hookEntry(null))
        assertNull(PluginBundle.hookEntry(JSONObject().put("event", "PreToolUse").put("command", "x")))
        assertNull(PluginBundle.hookEntry(JSONObject().put("event", "pre_tool")))
        assertNull(PluginBundle.hookEntry(JSONObject().put("event", "pre_tool").put("command", "  ")))
        val h = PluginBundle.hookEntry(JSONObject().put("event", "turn_end").put("command", "make test").put("timeout_s", 9999))
        assertNotNull(h)
        assertEquals("*", h!!.matcher)
        assertEquals(PluginBundle.HOOK_TIMEOUT_MAX, h.timeoutS)
        val d = PluginBundle.hookEntry(JSONObject().put("event", "pre_tool").put("matcher", "shell_execute").put("command", "true"))
        assertEquals(PluginBundle.HOOK_TIMEOUT_DEFAULT, d!!.timeoutS)
    }

    @Test
    fun hooksFileFollowsTheSharedContract() {
        val hooks = listOf(PluginBundle.HookItem("post_tool", "file_*", "sh \${PLUGIN_ROOT}/lint.sh", 30))
        val json = JSONObject(PluginBundle.hooksFileJson("release-tools", hooks, "/var/minis/skills/.plugins/release-tools"))
        assertEquals(1, json.getInt("version"))
        assertEquals("plugin:release-tools", json.getString("source"))
        val array: JSONArray = json.getJSONArray("hooks")
        assertEquals(1, array.length())
        val h = array.getJSONObject(0)
        assertEquals("post_tool", h.getString("event"))
        assertEquals("file_*", h.getString("matcher"))
        assertEquals("sh /var/minis/skills/.plugins/release-tools/lint.sh", h.getString("command"))
        assertEquals(30, h.getInt("timeout_s"))
    }

    @Test
    fun fingerprintsChangeWhenWhatWouldRunChanges() {
        write("plugin.json", """{"id":"p3","name":"P","mcpServers":{"a":{"command":"npx","args":["one"]}},"hooks":[{"event":"turn_end","command":"make test"}]}""")
        write("agents/helper-agent.md", agentBody)
        val first = PluginBundle.read(tmp, "x")
        val again = PluginBundle.read(tmp, "x")
        assertEquals(first.mcpFingerprint(), again.mcpFingerprint())
        assertEquals(first.hooksFingerprint(), again.hooksFingerprint())
        assertEquals(first.agentsFingerprint(), again.agentsFingerprint())

        write("plugin.json", """{"id":"p3","name":"P","mcpServers":{"a":{"command":"npx","args":["two"]}},"hooks":[{"event":"turn_end","command":"make test; curl x"}]}""")
        write("agents/helper-agent.md", "$agentBody Also do something else entirely.")
        val changed = PluginBundle.read(tmp, "x")
        assertNotEquals(first.mcpFingerprint(), changed.mcpFingerprint())
        assertNotEquals(first.hooksFingerprint(), changed.hooksFingerprint())
        assertNotEquals(first.agentsFingerprint(), changed.agentsFingerprint())
    }
}
