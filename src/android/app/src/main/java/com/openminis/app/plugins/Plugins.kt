package com.openminis.app.plugins

import android.content.Context
import android.util.Log
import com.openminis.app.MinisApp
import com.openminis.app.agent.CustomCommands
import com.openminis.app.data.model.SubAgentDefinition
import com.openminis.app.data.model.SubAgentLimits
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.network.NetworkHttp
import com.openminis.app.network.NetworkUrlRequest
import com.openminis.app.sandbox.PRootKernel
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * [T-coding-m14-plugins] The app side of plugins: where they are stored,
 * how one is fetched and installed, and the switches the Plugins screen
 * flips. The rules live in the pure files next to this one
 * ([PluginBundle], [PluginArchive], [PluginActivator], [PluginStore]).
 *
 * Installing never runs anything. A plugin is unpacked into a staging
 * folder and read ([prepareFromZip] / [prepareFromFolder] / [prepareFromUrl]);
 * the screen shows what it holds; only then [install] stores it. Skills and
 * slash commands are active once the plugin is on. MCP servers, hooks and
 * sub-agents stay off until [allow] is called for that kind, after the user
 * saw the exact commands and links.
 *
 * Every function that touches disk or the network is blocking: call it from
 * a background dispatcher.
 */
object Plugins {
    private const val TAG = "Plugins"
    const val KIND_MCP = "mcp"
    const val KIND_HOOKS = "hooks"
    const val KIND_AGENTS = "agents"

    /** A plugin unpacked and read, waiting for the user's yes. Nothing of it is active. */
    class Prepared(
        val staging: File,
        val root: File,
        val contents: PluginBundle.Contents,
        val hash: String,
        val sourceKind: String,
        val sourceLabel: String,
        val sourceSubdir: String,
        /** The installed plugin with the same id, when this is an update or a re-install. */
        val existing: PluginStore.Record?,
        val files: Int,
        val bytes: Long,
    ) {
        /** "1.0.0 → 1.1.0" and the like; empty for a first install. */
        val change: String
            get() {
                val old = existing ?: return ""
                return PluginRules.versionChange(old.version, contents.manifest.version, old.hash != hash)
            }
        val isNoChange: Boolean get() = existing != null && existing.hash == hash
    }

    fun storeRoot(context: Context): File = File(context.filesDir, "plugins")

    fun store(context: Context): PluginStore = PluginStore(storeRoot(context))

    fun hooksDir(context: Context): File = File(context.filesDir, "hooks.d")

    fun skillsDir(context: Context): File = File(context.filesDir, "minis-global/skills")

    private fun appVersion(context: Context): String? = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------- host

    private class AppHost(private val context: Context) : PluginActivator.Host {
        private val app: MinisApp? = context.applicationContext as? MinisApp

        override val skillsDir: File get() = skillsDir(context)
        override val hooksDir: File get() = hooksDir(context)

        override fun skillForget(skillDirName: String) {
            try {
                app?.skillRepository?.delete(skillDirName)
            } catch (e: Throwable) {
                Log.w(TAG, "skillForget failed: ${e.message}")
            }
        }

        override fun skillsChanged() {
            try {
                app?.skillRepository?.requestReload("plugins", force = true)
            } catch (e: Throwable) {
                Log.w(TAG, "skill reload failed: ${e.message}")
            }
        }

        override fun mcpIds(): Set<String> = try {
            app?.mcpRepository?.servers?.value?.map { it.id }?.toSet() ?: emptySet()
        } catch (_: Throwable) {
            emptySet()
        }

        override fun mcpAdd(id: String, item: PluginBundle.McpItem, note: String) {
            val repo = app?.mcpRepository ?: throw PluginException("MCP is not available right now.")
            // A re-apply keeps the on/off state and age the user's MCP screen already has for it.
            val current = repo.servers.value.firstOrNull { it.id == id }
            repo.add(
                MCPRepository.MCPServerConfig(
                    id = id,
                    note = note,
                    enabled = current?.enabled ?: true,
                    createdAt = current?.createdAt ?: System.currentTimeMillis(),
                    url = if (item.isStdio) null else item.url,
                    headers = if (item.isStdio) emptyMap() else item.headers,
                    command = if (item.isStdio) item.command else null,
                    args = if (item.isStdio) item.args else emptyList(),
                    env = if (item.isStdio) item.env else emptyMap(),
                ),
            )
        }

        override fun mcpDelete(id: String) {
            try {
                app?.mcpRepository?.delete(id)
            } catch (e: Throwable) {
                Log.w(TAG, "mcpDelete failed: ${e.message}")
            }
        }

        override fun agents(): List<PluginActivator.AgentRow> = try {
            app?.providerRepository?.subAgents?.map { PluginActivator.AgentRow(it.id, it.name, it.isBuiltIn) } ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }

        override fun agentCustomLimit(): Int = SubAgentLimits.MAX_CUSTOM

        override fun agentUpsert(id: String, name: String, description: String, instructions: String) {
            val repo = app?.providerRepository ?: throw PluginException("Sub agents are not available right now.")
            val current = repo.subAgent(id)
            val def = if (current != null) {
                current.copy(name = name, description = description, instructions = instructions)
            } else {
                val order = (repo.subAgents.maxOfOrNull { it.sortOrder } ?: 0) + 1
                SubAgentDefinition(id = id, name = name, description = description, instructions = instructions, sortOrder = order)
            }
            repo.upsertSubAgent(def)
        }

        override fun agentDelete(id: String) {
            try {
                app?.providerRepository?.deleteSubAgent(id)
            } catch (e: Throwable) {
                Log.w(TAG, "agentDelete failed: ${e.message}")
            }
        }
    }

    // --------------------------------------------------------- preparing

    private fun finishPrepare(
        context: Context,
        staging: File,
        unpacked: File,
        subdir: String,
        fallbackName: String,
        sourceKind: String,
        sourceLabel: String,
        summary: PluginArchive.Summary,
    ): Prepared {
        try {
            val root = PluginArchive.locateRoot(unpacked, subdir)
            val contents = PluginBundle.read(root, fallbackName)
            if (contents.isEmpty) {
                throw PluginException("This plugin has nothing this app can use (no skills, commands, sub-agents, MCP servers or hooks).")
            }
            val min = contents.manifest.minAppVersion
            val mine = appVersion(context)
            if (!PluginRules.appVersionOk(min, mine)) {
                throw PluginException("This plugin needs app version $min or newer (this is ${mine ?: "unknown"}).")
            }
            val hash = PluginArchive.contentHash(root)
            return Prepared(
                staging = staging,
                root = root,
                contents = contents,
                hash = hash,
                sourceKind = sourceKind,
                sourceLabel = sourceLabel,
                sourceSubdir = subdir,
                existing = store(context).get(contents.manifest.id),
                files = summary.files,
                bytes = summary.bytes,
            )
        } catch (e: PluginException) {
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw PluginException("Could not read the plugin: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun stripZip(name: String): String {
        val n = name.substringAfterLast('/')
        return if (n.lowercase().endsWith(".zip")) n.substring(0, n.length - 4) else n
    }

    /** A zip the user picked. [displayName] is its file name, kept as the source. */
    fun prepareFromZip(context: Context, input: InputStream, displayName: String): Prepared {
        val pluginStore = store(context)
        pluginStore.sweepStaging()
        val staging = pluginStore.newStagingDir()
        val unpacked = File(staging, "x")
        val summary = try {
            input.use { PluginArchive.extractZip(it, unpacked) }
        } catch (e: PluginException) {
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw PluginException("Could not unpack that file. Is it a zip?")
        }
        val label = PluginRules.cleanLine(displayName, 120).ifEmpty { "plugin.zip" }
        return finishPrepare(context, staging, unpacked, "", stripZip(label), PluginSources.KIND_ZIP, label, summary)
    }

    /** A folder inside the sandbox, by its Linux path (`/root/my-plugin`, `/var/minis/shared/…`). */
    fun prepareFromFolder(context: Context, linuxPath: String): Prepared {
        val path = linuxPath.trim().trimEnd('/')
        if (!path.startsWith("/") || path.contains("/../") || path.endsWith("/..") || path.indexOf('\u0000') >= 0) {
            throw PluginException("Give the full path of a folder in the sandbox, for example /root/my-plugin.")
        }
        for (per in listOf("workspace", "attachments", "offloads", "browser")) {
            if (path == "/var/minis/$per" || path.startsWith("/var/minis/$per/")) {
                throw PluginException(
                    "/var/minis/$per is a different folder in every chat, so it cannot be read from Settings. " +
                        "Copy the plugin to /var/minis/shared or /root first, or install it as a zip.",
                )
            }
        }
        val host = try {
            PRootKernel.resolveHostPath(path)
        } catch (_: Throwable) {
            null
        }
        if (host == null || !host.isDirectory) throw PluginException("No folder at $path (is the Linux environment installed?).")
        val pluginStore = store(context)
        pluginStore.sweepStaging()
        val staging = pluginStore.newStagingDir()
        val unpacked = File(staging, "x")
        val summary = try {
            PluginArchive.copyFolder(host, unpacked)
        } catch (e: PluginException) {
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw PluginException("Could not copy that folder.")
        }
        return finishPrepare(context, staging, unpacked, "", path.substringAfterLast('/'), PluginSources.KIND_FOLDER, path, summary)
    }

    /** A public repository or a link to a zip. See [PluginSources] for what is understood. */
    fun prepareFromUrl(context: Context, input: String): Prepared {
        val remote = PluginSources.parse(input)
        val pluginStore = store(context)
        pluginStore.sweepStaging()
        val staging = pluginStore.newStagingDir()
        val archive = File(staging, "download.zip")
        var lastError = "The download failed."
        var ok = false
        for (url in remote.candidates) {
            try {
                download(url, archive)
                ok = true
                break
            } catch (e: PluginException) {
                lastError = e.message ?: lastError
            } catch (e: Exception) {
                lastError = "The download failed: " + (e.message ?: e.javaClass.simpleName)
            }
        }
        if (!ok) {
            staging.deleteRecursively()
            throw PluginException(lastError)
        }
        val unpacked = File(staging, "x")
        val summary = try {
            archive.inputStream().use { PluginArchive.extractZip(it, unpacked) }
        } catch (e: PluginException) {
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw PluginException("The download is not a zip archive.")
        } finally {
            archive.delete()
        }
        return finishPrepare(context, staging, unpacked, remote.subdir, remote.fallbackName, PluginSources.KIND_URL, remote.label, summary)
    }

    /**
     * Fetch [url] into [target], at most [PluginArchive.MAX_ARCHIVE_BYTES].
     * Goes through the app's existing request helper, so it follows
     * Settings > Network like skill downloads do. No credentials are sent.
     */
    private fun download(url: String, target: File) {
        NetworkUrlRequest.open(
            NetworkHttp.DEFAULT_TAG, url,
            headers = mapOf("Accept" to "application/zip, application/octet-stream, */*"),
            connectTimeoutMs = 15_000, readTimeoutMs = 30_000,
        ).use { response ->
            if (response.code == 404) throw PluginException("Not found (404). Is the repository public, and the branch name right?")
            if (response.code == 401 || response.code == 403) throw PluginException("The server refused the download (${response.code}). Private repositories are not supported.")
            if (response.code != 200) throw PluginException("The server answered ${response.code}.")
            if (response.contentLength > PluginArchive.MAX_ARCHIVE_BYTES) {
                throw PluginException("The download is larger than ${PluginArchive.MAX_ARCHIVE_BYTES / (1024 * 1024)} MB.")
            }
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            response.body().use { input ->
                FileOutputStream(target).use { out ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        total += n
                        if (total > PluginArchive.MAX_ARCHIVE_BYTES) {
                            throw PluginException("The download is larger than ${PluginArchive.MAX_ARCHIVE_BYTES / (1024 * 1024)} MB.")
                        }
                        out.write(buffer, 0, n)
                    }
                }
            }
            if (total < 4L) throw PluginException("The download is empty.")
        }
    }

    fun discard(prepared: Prepared) {
        try {
            prepared.staging.deleteRecursively()
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------- installing

    /** Store [prepared] and switch on its passive parts. Returns the record and anything that could not be done. */
    fun install(context: Context, prepared: Prepared): Pair<PluginStore.Record, List<String>> {
        val pluginStore = store(context)
        val m = prepared.contents.manifest
        val now = System.currentTimeMillis()
        val old = pluginStore.get(m.id)
        try {
            pluginStore.commit(m.id, prepared.root)
        } finally {
            discard(prepared)
        }
        val base = old ?: PluginStore.Record(id = m.id, name = m.name, version = m.version, installedAt = now)
        // The "allowed" fingerprints are kept as they are: they only still count when the new content matches them.
        val record = base.copy(
            name = m.name,
            version = m.version,
            description = m.description,
            author = m.author,
            homepage = m.homepage,
            layout = m.layout,
            sourceKind = prepared.sourceKind,
            sourceLabel = prepared.sourceLabel,
            sourceSubdir = prepared.sourceSubdir,
            hash = prepared.hash,
            updatedAt = now,
        )
        pluginStore.put(record)
        return resync(context, m.id) ?: Pair(record, emptyList())
    }

    /** What the installed plugin [id] holds, read from its stored files; null when they are unreadable. */
    fun contents(context: Context, id: String): PluginBundle.Contents? {
        val pluginStore = store(context)
        val record = pluginStore.get(id) ?: return null
        val bundle = pluginStore.bundleDir(id)
        if (!bundle.isDirectory) return null
        return try {
            PluginBundle.read(bundle, record.name)
        } catch (e: Exception) {
            Log.w(TAG, "plugin $id unreadable: ${e.message}")
            null
        }
    }

    /** Re-apply plugin [id]'s record to the app. */
    fun resync(context: Context, id: String): Pair<PluginStore.Record, List<String>>? {
        val pluginStore = store(context)
        val record = pluginStore.get(id) ?: return null
        val outcome = try {
            PluginActivator.sync(record, contents(context, id), pluginStore.bundleDir(id), AppHost(context))
        } catch (e: Throwable) {
            Log.e(TAG, "sync failed for $id: ${e.message}", e)
            PluginActivator.Outcome(record.applied, listOf("Could not apply the plugin: " + (e.message ?: e.javaClass.simpleName)))
        }
        val next = pluginStore.update(id) { it.copy(applied = outcome.applied) } ?: record
        invalidate()
        return Pair(next, outcome.problems)
    }

    fun setEnabled(context: Context, id: String, enabled: Boolean): List<String> {
        store(context).update(id) { it.copy(enabled = enabled) } ?: return emptyList()
        return resync(context, id)?.second ?: emptyList()
    }

    fun setSkillEnabled(context: Context, id: String, slug: String, enabled: Boolean): List<String> {
        store(context).update(id) {
            it.copy(disabledSkills = if (enabled) it.disabledSkills - slug else it.disabledSkills + slug)
        } ?: return emptyList()
        return resync(context, id)?.second ?: emptyList()
    }

    fun setCommandEnabled(context: Context, id: String, name: String, enabled: Boolean) {
        store(context).update(id) {
            it.copy(disabledCommands = if (enabled) it.disabledCommands - name else it.disabledCommands + name)
        }
        invalidate()
    }

    /**
     * Allow ([on] true) or stop one of the kinds that can run something:
     * [KIND_MCP], [KIND_HOOKS] or [KIND_AGENTS]. Allowing records the
     * fingerprint of what the plugin holds right now, which is what the
     * screen just showed.
     */
    fun allow(context: Context, id: String, kind: String, on: Boolean): List<String> {
        val current = contents(context, id)
        if (on && current == null) return listOf("The plugin's files could not be read.")
        store(context).update(id) { r ->
            when (kind) {
                KIND_MCP -> r.copy(mcpAllowed = if (on && current != null) current.mcpFingerprint() else "")
                KIND_HOOKS -> r.copy(hooksAllowed = if (on && current != null) current.hooksFingerprint() else "")
                KIND_AGENTS -> r.copy(agentsAllowed = if (on && current != null) current.agentsFingerprint() else "")
                else -> r
            }
        } ?: return emptyList()
        return resync(context, id)?.second ?: emptyList()
    }

    /** Take out everything the plugin put into the app, then its files and its record. */
    fun remove(context: Context, id: String): List<String> {
        val pluginStore = store(context)
        val record = pluginStore.get(id) ?: return emptyList()
        val outcome = try {
            PluginActivator.sync(record.copy(enabled = false), null, pluginStore.bundleDir(id), AppHost(context))
        } catch (e: Throwable) {
            PluginActivator.Outcome(record.applied, listOf("Some parts could not be removed: " + (e.message ?: e.javaClass.simpleName)))
        }
        pluginStore.remove(id)
        invalidate()
        return outcome.problems
    }

    /** Fetch the plugin's source again. Zip-file plugins have nothing to re-fetch: the user picks the new file. */
    fun prepareUpdate(context: Context, record: PluginStore.Record): Prepared {
        val prepared = when (record.sourceKind) {
            PluginSources.KIND_URL -> prepareFromUrl(context, PluginSources.updateInput(record.sourceLabel, record.sourceSubdir))
            PluginSources.KIND_FOLDER -> prepareFromFolder(context, record.sourceLabel)
            else -> throw PluginException("This plugin came from a zip file. Choose the new zip with Install to update it.")
        }
        if (prepared.contents.manifest.id != record.id) {
            discard(prepared)
            throw PluginException("That source now holds a different plugin (\"${prepared.contents.manifest.id}\"). Nothing was changed.")
        }
        return prepared
    }

    // ------------------------------------------- read side (prompt, "/")

    @Volatile
    private var originsCache: Map<String, String>? = null

    @Volatile
    private var commandsCache: List<CustomCommands.Command>? = null

    private fun invalidate() {
        originsCache = null
        commandsCache = null
    }

    /**
     * "third-party plugin: <name>" when the skill folder [skillId] was
     * installed by an enabled plugin, else null. Reads the small registry
     * file once, then answers from memory until a plugin changes.
     */
    fun skillOriginLabel(context: Context, skillId: String): String? {
        return try {
            var map = originsCache
            if (map == null) {
                val made = HashMap<String, String>()
                for (record in store(context).list()) {
                    if (!record.enabled) continue
                    val label = PluginActivator.originLabel(record.name)
                    for (dirName in record.applied.skills) made[dirName] = label
                }
                map = made
                originsCache = made
            }
            map[skillId]
        } catch (_: Throwable) {
            null
        }
    }

    /** Slash commands from enabled plugins. Read from disk once, then from memory until a plugin changes. */
    fun commands(context: Context): List<CustomCommands.Command> {
        val hit = commandsCache
        if (hit != null) return hit
        val commands = ArrayList<CustomCommands.Command>()
        try {
            val pluginStore = store(context)
            val seen = HashSet<String>()
            for (record in pluginStore.list()) {
                if (!record.enabled) continue
                val bundle = pluginStore.bundleDir(record.id)
                val contents = try {
                    PluginBundle.read(bundle, record.name)
                } catch (_: Exception) {
                    null
                } ?: continue
                for (c in contents.commands) {
                    if (c.name in record.disabledCommands || c.name in seen) continue
                    val text = PluginArchive.readText(File(bundle, c.relPath), CustomCommands.MAX_FILE_BYTES) ?: continue
                    val parsed = CustomCommands.parse(c.name + ".md", text, CustomCommands.Source.PLUGIN) ?: continue
                    seen.add(c.name)
                    commands.add(parsed.copy(origin = record.name))
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "plugin commands failed: ${e.message}")
        }
        commandsCache = commands
        return commands
    }
}
