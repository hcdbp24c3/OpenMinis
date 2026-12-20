package com.openminis.app.plugins

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * [T-coding-m14-plugins] Reads an unpacked plugin folder: its manifest and
 * everything it would contribute. Reading never runs anything.
 *
 * Layouts accepted (see docs/plugins.md):
 *  - native: `plugin.json` at the root (`id`, `name`, `version`, …);
 *  - Claude-Code style: `.claude-plugin/plugin.json` with the conventional
 *    `skills/`, `commands/`, `agents/`, `.mcp.json` next to it;
 *  - AndroidHarness style `plugin.json` (`name` is the id, `skills` is a list
 *    of folders, `mcp` is the server map) — skills and MCP servers only;
 *  - no manifest: a single skill (`SKILL.md` at the root) or a loose
 *    collection (`skills/`, `commands/`, `agents/`, `.mcp.json`).
 *
 * [T-coding-m15-plugins] A `package.json` next to any of these fills in what
 * the manifest leaves out (version, description, author, homepage) and, for
 * a plugin fetched from npm, names it. It is only read as data: its scripts
 * are never run and its dependencies are never fetched.
 *
 * Pure JVM (java.io + org.json): no Android types.
 */
object PluginBundle {
    const val LAYOUT_NATIVE = "native"
    const val LAYOUT_CLAUDE = "claude"
    const val LAYOUT_SKILL = "skill"
    const val LAYOUT_LOOSE = "loose"

    val HOOK_EVENTS: Set<String> = setOf("pre_tool", "post_tool", "user_prompt", "turn_end")
    const val HOOK_TIMEOUT_DEFAULT = 20
    const val HOOK_TIMEOUT_MAX = 120
    const val MAX_LSP_SERVERS = 12

    /** Stand-ins a plugin may use for its own folder inside the sandbox. */
    val ROOT_PLACEHOLDERS: List<String> = listOf("\${PLUGIN_ROOT}", "\${CLAUDE_PLUGIN_ROOT}")

    class Manifest(
        val id: String,
        val name: String,
        val version: String,
        val description: String,
        val author: String,
        val homepage: String,
        val minAppVersion: String,
        val layout: String,
    )

    class SkillItem(
        /** Folder name under `/var/minis/skills` is `<pluginId>--<slug>`. */
        val slug: String,
        val name: String,
        val description: String,
        val version: String,
        val whenToUse: String,
        /** Folder inside the bundle, `/`-separated; "" for a root SKILL.md. */
        val relDir: String,
        val fileCount: Int,
    )

    class CommandItem(val name: String, val description: String, val relPath: String)

    class AgentItem(
        val slug: String,
        val name: String,
        val description: String,
        val instructions: String,
        val truncated: Boolean,
    )

    class McpItem(
        val name: String,
        val command: String,
        val args: List<String>,
        val env: Map<String, String>,
        val url: String,
        val headers: Map<String, String>,
    ) {
        val isStdio: Boolean get() = command.isNotEmpty()

        /** What the user is shown before allowing it: the command line or the URL. Values of env/headers are not shown. */
        fun summary(): String {
            val sb = StringBuilder()
            if (isStdio) {
                sb.append(command)
                for (a in args) sb.append(' ').append(a)
                if (env.isNotEmpty()) sb.append("  [env: ").append(env.keys.joinToString(", ")).append(']')
            } else {
                sb.append(url)
                if (headers.isNotEmpty()) sb.append("  [headers: ").append(headers.keys.joinToString(", ")).append(']')
            }
            return sb.toString()
        }
    }

    /**
     * [batch3-lsp] One language server the plugin declares (`lspServers`).
     * Read-only in use: the app only ever asks it for definition, references,
     * hover and diagnostics. It still starts a program in the sandbox, so it
     * is gated exactly like an MCP server (see Plugins.allow KIND_LSP).
     */
    class LspItem(
        val name: String,
        val command: String,
        val args: List<String>,
        val env: Map<String, String>,
        /** Lower-case extensions with the dot. */
        val extensions: Set<String>,
        /** Extension -> LSP languageId, from `extensionToLanguage`. */
        val languageIds: Map<String, String>,
    ) {
        /** What the user is shown before allowing it. Env values are not shown. */
        fun summary(): String {
            val sb = StringBuilder()
            sb.append(command)
            for (a in args) sb.append(' ').append(a)
            if (extensions.isNotEmpty()) sb.append("  [").append(extensions.sorted().joinToString(", ")).append(']')
            if (env.isNotEmpty()) sb.append("  [env: ").append(env.keys.joinToString(", ")).append(']')
            return sb.toString()
        }
    }

    class HookItem(val event: String, val matcher: String, val command: String, val timeoutS: Int) {
        fun summary(): String = "$event [$matcher]: $command"
    }

    class Contents(
        val manifest: Manifest,
        val skills: List<SkillItem>,
        val commands: List<CommandItem>,
        val agents: List<AgentItem>,
        val mcp: List<McpItem>,
        val hooks: List<HookItem>,
        // [batch3-lsp] Declared language servers; off until allowed, like MCP.
        val lsp: List<LspItem> = emptyList(),
        /** Things found but not used, in plain words, for the detail screen. */
        val notes: List<String>,
    ) {
        val isEmpty: Boolean get() = skills.isEmpty() && commands.isEmpty() && agents.isEmpty() && mcp.isEmpty() && hooks.isEmpty() && lsp.isEmpty()

        /** Fingerprints of the parts that can run something or reach the network: a change needs a new yes from the user. */
        fun mcpFingerprint(): String = PluginArchive.sha256(
            mcp.joinToString("\n") { m ->
                m.name + "\u0001" + m.command + "\u0001" + m.args.joinToString("\u0002") + "\u0001" +
                    m.env.entries.joinToString("\u0002") { it.key + "=" + it.value } + "\u0001" + m.url + "\u0001" +
                    m.headers.entries.joinToString("\u0002") { it.key + "=" + it.value }
            },
        )

        fun lspFingerprint(): String = PluginArchive.sha256(
            lsp.joinToString("\n") { l ->
                l.name + "\u0001" + l.command + "\u0001" + l.args.joinToString("\u0002") + "\u0001" +
                    l.env.entries.joinToString("\u0002") { it.key + "=" + it.value } + "\u0001" +
                    l.extensions.sorted().joinToString("\u0002") + "\u0001" +
                    l.languageIds.entries.sortedBy { it.key }.joinToString("\u0002") { it.key + "=" + it.value }
            },
        )

        fun hooksFingerprint(): String = PluginArchive.sha256(
            hooks.joinToString("\n") { it.event + "\u0001" + it.matcher + "\u0001" + it.command + "\u0001" + it.timeoutS },
        )

        fun agentsFingerprint(): String = PluginArchive.sha256(
            agents.joinToString("\n") { it.name + "\u0001" + it.description + "\u0001" + it.instructions },
        )
    }

    private val AGENT_NAME = Regex("^[A-Za-z][A-Za-z0-9 _-]*$")
    private val MCP_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$")
    private val COMMAND_FILE = Regex("^[a-z0-9][a-z0-9_-]*$")
    const val AGENT_NAME_MAX = 40
    const val AGENT_DESCRIPTION_MAX = 200
    const val AGENT_INSTRUCTIONS_MAX = 3600
    const val COMMAND_NAME_MAX = 32

    // ------------------------------------------------------------ manifest

    private fun str(o: JSONObject, key: String): String {
        if (!o.has(key) || o.isNull(key)) return ""
        val v = o.opt(key)
        return if (v is String) v else if (v is Number || v is Boolean) v.toString() else ""
    }

    private fun author(o: JSONObject): String {
        val v = o.opt("author")
        if (v is String) return v
        if (v is JSONObject) return str(v, "name")
        return ""
    }

    private fun parseJson(text: String?): JSONObject? {
        if (text == null) return null
        return try {
            JSONObject(text.removePrefix("\uFEFF").trim())
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Read the manifest of the plugin in [root]. [fallbackName] names a
     * bundle that does not name itself (the repository or file name).
     */
    fun readManifest(root: File, fallbackName: String, npmPackage: Boolean = false): Pair<Manifest, JSONObject?> {
        val nativeFile = File(root, "plugin.json")
        val claudeFile = File(root, ".claude-plugin/plugin.json")
        var json: JSONObject? = null
        var layout = ""
        if (nativeFile.isFile) {
            json = parseJson(PluginArchive.readText(nativeFile, PluginRules.MAX_MANIFEST_BYTES))
                ?: throw PluginException("plugin.json is not valid JSON (or is too big).")
            layout = LAYOUT_NATIVE
        } else if (claudeFile.isFile) {
            json = parseJson(PluginArchive.readText(claudeFile, PluginRules.MAX_MANIFEST_BYTES))
                ?: throw PluginException(".claude-plugin/plugin.json is not valid JSON (or is too big).")
            layout = LAYOUT_CLAUDE
        } else if (File(root, "SKILL.md").isFile) {
            layout = LAYOUT_SKILL
        } else if (PluginArchive.looksLikePlugin(root)) {
            layout = LAYOUT_LOOSE
        } else {
            throw PluginException(
                "Nothing here looks like a plugin: no plugin.json, no .claude-plugin/plugin.json, no SKILL.md " +
                    "and no skills/, commands/ or agents/ folder.",
            )
        }

        var rawId = ""
        var name = ""
        var version = ""
        var description = ""
        var authorName = ""
        var homepage = ""
        var minApp = ""
        if (json != null) {
            rawId = str(json, "id")
            name = str(json, "name")
            version = str(json, "version")
            description = str(json, "description")
            authorName = author(json)
            homepage = str(json, "homepage")
            minApp = str(json, "minAppVersion").ifEmpty { str(json, "min_app_version") }
        } else if (layout == LAYOUT_SKILL) {
            val fm = SkillFrontmatter.parse(PluginArchive.readText(File(root, "SKILL.md"), PluginRules.MAX_TEXT_FILE_BYTES))
            name = fm.name
            version = fm.version
            description = fm.description
            authorName = fm.value("author")
        }
        // [T-coding-m15-plugins] package.json fills the gaps. For an npm package without a plugin
        // manifest the package IS the plugin, so its name wins over the single skill's own name.
        val pkg = packageInfo(root)
        if (pkg != null) {
            if (npmPackage && json == null && pkg.name.isNotEmpty()) name = pkg.name
            if (version.isEmpty()) version = pkg.version
            if (description.isEmpty()) description = pkg.description
            if (authorName.isEmpty()) authorName = pkg.author
            if (homepage.isEmpty()) homepage = pkg.homepage
        }
        if (name.isEmpty()) name = fallbackName
        // An explicit id must be valid as written; otherwise one is made from the name.
        val id: String
        if (rawId.isNotEmpty()) {
            val error = PluginRules.idError(rawId)
            if (error != null) throw PluginException(error)
            id = rawId
        } else {
            var made = PluginRules.slug(name)
            if (made.isEmpty()) made = PluginRules.slug(fallbackName)
            if (made in PluginRules.RESERVED_IDS) made = "$made-plugin"
            val error = PluginRules.idError(made)
            if (error != null) throw PluginException("Could not work out an id for this plugin. Add \"id\" to its plugin.json.")
            id = made
        }
        return Pair(
            Manifest(
                id = id,
                name = PluginRules.cleanLine(name, PluginRules.NAME_MAX).ifEmpty { id },
                version = PluginRules.cleanLine(version, PluginRules.VERSION_MAX).ifEmpty { "0.0.0" },
                description = PluginRules.cleanLine(description, PluginRules.DESCRIPTION_MAX),
                author = PluginRules.cleanLine(authorName, PluginRules.AUTHOR_MAX),
                homepage = homepageOrEmpty(homepage),
                minAppVersion = PluginRules.cleanLine(minApp, PluginRules.VERSION_MAX),
                layout = layout,
            ),
            json,
        )
    }

    /** [T-coding-m15-plugins] The `package.json` beside the plugin, when there is a readable one. */
    fun packageInfo(root: File): PluginNpm.PackageInfo? =
        PluginNpm.packageInfo(PluginArchive.readText(File(root, "package.json"), PluginRules.MAX_MANIFEST_BYTES))

    /** Only an https link is kept; it is shown, never fetched. */
    private fun homepageOrEmpty(raw: String): String {
        val v = PluginRules.cleanLine(raw, PluginRules.HOMEPAGE_MAX)
        return if (v.startsWith("https://") && !v.contains(' ')) v else ""
    }

    // ------------------------------------------------------------ contents

    private fun paths(json: JSONObject?, key: String, default: String): List<String> {
        val v = json?.opt(key)
        val out = ArrayList<String>()
        if (v is String) {
            out.add(v)
        } else if (v is JSONArray) {
            for (i in 0 until v.length()) {
                val item = v.opt(i)
                if (item is String) out.add(item)
            }
        }
        if (out.isEmpty()) out.add(default)
        val clean = ArrayList<String>()
        for (p in out) {
            val t = p.trim().removePrefix("./").trim('/')
            if (t.isEmpty()) {
                clean.add("")
                continue
            }
            if (PluginArchive.entryPathError(t) != null) continue
            if (t !in clean) clean.add(t)
        }
        return clean
    }

    private fun inside(root: File, rel: String): File? = try {
        if (rel.isEmpty()) root.canonicalFile else PluginArchive.resolveInside(root, rel)
    } catch (_: Exception) {
        null
    }

    /** Read everything the plugin in [root] offers. Throws [PluginException] only for a broken manifest. */
    fun read(root: File, fallbackName: String, npmPackage: Boolean = false): Contents {
        val pair = readManifest(root, fallbackName, npmPackage)
        val manifest = pair.first
        val json = pair.second
        val notes = ArrayList<String>()

        val skills = readSkills(root, manifest, json, notes)
        val commands = readCommands(root, json, notes)
        val agents = readAgents(root, json, notes)
        val mcp = readMcp(root, json, notes)
        val hooks = readHooks(root, json, notes)
        val lsp = readLsp(root, json, notes)

        if (json != null) {
            if (json.has("instructions")) notes.add("Always-on instruction files are not supported and were ignored.")
            if (json.has("commandHooks")) notes.add("AndroidHarness-style commandHooks are not supported and were ignored.")
            if (json.has("entry")) notes.add("JavaScript hook entry files are not supported and were ignored.")
            if (json.has("bin")) notes.add("Plugin bin folders are not supported and were ignored.")
            if (json.has("outputStyles")) notes.add("Output styles are not supported and were ignored.")
        }
        // [T-coding-m15-plugins] What a package.json promises that never happens here.
        val pkg = packageInfo(root)
        if (pkg != null) {
            if (pkg.dependencies > 0) {
                notes.add(
                    "Its ${pkg.dependencies} npm dependenc${if (pkg.dependencies == 1) "y is" else "ies are"} not installed. " +
                        "Anything in this plugin that needs them will not work until you install them yourself in the sandbox.",
                )
            }
            if (pkg.installScripts.isNotEmpty()) {
                notes.add("Its npm install scripts (${pkg.installScripts.joinToString(", ")}) are never run.")
            }
        }
        return Contents(manifest, skills, commands, agents, mcp, hooks, lsp, notes)
    }

    private fun readSkills(root: File, manifest: Manifest, json: JSONObject?, notes: MutableList<String>): List<SkillItem> {
        val folders = ArrayList<Pair<File, String>>() // folder, relDir
        if (manifest.layout == LAYOUT_SKILL) {
            folders.add(Pair(root, ""))
        } else {
            for (rel in paths(json, "skills", "skills")) {
                val dir = inside(root, rel) ?: continue
                if (!dir.isDirectory) continue
                if (File(dir, "SKILL.md").isFile) {
                    folders.add(Pair(dir, rel))
                    continue
                }
                val children = dir.listFiles() ?: continue
                children.sortBy { it.name }
                for (child in children) {
                    if (child.isDirectory && File(child, "SKILL.md").isFile) {
                        folders.add(Pair(child, if (rel.isEmpty()) child.name else rel + "/" + child.name))
                    }
                }
            }
        }
        val out = ArrayList<SkillItem>()
        val seen = HashSet<String>()
        for (pair in folders) {
            if (out.size >= PluginRules.MAX_SKILLS) {
                notes.add("Only the first ${PluginRules.MAX_SKILLS} skills are used.")
                break
            }
            val dir = pair.first
            val text = PluginArchive.readText(File(dir, "SKILL.md"), PluginRules.MAX_TEXT_FILE_BYTES)
            if (text == null) {
                notes.add("Skipped skill \"${PluginRules.cleanLine(dir.name, 60)}\": SKILL.md is missing, too big or not text.")
                continue
            }
            val fm = SkillFrontmatter.parse(text)
            val folderName = if (pair.second.isEmpty()) manifest.id else dir.name
            var slug = PluginRules.slug(folderName, 40)
            if (slug.isEmpty()) slug = PluginRules.slug(fm.name, 40)
            if (slug.isEmpty() || !seen.add(slug)) {
                notes.add("Skipped skill \"${PluginRules.cleanLine(dir.name, 60)}\": its folder name is not usable or is a duplicate.")
                continue
            }
            if (fm.body.trim().isEmpty()) {
                notes.add("Skipped skill \"$slug\": it has no instructions.")
                continue
            }
            val name = PluginRules.cleanLine(fm.name, 80).ifEmpty { slug }
            var description = PluginRules.cleanLine(fm.description, 600)
            val whenToUse = PluginRules.cleanLine(fm.whenToUse, 300)
            if (description.isEmpty()) description = whenToUse
            if (description.isEmpty()) description = SkillFrontmatter.firstLine(fm.body, 200)
            out.add(
                SkillItem(
                    slug = slug,
                    name = name,
                    description = description,
                    version = PluginRules.cleanLine(fm.version, PluginRules.VERSION_MAX),
                    whenToUse = whenToUse,
                    relDir = pair.second,
                    fileCount = PluginArchive.listFiles(dir).size,
                ),
            )
        }
        return out
    }

    private fun readCommands(root: File, json: JSONObject?, notes: MutableList<String>): List<CommandItem> {
        val out = ArrayList<CommandItem>()
        val seen = HashSet<String>()
        for (rel in paths(json, "commands", "commands")) {
            if (rel.isEmpty()) continue
            val dir = inside(root, rel) ?: continue
            if (!dir.isDirectory) continue
            val files = dir.listFiles() ?: continue
            files.sortBy { it.name }
            for (file in files) {
                if (!file.isFile || !file.name.endsWith(".md", ignoreCase = true)) continue
                val stem = file.name.substring(0, file.name.length - 3).lowercase()
                if (stem.isEmpty() || stem.length > COMMAND_NAME_MAX || !COMMAND_FILE.matches(stem)) {
                    notes.add("Skipped command \"${PluginRules.cleanLine(file.name, 60)}\": the file name cannot be a command name.")
                    continue
                }
                if (out.size >= PluginRules.MAX_COMMANDS) {
                    notes.add("Only the first ${PluginRules.MAX_COMMANDS} commands are used.")
                    return out
                }
                val text = PluginArchive.readText(file, 16_384L)
                if (text == null) {
                    notes.add("Skipped command \"$stem\": the file is too big or not text.")
                    continue
                }
                val fm = SkillFrontmatter.parse(text)
                if (fm.body.trim().isEmpty() || !seen.add(stem)) continue
                var description = PluginRules.cleanLine(fm.description, 120)
                if (description.isEmpty()) description = SkillFrontmatter.firstLine(fm.body, 120)
                if (text.contains("!`")) {
                    // Claude-Code command files can ask for shell output to be spliced in. That never happens here.
                    notes.add("Command \"$stem\" uses shell placeholders (!`…`); they are left as plain text, nothing is run.")
                }
                out.add(CommandItem(stem, description, rel + "/" + file.name))
            }
        }
        return out
    }

    private fun readAgents(root: File, json: JSONObject?, notes: MutableList<String>): List<AgentItem> {
        val out = ArrayList<AgentItem>()
        val seen = HashSet<String>()
        if (json != null && json.opt("agents") is JSONObject) {
            notes.add("Sub-agents declared inside plugin.json are not supported; put one Markdown file per sub-agent in agents/.")
        }
        for (rel in paths(json, "agents", "agents")) {
            if (rel.isEmpty()) continue
            val dir = inside(root, rel) ?: continue
            if (!dir.isDirectory) continue
            val files = dir.listFiles() ?: continue
            files.sortBy { it.name }
            for (file in files) {
                if (!file.isFile || !file.name.endsWith(".md", ignoreCase = true)) continue
                val stem = file.name.substring(0, file.name.length - 3)
                val text = PluginArchive.readText(file, PluginRules.MAX_TEXT_FILE_BYTES)
                if (text == null) {
                    notes.add("Skipped sub-agent \"${PluginRules.cleanLine(stem, 60)}\": the file is too big or not text.")
                    continue
                }
                val fm = SkillFrontmatter.parse(text)
                val name = PluginRules.cleanLine(fm.name.ifEmpty { stem }, 200)
                val slug = PluginRules.slug(name, 40)
                if (name.length < 3 || name.length > AGENT_NAME_MAX || !AGENT_NAME.matches(name) || slug.isEmpty()) {
                    notes.add("Skipped sub-agent \"${PluginRules.cleanLine(stem, 60)}\": its name must be 3-$AGENT_NAME_MAX ASCII letters, digits, spaces, '-' or '_', starting with a letter.")
                    continue
                }
                val body = fm.body.trim()
                if (body.length < 40) {
                    notes.add("Skipped sub-agent \"$name\": it has no real instructions.")
                    continue
                }
                if (!seen.add(slug)) continue
                if (out.size >= PluginRules.MAX_AGENTS) {
                    notes.add("Only the first ${PluginRules.MAX_AGENTS} sub-agents are used.")
                    return out
                }
                var description = PluginRules.cleanLine(fm.description, 2000)
                if (description.isEmpty()) description = SkillFrontmatter.firstLine(body, AGENT_DESCRIPTION_MAX)
                if (description.length > AGENT_DESCRIPTION_MAX) description = description.substring(0, AGENT_DESCRIPTION_MAX - 1).trimEnd() + "…"
                val truncated = body.length > AGENT_INSTRUCTIONS_MAX
                val instructions = if (truncated) body.substring(0, AGENT_INSTRUCTIONS_MAX).trimEnd() else body
                if (fm.value("tools").isNotEmpty() || fm.value("model").isNotEmpty()) {
                    notes.add("Sub-agent \"$name\": its tools/model settings are ignored (it gets the tools every sub agent gets).")
                }
                out.add(AgentItem(slug, name, description, instructions, truncated))
            }
        }
        return out
    }

    private fun stringMap(o: JSONObject?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (o == null) return out
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = o.opt(k)
            if (v is String) out[k] = v else if (v is Number || v is Boolean) out[k] = v.toString()
        }
        return out
    }

    private fun mcpEntry(name: String, e: JSONObject, notes: MutableList<String>): McpItem? {
        if (!MCP_NAME.matches(name)) {
            notes.add("Skipped MCP server \"${PluginRules.cleanLine(name, 60)}\": the name is not usable.")
            return null
        }
        var command = ""
        val args = ArrayList<String>()
        val c = e.opt("command")
        if (c is String) {
            command = c.trim()
        } else if (c is JSONArray) {
            // AndroidHarness writes the command and its arguments as one list.
            for (i in 0 until c.length()) {
                val item = c.opt(i)
                if (item is String) {
                    if (i == 0) command = item.trim() else args.add(item)
                }
            }
        }
        val a = e.optJSONArray("args")
        if (a != null) {
            for (i in 0 until a.length()) {
                val item = a.opt(i)
                if (item is String) args.add(item) else if (item is Number || item is Boolean) args.add(item.toString())
            }
        }
        val url = str(e, "url").trim()
        if (command.isEmpty() && url.isEmpty()) {
            notes.add("Skipped MCP server \"$name\": it has neither a command nor a url.")
            return null
        }
        if (command.isEmpty()) {
            val lower = url.lowercase()
            if (!(lower.startsWith("https://") || lower.startsWith("http://")) || url.contains(' ') || url.length > 500) {
                notes.add("Skipped MCP server \"$name\": its url is not an http(s) link.")
                return null
            }
        } else if (command.length > 300 || command.contains('\n')) {
            notes.add("Skipped MCP server \"$name\": its command is not usable.")
            return null
        }
        if (args.size > 40) {
            notes.add("Skipped MCP server \"$name\": too many arguments.")
            return null
        }
        return McpItem(
            name = name,
            command = command,
            args = if (command.isEmpty()) emptyList() else args,
            env = if (command.isEmpty()) emptyMap() else stringMap(e.optJSONObject("env")),
            url = if (command.isEmpty()) url else "",
            headers = if (command.isEmpty()) stringMap(e.optJSONObject("headers")) else emptyMap(),
        )
    }

    private fun readMcp(root: File, json: JSONObject?, notes: MutableList<String>): List<McpItem> {
        var servers: JSONObject? = null
        val declared = json?.opt("mcpServers") ?: json?.opt("mcp")
        if (declared is JSONObject) {
            servers = declared.optJSONObject("mcpServers") ?: declared
        } else {
            val rel = if (declared is String) declared.trim().removePrefix("./") else ".mcp.json"
            val file = if (PluginArchive.entryPathError(rel) == null) inside(root, rel) else null
            if (file != null && file.isFile) {
                val parsed = parseJson(PluginArchive.readText(file, PluginRules.MAX_MANIFEST_BYTES))
                if (parsed == null) {
                    notes.add("$rel is not valid JSON and was ignored.")
                } else {
                    servers = parsed.optJSONObject("mcpServers") ?: parsed
                }
            }
        }
        val out = ArrayList<McpItem>()
        if (servers == null) return out
        val names = ArrayList<String>()
        val keys = servers.keys()
        while (keys.hasNext()) names.add(keys.next())
        names.sort()
        for (name in names) {
            val entry = servers.optJSONObject(name) ?: continue
            if (out.size >= PluginRules.MAX_MCP_SERVERS) {
                notes.add("Only the first ${PluginRules.MAX_MCP_SERVERS} MCP servers are used.")
                break
            }
            val item = mcpEntry(name, entry, notes)
            if (item != null) out.add(item)
        }
        return out
    }

    /** One hook in the app's own hook format; null when [e] is not a valid one. */
    fun hookEntry(e: JSONObject?): HookItem? {
        if (e == null) return null
        val event = str(e, "event")
        if (event !in HOOK_EVENTS) return null
        val command = str(e, "command").trim()
        if (command.isEmpty() || command.length > PluginRules.MAX_HOOK_COMMAND_CHARS || command.indexOf('\u0000') >= 0) return null
        var matcher = str(e, "matcher").trim()
        if (matcher.isEmpty()) matcher = "*"
        if (matcher.length > 80 || matcher.contains('\n')) return null
        var timeout = e.optInt("timeout_s", HOOK_TIMEOUT_DEFAULT)
        if (timeout < 1) timeout = HOOK_TIMEOUT_DEFAULT
        if (timeout > HOOK_TIMEOUT_MAX) timeout = HOOK_TIMEOUT_MAX
        return HookItem(event, matcher, command, timeout)
    }


    /**
     * [batch3-lsp] Language servers from `lspServers` / `lsp` in the manifest
     * (a map, or a path to a JSON file holding one), or a `.lsp.json` beside
     * the manifest — the Claude Code plugin layout. Entry shape:
     * `{command, args, env, extensionToLanguage: {".py": "python"}}`; a plain
     * `extensions`/`languages` list is accepted too. Reading runs nothing.
     */
    private fun readLsp(root: File, json: JSONObject?, notes: MutableList<String>): List<LspItem> {
        var servers: JSONObject? = null
        val declared = json?.opt("lspServers") ?: json?.opt("lsp")
        if (declared is JSONObject) {
            servers = declared.optJSONObject("lspServers") ?: declared
        } else {
            val rel = if (declared is String) declared.trim().removePrefix("./") else ".lsp.json"
            val file = if (PluginArchive.entryPathError(rel) == null) inside(root, rel) else null
            if (file != null && file.isFile) {
                val parsed = parseJson(PluginArchive.readText(file, PluginRules.MAX_MANIFEST_BYTES))
                if (parsed == null) {
                    if (declared is String) notes.add("$rel is not valid JSON and was ignored.")
                } else {
                    servers = parsed.optJSONObject("lspServers") ?: parsed
                }
            } else if (declared is String && declared.isNotBlank()) {
                notes.add("Language servers file \"$rel\" was not found and was ignored.")
            }
        }
        val out = ArrayList<LspItem>()
        if (servers == null) return out
        val names = ArrayList<String>()
        val keys = servers.keys()
        while (keys.hasNext()) names.add(keys.next())
        names.sort()
        for (name in names) {
            val entry = servers.optJSONObject(name) ?: continue
            if (out.size >= MAX_LSP_SERVERS) {
                notes.add("Only the first $MAX_LSP_SERVERS language servers are used.")
                break
            }
            val item = lspEntry(name, entry, notes)
            if (item != null) out.add(item)
        }
        return out
    }

    private fun lspEntry(name: String, e: JSONObject, notes: MutableList<String>): LspItem? {
        if (!MCP_NAME.matches(name)) {
            notes.add("Skipped language server \"${PluginRules.cleanLine(name, 60)}\": the name is not usable.")
            return null
        }
        var command = ""
        val args = ArrayList<String>()
        val c = e.opt("command")
        if (c is String) {
            command = c.trim()
        } else if (c is JSONArray) {
            for (i in 0 until c.length()) {
                val item = c.opt(i)
                if (item is String) {
                    if (i == 0) command = item.trim() else args.add(item)
                }
            }
        }
        val a = e.optJSONArray("args")
        if (a != null) {
            for (i in 0 until a.length()) {
                val item = a.opt(i)
                if (item is String) args.add(item) else if (item is Number || item is Boolean) args.add(item.toString())
            }
        }
        if (command.isEmpty() || command.length > 300 || command.contains('\n')) {
            notes.add("Skipped language server \"$name\": it has no usable command.")
            return null
        }
        if (args.size > 40) {
            notes.add("Skipped language server \"$name\": too many arguments.")
            return null
        }
        val languageIds = LinkedHashMap<String, String>()
        val extToLang = e.optJSONObject("extensionToLanguage")
        if (extToLang != null) {
            val keys = extToLang.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val ext = normalizeExtension(k) ?: continue
                val lang = str(extToLang, k).trim()
                if (lang.isNotEmpty() && lang.length <= 40) languageIds[ext] = lang
            }
        }
        val extensions = LinkedHashSet<String>()
        extensions.addAll(languageIds.keys)
        for (key in listOf("extensions", "languages")) {
            val arr = e.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val raw = arr.opt(i) as? String ?: continue
                normalizeExtension(raw)?.let { extensions.add(it) }
            }
        }
        if (extensions.isEmpty()) {
            notes.add("Skipped language server \"$name\": it declares no file extensions (extensionToLanguage).")
            return null
        }
        return LspItem(
            name = name,
            command = command,
            args = args,
            env = stringMap(e.optJSONObject("env")),
            extensions = extensions,
            languageIds = languageIds,
        )
    }

    /** ".py" / "py" -> ".py"; null for anything that is not an extension. */
    private fun normalizeExtension(raw: String): String? {
        val t = raw.trim().lowercase().removePrefix(".")
        if (t.isEmpty() || t.length > 16 || !t.all { it.isLetterOrDigit() || it == '+' || it == '#' || it == '-' }) return null
        return ".$t"
    }

    private fun readHooks(root: File, json: JSONObject?, notes: MutableList<String>): List<HookItem> {
        var array: JSONArray? = null
        var claudeStyle = false
        val declared = json?.opt("hooks")
        if (declared is JSONArray) {
            // AndroidHarness lists event names here (strings); the app's format lists hook objects.
            array = declared
        } else if (declared is JSONObject) {
            val inner = declared.opt("hooks")
            if (inner is JSONArray) array = inner else claudeStyle = true
        } else {
            val rel = if (declared is String) declared.trim().removePrefix("./") else "hooks/hooks.json"
            val file = if (PluginArchive.entryPathError(rel) == null) inside(root, rel) else null
            if (file != null && file.isFile) {
                val parsed = parseJson(PluginArchive.readText(file, PluginRules.MAX_MANIFEST_BYTES))
                val inner = parsed?.opt("hooks")
                if (parsed == null) {
                    notes.add("$rel is not valid JSON and was ignored.")
                } else if (inner is JSONArray) {
                    array = inner
                } else if (inner is JSONObject) {
                    claudeStyle = true
                }
            }
        }
        if (claudeStyle) {
            notes.add(
                "This plugin's hooks are written for Claude Code (PreToolUse/PostToolUse with its tool names). " +
                    "They are not converted and will not run. Hooks must use this app's format (see docs/plugins.md).",
            )
        }
        val out = ArrayList<HookItem>()
        if (array == null) return out
        var bad = 0
        for (i in 0 until array.length()) {
            val item = hookEntry(array.optJSONObject(i))
            if (item == null) {
                bad++
                continue
            }
            if (out.size >= PluginRules.MAX_HOOKS) {
                notes.add("Only the first ${PluginRules.MAX_HOOKS} hooks are used.")
                break
            }
            out.add(item)
        }
        if (bad > 0) notes.add("$bad hook entr${if (bad == 1) "y is" else "ies are"} not in this app's hook format and ${if (bad == 1) "was" else "were"} ignored.")
        return out
    }

    // ------------------------------------------------------- placeholders

    /** [text] with the plugin-folder stand-ins replaced by [sandboxRoot]. */
    fun expandRoot(text: String, sandboxRoot: String): String {
        var out = text
        for (p in ROOT_PLACEHOLDERS) out = out.replace(p, sandboxRoot)
        return out
    }

    /** The hook file HARNESS's engine reads (`hooks.d/plugin-<id>.json`), in the agreed format. */
    fun hooksFileJson(pluginId: String, hooks: List<HookItem>, sandboxRoot: String): String {
        val array = JSONArray()
        for (h in hooks) {
            array.put(
                JSONObject()
                    .put("event", h.event)
                    .put("matcher", h.matcher)
                    .put("command", expandRoot(h.command, sandboxRoot))
                    .put("timeout_s", h.timeoutS),
            )
        }
        return JSONObject().put("version", 1).put("source", "plugin:$pluginId").put("hooks", array).toString(2)
    }
}
