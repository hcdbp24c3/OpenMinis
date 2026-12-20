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
 * [T-coding-m15-plugins] Two more places a plugin can come from: an npm
 * package ([prepareFromNpm]: the registry's HTTP API and a checksum-verified
 * tarball, never the npm program, never a package script, no dependencies)
 * and a marketplace entry ([prepareFromMarket]). Updates: [checkUpdate] /
 * [checkAll] only look; [prepareUpdate] / [prepareUpdateAll] fetch and read,
 * and still nothing is installed until the user confirms what is shown.
 *
 * Every function that touches disk or the network is blocking: call it from
 * a background dispatcher.
 */
object Plugins {
    private const val TAG = "Plugins"
    const val KIND_MCP = "mcp"
    const val KIND_HOOKS = "hooks"
    const val KIND_AGENTS = "agents"
    // [batch3-lsp]
    const val KIND_LSP = "lsp"

    /** [T-coding-m15-plugins] The marketplace entry a fetch came through, when there is one. */
    class Origin(
        val marketId: String = "",
        val marketEntry: String = "",
        /** The manifest the entry stands in for when the fetched folder has none ([PluginMarketplace.Entry.manifest]). */
        val manifest: String = "",
        /** The name to fall back on when the plugin does not name itself. */
        val fallbackName: String = "",
    )

    private val NO_ORIGIN = Origin()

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
        // [T-coding-m15-plugins]
        /** npm version or repository commit that was fetched; "" when unknown. */
        val sourceRevision: String = "",
        val sourceWanted: String = "",
        val sourceRegistry: String = "",
        val marketId: String = "",
        val marketEntry: String = "",
        /** For an update: what it does to MCP servers, hooks and sub-agents ([PluginUpdates.surfaceChanges]). */
        val surface: List<String> = emptyList(),
        /** Things worth saying about how it was fetched (checksum checked, deprecated version, …). */
        val remarks: List<String> = emptyList(),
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

    /** [T-coding-m15-plugins] The marketplaces the user added. */
    fun marketStore(context: Context): PluginMarketStore = PluginMarketStore(storeRoot(context))

    /** [T-coding-m15-plugins] Last update-check results and the plugin settings. */
    fun prefs(context: Context): PluginPrefs = PluginPrefs(storeRoot(context))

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
        origin: Origin = NO_ORIGIN,
        npmPackage: Boolean = false,
        revision: String = "",
        wanted: String = "",
        registry: String = "",
        remarks: List<String> = emptyList(),
    ): Prepared {
        try {
            val root = PluginArchive.locateRoot(unpacked, subdir)
            // [T-coding-m15-plugins] A marketplace entry stands in for a missing manifest.
            PluginMarketplace.applyEntryManifest(root, origin.manifest)
            val contents = PluginBundle.read(root, origin.fallbackName.ifEmpty { fallbackName }, npmPackage)
            if (contents.isEmpty) {
                throw PluginException("This plugin has nothing this app can use (no skills, commands, sub-agents, MCP servers or hooks).")
            }
            val min = contents.manifest.minAppVersion
            val mine = appVersion(context)
            if (!PluginRules.appVersionOk(min, mine)) {
                throw PluginException("This plugin needs app version $min or newer (this is ${mine ?: "unknown"}).")
            }
            val hash = PluginArchive.contentHash(root)
            val existing = store(context).get(contents.manifest.id)
            val surface = if (existing == null) emptyList() else PluginUpdates.surfaceChanges(existing, installedContents(context, existing.id), contents)
            return Prepared(
                staging = staging,
                root = root,
                contents = contents,
                hash = hash,
                sourceKind = sourceKind,
                sourceLabel = sourceLabel,
                sourceSubdir = subdir,
                existing = existing,
                files = summary.files,
                bytes = summary.bytes,
                sourceRevision = revision,
                sourceWanted = wanted,
                sourceRegistry = registry,
                marketId = origin.marketId,
                marketEntry = origin.marketEntry,
                surface = surface,
                remarks = remarks,
            )
        } catch (e: PluginException) {
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw PluginException("Could not read the plugin: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** A fresh staging folder. [sweep] first clears what earlier, abandoned fetches left (not while several are being prepared). */
    private fun newStaging(context: Context, sweep: Boolean): File {
        val pluginStore = store(context)
        if (sweep) pluginStore.sweepStaging()
        return pluginStore.newStagingDir()
    }

    private fun stripZip(name: String): String {
        val n = name.substringAfterLast('/')
        return if (n.lowercase().endsWith(".zip")) n.substring(0, n.length - 4) else n
    }

    /** A zip the user picked. [displayName] is its file name, kept as the source. */
    fun prepareFromZip(context: Context, input: InputStream, displayName: String): Prepared {
        val staging = newStaging(context, true)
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
    fun prepareFromFolder(context: Context, linuxPath: String, sweep: Boolean = true): Prepared {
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
        val staging = newStaging(context, sweep)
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
    fun prepareFromUrl(context: Context, input: String, origin: Origin = NO_ORIGIN, sweep: Boolean = true, remark: String = ""): Prepared {
        val remote = PluginSources.parse(input)
        val staging = newStaging(context, sweep)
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
        // [T-coding-m15-plugins] A repository archive names the commit it was made from; a later check can ask for just that.
        val commit = PluginUpdates.zipCommit(archive)
        val summary = unzip(staging, archive)
        return finishPrepare(
            context, staging, File(staging, "x"), remote.subdir, remote.fallbackName, PluginSources.KIND_URL, remote.label, summary,
            origin = origin, revision = commit, remarks = if (remark.isEmpty()) emptyList() else listOf(remark),
        )
    }

    /** Unpack the downloaded zip [archive] into `[staging]/x` and delete it; [staging] is removed when that fails. */
    private fun unzip(staging: File, archive: File): PluginArchive.Summary {
        val unpacked = File(staging, "x")
        return try {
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
    }

    // ------------------------------------------- [T-coding-m15-plugins] npm

    /** Ask [registry] about the package and pick the version [spec] means. One small request; nothing is downloaded. */
    private fun resolveNpm(spec: PluginNpm.Spec, registry: String): PluginNpm.Resolved {
        val json = fetchText(
            PluginNpm.metadataUrl(registry, spec.name), PluginNpm.MAX_METADATA_BYTES, PluginNpm.METADATA_ACCEPT,
            "No npm package named ${spec.name} was found on $registry.",
        )
        return PluginNpm.resolve(json, spec)
    }

    private fun registryFor(context: Context, registry: String): String =
        PluginNpm.registryOrDefault(registry.ifEmpty { prefs(context).settings().npmRegistry })

    /**
     * An npm package: `name`, `name@1.2.0`, `name@beta`, `name@^1.2`, `@scope/name[@…]`.
     * The registry is asked which version that is and where its tarball
     * is; the tarball is downloaded, checked against the registry's
     * checksum and unpacked in the app. The npm program is not involved:
     * no package script runs and the package's dependencies are not fetched.
     */
    fun prepareFromNpm(
        context: Context,
        input: String,
        registry: String = "",
        origin: Origin = NO_ORIGIN,
        sweep: Boolean = true,
        remark: String = "",
    ): Prepared {
        val spec = PluginNpm.parseSpec(input)
        val reg = registryFor(context, registry)
        val resolved = resolveNpm(spec, reg)
        val staging = newStaging(context, sweep)
        val archive = File(staging, "package.tgz")
        val unpacked = File(staging, "x")
        val remarks = ArrayList<String>()
        val summary = try {
            download(resolved.tarball, archive, "application/octet-stream, */*")
            val checked = PluginNpm.verify(archive, resolved.integrity, resolved.shasum)
            remarks.add("npm ${resolved.name}@${resolved.version}: the download matches the registry's $checked checksum.")
            archive.inputStream().use { PluginTar.extractTarGz(it, unpacked) }
        } catch (e: PluginException) {
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw PluginException("The package could not be downloaded: " + (e.message ?: e.javaClass.simpleName))
        } finally {
            archive.delete()
        }
        if (resolved.deprecated.isNotEmpty()) remarks.add("The publisher marked this version as deprecated: ${resolved.deprecated}")
        if (remark.isNotEmpty()) remarks.add(remark)
        return finishPrepare(
            context, staging, unpacked, "", spec.bareName, PluginSources.KIND_NPM, spec.name, summary,
            origin = origin, npmPackage = true, revision = resolved.version, wanted = spec.wanted,
            registry = if (reg == PluginNpm.DEFAULT_REGISTRY) "" else reg, remarks = remarks,
        )
    }

    /** A zip at an https link that need not end in `.zip`; [sha256] (hex), when given, must match the download. */
    fun prepareFromArchive(
        context: Context,
        url: String,
        sha256: String = "",
        origin: Origin = NO_ORIGIN,
        sweep: Boolean = true,
        remark: String = "",
    ): Prepared {
        val error = PluginSources.httpsUrlError(url)
        if (error != null) throw PluginException("That link is not usable: $error.")
        val staging = newStaging(context, sweep)
        val archive = File(staging, "download.zip")
        val remarks = ArrayList<String>()
        try {
            download(url, archive)
            if (sha256.isNotEmpty()) {
                if (!PluginArchive.sha256File(archive).equals(sha256, ignoreCase = true)) {
                    throw PluginException("The download does not match the SHA-256 the marketplace lists for it. Nothing was installed.")
                }
                remarks.add("The download matches the SHA-256 the marketplace lists.")
            }
        } catch (e: PluginException) {
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw PluginException("The download failed: " + (e.message ?: e.javaClass.simpleName))
        }
        val summary = unzip(staging, archive)
        if (remark.isNotEmpty()) remarks.add(remark)
        val name = stripZip(url.substringBefore('?').substringBefore('#').trimEnd('/'))
        return finishPrepare(
            context, staging, File(staging, "x"), "", name, PluginSources.KIND_ARCHIVE, url, summary,
            origin = origin, remarks = remarks,
        )
    }

    private fun prepareTarget(context: Context, target: PluginMarketplace.Target, origin: Origin, sweep: Boolean, remark: String): Prepared =
        when (target.kind) {
            PluginMarketplace.TARGET_NPM -> prepareFromNpm(context, target.input, target.registry, origin, sweep, remark)
            PluginMarketplace.TARGET_ARCHIVE -> prepareFromArchive(context, target.input, target.sha256, origin, sweep, remark)
            else -> prepareFromUrl(context, target.input, origin, sweep, remark)
        }

    // ---------------------------------- [T-coding-m15-plugins] marketplaces

    /**
     * Add the marketplace [input] names (`owner/repo[@ref]` or a link to a
     * marketplace.json), or refresh it when it is already there. Downloads
     * that one file and reads it; installs nothing.
     */
    fun addMarket(context: Context, input: String): PluginMarketStore.Market {
        val location = PluginMarketplace.parseLocation(input)
        var text: String? = null
        var lastError = "The marketplace file could not be downloaded."
        for (url in location.candidates) {
            try {
                text = fetchText(
                    url, PluginMarketplace.MAX_DOC_BYTES, "application/json, text/plain, */*",
                    "No marketplace file was found there (looked for .claude-plugin/marketplace.json). Is the repository public?",
                )
                break
            } catch (e: PluginException) {
                lastError = e.message ?: lastError
            } catch (e: Exception) {
                lastError = "The download failed: " + (e.message ?: e.javaClass.simpleName)
            }
        }
        val document = text ?: throw PluginException(lastError)
        val doc = PluginMarketplace.parse(document, location)
        val markets = marketStore(context)
        val id = markets.idFor(location.label, doc.name)
        val now = System.currentTimeMillis()
        val market = PluginMarketStore.Market(
            id = id,
            name = doc.name,
            description = doc.description,
            owner = doc.owner,
            source = location.label,
            entryCount = doc.entries.size,
            addedAt = markets.get(id)?.addedAt ?: now,
            refreshedAt = now,
        )
        markets.put(market, document)
        return market
    }

    /** Download marketplace [id]'s file again. */
    fun refreshMarket(context: Context, id: String): PluginMarketStore.Market {
        val market = marketStore(context).get(id) ?: throw PluginException("That marketplace is no longer in the list.")
        return addMarket(context, market.source)
    }

    /** Forget marketplace [id]. Plugins installed from it stay installed and keep their own source for updates. */
    fun removeMarket(context: Context, id: String) {
        marketStore(context).remove(id)
    }

    /** The stored list of marketplace [id], read from disk (no network); null when it is gone or unreadable. */
    fun marketDoc(context: Context, id: String): PluginMarketplace.Doc? {
        val markets = marketStore(context)
        val market = markets.get(id) ?: return null
        val text = markets.document(id) ?: return null
        return try {
            PluginMarketplace.parse(text, PluginMarketplace.parseLocation(market.source))
        } catch (_: Exception) {
            null
        }
    }

    /** Fetch and read the entry [entryName] of marketplace [marketId], ready to be shown and confirmed. */
    fun prepareFromMarket(context: Context, marketId: String, entryName: String): Prepared {
        val doc = marketDoc(context, marketId) ?: throw PluginException("That marketplace's list could not be read. Refresh it.")
        val entry = doc.entries.firstOrNull { it.name == entryName }
            ?: throw PluginException("\"$entryName\" is no longer listed in that marketplace.")
        val target = entry.target ?: throw PluginException(entry.problem)
        return prepareTarget(context, target, Origin(marketId, entry.name, entry.manifest, entry.name), true, "")
    }

    /**
     * Fetch [url] into [target], at most [PluginArchive.MAX_ARCHIVE_BYTES].
     * Goes through the app's existing request helper, so it follows
     * Settings > Network like skill downloads do. No credentials are sent.
     */
    private fun download(url: String, target: File, accept: String = "application/zip, application/octet-stream, */*") {
        NetworkUrlRequest.open(
            NetworkHttp.DEFAULT_TAG, url,
            headers = mapOf("Accept" to accept),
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

    /**
     * [T-coding-m15-plugins] Fetch a small text document (a registry's
     * package document, a marketplace file), at most [maxBytes]. Same
     * request helper as [download]; no credentials are sent.
     */
    private fun fetchText(url: String, maxBytes: Long, accept: String, notFound: String): String {
        NetworkUrlRequest.open(
            NetworkHttp.DEFAULT_TAG, url,
            headers = mapOf("Accept" to accept),
            connectTimeoutMs = 15_000, readTimeoutMs = 30_000,
        ).use { response ->
            if (response.code == 404) throw PluginException(notFound)
            if (response.code == 401 || response.code == 403) throw PluginException("The server refused the request (${response.code}).")
            if (response.code == 429) throw PluginException("The server is asking to slow down (429). Try again later.")
            if (response.code != 200) throw PluginException("The server answered ${response.code}.")
            if (response.contentLength > maxBytes) throw PluginException("The server's answer is too big.")
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            response.body().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) throw PluginException("The server's answer is too big.")
                    out.write(buffer, 0, n)
                }
            }
            return String(out.toByteArray(), Charsets.UTF_8)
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
            sourceRevision = prepared.sourceRevision,
            sourceWanted = prepared.sourceWanted,
            sourceRegistry = prepared.sourceRegistry,
            marketId = prepared.marketId,
            marketEntry = prepared.marketEntry,
        )
        pluginStore.put(record)
        try {
            prefs(context).putUpdate(PluginUpdates.State(m.id, PluginUpdates.CURRENT, checkedAt = now))
        } catch (_: Exception) {
        }
        return resync(context, m.id) ?: Pair(record, emptyList())
    }

    private fun installedContents(context: Context, id: String): PluginBundle.Contents? = contents(context, id)

    /** What the installed plugin [id] holds, read from its stored files; null when they are unreadable. */
    fun contents(context: Context, id: String): PluginBundle.Contents? {
        val pluginStore = store(context)
        val record = pluginStore.get(id) ?: return null
        val bundle = pluginStore.bundleDir(id)
        if (!bundle.isDirectory) return null
        return try {
            PluginBundle.read(bundle, record.name, record.sourceKind == PluginSources.KIND_NPM)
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
     * [KIND_MCP], [KIND_HOOKS], [KIND_AGENTS] or [KIND_LSP]. Allowing records the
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
                KIND_LSP -> r.copy(lspAllowed = if (on && current != null) current.lspFingerprint() else "")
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
        try {
            prefs(context).clearUpdate(id)
        } catch (_: Exception) {
        }
        invalidate()
        return outcome.problems
    }

    // --------------------------------------- [T-coding-m15-plugins] updates

    private class UpdateTarget(val target: PluginMarketplace.Target, val origin: Origin, val note: String)

    /**
     * Where an update of [record] comes from. A plugin installed from a
     * marketplace follows what its entry there says NOW (the list is
     * refreshed first when [refresh]); otherwise, or when the entry is
     * gone, the plugin's own recorded source is used. Null for a plugin
     * that has no network source (a picked zip, a sandbox folder).
     */
    private fun updateTarget(context: Context, record: PluginStore.Record, refresh: Boolean): UpdateTarget? {
        val own: PluginMarketplace.Target? = when (record.sourceKind) {
            PluginSources.KIND_URL ->
                PluginMarketplace.Target(PluginMarketplace.TARGET_REPO, PluginSources.updateInput(record.sourceLabel, record.sourceSubdir))
            PluginSources.KIND_NPM -> PluginMarketplace.Target(
                PluginMarketplace.TARGET_NPM,
                record.sourceLabel + (if (record.sourceWanted.isEmpty()) "" else "@" + record.sourceWanted),
                registry = record.sourceRegistry,
            )
            PluginSources.KIND_ARCHIVE -> PluginMarketplace.Target(PluginMarketplace.TARGET_ARCHIVE, record.sourceLabel)
            else -> null
        }
        if (record.marketId.isEmpty()) return if (own == null) null else UpdateTarget(own, NO_ORIGIN, "")
        if (marketStore(context).get(record.marketId) == null) {
            // The marketplace was removed from the list: the plugin's own source still works.
            return if (own == null) null else UpdateTarget(own, Origin(record.marketId, record.marketEntry, "", record.name), "")
        }
        var note = ""
        if (refresh) {
            try {
                refreshMarket(context, record.marketId)
            } catch (e: Exception) {
                note = "Its marketplace could not be refreshed, so the stored list was used."
            }
        }
        val entry = marketDoc(context, record.marketId)?.entries?.firstOrNull { it.name == record.marketEntry }
        val target = entry?.target
        if (entry != null && target != null) {
            return UpdateTarget(target, Origin(record.marketId, entry.name, entry.manifest, entry.name), note)
        }
        if (own == null) return null
        return UpdateTarget(
            own, Origin(record.marketId, record.marketEntry, "", record.name),
            "It is no longer listed in its marketplace, so its last known source was used.",
        )
    }

    /**
     * True when one small request (or none) proves [record] is what
     * [target] offers right now: the npm registry still resolves to the
     * installed version, or the repository branch is still at the commit
     * that was installed. False means "not proven" — fetch and compare.
     */
    private fun provenCurrent(context: Context, record: PluginStore.Record, target: PluginMarketplace.Target): Boolean {
        if (record.sourceRevision.isEmpty()) return false
        if (target.kind == PluginMarketplace.TARGET_NPM) {
            if (record.sourceKind != PluginSources.KIND_NPM) return false
            val spec = PluginNpm.parseSpec(target.input)
            if (spec.name != record.sourceLabel) return false
            return resolveNpm(spec, registryFor(context, target.registry)).version == record.sourceRevision
        }
        if (target.kind == PluginMarketplace.TARGET_REPO) {
            if (record.sourceKind != PluginSources.KIND_URL) return false
            val remote = PluginSources.parse(target.input)
            if (remote.label != record.sourceLabel || remote.subdir != record.sourceSubdir) return false
            if (target.pinned.isNotEmpty()) return target.pinned == record.sourceRevision
            val github = PluginSources.githubRepoOf(remote.label) ?: return false
            return try {
                val answer = fetchText(
                    PluginSources.githubCommitUrl(github.first, github.second), 4096L, "application/vnd.github.sha", "Not found.",
                )
                PluginUpdates.commitOrEmpty(answer) == record.sourceRevision
            } catch (_: Exception) {
                // Rate-limited or unreachable: not proven, the caller compares the real files instead.
                false
            }
        }
        return false
    }

    private fun sameIdOrThrow(record: PluginStore.Record, prepared: Prepared) {
        if (prepared.contents.manifest.id != record.id) {
            discard(prepared)
            throw PluginException("That source now holds a different plugin (\"${prepared.contents.manifest.id}\"). Nothing was changed.")
        }
    }

    /**
     * Fetch the plugin's source again and read it, ready to be shown and
     * confirmed. Nothing is installed here. A plugin from a picked zip has
     * nothing to fetch.
     */
    fun prepareUpdate(context: Context, record: PluginStore.Record, sweep: Boolean = true): Prepared {
        val prepared = if (record.sourceKind == PluginSources.KIND_FOLDER) {
            prepareFromFolder(context, record.sourceLabel, sweep)
        } else {
            val from = updateTarget(context, record, true) ?: throw PluginException(PluginUpdates.NO_SOURCE_TEXT)
            prepareTarget(context, from.target, from.origin, sweep, from.note)
        }
        sameIdOrThrow(record, prepared)
        return prepared
    }

    private fun checkOne(context: Context, record: PluginStore.Record, now: Long): PluginUpdates.State {
        if (!PluginUpdates.hasSource(record.sourceKind)) {
            return PluginUpdates.State(record.id, PluginUpdates.NO_SOURCE, detail = PluginUpdates.NO_SOURCE_TEXT, checkedAt = now)
        }
        var note = ""
        if (record.sourceKind != PluginSources.KIND_FOLDER) {
            val from = updateTarget(context, record, true)
                ?: return PluginUpdates.State(record.id, PluginUpdates.NO_SOURCE, detail = PluginUpdates.NO_SOURCE_TEXT, checkedAt = now)
            note = from.note
            if (provenCurrent(context, record, from.target)) {
                return PluginUpdates.State(record.id, PluginUpdates.CURRENT, detail = note, checkedAt = now)
            }
            // An npm package whose registry version moved: say so without downloading it.
            if (from.target.kind == PluginMarketplace.TARGET_NPM && record.sourceKind == PluginSources.KIND_NPM && record.sourceRevision.isNotEmpty()) {
                val spec = PluginNpm.parseSpec(from.target.input)
                if (spec.name == record.sourceLabel) {
                    val next = resolveNpm(spec, registryFor(context, from.target.registry)).version
                    return PluginUpdates.State(
                        record.id, PluginUpdates.AVAILABLE,
                        change = PluginRules.versionChange(record.sourceRevision, next, true), detail = note, checkedAt = now,
                    )
                }
            }
        }
        // Compare the real files: fetch into a scratch folder, read, throw away. Nothing is installed.
        val prepared = prepareUpdate(context, record, sweep = false)
        try {
            if (prepared.isNoChange) {
                if (prepared.sourceRevision.isNotEmpty() && prepared.sourceRevision != record.sourceRevision) {
                    // Same files at a newer commit: remember the commit so the next check is one small request.
                    store(context).update(record.id) { it.copy(sourceRevision = prepared.sourceRevision) }
                }
                return PluginUpdates.State(record.id, PluginUpdates.CURRENT, detail = note, checkedAt = now)
            }
            return PluginUpdates.State(record.id, PluginUpdates.AVAILABLE, change = prepared.change, detail = note, checkedAt = now)
        } finally {
            discard(prepared)
        }
    }

    /**
     * Look whether plugin [id] has an update. Network (and scratch files)
     * only: nothing is installed or switched. The result is also kept for
     * the list ([PluginPrefs.updates]).
     */
    fun checkUpdate(context: Context, id: String): PluginUpdates.State {
        val now = System.currentTimeMillis()
        val record = store(context).get(id)
            ?: return PluginUpdates.State(id, PluginUpdates.FAILED, detail = "The plugin is no longer installed.", checkedAt = now)
        val state = try {
            checkOne(context, record, now)
        } catch (e: PluginException) {
            PluginUpdates.State(id, PluginUpdates.FAILED, detail = e.message ?: "Something went wrong.", checkedAt = now)
        } catch (e: Throwable) {
            PluginUpdates.State(id, PluginUpdates.FAILED, detail = e.message ?: e.javaClass.simpleName, checkedAt = now)
        }
        try {
            prefs(context).putUpdate(state)
        } catch (_: Exception) {
        }
        return state
    }

    /** [checkUpdate] for every installed plugin, one after the other. */
    fun checkAll(context: Context): List<PluginUpdates.State> {
        val pluginStore = store(context)
        pluginStore.sweepStaging()
        val out = ArrayList<PluginUpdates.State>()
        for (record in pluginStore.list()) out.add(checkUpdate(context, record.id))
        return out
    }

    /** What "Update all" fetched: the plugins that would change, and what could not be fetched. */
    class Batch(val ready: List<Prepared>, val upToDate: Int, val skipped: Int, val problems: List<String>)

    /**
     * Fetch every plugin that has an update source and read the ones that
     * changed, ready to be shown together and confirmed. Nothing is
     * installed here; the caller installs each of [Batch.ready] after the
     * user's yes, or discards them.
     */
    fun prepareUpdateAll(context: Context): Batch {
        val pluginStore = store(context)
        pluginStore.sweepStaging()
        val ready = ArrayList<Prepared>()
        val problems = ArrayList<String>()
        var upToDate = 0
        var skipped = 0
        val now = System.currentTimeMillis()
        for (record in pluginStore.list()) {
            if (!PluginUpdates.hasSource(record.sourceKind)) {
                skipped++
                continue
            }
            try {
                if (record.sourceKind != PluginSources.KIND_FOLDER) {
                    val from = updateTarget(context, record, true)
                    if (from == null) {
                        skipped++
                        continue
                    }
                    if (provenCurrent(context, record, from.target)) {
                        upToDate++
                        prefs(context).putUpdate(PluginUpdates.State(record.id, PluginUpdates.CURRENT, checkedAt = now))
                        continue
                    }
                }
                val prepared = prepareUpdate(context, record, sweep = false)
                if (prepared.isNoChange) {
                    discard(prepared)
                    upToDate++
                    prefs(context).putUpdate(PluginUpdates.State(record.id, PluginUpdates.CURRENT, checkedAt = now))
                } else {
                    ready.add(prepared)
                }
            } catch (e: PluginException) {
                problems.add(record.name + ": " + (e.message ?: "Something went wrong."))
            } catch (e: Throwable) {
                problems.add(record.name + ": " + (e.message ?: e.javaClass.simpleName))
            }
        }
        return Batch(ready, upToDate, skipped, problems)
    }

    /**
     * The optional check on opening the Plugins screen: only when the user
     * switched it on, at most once a day, and it only checks. Null when
     * nothing was checked.
     */
    fun autoCheckIfDue(context: Context): List<PluginUpdates.State>? {
        val p = prefs(context)
        val settings = p.settings()
        val now = System.currentTimeMillis()
        if (!PluginPrefs.autoCheckDue(settings, now)) return null
        p.saveSettings(settings.copy(lastAutoCheck = now))
        return checkAll(context)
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
                    PluginBundle.read(bundle, record.name, record.sourceKind == PluginSources.KIND_NPM)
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

    /**
     * [batch3-lsp] Language servers from enabled plugins whose LSP list the
     * user allowed exactly as it stands (fingerprint match), with the plugin
     * folder placeholders expanded to the sandbox copy. Blocking (reads the
     * registry and manifests): call off the main thread.
     */
    fun lspServers(context: Context): List<com.openminis.app.agent.LspServers.Server> {
        val out = ArrayList<com.openminis.app.agent.LspServers.Server>()
        try {
            val pluginStore = store(context)
            for (record in pluginStore.list()) {
                if (!record.enabled || record.lspAllowed.isEmpty()) continue
                val bundle = pluginStore.bundleDir(record.id)
                val contents = try {
                    PluginBundle.read(bundle, record.name, record.sourceKind == PluginSources.KIND_NPM)
                } catch (_: Exception) {
                    null
                } ?: continue
                if (contents.lsp.isEmpty() || record.lspAllowed != contents.lspFingerprint()) continue
                val root = PluginActivator.sandboxRoot(record.id)
                for (item in contents.lsp) {
                    out.add(
                        com.openminis.app.agent.LspServers.Server(
                            name = item.name,
                            command = PluginBundle.expandRoot(item.command, root),
                            args = item.args.map { PluginBundle.expandRoot(it, root) },
                            env = item.env.mapValues { PluginBundle.expandRoot(it.value, root) },
                            extensions = item.extensions,
                            languageIds = item.languageIds,
                            source = "plugin:" + record.id,
                        ),
                    )
                    if (out.size >= com.openminis.app.agent.LspServers.MAX_SERVERS) return out
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "plugin lsp servers failed: ${e.message}")
        }
        return out
    }
}
