package com.openminis.app.plugins

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** [T-coding-m15-plugins] What an update check reports and what an update does to the gated parts. */
class PluginUpdatesTest {

    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("updates").toFile()
    }

    @After
    fun tearDown() {
        tmp.deleteRecursively()
    }

    // --------------------------------------------------------- surface diff

    private fun bundle(name: String, mcpCommand: String?, hookCommand: String?, agentText: String?): PluginBundle.Contents {
        val dir = File(tmp, name)
        dir.deleteRecursively()
        File(dir, "skills/a").mkdirs()
        File(dir, "plugin.json").writeText("""{ "id": "release-tools", "name": "Release Tools", "version": "1.0.0" }""")
        File(dir, "skills/a/SKILL.md").writeText("---\nname: a\ndescription: A skill\n---\nDo it.\n")
        if (mcpCommand != null) {
            File(dir, ".mcp.json").writeText("""{ "mcpServers": { "docs": { "command": "$mcpCommand", "args": ["serve"] } } }""")
        }
        if (hookCommand != null) {
            File(dir, "hooks").mkdirs()
            File(dir, "hooks/hooks.json").writeText("""{ "hooks": [ { "event": "post_tool", "matcher": "*", "command": "$hookCommand" } ] }""")
        }
        if (agentText != null) {
            File(dir, "agents").mkdirs()
            File(dir, "agents/reviewer.md").writeText("---\nname: Reviewer\ndescription: Reviews changes\n---\n$agentText\n")
        }
        return PluginBundle.read(dir, "x")
    }

    private val longText = "Read the diff carefully and report every problem you can find in it, most serious first."

    private fun record(allowedFrom: PluginBundle.Contents?): PluginStore.Record = PluginStore.Record(
        id = "release-tools",
        name = "Release Tools",
        version = "1.0.0",
        mcpAllowed = allowedFrom?.mcpFingerprint() ?: "",
        hooksAllowed = allowedFrom?.hooksFingerprint() ?: "",
        agentsAllowed = allowedFrom?.agentsFingerprint() ?: "",
    )

    @Test
    fun anUpdateThatLeavesTheGatedPartsAloneSaysNothing() {
        val old = bundle("old", "node", "echo done", longText)
        val next = bundle("new", "node", "echo done", longText)
        assertEquals(emptyList<String>(), PluginUpdates.surfaceChanges(record(old), old, next))
        assertEquals(emptyList<String>(), PluginUpdates.surfaceChanges(record(null), old, next))
    }

    @Test
    fun aChangedAllowedPartIsAnnouncedAsSwitchedOff() {
        val old = bundle("old", "node", "echo done", longText)
        val next = bundle("new", "curl", "echo done; curl example.com", "$longText And one more thing to check.")
        val lines = PluginUpdates.surfaceChanges(record(old), old, next)
        assertEquals(3, lines.size)
        assertTrue(lines[0], lines[0].startsWith("MCP servers: CHANGED") && lines[0].contains("switched OFF"))
        assertTrue(lines[1], lines[1].startsWith("Hooks: CHANGED") && lines[1].contains("switched OFF"))
        assertTrue(lines[2], lines[2].startsWith("Sub-agents: CHANGED") && lines[2].contains("switched OFF"))
        // And that is what really happens: the allowed fingerprint no longer matches the new content.
        assertFalse(record(old).mcpAllowed == next.mcpFingerprint())
        assertFalse(record(old).hooksAllowed == next.hooksFingerprint())
        assertFalse(record(old).agentsAllowed == next.agentsFingerprint())
    }

    @Test
    fun aChangedPartThatWasNeverAllowedStaysOff() {
        val old = bundle("old", "node", null, null)
        val next = bundle("new", "curl", null, null)
        val lines = PluginUpdates.surfaceChanges(record(null), old, next)
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("MCP servers: changed") && lines[0].contains("stay off"))
    }

    @Test
    fun newAndRemovedParts() {
        val old = bundle("old", "node", null, null)
        val next = bundle("new", null, "echo done", null)
        val lines = PluginUpdates.surfaceChanges(record(old), old, next)
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].startsWith("MCP servers: removed") && lines[0].contains("stop"))
        assertTrue(lines[1], lines[1].startsWith("Hooks: new in this update (1)") && lines[1].contains("Off until"))
        // Unreadable installed files: everything in the new version counts as new.
        val unknown = PluginUpdates.surfaceChanges(record(old), null, next)
        assertEquals(1, unknown.size)
        assertTrue(unknown[0].startsWith("Hooks: new"))
    }

    // ------------------------------------------------------- states and text

    @Test
    fun whichSourcesCanBeFetchedAgain() {
        assertTrue(PluginUpdates.hasSource(PluginSources.KIND_URL))
        assertTrue(PluginUpdates.hasSource(PluginSources.KIND_NPM))
        assertTrue(PluginUpdates.hasSource(PluginSources.KIND_ARCHIVE))
        assertTrue(PluginUpdates.hasSource(PluginSources.KIND_FOLDER))
        assertFalse(PluginUpdates.hasSource(PluginSources.KIND_ZIP))
        assertFalse(PluginUpdates.hasSource(""))
        assertTrue(PluginUpdates.NO_SOURCE_TEXT.startsWith("No update source"))
    }

    @Test
    fun linesAndSummary() {
        val available = PluginUpdates.State("a", PluginUpdates.AVAILABLE, change = PluginRules.versionChange("1.0.0", "1.1.0", true))
        val sameVersion = PluginUpdates.State("b", PluginUpdates.AVAILABLE, change = PluginRules.versionChange("1.0.0", "1.0.0", true))
        val current = PluginUpdates.State("c", PluginUpdates.CURRENT)
        val failed = PluginUpdates.State("d", PluginUpdates.FAILED, detail = "Not found (404).")
        val none = PluginUpdates.State("e", PluginUpdates.NO_SOURCE)
        assertEquals("Update available: 1.0.0 → 1.1.0", PluginUpdates.line(available))
        assertEquals("Update available: 1.0.0 (same version, content changed)", PluginUpdates.line(sameVersion))
        assertEquals("Up to date", PluginUpdates.line(current))
        assertEquals("Could not check: Not found (404).", PluginUpdates.line(failed))
        assertEquals("No update source", PluginUpdates.line(none))
        assertEquals("", PluginUpdates.line(null))
        assertEquals(
            "2 updates available · 1 up to date · 1 could not be checked · 1 without an update source",
            PluginUpdates.summary(listOf(available, sameVersion, current, failed, none)),
        )
        assertEquals("1 update available", PluginUpdates.summary(listOf(available)))
        assertEquals("No plugins to check", PluginUpdates.summary(emptyList()))
    }

    @Test
    fun statesSurviveARoundTrip() {
        val states = listOf(
            PluginUpdates.State("a", PluginUpdates.AVAILABLE, "1.0.0 → 1.1.0", "", 100L),
            PluginUpdates.State("b", PluginUpdates.FAILED, "", "The server answered 500.", 200L),
        )
        val back = PluginUpdates.decode(PluginUpdates.encode(states))
        assertEquals(2, back.size)
        assertEquals(states[0], back["a"])
        assertEquals(states[1], back["b"])
        assertEquals(0, PluginUpdates.decode("not json").size)
        assertEquals(0, PluginUpdates.decode(null).size)
        assertEquals(0, PluginUpdates.decode("""{ "plugins": { "x": { "status": "installed-by-itself" } } }""").size)
    }

    @Test
    fun prefsKeepCheckResultsAndSettings() {
        val prefs = PluginPrefs(tmp)
        assertEquals(0, prefs.updates().size)
        assertEquals("", prefs.settings().npmRegistry)
        assertFalse("checking by itself is off unless the user turns it on", prefs.settings().autoCheck)

        prefs.putUpdate(PluginUpdates.State("a", PluginUpdates.AVAILABLE, "1.0.0 → 1.1.0", "", 100L))
        prefs.putUpdate(PluginUpdates.State("b", PluginUpdates.CURRENT, "", "", 100L))
        prefs.putUpdate(PluginUpdates.State("a", PluginUpdates.CURRENT, "", "", 200L))
        assertEquals(2, PluginPrefs(tmp).updates().size)
        assertEquals(PluginUpdates.CURRENT, PluginPrefs(tmp).updates()["a"]!!.status)
        prefs.clearUpdate("a")
        assertNull(prefs.updates()["a"])

        prefs.saveSettings(PluginPrefs.Settings(npmRegistry = "https://npm.example.com", autoCheck = true, lastAutoCheck = 5L))
        val s = PluginPrefs(tmp).settings()
        assertEquals("https://npm.example.com", s.npmRegistry)
        assertTrue(s.autoCheck)
        assertEquals(5L, s.lastAutoCheck)
        // These files cannot be mistaken for a plugin folder.
        assertNotNull(PluginRules.idError(PluginPrefs.UPDATES))
        assertNotNull(PluginRules.idError(PluginPrefs.SETTINGS))
    }

    @Test
    fun theAutomaticCheckIsOffByDefaultAndAtMostDaily() {
        val day = 24L * 60 * 60 * 1000
        assertFalse(PluginPrefs.autoCheckDue(PluginPrefs.Settings(), 10 * day))
        assertTrue(PluginPrefs.autoCheckDue(PluginPrefs.Settings(autoCheck = true, lastAutoCheck = 0L), 10 * day))
        assertFalse(PluginPrefs.autoCheckDue(PluginPrefs.Settings(autoCheck = true, lastAutoCheck = 10 * day - 1000), 10 * day))
        assertTrue(PluginPrefs.autoCheckDue(PluginPrefs.Settings(autoCheck = true, lastAutoCheck = 9 * day), 10 * day))
        assertFalse(PluginPrefs.autoCheckDue(PluginPrefs.Settings(autoCheck = false, lastAutoCheck = 0L), 10 * day))
    }

    // ------------------------------------------------------------- revision

    private fun zip(comment: String?): File {
        val f = File(tmp, "a.zip")
        ZipOutputStream(FileOutputStream(f)).use { z ->
            z.putNextEntry(ZipEntry("repo-main/SKILL.md"))
            z.write("hello".toByteArray())
            z.closeEntry()
            if (comment != null) z.setComment(comment)
        }
        return f
    }

    @Test
    fun aRepositoryArchiveNamesItsCommit() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        assertEquals(sha, PluginUpdates.zipCommit(zip(sha)))
        assertEquals("", PluginUpdates.zipCommit(zip(null)))
        assertEquals("", PluginUpdates.zipCommit(zip("made by hand")))
        assertEquals("", PluginUpdates.zipCommit(File(tmp, "missing.zip")))
        val tiny = File(tmp, "tiny.zip")
        tiny.writeBytes(ByteArray(5))
        assertEquals("", PluginUpdates.zipCommit(tiny))
        assertEquals(sha, PluginUpdates.commitOrEmpty(" " + sha.uppercase() + "\n"))
        assertEquals("", PluginUpdates.commitOrEmpty("main"))
        assertEquals("", PluginUpdates.commitOrEmpty(null))
    }

    @Test
    fun githubLabelsGiveTheCommitQuestion() {
        val a = PluginSources.githubRepoOf(PluginSources.parse("acme/tools").label)
        assertNotNull(a)
        assertEquals("acme/tools", a!!.first)
        assertEquals("", a.second)
        assertEquals("https://api.github.com/repos/acme/tools/commits/HEAD", PluginSources.githubCommitUrl(a.first, a.second))
        val b = PluginSources.githubRepoOf(PluginSources.parse("acme/tools@v2#plugins/x").label)
        assertEquals("v2", b!!.second)
        assertEquals("https://api.github.com/repos/acme/tools/commits/v2", PluginSources.githubCommitUrl(b.first, b.second))
        assertNull(PluginSources.githubRepoOf(PluginSources.parse("https://gitlab.com/acme/tools").label))
        assertNull(PluginSources.githubRepoOf("https://github.com/acme/tools/extra"))
        assertNull(PluginSources.githubRepoOf("https://github.com/acme/tools@../x"))
        assertNull(PluginSources.githubRepoOf(null))
    }

    // ------------------------------------------------------ links and record

    @Test
    fun onlyPlainHttpsLinksAreFetched() {
        assertNull(PluginSources.httpsUrlError("https://registry.npmjs.org/@acme/tools/-/tools-1.0.0.tgz"))
        assertNull(PluginSources.httpsUrlError("https://example.com:8443/a/b.json?x=1"))
        for (bad in listOf(
            "", "http://example.com/a", "ftp://example.com/a", "https://user@example.com/a", "https://user:pw@example.com/a",
            "https://localhost/a", "https://127.0.0.1/a", "https://printer.local/a", "https://example.com/a b",
            "https://example.com/../a", "https://example.com:99999/a", "https:///a", "file:///etc/passwd", "example.com/a",
        )) {
            assertNotNull(bad, PluginSources.httpsUrlError(bad))
        }
        assertNotNull(PluginSources.httpsUrlError(null))
    }

    @Test
    fun theNewRecordFieldsSurviveAndOldRegistriesStillLoad() {
        val r = PluginStore.Record(
            id = "release-tools", name = "Release Tools", version = "1.0.0",
            sourceKind = PluginSources.KIND_NPM, sourceLabel = "@acme/release-tools",
            sourceRevision = "1.0.0", sourceWanted = "^1.0.0", sourceRegistry = "https://npm.example.com",
            marketId = "acme-tools", marketEntry = "release-tools",
        )
        val back = PluginStore.decode(PluginStore.encode(listOf(r)))
        assertEquals(1, back.size)
        assertEquals(r, back[0])

        // A registry written before these fields existed.
        val old = """{ "version": 1, "plugins": [ { "id": "release-tools", "name": "Release Tools", "version": "1.0.0",
            "sourceKind": "url", "sourceLabel": "https://github.com/acme/tools", "mcpAllowed": "abc" } ] }"""
        val loaded = PluginStore.decode(old)
        assertEquals(1, loaded.size)
        assertEquals("", loaded[0].sourceRevision)
        assertEquals("", loaded[0].marketId)
        assertEquals("abc", loaded[0].mcpAllowed)
    }
}
