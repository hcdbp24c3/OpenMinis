package com.openminis.app.plugins

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * [T-coding-m14-plugins] The installed plugins: one folder per plugin under
 * [root] (`<root>/<id>/bundle/` holds the unpacked files exactly as they
 * came) and `registry.json` beside them, which records where each plugin
 * came from, its version and content hash, what the user switched on, and
 * exactly what the plugin put into the rest of the app — so removing it
 * removes that and nothing else.
 *
 * Files only, no database. Pure JVM: no Android types.
 */
class PluginStore(private val root: File) {

    /** What a plugin currently has in the rest of the app. */
    data class Applied(
        /** Skill folder names under the skills dir. */
        val skills: List<String> = emptyList(),
        /** MCP server ids. */
        val mcp: List<String> = emptyList(),
        /** Sub-agent roster ids. */
        val agents: List<String> = emptyList(),
        val hooks: Boolean = false,
        val sandboxCopy: Boolean = false,
    )

    data class Record(
        val id: String,
        val name: String,
        val version: String,
        val description: String = "",
        val author: String = "",
        val homepage: String = "",
        val layout: String = "",
        /**
         * [PluginSources.KIND_ZIP], [PluginSources.KIND_FOLDER], [PluginSources.KIND_URL],
         * [PluginSources.KIND_NPM] or [PluginSources.KIND_ARCHIVE].
         */
        val sourceKind: String = "",
        /** File name, sandbox path, repository / zip link or npm package name. */
        val sourceLabel: String = "",
        val sourceSubdir: String = "",
        /** SHA-256 of the unpacked files. */
        val hash: String = "",
        val installedAt: Long = 0L,
        val updatedAt: Long = 0L,
        /** The whole plugin. Off = nothing of it is active. */
        val enabled: Boolean = true,
        /** Skill slugs and command names the user switched off. */
        val disabledSkills: Set<String> = emptySet(),
        val disabledCommands: Set<String> = emptySet(),
        /**
         * The three kinds that can run something, reach the network or act
         * on their own. Each is off until the user allows it, and the
         * fingerprint is of exactly what was shown then: after an update
         * that changes it, the permission is gone until the user looks again.
         */
        val mcpAllowed: String = "",
        val hooksAllowed: String = "",
        val agentsAllowed: String = "",
        // [batch3-lsp] Language servers: same gate as MCP (they start a program).
        val lspAllowed: String = "",
        val applied: Applied = Applied(),
        // [T-coding-m15-plugins] Where an update comes from. All empty for plugins installed before this existed.
        /**
         * What exactly was fetched: the npm version for [PluginSources.KIND_NPM],
         * the commit id for a repository archive that carries one. "" when unknown.
         */
        val sourceRevision: String = "",
        /** npm only: the tag or range the user asked for ("" = `latest`); an update resolves it again. */
        val sourceWanted: String = "",
        /** npm only: the registry it came from when that is not the default one. */
        val sourceRegistry: String = "",
        /** Set when the plugin was installed from a marketplace: its id and the entry's name there. */
        val marketId: String = "",
        val marketEntry: String = "",
    )

    private val lock = Any()
    private val registryFile: File get() = File(root, REGISTRY)

    fun bundleDir(id: String): File = File(File(root, id), "bundle")

    /** A fresh empty folder to unpack into; the caller deletes it or hands it to [commit]. */
    fun newStagingDir(): File {
        val dir = File(File(root, STAGING), UUID.randomUUID().toString())
        dir.mkdirs()
        return dir
    }

    /** Staging folders left behind by a crash. */
    fun sweepStaging() {
        try {
            File(root, STAGING).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    fun list(): List<Record> = synchronized(lock) { readAll().sortedBy { it.name.lowercase() } }

    fun get(id: String): Record? = synchronized(lock) { readAll().firstOrNull { it.id == id } }

    /** Insert or replace [record]. */
    fun put(record: Record) = synchronized(lock) {
        val all = readAll().filter { it.id != record.id } + record
        writeAll(all)
    }

    fun update(id: String, change: (Record) -> Record): Record? = synchronized(lock) {
        val all = readAll()
        val current = all.firstOrNull { it.id == id } ?: return@synchronized null
        val next = change(current)
        writeAll(all.map { if (it.id == id) next else it })
        next
    }

    /**
     * Move the unpacked plugin at [pluginRoot] (inside a staging folder) into
     * place as plugin [id], replacing any earlier files of that plugin.
     */
    fun commit(id: String, pluginRoot: File) = synchronized(lock) {
        if (PluginRules.idError(id) != null) throw PluginException("Bad plugin id.")
        val home = File(root, id)
        val target = File(home, "bundle")
        val old = File(home, "bundle.old")
        old.deleteRecursively()
        home.mkdirs()
        if (target.exists() && !target.renameTo(old)) {
            target.deleteRecursively()
        }
        if (!pluginRoot.renameTo(target)) {
            // Different volume or a busy folder: copy instead.
            try {
                pluginRoot.copyRecursively(target, overwrite = true)
            } catch (e: Exception) {
                target.deleteRecursively()
                if (old.exists()) old.renameTo(target)
                throw PluginException("Could not store the plugin's files.")
            }
        }
        old.deleteRecursively()
    }

    /** Forget plugin [id] and delete its files. What it put elsewhere is the activator's job, done first. */
    fun remove(id: String) = synchronized(lock) {
        writeAll(readAll().filter { it.id != id })
        if (PluginRules.idError(id) == null) File(root, id).deleteRecursively()
    }

    // ------------------------------------------------------------- JSON

    private fun readAll(): List<Record> {
        val file = registryFile
        if (!file.isFile) return emptyList()
        return try {
            decode(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeAll(records: List<Record>) {
        root.mkdirs()
        val tmp = File(root, "$REGISTRY.tmp")
        tmp.writeText(encode(records), Charsets.UTF_8)
        if (!tmp.renameTo(registryFile)) {
            registryFile.writeText(encode(records), Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        const val REGISTRY = "registry.json"
        const val STAGING = ".staging"

        private fun strings(a: JSONArray?): List<String> {
            val out = ArrayList<String>()
            if (a == null) return out
            for (i in 0 until a.length()) {
                val v = a.opt(i)
                if (v is String) out.add(v)
            }
            return out
        }

        fun encode(records: List<Record>): String {
            val array = JSONArray()
            for (r in records) {
                val applied = JSONObject()
                    .put("skills", JSONArray(r.applied.skills))
                    .put("mcp", JSONArray(r.applied.mcp))
                    .put("agents", JSONArray(r.applied.agents))
                    .put("hooks", r.applied.hooks)
                    .put("sandboxCopy", r.applied.sandboxCopy)
                array.put(
                    JSONObject()
                        .put("id", r.id)
                        .put("name", r.name)
                        .put("version", r.version)
                        .put("description", r.description)
                        .put("author", r.author)
                        .put("homepage", r.homepage)
                        .put("layout", r.layout)
                        .put("sourceKind", r.sourceKind)
                        .put("sourceLabel", r.sourceLabel)
                        .put("sourceSubdir", r.sourceSubdir)
                        .put("hash", r.hash)
                        .put("installedAt", r.installedAt)
                        .put("updatedAt", r.updatedAt)
                        .put("enabled", r.enabled)
                        .put("disabledSkills", JSONArray(r.disabledSkills.sorted()))
                        .put("disabledCommands", JSONArray(r.disabledCommands.sorted()))
                        .put("mcpAllowed", r.mcpAllowed)
                        .put("hooksAllowed", r.hooksAllowed)
                        .put("agentsAllowed", r.agentsAllowed)
                        .put("lspAllowed", r.lspAllowed)
                        .put("applied", applied)
                        .put("sourceRevision", r.sourceRevision)
                        .put("sourceWanted", r.sourceWanted)
                        .put("sourceRegistry", r.sourceRegistry)
                        .put("marketId", r.marketId)
                        .put("marketEntry", r.marketEntry),
                )
            }
            return JSONObject().put("version", 1).put("plugins", array).toString(2)
        }

        /** Unknown fields are ignored; an entry without a valid id is dropped. */
        fun decode(text: String?): List<Record> {
            if (text == null || text.isBlank()) return emptyList()
            val rootObject = try {
                JSONObject(text)
            } catch (_: Exception) {
                return emptyList()
            }
            val array = rootObject.optJSONArray("plugins") ?: return emptyList()
            val out = ArrayList<Record>()
            val seen = HashSet<String>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (PluginRules.idError(id) != null || !seen.add(id)) continue
                val a = o.optJSONObject("applied")
                out.add(
                    Record(
                        id = id,
                        name = o.optString("name", id),
                        version = o.optString("version", "0.0.0"),
                        description = o.optString("description", ""),
                        author = o.optString("author", ""),
                        homepage = o.optString("homepage", ""),
                        layout = o.optString("layout", ""),
                        sourceKind = o.optString("sourceKind", ""),
                        sourceLabel = o.optString("sourceLabel", ""),
                        sourceSubdir = o.optString("sourceSubdir", ""),
                        hash = o.optString("hash", ""),
                        installedAt = o.optLong("installedAt", 0L),
                        updatedAt = o.optLong("updatedAt", 0L),
                        enabled = o.optBoolean("enabled", true),
                        disabledSkills = strings(o.optJSONArray("disabledSkills")).toSet(),
                        disabledCommands = strings(o.optJSONArray("disabledCommands")).toSet(),
                        mcpAllowed = o.optString("mcpAllowed", ""),
                        hooksAllowed = o.optString("hooksAllowed", ""),
                        agentsAllowed = o.optString("agentsAllowed", ""),
                        lspAllowed = o.optString("lspAllowed", ""),
                        applied = Applied(
                            skills = strings(a?.optJSONArray("skills")),
                            mcp = strings(a?.optJSONArray("mcp")),
                            agents = strings(a?.optJSONArray("agents")),
                            hooks = a?.optBoolean("hooks", false) ?: false,
                            sandboxCopy = a?.optBoolean("sandboxCopy", false) ?: false,
                        ),
                        sourceRevision = o.optString("sourceRevision", ""),
                        sourceWanted = o.optString("sourceWanted", ""),
                        sourceRegistry = o.optString("sourceRegistry", ""),
                        marketId = o.optString("marketId", ""),
                        marketEntry = o.optString("marketEntry", ""),
                    ),
                )
            }
            return out
        }
    }
}
