package com.openminis.app.plugins

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * [T-coding-m15-plugins] Plugin marketplaces: a list of plugins somebody
 * publishes as one JSON file, and where to fetch each of them.
 *
 * The file format is the one Claude Code documents
 * (`.claude-plugin/marketplace.json`: `name`, `owner`, `plugins[]`, each
 * with `name` and `source`), which is also what AndroidHarness reads. A
 * looser hand-written list is accepted too (see [parse]).
 *
 * A marketplace is only a catalogue. Adding or refreshing one downloads
 * that one JSON file; nothing is installed and nothing in it is run.
 * Installing an entry goes through the same download → unpack → show →
 * confirm path as any other plugin.
 *
 * Pure JVM (java.io + org.json): no Android types, no network.
 */
object PluginMarketplace {
    const val MAX_DOC_BYTES = 2L * 1024 * 1024
    const val MAX_ENTRIES = 2000
    const val MAX_MARKETS = 30
    const val MAX_ENTRY_MANIFEST_CHARS = 32_000

    const val KIND_GITHUB = "github"
    const val KIND_URL = "url"

    const val TARGET_REPO = "repo"
    const val TARGET_NPM = "npm"
    const val TARGET_ARCHIVE = "archive"

    /** Where a marketplace file is fetched from. */
    class Location(
        /** [KIND_GITHUB]: a repository, so entries may point at folders inside it. [KIND_URL]: just the one file. */
        val kind: String,
        /** What is stored and shown: `owner/repo`, `owner/repo@ref` or the link. */
        val label: String,
        /** `owner/repo` for [KIND_GITHUB], else "". */
        val repo: String,
        val ref: String,
        /** Links to try, most likely first. */
        val candidates: List<String>,
    )

    private val GITHUB_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$")
    private val REF = Regex("^[A-Za-z0-9][A-Za-z0-9._/-]{0,119}$")
    private val SHA = Regex("^[0-9a-f]{40}$")
    private val SHA256 = Regex("^[0-9a-fA-F]{64}$")

    private fun github(owner: String, repoName: String, ref: String): Location {
        val repo = repoName.removeSuffix(".git")
        if (!GITHUB_NAME.matches(owner) || !GITHUB_NAME.matches(repo)) throw PluginException("That is not a GitHub owner/repository name.")
        if (ref.isNotEmpty() && (!REF.matches(ref) || ref.contains("..") || ref.contains("//"))) {
            throw PluginException("That branch or tag name is not usable.")
        }
        val at = if (ref.isEmpty()) "HEAD" else ref
        val base = "https://raw.githubusercontent.com/$owner/$repo/$at/"
        return Location(
            kind = KIND_GITHUB,
            label = "$owner/$repo" + (if (ref.isEmpty()) "" else "@$ref"),
            repo = "$owner/$repo",
            ref = ref,
            candidates = listOf(base + ".claude-plugin/marketplace.json", base + "marketplace.json"),
        )
    }

    /**
     * Read what the user typed to add a marketplace:
     *  - `owner/repo`, `owner/repo@ref`, `owner/repo#ref` (GitHub);
     *  - `https://github.com/owner/repo[/tree/<ref>]`;
     *  - a `raw.githubusercontent.com` link to the repository's marketplace file;
     *  - any other `https://` link to a marketplace JSON file. Entries of
     *    such a marketplace that point at a folder "inside the marketplace"
     *    cannot be fetched, because only the one file is known.
     */
    fun parseLocation(input: String?): Location {
        val text = (input ?: "").trim()
        if (text.isEmpty()) throw PluginException("Enter a marketplace like owner/repo, or a link to a marketplace.json file.")
        if (text.length > 500) throw PluginException("That is too long.")
        for (ch in text) {
            if (ch <= ' ' || ch == '\u007f') throw PluginException("The marketplace address may not contain spaces or control characters.")
        }
        if (!text.contains("://")) {
            if (text.startsWith("git@")) throw PluginException("SSH links are not supported. Use owner/repo or an https link.")
            var body = text
            var ref = ""
            var cut = body.indexOf('@')
            if (cut < 0) cut = body.indexOf('#')
            if (cut >= 0) {
                ref = body.substring(cut + 1)
                body = body.substring(0, cut)
            }
            val parts = body.split('/')
            if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
                throw PluginException("Enter a marketplace like owner/repo, or a link to a marketplace.json file.")
            }
            return github(parts[0], parts[1], ref)
        }
        val error = PluginSources.httpsUrlError(text)
        if (error != null) throw PluginException("That link is not usable: $error.")
        val rest = text.substring("https://".length)
        val slash = rest.indexOf('/')
        val host = (if (slash < 0) rest else rest.substring(0, slash)).lowercase()
        val path = (if (slash < 0) "" else rest.substring(slash + 1)).substringBefore('?').substringBefore('#')
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (host == "github.com" || host == "www.github.com") {
            if (segments.size < 2) throw PluginException("A GitHub link needs an owner and a repository.")
            var ref = ""
            if (segments.size >= 4 && (segments[2] == "tree" || segments[2] == "blob")) ref = segments[3]
            return github(segments[0], segments[1], ref)
        }
        if (host == "raw.githubusercontent.com" && segments.size >= 4) {
            var refEnd = 3
            if (segments[2] == "refs" && segments.size >= 6 && (segments[3] == "heads" || segments[3] == "tags")) refEnd = 5
            val tail = segments.subList(refEnd, segments.size).joinToString("/")
            if (tail == ".claude-plugin/marketplace.json" || tail == "marketplace.json") {
                return github(segments[0], segments[1], segments[refEnd - 1])
            }
        }
        return Location(KIND_URL, text, "", "", listOf(text))
    }

    // ------------------------------------------------------------ entries

    /** Where one entry's plugin is fetched from. */
    class Target(
        /** [TARGET_REPO], [TARGET_NPM] or [TARGET_ARCHIVE]. */
        val kind: String,
        /**
         * [TARGET_REPO]: what [PluginSources.parse] takes (`owner/repo@ref#folder`, a repository or `.zip` link).
         * [TARGET_NPM]: what [PluginNpm.parseSpec] takes. [TARGET_ARCHIVE]: the https link of a zip.
         */
        val input: String,
        /** npm only: a registry other than the default, or "". */
        val registry: String = "",
        /** archive only: the zip's SHA-256 in hex when the marketplace pins one, or "". */
        val sha256: String = "",
        /** A commit id the marketplace pins the repository to, or "". */
        val pinned: String = "",
    ) {
        /** One line for the screen. */
        val shown: String
            get() = when (kind) {
                TARGET_NPM -> "npm: $input" + (if (registry.isEmpty()) "" else " ($registry)")
                TARGET_ARCHIVE -> "zip: $input"
                else -> input
            }
    }

    class Entry(
        val name: String,
        val description: String,
        val version: String,
        val author: String,
        val category: String,
        val homepage: String,
        val keywords: List<String>,
        /** Null when this app cannot fetch the entry; [problem] says why. */
        val target: Target?,
        val problem: String,
        /**
         * A `plugin.json` made from the entry itself, used only when the
         * fetched folder has no manifest of its own ("the entry is the
         * manifest" in the Claude Code format). "" when the entry declares
         * nothing beyond a name.
         */
        val manifest: String,
    )

    class Doc(
        val name: String,
        val description: String,
        val owner: String,
        val version: String,
        val entries: List<Entry>,
        /** Entries that could not be read at all (no name, not an object, over the limit). */
        val dropped: Int,
    )

    private fun str(o: JSONObject?, key: String): String {
        if (o == null || !o.has(key) || o.isNull(key)) return ""
        val v = o.opt(key)
        return if (v is String) v else if (v is Number) v.toString() else ""
    }

    private fun strings(v: Any?): List<String> {
        val out = ArrayList<String>()
        if (v is String) {
            out.add(v)
        } else if (v is JSONArray) {
            for (i in 0 until v.length()) {
                val item = v.opt(i)
                if (item is String) out.add(item)
            }
        }
        return out
    }

    /** `./plugins/x` → `plugins/x`; null when the path would leave the marketplace. "" means the marketplace root. */
    private fun cleanRelative(path: String): String? {
        var p = path.trim()
        if (p.indexOf('\\') >= 0) return null
        while (p.startsWith("./")) p = p.substring(2)
        p = p.trim('/')
        if (p.isEmpty() || p == ".") return ""
        return if (PluginArchive.entryPathError(p) == null) p else null
    }

    private fun repoInput(repoOrLink: String, ref: String, subdir: String): String =
        repoOrLink + (if (ref.isEmpty()) "" else "@$ref") + (if (subdir.isEmpty()) "" else "#$subdir")

    private fun pinnedOrRef(o: JSONObject): Pair<String, String> {
        val sha = str(o, "sha").trim().lowercase()
        val ref = str(o, "ref").trim()
        return if (SHA.matches(sha)) Pair(sha, sha) else Pair(ref, "")
    }

    /** A repository given as `owner/repo` or as an https link (a trailing `.git` is dropped); null when it is neither. */
    private fun repoBase(value: String): String? {
        val v = value.trim().removeSuffix("/").removeSuffix(".git")
        if (v.isEmpty()) return null
        if (!v.contains("://")) {
            if (v.startsWith("git@")) return null
            val parts = v.split('/')
            return if (parts.size == 2 && GITHUB_NAME.matches(parts[0]) && GITHUB_NAME.matches(parts[1])) v else null
        }
        return if (PluginSources.httpsUrlError(v) == null) v else null
    }

    private class Resolution(val target: Target?, val problem: String)

    private fun checkedRepo(input: String, pinned: String): Resolution = try {
        PluginSources.parse(input)
        Resolution(Target(TARGET_REPO, input, pinned = pinned), "")
    } catch (e: PluginException) {
        Resolution(null, e.message ?: "The entry's source is not usable.")
    }

    private fun checkedNpm(pkg: String, version: String, registry: String): Resolution {
        val name = pkg.trim()
        if (name.contains("://")) return Resolution(null, "This entry points at a package tarball link, which is not supported. Only registry packages are.")
        return try {
            val base = PluginNpm.parseSpec(name)
            val wanted = if (base.wanted.isNotEmpty()) base.wanted else version.trim()
            val spec = PluginNpm.parseSpec(if (wanted.isEmpty()) base.name else base.name + "@" + wanted)
            val reg = if (registry.trim().isEmpty()) "" else PluginNpm.registryOrDefault(registry)
            Resolution(Target(TARGET_NPM, spec.label, registry = if (reg == PluginNpm.DEFAULT_REGISTRY) "" else reg), "")
        } catch (e: PluginException) {
            Resolution(null, e.message ?: "The entry's npm package is not usable.")
        }
    }

    private fun resolve(entry: JSONObject, location: Location, pluginRoot: String): Resolution {
        val source = entry.opt("source")
        if (source is String) {
            val text = source.trim()
            if (text.startsWith("npm:")) return checkedNpm(text.substring(4), str(entry, "version"), "")
            if (text.contains("://")) return checkedRepo(text, "")
            // A folder inside the marketplace.
            if (location.kind != KIND_GITHUB) {
                return Resolution(
                    null,
                    "This entry is a folder inside the marketplace, but the marketplace was added as a link to one file. " +
                        "Add the marketplace as owner/repo to install it.",
                )
            }
            val bare = !text.startsWith("./") && !text.startsWith(".") && !text.contains('/')
            val joined = if (bare && pluginRoot.isNotEmpty()) "$pluginRoot/$text" else text
            val rel = cleanRelative(joined) ?: return Resolution(null, "This entry's folder is not a usable path.")
            return checkedRepo(repoInput(location.repo, location.ref, rel), "")
        }
        if (source is JSONObject) {
            val type = str(source, "source").ifEmpty { str(source, "type") }.lowercase()
            when (type) {
                "github" -> {
                    val repo = repoBase(str(source, "repo")) ?: return Resolution(null, "This entry names no usable GitHub repository.")
                    val at = pinnedOrRef(source)
                    val sub = cleanRelative(str(source, "path")) ?: return Resolution(null, "This entry's folder is not a usable path.")
                    return checkedRepo(repoInput(repo, at.first, sub), at.second)
                }
                "url", "git" -> {
                    val link = str(source, "url")
                    val repo = repoBase(link)
                        ?: return Resolution(null, "This entry's repository link is not a public https link (ssh, http and file links are not supported).")
                    val at = pinnedOrRef(source)
                    return checkedRepo(repoInput(repo, at.first, ""), at.second)
                }
                "git-subdir" -> {
                    val repo = repoBase(str(source, "url"))
                        ?: return Resolution(null, "This entry's repository link is not a public https link (ssh, http and file links are not supported).")
                    val at = pinnedOrRef(source)
                    val sub = cleanRelative(str(source, "path")) ?: return Resolution(null, "This entry's folder is not a usable path.")
                    return checkedRepo(repoInput(repo, at.first, sub), at.second)
                }
                "npm" -> return checkedNpm(str(source, "package"), str(source, "version"), str(source, "registry"))
                "archive", "zip" -> {
                    val link = str(source, "url").trim()
                    val error = PluginSources.httpsUrlError(link)
                    if (error != null) return Resolution(null, "This entry's zip link is not usable: $error.")
                    val sha = str(source, "sha256").trim()
                    if (sha.isNotEmpty() && !SHA256.matches(sha)) return Resolution(null, "This entry's sha256 is not 64 hex characters.")
                    return Resolution(Target(TARGET_ARCHIVE, link, sha256 = sha.lowercase()), "")
                }
                "command" -> return Resolution(
                    null,
                    "This entry is produced by running a command on the device. That is not supported: installing never runs anything.",
                )
                else -> return Resolution(null, "This entry uses a source type this app does not know (\"${PluginRules.cleanLine(type, 30)}\").")
            }
        }
        // The loose form: no "source", but a field that says where it is.
        val npm = str(entry, "npm").ifEmpty { str(entry, "package") }
        if (npm.isNotEmpty()) return checkedNpm(npm, "", str(entry, "registry"))
        val repo = str(entry, "repo").ifEmpty { str(entry, "repository") }.ifEmpty { str(entry, "url") }
        if (repo.isNotEmpty()) {
            val base = repoBase(repo)
            if (base != null) return checkedRepo(repoInput(base, str(entry, "ref"), cleanRelative(str(entry, "path")) ?: ""), "")
            return checkedRepo(repo.trim(), "")
        }
        return Resolution(null, "This entry does not say where the plugin is.")
    }

    /** The manifest an entry stands in for when the fetched folder has none; "" when there is nothing worth writing. */
    private fun entryManifest(entry: JSONObject, name: String): String {
        val out = JSONObject()
        out.put("name", name)
        for (key in listOf("version", "description", "homepage")) {
            val v = str(entry, key)
            if (v.isNotEmpty()) out.put(key, v)
        }
        val author = entry.opt("author")
        if (author is String || author is JSONObject) out.put("author", author)
        for (key in listOf("skills", "commands", "agents")) {
            val list = strings(entry.opt(key))
            if (list.isNotEmpty()) out.put(key, JSONArray(list))
        }
        val mcp = entry.opt("mcpServers")
        if (mcp is JSONObject) out.put("mcpServers", mcp)
        val text = out.toString(2)
        return if (text.length > MAX_ENTRY_MANIFEST_CHARS) "" else text
    }

    /**
     * Read a marketplace file. Accepts:
     *  - the Claude Code / AndroidHarness form: `{ "name", "owner": {"name"}, "metadata": {"pluginRoot"},
     *    "plugins": [ { "name", "source": "./folder" | { "source": "github" | "url" | "git-subdir" | "npm" |
     *    "archive", … }, "description", "version", "author", "category", "homepage", "keywords"/"tags" } ] }`;
     *  - a loose form: the list under `plugins` or `entries` (or the file being just the list), where an entry
     *    says where it is with `"source": "npm:<pkg>"`, `"source": "https://…"`, or with `repo` / `npm` / `url`.
     * One unreadable entry never fails the whole file. Throws [PluginException] when the file is not a
     * marketplace at all.
     */
    fun parse(text: String?, location: Location): Doc {
        val raw = (text ?: "").removePrefix("\uFEFF").trim()
        if (raw.isEmpty()) throw PluginException("The marketplace file is empty.")
        var top: JSONObject? = null
        var list: JSONArray? = null
        try {
            if (raw.startsWith("[")) list = JSONArray(raw) else top = JSONObject(raw)
        } catch (_: Exception) {
            throw PluginException("The marketplace file is not valid JSON.")
        }
        if (top != null) list = top.optJSONArray("plugins") ?: top.optJSONArray("entries")
        if (list == null) throw PluginException("That file is not a marketplace: it has no \"plugins\" list.")
        val metadata = top?.optJSONObject("metadata")
        val pluginRoot = cleanRelative(str(metadata, "pluginRoot")) ?: ""
        val ownerValue = top?.opt("owner")
        val owner = if (ownerValue is JSONObject) str(ownerValue, "name") else if (ownerValue is String) ownerValue else ""

        val entries = ArrayList<Entry>()
        val seen = HashSet<String>()
        var dropped = 0
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i)
            if (o == null) {
                dropped++
                continue
            }
            val name = PluginRules.cleanLine(str(o, "name"), 80)
            if (name.isEmpty() || !seen.add(name.lowercase())) {
                dropped++
                continue
            }
            if (entries.size >= MAX_ENTRIES) {
                dropped++
                continue
            }
            val resolution = try {
                resolve(o, location, pluginRoot)
            } catch (e: Exception) {
                Resolution(null, "This entry could not be read.")
            }
            val authorValue = o.opt("author")
            val author = if (authorValue is JSONObject) str(authorValue, "name") else if (authorValue is String) authorValue else owner
            val homepage = PluginRules.cleanLine(str(o, "homepage"), PluginRules.HOMEPAGE_MAX)
            val keywords = ArrayList<String>()
            for (k in strings(o.opt("keywords")) + strings(o.opt("tags"))) {
                val clean = PluginRules.cleanLine(k, 40)
                if (clean.isNotEmpty() && clean !in keywords && keywords.size < 20) keywords.add(clean)
            }
            entries.add(
                Entry(
                    name = name,
                    description = PluginRules.cleanLine(str(o, "description"), 600),
                    version = PluginRules.cleanLine(str(o, "version"), PluginRules.VERSION_MAX),
                    author = PluginRules.cleanLine(author, PluginRules.AUTHOR_MAX),
                    category = PluginRules.cleanLine(str(o, "category"), 40),
                    homepage = if (homepage.startsWith("https://") && !homepage.contains(' ')) homepage else "",
                    keywords = keywords,
                    target = resolution.target,
                    problem = resolution.problem,
                    manifest = entryManifest(o, name),
                ),
            )
        }
        val fallback = if (location.repo.isNotEmpty()) location.repo else location.label.substringAfterLast('/').removeSuffix(".json")
        return Doc(
            name = PluginRules.cleanLine(str(top, "name"), 80).ifEmpty { PluginRules.cleanLine(fallback, 80) },
            description = PluginRules.cleanLine(str(top, "description").ifEmpty { str(metadata, "description") }, 300),
            owner = PluginRules.cleanLine(owner, PluginRules.AUTHOR_MAX),
            version = PluginRules.cleanLine(str(top, "version").ifEmpty { str(metadata, "version") }, PluginRules.VERSION_MAX),
            entries = entries,
            dropped = dropped,
        )
    }

    /** Entries whose name, description, author, category or keywords contain every word of [query]; all of them for an empty query. */
    fun search(entries: List<Entry>, query: String?): List<Entry> {
        val words = (query ?: "").lowercase().split(' ', '\t', ',').filter { it.isNotEmpty() }
        if (words.isEmpty()) return entries
        val out = ArrayList<Entry>()
        for (e in entries) {
            val hay = (e.name + " " + e.description + " " + e.author + " " + e.category + " " + e.keywords.joinToString(" ")).lowercase()
            var all = true
            for (w in words) {
                if (!hay.contains(w)) {
                    all = false
                    break
                }
            }
            if (all) out.add(e)
        }
        return out
    }

    /**
     * When the fetched plugin folder [root] has no manifest of its own,
     * write the one the marketplace entry stands in for
     * (`.claude-plugin/plugin.json`). A lone `SKILL.md` at the root stays
     * the plugin's one skill. Returns true when a file was written.
     */
    fun applyEntryManifest(root: File, manifest: String): Boolean {
        if (manifest.isEmpty()) return false
        if (File(root, "plugin.json").exists() || File(root, ".claude-plugin/plugin.json").exists()) return false
        val o = try {
            JSONObject(manifest)
        } catch (_: Exception) {
            return false
        }
        if (!o.has("skills") && File(root, "SKILL.md").isFile) o.put("skills", JSONArray(listOf("./")))
        val dir = File(root, ".claude-plugin")
        if (!dir.isDirectory && !dir.mkdirs()) return false
        File(dir, "plugin.json").writeText(o.toString(2), Charsets.UTF_8)
        return true
    }
}

/**
 * [T-coding-m15-plugins] The marketplaces the user added: an index and, per
 * marketplace, the last downloaded file, so browsing works offline and a
 * refresh is always the user's choice. Lives in `<root>/.marketplaces/`
 * (a plugin id cannot start with a dot, so it never collides with one).
 *
 * Files only. Pure JVM.
 */
class PluginMarketStore(private val root: File) {

    data class Market(
        val id: String,
        val name: String,
        val description: String = "",
        val owner: String = "",
        /** What [PluginMarketplace.parseLocation] takes: `owner/repo[@ref]` or a link. */
        val source: String = "",
        val entryCount: Int = 0,
        val addedAt: Long = 0L,
        val refreshedAt: Long = 0L,
    )

    private val lock = Any()
    private val dir: File get() = File(root, DIR)
    private val indexFile: File get() = File(dir, INDEX)

    fun list(): List<Market> = synchronized(lock) { readAll().sortedBy { it.name.lowercase() } }

    fun get(id: String): Market? = synchronized(lock) { readAll().firstOrNull { it.id == id } }

    /** The id an existing marketplace with this [source] has, else a free one made from [name]. */
    fun idFor(source: String, name: String): String = synchronized(lock) {
        val all = readAll()
        val same = all.firstOrNull { it.source.equals(source, ignoreCase = true) }
        if (same != null) return@synchronized same.id
        var base = PluginRules.slug(name, 40)
        if (base.isEmpty()) base = "marketplace"
        var id = base
        var n = 2
        while (all.any { it.id == id }) {
            id = "$base-$n"
            n++
        }
        id
    }

    /** Insert or replace [market] and keep [document] (the downloaded file) beside it. */
    fun put(market: Market, document: String) = synchronized(lock) {
        if (!ID.matches(market.id)) throw PluginException("Bad marketplace id.")
        val all = readAll()
        if (all.none { it.id == market.id } && all.size >= PluginMarketplace.MAX_MARKETS) {
            throw PluginException("At most ${PluginMarketplace.MAX_MARKETS} marketplaces can be added. Remove one first.")
        }
        dir.mkdirs()
        File(dir, market.id + ".json").writeText(document, Charsets.UTF_8)
        writeAll(all.filter { it.id != market.id } + market)
    }

    /** The stored marketplace file, or null. */
    fun document(id: String): String? = synchronized(lock) {
        if (!ID.matches(id)) return@synchronized null
        PluginArchive.readText(File(dir, "$id.json"), PluginMarketplace.MAX_DOC_BYTES)
    }

    fun remove(id: String) = synchronized(lock) {
        writeAll(readAll().filter { it.id != id })
        if (ID.matches(id)) File(dir, "$id.json").delete()
    }

    private fun readAll(): List<Market> {
        val file = indexFile
        if (!file.isFile) return emptyList()
        return try {
            decode(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeAll(markets: List<Market>) {
        dir.mkdirs()
        val tmp = File(dir, "$INDEX.tmp")
        tmp.writeText(encode(markets), Charsets.UTF_8)
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(encode(markets), Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        const val DIR = ".marketplaces"
        const val INDEX = "index.json"
        private val ID = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")

        fun encode(markets: List<Market>): String {
            val array = JSONArray()
            for (m in markets) {
                array.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("name", m.name)
                        .put("description", m.description)
                        .put("owner", m.owner)
                        .put("source", m.source)
                        .put("entryCount", m.entryCount)
                        .put("addedAt", m.addedAt)
                        .put("refreshedAt", m.refreshedAt),
                )
            }
            return JSONObject().put("version", 1).put("marketplaces", array).toString(2)
        }

        fun decode(text: String?): List<Market> {
            if (text == null || text.isBlank()) return emptyList()
            val top = try {
                JSONObject(text)
            } catch (_: Exception) {
                return emptyList()
            }
            val array = top.optJSONArray("marketplaces") ?: return emptyList()
            val out = ArrayList<Market>()
            val seen = HashSet<String>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (!ID.matches(id) || !seen.add(id)) continue
                out.add(
                    Market(
                        id = id,
                        name = o.optString("name", id),
                        description = o.optString("description", ""),
                        owner = o.optString("owner", ""),
                        source = o.optString("source", ""),
                        entryCount = o.optInt("entryCount", 0),
                        addedAt = o.optLong("addedAt", 0L),
                        refreshedAt = o.optLong("refreshedAt", 0L),
                    ),
                )
            }
            return out
        }
    }
}
