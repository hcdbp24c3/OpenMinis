package com.openminis.app.plugins

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** [T-coding-m15-plugins] Marketplace addresses, the marketplace file in both accepted forms, and the stored list. */
class PluginMarketplaceTest {

    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("market").toFile()
    }

    @After
    fun tearDown() {
        tmp.deleteRecursively()
    }

    private fun refused(block: () -> Unit): String {
        try {
            block()
        } catch (e: PluginException) {
            return e.message ?: ""
        }
        fail("expected a PluginException")
        return ""
    }

    // ------------------------------------------------------------ location

    @Test
    fun aRepositoryIsReadFromItsRawFiles() {
        val a = PluginMarketplace.parseLocation("acme/plugins")
        assertEquals(PluginMarketplace.KIND_GITHUB, a.kind)
        assertEquals("acme/plugins", a.label)
        assertEquals("acme/plugins", a.repo)
        assertEquals("", a.ref)
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/acme/plugins/HEAD/.claude-plugin/marketplace.json",
                "https://raw.githubusercontent.com/acme/plugins/HEAD/marketplace.json",
            ),
            a.candidates,
        )
        val b = PluginMarketplace.parseLocation("acme/plugins@v2")
        assertEquals("acme/plugins@v2", b.label)
        assertEquals("v2", b.ref)
        assertEquals("https://raw.githubusercontent.com/acme/plugins/v2/.claude-plugin/marketplace.json", b.candidates[0])
        assertEquals("v2", PluginMarketplace.parseLocation("acme/plugins#v2").ref)
        assertEquals("acme/plugins", PluginMarketplace.parseLocation("https://github.com/acme/plugins.git").label)
        assertEquals("acme/plugins@dev", PluginMarketplace.parseLocation("https://github.com/acme/plugins/tree/dev").label)
        val raw = PluginMarketplace.parseLocation("https://raw.githubusercontent.com/acme/plugins/main/.claude-plugin/marketplace.json")
        assertEquals(PluginMarketplace.KIND_GITHUB, raw.kind)
        assertEquals("acme/plugins@main", raw.label)
        val heads = PluginMarketplace.parseLocation("https://raw.githubusercontent.com/acme/plugins/refs/heads/main/marketplace.json")
        assertEquals("acme/plugins@main", heads.label)
    }

    @Test
    fun aLinkToOneFileIsJustThatFile() {
        val a = PluginMarketplace.parseLocation("https://example.com/lists/marketplace.json")
        assertEquals(PluginMarketplace.KIND_URL, a.kind)
        assertEquals("", a.repo)
        assertEquals(listOf("https://example.com/lists/marketplace.json"), a.candidates)
        // A raw link to some other file in a repository is also just a file.
        assertEquals(PluginMarketplace.KIND_URL, PluginMarketplace.parseLocation("https://raw.githubusercontent.com/acme/plugins/main/lists/a.json").kind)
    }

    @Test
    fun badAddressesAreRefused() {
        refused { PluginMarketplace.parseLocation("") }
        refused { PluginMarketplace.parseLocation("just-a-name") }
        refused { PluginMarketplace.parseLocation("a/b/c") }
        refused { PluginMarketplace.parseLocation("acme/plugins@../x") }
        refused { PluginMarketplace.parseLocation("http://example.com/marketplace.json") }
        refused { PluginMarketplace.parseLocation("https://user:token@example.com/marketplace.json") }
        refused { PluginMarketplace.parseLocation("https://localhost/marketplace.json") }
        refused { PluginMarketplace.parseLocation("git@github.com:acme/plugins.git") }
        refused { PluginMarketplace.parseLocation("acme/plug ins") }
    }

    // ------------------------------------------------- Claude Code format

    private val claude = """
        {
          "name": "acme-tools",
          "owner": { "name": "Acme Team", "email": "team@example.com" },
          "metadata": { "description": "Acme's plugins", "version": "3", "pluginRoot": "./plugins" },
          "plugins": [
            { "name": "formatter", "source": "./plugins/formatter", "description": "Formats code", "version": "1.2.0",
              "author": { "name": "Ada" }, "category": "development", "keywords": ["format", "style"], "homepage": "https://example.com/formatter" },
            { "name": "bare", "source": "linter" },
            { "name": "root", "source": "./" },
            { "name": "gh", "source": { "source": "github", "repo": "acme/gh-plugin", "ref": "v2.0.0" } },
            { "name": "gh-pinned", "source": { "source": "github", "repo": "acme/gh-plugin", "ref": "main",
                "sha": "0123456789abcdef0123456789abcdef01234567", "path": "tools/x" } },
            { "name": "git", "source": { "source": "url", "url": "https://gitlab.com/acme/tools.git", "ref": "main" } },
            { "name": "subdir", "source": { "source": "git-subdir", "url": "acme/monorepo", "path": "packages/plugin", "ref": "dev" } },
            { "name": "pkg", "source": { "source": "npm", "package": "@acme/plugin", "version": "^2.0.0" } },
            { "name": "pkg-reg", "source": { "source": "npm", "package": "plain-plugin@1.0.0", "registry": "https://npm.example.com/" } },
            { "name": "zip", "source": { "source": "archive", "url": "https://example.com/dl/plugin?id=7",
                "sha256": "ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef0123456789" } },
            { "name": "cmd", "source": { "source": "command", "command": "ide --print-plugin-dir" } },
            { "name": "ssh", "source": { "source": "url", "url": "git@github.com:acme/private.git" } },
            { "name": "escape", "source": "./../../etc" },
            { "name": "tarball", "source": { "source": "npm", "package": "https://example.com/p.tgz" } },
            { "name": "strange", "source": { "source": "teleport" } },
            { "name": "formatter", "source": "./dup" },
            { "source": "./nameless" },
            "not an object",
            { "name": "skills-only", "source": "./", "strict": false, "skills": ["./skills/xlsx", "./skills/pdf"],
              "mcpServers": { "docs": { "url": "https://mcp.example.com/mcp" } }, "hooks": { "PreToolUse": [] } }
          ]
        }
    """.trimIndent()

    private fun doc(): PluginMarketplace.Doc = PluginMarketplace.parse(claude, PluginMarketplace.parseLocation("acme/market@stable"))

    private fun entry(d: PluginMarketplace.Doc, name: String): PluginMarketplace.Entry {
        val e = d.entries.firstOrNull { it.name == name }
        assertNotNull("entry $name", e)
        return e!!
    }

    @Test
    fun theClaudeCodeFormatIsRead() {
        val d = doc()
        assertEquals("acme-tools", d.name)
        assertEquals("Acme Team", d.owner)
        assertEquals("Acme's plugins", d.description)
        assertEquals("3", d.version)
        assertEquals(16, d.entries.size)
        assertEquals("the duplicate, the nameless one and the non-object", 3, d.dropped)

        val f = entry(d, "formatter")
        assertEquals("Formats code", f.description)
        assertEquals("1.2.0", f.version)
        assertEquals("Ada", f.author)
        assertEquals("development", f.category)
        assertEquals(listOf("format", "style"), f.keywords)
        assertEquals("https://example.com/formatter", f.homepage)
        assertEquals(PluginMarketplace.TARGET_REPO, f.target!!.kind)
        assertEquals("a folder of the marketplace repository, at the marketplace's ref", "acme/market@stable#plugins/formatter", f.target!!.input)

        assertEquals("a bare name sits under pluginRoot", "acme/market@stable#plugins/linter", entry(d, "bare").target!!.input)
        assertEquals("acme/market@stable", entry(d, "root").target!!.input)
        assertEquals("the owner is the author when the entry names none", "Acme Team", entry(d, "bare").author)
    }

    @Test
    fun everyRemoteSourceTypeBecomesAnArchiveDownload() {
        val d = doc()
        assertEquals("acme/gh-plugin@v2.0.0", entry(d, "gh").target!!.input)
        assertEquals("", entry(d, "gh").target!!.pinned)

        val pinned = entry(d, "gh-pinned").target!!
        assertEquals("a commit id wins over the branch", "acme/gh-plugin@0123456789abcdef0123456789abcdef01234567#tools/x", pinned.input)
        assertEquals("0123456789abcdef0123456789abcdef01234567", pinned.pinned)

        assertEquals("https://gitlab.com/acme/tools@main", entry(d, "git").target!!.input)
        assertEquals("acme/monorepo@dev#packages/plugin", entry(d, "subdir").target!!.input)

        // Each of them is something the ordinary link installer accepts.
        for (name in listOf("formatter", "bare", "root", "gh", "gh-pinned", "git", "subdir")) {
            val remote = PluginSources.parse(entry(d, name).target!!.input)
            assertTrue(name, remote.candidates[0].startsWith("https://"))
        }
        assertEquals(
            "https://codeload.github.com/acme/gh-plugin/zip/0123456789abcdef0123456789abcdef01234567",
            PluginSources.parse(pinned.input).candidates[0],
        )
        assertEquals("tools/x", PluginSources.parse(pinned.input).subdir)
    }

    @Test
    fun npmAndArchiveEntries() {
        val d = doc()
        val pkg = entry(d, "pkg").target!!
        assertEquals(PluginMarketplace.TARGET_NPM, pkg.kind)
        assertEquals("@acme/plugin@^2.0.0", pkg.input)
        assertEquals("", pkg.registry)
        assertEquals("npm: @acme/plugin@^2.0.0", pkg.shown)

        val reg = entry(d, "pkg-reg").target!!
        assertEquals("a version in the package field wins", "plain-plugin@1.0.0", reg.input)
        assertEquals("https://npm.example.com", reg.registry)

        val zip = entry(d, "zip").target!!
        assertEquals(PluginMarketplace.TARGET_ARCHIVE, zip.kind)
        assertEquals("https://example.com/dl/plugin?id=7", zip.input)
        assertEquals("abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789", zip.sha256)
    }

    @Test
    fun entriesThatCannotBeFetchedSayWhy() {
        val d = doc()
        val cmd = entry(d, "cmd")
        assertNull(cmd.target)
        assertTrue(cmd.problem, cmd.problem.contains("never runs anything"))
        assertNull(entry(d, "ssh").target)
        assertTrue(entry(d, "ssh").problem.contains("https"))
        assertNull(entry(d, "escape").target)
        assertNull(entry(d, "tarball").target)
        assertNull(entry(d, "strange").target)
        assertTrue(entry(d, "strange").problem.contains("teleport"))
    }

    @Test
    fun aMarketplaceAddedAsOneFileCannotReachFoldersInsideIt() {
        val d = PluginMarketplace.parse(claude, PluginMarketplace.parseLocation("https://example.com/marketplace.json"))
        assertNull(entry(d, "formatter").target)
        assertTrue(entry(d, "formatter").problem.contains("owner/repo"))
        // Entries that name their own source still work.
        assertEquals("acme/gh-plugin@v2.0.0", entry(d, "gh").target!!.input)
        assertEquals(PluginMarketplace.TARGET_NPM, entry(d, "pkg").target!!.kind)
    }

    @Test
    fun theEntryStandsInForAMissingManifest() {
        val e = entry(doc(), "skills-only")
        val manifest = JSONObject(e.manifest)
        assertEquals("skills-only", manifest.getString("name"))
        assertEquals(2, manifest.getJSONArray("skills").length())
        assertTrue(manifest.has("mcpServers"))
        assertFalse("Claude-format hooks are not carried over", manifest.has("hooks"))

        // A folder without a manifest: only the listed skills become the plugin.
        val root = File(tmp, "repo")
        for (s in listOf("xlsx", "pdf", "other")) {
            File(root, "skills/$s").mkdirs()
            File(root, "skills/$s/SKILL.md").writeText("---\nname: $s\ndescription: Works with $s files\n---\nInstructions for $s.\n")
        }
        assertTrue(PluginMarketplace.applyEntryManifest(root, e.manifest))
        val c = PluginBundle.read(root, "fallback")
        assertEquals("skills-only", c.manifest.id)
        assertEquals(listOf("pdf", "xlsx"), c.skills.map { it.slug }.sorted())
        assertEquals("the entry's MCP server is read, and is gated like any other", 1, c.mcp.size)

        // A folder that has its own manifest is left alone.
        val own = File(tmp, "own")
        own.mkdirs()
        File(own, "plugin.json").writeText("""{ "id": "own-plugin", "name": "Own", "version": "1.0.0" }""")
        assertFalse(PluginMarketplace.applyEntryManifest(own, e.manifest))
        assertFalse(File(own, ".claude-plugin").exists())
        assertFalse(PluginMarketplace.applyEntryManifest(File(tmp, "nothing"), ""))
    }

    @Test
    fun aLoneSkillStaysTheOneSkill() {
        val e = entry(doc(), "gh")
        val root = File(tmp, "skill")
        root.mkdirs()
        File(root, "SKILL.md").writeText("---\nname: lone\ndescription: A single skill\n---\nDo it.\n")
        assertTrue(PluginMarketplace.applyEntryManifest(root, e.manifest))
        val c = PluginBundle.read(root, "fallback")
        assertEquals("gh", c.manifest.id)
        assertEquals(1, c.skills.size)
    }

    // --------------------------------------------------------- loose format

    @Test
    fun theLooseFormIsReadToo() {
        val loose = """
            [
              { "name": "from-npm", "source": "npm:@acme/plugin@beta", "description": "An npm one", "tags": ["x"] },
              { "name": "from-link", "source": "https://github.com/acme/tools/tree/main/plugins/a" },
              { "name": "from-zip", "source": "https://example.com/a/plugin.zip" },
              { "name": "by-repo", "repo": "acme/tools", "ref": "v1", "path": "plugins/b" },
              { "name": "by-npm", "npm": "plain-plugin" },
              { "name": "nowhere" }
            ]
        """.trimIndent()
        val d = PluginMarketplace.parse(loose, PluginMarketplace.parseLocation("https://example.com/list.json"))
        assertEquals("list", d.name)
        assertEquals(6, d.entries.size)
        assertEquals("@acme/plugin@beta", entry(d, "from-npm").target!!.input)
        assertEquals(listOf("x"), entry(d, "from-npm").keywords)
        assertEquals("https://github.com/acme/tools/tree/main/plugins/a", entry(d, "from-link").target!!.input)
        assertEquals("https://example.com/a/plugin.zip", entry(d, "from-zip").target!!.input)
        assertEquals("acme/tools@v1#plugins/b", entry(d, "by-repo").target!!.input)
        assertEquals(PluginMarketplace.TARGET_NPM, entry(d, "by-npm").target!!.kind)
        assertNull(entry(d, "nowhere").target)

        val wrapped = PluginMarketplace.parse("""{ "entries": [ { "name": "a", "repo": "acme/a" } ] }""", PluginMarketplace.parseLocation("acme/list"))
        assertEquals("acme/list", wrapped.name)
        assertEquals("acme/a", entry(wrapped, "a").target!!.input)
    }

    @Test
    fun notAMarketplace() {
        val where = PluginMarketplace.parseLocation("acme/list")
        refused { PluginMarketplace.parse("", where) }
        refused { PluginMarketplace.parse("<html>404</html>", where) }
        refused { PluginMarketplace.parse("""{ "name": "x" }""", where) }
        assertEquals(0, PluginMarketplace.parse("""{ "name": "x", "plugins": [] }""", where).entries.size)
    }

    @Test
    fun searchLooksAtNamesDescriptionsAndKeywords() {
        val entries = doc().entries
        assertEquals(entries.size, PluginMarketplace.search(entries, "").size)
        assertEquals(listOf("formatter"), PluginMarketplace.search(entries, "FORMAT code").map { it.name })
        assertEquals(listOf("formatter"), PluginMarketplace.search(entries, "style").map { it.name })
        assertEquals(listOf("gh", "gh-pinned"), PluginMarketplace.search(entries, "gh").map { it.name })
        assertEquals(0, PluginMarketplace.search(entries, "no-such-thing").size)
    }

    // ---------------------------------------------------------------- store

    @Test
    fun theListOfMarketplacesIsKeptWithTheirFiles() {
        val store = PluginMarketStore(tmp)
        assertEquals(0, store.list().size)
        val id = store.idFor("acme/market", "Acme Tools")
        assertEquals("acme-tools", id)
        store.put(PluginMarketStore.Market(id = id, name = "Acme Tools", source = "acme/market", entryCount = 3, addedAt = 5L, refreshedAt = 6L), "{\"plugins\":[]}")
        assertEquals("{\"plugins\":[]}", store.document(id))
        assertEquals("the same source keeps its id", "acme-tools", store.idFor("ACME/market", "Renamed"))
        assertEquals("another source with the same name gets its own", "acme-tools-2", store.idFor("other/market", "Acme Tools"))

        val again = PluginMarketStore(tmp).list()
        assertEquals(1, again.size)
        assertEquals("acme/market", again[0].source)
        assertEquals(3, again[0].entryCount)
        assertEquals(5L, again[0].addedAt)

        store.remove(id)
        assertEquals(0, store.list().size)
        assertNull(store.document(id))
        // The marketplace folder cannot be mistaken for a plugin.
        assertNotNull(PluginRules.idError(PluginMarketStore.DIR))
        assertNull(store.document("../registry"))
    }

    @Test
    fun theNumberOfMarketplacesIsCapped() {
        val store = PluginMarketStore(tmp)
        for (i in 0 until PluginMarketplace.MAX_MARKETS) {
            store.put(PluginMarketStore.Market(id = "m$i", name = "M$i", source = "acme/m$i"), "[]")
        }
        assertTrue(refused { store.put(PluginMarketStore.Market(id = "one-more", name = "x", source = "acme/x"), "[]") }.contains("At most"))
        // Refreshing one that is already there still works.
        store.put(PluginMarketStore.Market(id = "m0", name = "M0 again", source = "acme/m0"), "[]")
        assertEquals("M0 again", store.get("m0")!!.name)
    }
}
