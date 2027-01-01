package com.openminis.app.agent.ssh

import org.json.JSONArray
import org.json.JSONObject

/**
 * Import/export of SSH host definitions, ported from dsh-ssh 0.4.0 and
 * hardened after the 49171 audit (S-C3, S-C4, S-T7).
 *
 * Two sources, one shape ([Entry]):
 *  - an OpenSSH client config (`~/.ssh/config` text the user pastes — a
 *    phone has no such file to scan): Host/HostName/Port/User/IdentityFile/
 *    ProxyJump are read. Anything that would change WHERE or HOW a
 *    connection goes is never silently dropped: a host with ProxyCommand
 *    is skipped with a warning (it must not become a direct connection),
 *    Match blocks and Include lines warn that their options were not
 *    imported, `Host *` / global defaults fill missing fields with a
 *    warning, duplicate Host blocks merge first-value-wins like OpenSSH,
 *    an invalid Port skips the host instead of silently becoming 22, and
 *    `ProxyJump none` means no jump. IdentityFile is a path on some other
 *    machine: only its file NAME is kept, as a hint for picking the
 *    matching Git vault key. No secret material is ever read.
 *  - this app's own export JSON, which contains no secret either (a
 *    password never leaves the encrypted store; a key is referenced by
 *    vault id). A jump host that no longer exists is exported as missing,
 *    never as a direct connection.
 *
 * [planImport] merges by name (exact, case/whitespace-normalized): an
 * existing host keeps its id and its stored secret, and the plan carries
 * a per-host diff (endpoint/user/login/jump, old → new) for the preview,
 * including a warning when a kept credential will now be sent to a
 * different endpoint. A ProxyJump reference resolves by exact name/id/
 * endpoint only, against hosts that will actually be saved; a host whose
 * jump host cannot be resolved (or is itself skipped) is SKIPPED with a
 * warning rather than imported as a direct connection it is not. A
 * multi-hop `ProxyJump a,b` is rebuilt as a chain through each hop's own
 * jump host when every hop resolves and intermediate hops are part of the
 * import; otherwise the host is skipped rather than shortened.
 *
 * Pure and unit-tested. No regex with literal braces (ICU).
 */
object SshConfigImport {

    /** Largest paste accepted (S-N5): a real ~/.ssh/config is far smaller. */
    const val MAX_IMPORT_CHARS = 256 * 1024

    /** Most host entries read from one paste (the profile cap is 30). */
    const val MAX_IMPORT_ENTRIES = 128

    /** Lines of changes/warnings the preview renders before "and N more". */
    const val MAX_PREVIEW_LINES = 20

    /**
     * [text] capped at the import limit, for the paste field itself:
     * an oversized paste is truncated before it ever enters UI state,
     * instead of sitting whole in Compose memory behind a disabled
     * Preview button (audit 49182 T-5). The dialog says so when the
     * field is at the cap.
     */
    fun capImportText(text: String): String =
        if (text.length <= MAX_IMPORT_CHARS) text else text.substring(0, MAX_IMPORT_CHARS)

    /** Why [text] cannot be imported at all, or null when it fits. */
    fun importSizeError(text: String): String? =
        if (text.length > MAX_IMPORT_CHARS) {
            "The pasted text is ${text.length / 1024} KB, over the " +
                "${MAX_IMPORT_CHARS / 1024} KB import limit. Paste only the Host " +
                "entries you need."
        } else {
            null
        }

    /** [lines] capped for rendering, plus how many were left out. */
    fun previewLines(lines: List<String>, cap: Int = MAX_PREVIEW_LINES): Pair<List<String>, Int> =
        if (lines.size <= cap) lines to 0 else lines.take(cap) to (lines.size - cap)

    /** One importable host definition, from either source. */
    data class Entry(
        val name: String,
        val host: String,
        val port: Int = 22,
        val user: String = "",
        /** AUTH_KEY / AUTH_PASSWORD when the source said; empty = unknown. */
        val auth: String = "",
        val vaultKeyId: String = "",
        val defaultDir: String = "",
        /** Jump-host reference as written (name, id or user@host:port). */
        val jumpRef: String = "",
        /** Base name of an IdentityFile, as a hint only. */
        val identityFileName: String = "",
        /** The source said something about jumping (incl. `ProxyJump none`). */
        val jumpSpecified: Boolean = false,
        /** Why this entry must be skipped, or empty when it may import. */
        val skipReason: String = "",
        /** Multi-hop / missing-jump information to keep on the profile. */
        val jumpNote: String = "",
    )

    /** Entries plus everything the parser had to warn about. */
    data class Parsed(val entries: List<Entry>, val warnings: List<String>)

    data class Plan(
        /** Profiles to save (creates and updates), jump links resolved. */
        val saves: List<SshHostProfile>,
        val created: Int,
        val updated: Int,
        val warnings: List<String>,
        /** Per-host diff lines for the preview (endpoint/user/login/jump). */
        val changes: List<String> = emptyList(),
    )

    // ------------------------------------------------------------ ssh_config

    /** Mutable builder so first-value-wins and defaults can be told apart. */
    private class Builder(val name: String) {
        var host: String? = null
        var port: Int? = null
        var user: String? = null
        var identityFileName: String? = null
        var jumpRef: String? = null
        var skipReason: String = ""

        fun applyDefaults(d: Builder) {
            if (user == null) user = d.user
            if (port == null) port = d.port
            if (identityFileName == null) identityFileName = d.identityFileName
            if (jumpRef == null) jumpRef = d.jumpRef
        }

        fun toEntry(): Entry = Entry(
            name = name,
            host = host ?: name,
            port = port ?: 22,
            user = user ?: "",
            jumpRef = jumpRef?.takeUnless { it.equals("none", ignoreCase = true) } ?: "",
            jumpSpecified = jumpRef != null,
            identityFileName = identityFileName ?: "",
            skipReason = skipReason,
        )
    }

    fun parseSshConfig(text: String): List<Entry> = parseSshConfigDetailed(text).entries

    fun parseSshConfigDetailed(text: String): Parsed {
        val warnings = ArrayList<String>()
        val builders = LinkedHashMap<String, Builder>() // normalized name -> builder
        val order = ArrayList<String>()
        val defaults = Builder("*")
        var defaultsUsed = false
        var current: Builder? = null
        var inMatch = false
        var seen = HashSet<String>()

        fun warnOnce(message: String) {
            if (message !in warnings) warnings.add(message)
        }

        for (rawLine in text.lines()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val splitAt = line.indexOfFirst { it.isWhitespace() || it == '=' }
            if (splitAt <= 0) continue
            val keyword = line.substring(0, splitAt).lowercase()
            val value = line.substring(splitAt + 1).trim().trimStart('=').trim()
            if (value.isEmpty()) continue
            when (keyword) {
                "include" -> warnOnce(
                    "Include \"$value\" was not followed: hosts defined in included files are not imported. " +
                        "Paste their contents as well if you need them.",
                )
                "host" -> {
                    inMatch = false
                    seen = HashSet()
                    val patterns = value.split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val usable = patterns.filter { p -> p.none { it == '*' || it == '?' || it == '!' } }
                    val wildcard = patterns.filter { it !in usable }
                    if (usable.isEmpty()) {
                        // `Host *` (or only wildcards): defaults for the rest.
                        current = defaults
                        if (patterns.any { it != "*" }) {
                            warnOnce(
                                "Wildcard Host pattern(s) ${wildcard.joinToString(", ")} were skipped: " +
                                    "only concrete host names are imported.",
                            )
                        }
                        continue
                    }
                    if (wildcard.isNotEmpty()) {
                        warnOnce(
                            "Host \"${usable[0]}\": wildcard/negated pattern(s) ${wildcard.joinToString(", ")} " +
                                "were ignored; the host is imported under its concrete name only.",
                        )
                    }
                    if (usable.size > 1) {
                        warnOnce(
                            "Host line lists several names (${usable.joinToString(", ")}): only \"${usable[0]}\" " +
                                "is imported; the other names are aliases of the same host in OpenSSH.",
                        )
                    }
                    val key = SshHostResolver.normalizeRef(usable[0])
                    val existing = builders[key]
                    if (existing != null) {
                        warnOnce(
                            "Duplicate Host \"${usable[0]}\": merged with the first block, first value wins " +
                                "per option, as in OpenSSH.",
                        )
                        current = existing
                        // Options already set in the first block count as seen.
                        seen = HashSet()
                        if (existing.host != null) seen.add("hostname")
                        if (existing.port != null) seen.add("port")
                        if (existing.user != null) seen.add("user")
                        if (existing.identityFileName != null) seen.add("identityfile")
                        if (existing.jumpRef != null) seen.add("proxyjump")
                    } else if (builders.size >= MAX_IMPORT_ENTRIES) {
                        warnOnce(
                            "More than $MAX_IMPORT_ENTRIES hosts in the paste: only the first " +
                                "$MAX_IMPORT_ENTRIES are read. Import the rest in a second paste.",
                        )
                        // Swallow this block's options without registering it.
                        current = Builder(usable[0])
                    } else {
                        val builder = Builder(usable[0])
                        builders[key] = builder
                        order.add(key)
                        current = builder
                    }
                }
                "match" -> {
                    current = null
                    inMatch = true
                    warnOnce(
                        "A Match block (\"Match $value\") was not imported: options that only apply under " +
                            "those conditions are missing here, so a host that relied on them may connect " +
                            "differently. Check the imported hosts before use.",
                    )
                }
                else -> {
                    if (inMatch) {
                        if (keyword == "proxycommand" || keyword == "proxyjump") {
                            warnOnce(
                                "A Match block sets ${keyword.replaceFirstChar { it.uppercase() }}: hosts it " +
                                    "applied to are imported WITHOUT that routing and must not be used until " +
                                    "you check them.",
                            )
                        }
                        continue
                    }
                    val c = current ?: defaults
                    if (c === defaults) defaultsUsed = true
                    if (!seen.add(keyword)) continue // first value wins (OpenSSH)
                    when (keyword) {
                        "hostname" -> {
                            if (c === defaults) {
                                warnOnce("A default HostName (Host * / global) was ignored: each host keeps its own address.")
                            } else {
                                c.host = value.split(Regex("\\s+"))[0]
                            }
                        }
                        "port" -> {
                            val port = value.split(Regex("\\s+"))[0].toIntOrNull()
                            if (port == null || port !in 1..65535) {
                                if (c === defaults) {
                                    warnOnce("Default Port \"$value\" is not a valid port and was ignored.")
                                } else if (c.skipReason.isEmpty()) {
                                    c.skipReason = "Port \"$value\" is not a valid port (1-65535)"
                                }
                            } else {
                                c.port = port
                            }
                        }
                        "user" -> c.user = value.split(Regex("\\s+"))[0]
                        "identityfile" -> c.identityFileName =
                            value.trim('"').substringAfterLast('/').substringAfterLast('\\')
                        "proxyjump" -> c.jumpRef = value
                        "proxycommand" -> {
                            if (c === defaults) {
                                warnOnce(
                                    "A default ProxyCommand was found: hosts that relied on it would connect " +
                                        "directly here, so check every imported host before use.",
                                )
                            } else if (c.skipReason.isEmpty()) {
                                c.skipReason =
                                    "it uses ProxyCommand, which this app cannot run; importing it as a " +
                                        "direct connection would reach the wrong machine"
                            }
                        }
                        "localforward", "remoteforward", "dynamicforward", "forwardagent",
                        "permitlocalcommand", "localcommand" -> warnOnce(
                            "Option ${keyword.replaceFirstChar { it.uppercase() }} was not imported: " +
                                "forwarding/agent settings from the config do not carry over.",
                        )
                        else -> Unit // cosmetic options (ServerAliveInterval etc.) need no warning
                    }
                }
            }
        }
        val entries = order.map { key ->
            val builder = builders.getValue(key)
            builder.applyDefaults(defaults)
            builder.toEntry()
        }
        if (defaultsUsed && entries.isNotEmpty()) {
            warnings.add(
                0,
                "Default options (Host * / global) filled in missing User/Port/IdentityFile/ProxyJump " +
                    "values on imported hosts; check the preview diff for each host.",
            )
        }
        return Parsed(entries, warnings)
    }

    // ---------------------------------------------------------------- export

    const val EXPORT_FORMAT = "openminis-ssh-hosts"

    /** Portable host definitions. No password, no key material, ever. */
    fun exportJson(hosts: List<SshHostProfile>): String {
        val byId = hosts.associateBy { it.id }
        val arr = JSONArray()
        for (p in hosts) {
            val jump = byId[p.jumpHostId]
            arr.put(
                JSONObject()
                    .put("name", p.name)
                    .put("host", p.host)
                    .put("port", p.port)
                    .put("user", p.user)
                    .put("auth", p.auth)
                    .put("vaultKeyId", if (p.auth == SshHostProfile.AUTH_KEY) p.vaultKeyId else "")
                    .put("defaultDir", p.defaultDir)
                    .put("jumpHost", jump?.name ?: "")
                    // An orphan jump is exported as missing, never as direct.
                    .put("jumpMissing", p.jumpHostId.isNotEmpty() && jump == null)
                    .put("jumpNote", p.jumpNote),
            )
        }
        return JSONObject()
            .put("format", EXPORT_FORMAT)
            .put("version", 1)
            .put("hosts", arr)
            .toString(2)
    }

    /** Names of hosts whose jump host is missing (export warning, S-T7). */
    fun orphanJumpNames(hosts: List<SshHostProfile>): List<String> {
        val ids = hosts.map { it.id }.toSet()
        return hosts.filter { it.jumpHostId.isNotEmpty() && it.jumpHostId !in ids }.map { it.name }
    }

    /** Entries from an export JSON text (the wrapped form or a bare array), or null. */
    fun parseExportJson(text: String): List<Entry>? = parseExportJsonDetailed(text)?.entries

    fun parseExportJsonDetailed(text: String): Parsed? {
        val trimmed = text.trim()
        val arr = try {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("hosts") ?: return null
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> return null
            }
        } catch (_: Exception) {
            return null
        }
        val out = ArrayList<Entry>()
        val warnings = ArrayList<String>()
        if (arr.length() > MAX_IMPORT_ENTRIES) {
            warnings.add(
                "More than $MAX_IMPORT_ENTRIES hosts in the paste: only the first " +
                    "$MAX_IMPORT_ENTRIES are read. Import the rest in a second paste.",
            )
        }
        for (i in 0 until minOf(arr.length(), MAX_IMPORT_ENTRIES)) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "")
            val jumpMissing = o.optBoolean("jumpMissing", false)
            val port = if (o.has("port")) o.optInt("port", -1) else 22
            out.add(
                Entry(
                    name = name,
                    host = SshProfileRules.normalizeHost(o.optString("host", "")),
                    port = port,
                    user = o.optString("user", ""),
                    auth = o.optString("auth", ""),
                    vaultKeyId = o.optString("vaultKeyId", ""),
                    defaultDir = o.optString("defaultDir", ""),
                    jumpRef = o.optString("jumpHost", ""),
                    jumpSpecified = true,
                    skipReason = when {
                        jumpMissing ->
                            "its jump host was missing in the export; importing it as a direct " +
                                "connection would reach the wrong machine"
                        port !in 1..65535 -> "Port \"$port\" is not a valid port (1-65535)"
                        else -> ""
                    },
                    jumpNote = SshProfileRules.cleanDisplayText(o.optString("jumpNote", "")).take(300),
                ),
            )
            if (jumpMissing) {
                warnings.add("\"$name\" skipped: its jump host was missing in the export (see above).")
            }
        }
        return Parsed(out, warnings)
    }

    /** Pasted text of either kind: JSON when it looks like JSON, else ssh_config. */
    fun parseAny(text: String): List<Entry> = parseAnyDetailed(text).entries

    fun parseAnyDetailed(text: String): Parsed {
        val trimmed = text.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            parseExportJsonDetailed(trimmed)?.let { return it }
        }
        return parseSshConfigDetailed(text)
    }

    // ----------------------------------------------------------------- merge

    private fun endpointText(user: String, host: String, port: Int): String =
        if (port == 22) "$user@$host" else "$user@$host:$port"

    private fun loginText(auth: String): String = when (auth) {
        SshHostProfile.AUTH_KEY -> "SSH key"
        SshHostProfile.AUTH_PASTED_KEY -> "pasted private key"
        else -> "password"
    }

    /**
     * Merge [entries] into [existing]. [vaultKeyIds] are the Git vault SSH
     * keys this phone actually has; [newId] mints profile ids. Nothing is
     * saved here — the caller saves [Plan.saves] and shows the diff and
     * warnings first. [parseWarnings] from the parser ride along.
     */
    fun planImport(
        existing: List<SshHostProfile>,
        entries: List<Entry>,
        vaultKeyIds: Set<String>,
        newId: () -> String,
        parseWarnings: List<String> = emptyList(),
    ): Plan {
        val warnings = ArrayList(parseWarnings)
        val changes = ArrayList<String>()
        val byName = LinkedHashMap<String, SshHostProfile>()
        for (p in existing) byName[SshHostResolver.normalizeRef(p.name)] = p
        val staged = LinkedHashMap<String, SshHostProfile>() // id -> profile
        val jumpRefs = LinkedHashMap<String, String>() // profile id -> reference
        val priors = HashMap<String, SshHostProfile?>() // profile id -> prior
        var created = 0
        var updated = 0

        for (entry in entries) {
            val name = entry.name.trim()
            if (entry.skipReason.isNotEmpty()) {
                warnings.add("\"$name\" skipped: ${entry.skipReason}.")
                continue
            }
            val host = SshProfileRules.normalizeHost(entry.host)
            val prior = byName[SshHostResolver.normalizeRef(name)]
            if (prior != null && staged.containsKey(prior.id)) {
                warnings.add("\"$name\" appears more than once in the import; only the first entry is used.")
                continue
            }
            val user = entry.user.trim().ifEmpty { prior?.user ?: "" }
            if (user.isEmpty()) {
                warnings.add("\"$name\" skipped: no user name in the import. Add it by hand in Settings.")
                continue
            }
            // Auth: keep an existing host's login; for a new host, carry a
            // vault key only when this phone has it, else downgrade to an
            // empty password login the user finishes in Settings.
            var auth = prior?.auth ?: SshHostProfile.AUTH_PASSWORD
            var vaultKeyId = prior?.vaultKeyId ?: ""
            if (prior == null) {
                when {
                    entry.auth == SshHostProfile.AUTH_KEY && entry.vaultKeyId in vaultKeyIds -> {
                        auth = SshHostProfile.AUTH_KEY
                        vaultKeyId = entry.vaultKeyId
                    }
                    entry.auth == SshHostProfile.AUTH_KEY -> warnings.add(
                        "\"$name\" imported without its key (not in this phone's Git vault): " +
                            "choose a key, paste a private key or set a password in Settings > SSH before connecting.",
                    )
                    entry.auth == SshHostProfile.AUTH_PASTED_KEY -> {
                        // The export never carries key material: keep the
                        // pasted-key login shape, the user pastes the key
                        // itself on this phone before connecting.
                        auth = SshHostProfile.AUTH_PASTED_KEY
                        warnings.add(
                            "\"$name\" used a pasted private key, which exports never carry: " +
                                "paste the key for this host in Settings > SSH before connecting.",
                        )
                    }
                    entry.identityFileName.isNotEmpty() -> warnings.add(
                        "\"$name\" used key file ${entry.identityFileName} in the config, which is not " +
                            "imported: paste that private key directly for this host in Settings > SSH, " +
                            "or add it to the Git vault and select it, before connecting.",
                    )
                    else -> warnings.add(
                        "\"$name\" imported without a login secret: set a password or choose a key in Settings before connecting.",
                    )
                }
            } else if (entry.auth.isNotEmpty() && entry.auth != prior.auth) {
                warnings.add(
                    "\"$name\": the import says ${loginText(entry.auth)} login but the saved " +
                        "${loginText(prior.auth)} login is kept. Change it in Settings if that is wrong.",
                )
            }
            val jumpNote = entry.jumpNote.ifEmpty {
                if (entry.jumpSpecified) "" else prior?.jumpNote ?: ""
            }
            if (prior != null && !entry.jumpSpecified && prior.jumpHostId.isNotEmpty()) {
                val keptName = existing.firstOrNull { it.id == prior.jumpHostId }?.name
                warnings.add(
                    "\"$name\": the import does not mention ProxyJump, so its saved jump host " +
                        (keptName?.let { "\"$it\" " } ?: "") +
                        "is kept — it will not connect directly. Add \"ProxyJump none\" to the " +
                        "import, or clear the jump host in Settings, to remove it.",
                )
            }
            val profile = SshHostProfile(
                id = prior?.id ?: newId(),
                name = prior?.name ?: name,
                host = host,
                port = entry.port,
                user = user,
                auth = auth,
                vaultKeyId = vaultKeyId,
                defaultDir = SshProfileRules.normalizeDir(entry.defaultDir.ifEmpty { prior?.defaultDir ?: "" }),
                // A source that said nothing about jumping (partial config)
                // keeps the saved jump; a source that specified it —
                // including `ProxyJump none` / an empty export field —
                // replaces it, and the diff below says so.
                jumpHostId = if (entry.jumpSpecified) "" else prior?.jumpHostId ?: "",
                jumpNote = jumpNote,
            )
            val problems = SshProfileRules.errors(profile)
            if (problems.isNotEmpty()) {
                warnings.add("\"$name\" skipped: ${problems.first()}")
                continue
            }
            if (prior == null && existing.size + created >= SshProfileRules.MAX_PROFILES) {
                warnings.add("\"$name\" skipped: at most ${SshProfileRules.MAX_PROFILES} hosts.")
                continue
            }
            staged[profile.id] = profile
            priors[profile.id] = prior
            byName[SshHostResolver.normalizeRef(profile.name)] = profile
            if (entry.jumpRef.isNotBlank()) jumpRefs[profile.id] = entry.jumpRef.trim()
            if (prior == null) created++ else updated++
        }

        // Resolve jump references against the hosts that will actually be
        // saved, pruning dependents of skipped hosts until stable: a jump
        // to a skipped host must not leave a dangling jumpHostId (S-T7).
        val skipped = HashSet<String>()
        fun finalHosts(): List<SshHostProfile> {
            val byId = LinkedHashMap<String, SshHostProfile>()
            for (p in existing) byId[p.id] = p
            for ((id, p) in staged) {
                if (id !in skipped) byId[id] = p
            }
            return byId.values.toList()
        }
        fun skip(id: String, reason: String) {
            if (!skipped.add(id)) return
            val profile = staged[id] ?: return
            warnings.add("\"${profile.name}\" skipped: $reason")
            if (existing.none { it.id == id }) created-- else updated--
        }
        val processedRefs = HashSet<String>()
        var progressed = true
        while (progressed) {
            progressed = false
            for ((id, ref) in jumpRefs) {
                if (id in skipped || id in processedRefs) continue
                val profile = staged[id] ?: continue
                // A jumpHostId set by linking another host's multi-hop
                // chain does not excuse this host's own ProxyJump: it is
                // still resolved below (and must agree, checked at link
                // time), or its earlier hops would be silently dropped.
                if (profile.jumpHostId.isNotEmpty() && id !in jumpRefs) continue
                processedRefs.add(id)
                val hops = ref.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (hops.isEmpty() || hops.all { it.equals("none", ignoreCase = true) }) continue
                // Resolve EVERY hop, not just the last: ProxyJump a,b is
                // the chain a then b then this host, and the model holds
                // one jumpHostId per host, so it is rebuilt as this host
                // jumping through b and b jumping through a. A hop that
                // cannot be resolved, or an intermediate hop whose own
                // jump cannot be set here, skips the host - importing a
                // shortened chain would connect through the wrong topology.
                val resolved = ArrayList<SshHostProfile>()
                var hopProblem: String? = null
                for (hopRef in hops) {
                    if (hopRef.equals("none", ignoreCase = true)) {
                        hopProblem = "its ProxyJump \"$ref\" mixes \"none\" with real hops."
                        break
                    }
                    when (val r = SshHostResolver.resolveExact(finalHosts(), hopRef)) {
                        is SshHostResolver.Result.Found -> resolved.add(r.profile)
                        is SshHostResolver.Result.Ambiguous -> {
                            hopProblem = "its jump host \"$hopRef\" is ambiguous (matches " +
                                r.matches.joinToString(", ") { "\"${it.name}\"" } +
                                "). Rename a host or fix the ProxyJump, then import again."
                            break
                        }
                        SshHostResolver.Result.Unknown -> {
                            hopProblem = "its jump host \"$hopRef\" is not a saved or imported host. " +
                                "Import or add the jump host first, then import again."
                            break
                        }
                    }
                }
                if (hopProblem != null) {
                    skip(id, hopProblem)
                    progressed = true
                    continue
                }
                if (resolved.any { it.id == id }) {
                    skip(id, "its jump host chain \"$ref\" includes itself.")
                    progressed = true
                    continue
                }
                if (resolved.distinctBy { it.id }.size != resolved.size) {
                    skip(
                        id,
                        "its ProxyJump \"$ref\" repeats a hop, which one jump host per host cannot " +
                            "represent. Simplify the chain, then import again.",
                    )
                    progressed = true
                    continue
                }
                // Link intermediate hops: hop i must jump through hop i-1.
                // Only a hop staged in this import may be re-pointed, and
                // only when it does not already jump somewhere else (its
                // own ProxyJump wins; a conflict skips this host rather
                // than silently rewriting another host's topology).
                var linkProblem: String? = null
                val links = ArrayList<Pair<String, String>>() // staged id -> jump id
                for (i in 1 until resolved.size) {
                    val hop = resolved[i]
                    val want = resolved[i - 1].id
                    val current = staged[hop.id]?.jumpHostId ?: hop.jumpHostId
                    when {
                        current == want -> Unit
                        current.isNotEmpty() -> linkProblem =
                            "its multi-hop ProxyJump \"$ref\" needs \"${hop.name}\" to jump through " +
                                "\"${resolved[i - 1].name}\", but \"${hop.name}\" already jumps elsewhere. " +
                                "Fix that host's jump host, then import again."
                        hop.id !in staged -> linkProblem =
                            "its multi-hop ProxyJump \"$ref\" needs \"${hop.name}\" to jump through " +
                                "\"${resolved[i - 1].name}\", but \"${hop.name}\" is not part of this import " +
                                "and will not be re-pointed silently. Set its jump host in Settings, then import again."
                        hop.id in jumpRefs && jumpRefs[hop.id]?.isNotBlank() == true &&
                            (SshHostResolver.resolveExact(finalHosts(), jumpRefs[hop.id]!!.split(',').last().trim())
                                as? SshHostResolver.Result.Found)?.profile?.id != want -> linkProblem =
                            "its multi-hop ProxyJump \"$ref\" needs \"${hop.name}\" to jump through " +
                                "\"${resolved[i - 1].name}\", but the import gives \"${hop.name}\" its own " +
                                "ProxyJump. Make them agree, then import again."
                        else -> links.add(hop.id to want)
                    }
                    if (linkProblem != null) break
                }
                if (linkProblem != null) {
                    skip(id, linkProblem)
                    progressed = true
                    continue
                }
                for ((hopId, want) in links) {
                    staged[hopId]?.let { staged[hopId] = it.copy(jumpHostId = want) }
                }
                if (resolved.size > 1) {
                    warnings.add(
                        "\"${profile.name}\" had a multi-hop ProxyJump ($ref): rebuilt as the chain " +
                            (resolved.map { "\"${it.name}\"" } + "\"${profile.name}\"").joinToString(" then ") +
                            ". Test it to trust each hop's fingerprint in order.",
                    )
                }
                staged[id] = profile.copy(
                    jumpHostId = resolved.last().id,
                    jumpNote = if (resolved.size > 1) "" else profile.jumpNote,
                )
            }
            // A chain that loops, runs too deep, or points at a skipped
            // host is refused per host; pruning may cascade.
            for ((id, profile) in staged.toMap()) {
                if (id in skipped || profile.jumpHostId.isEmpty()) continue
                val chain = SshHostResolver.jumpChain(finalHosts(), profile)
                if (chain is SshHostResolver.Chain.Bad) {
                    skip(id, chain.message)
                    progressed = true
                }
            }
        }

        // Per-host diff for the preview, after jump resolution.
        val finalById = finalHosts().associateBy { it.id }
        for ((id, profile) in staged) {
            if (id in skipped) continue
            val prior = priors[id]
            val jumpName = finalById[profile.jumpHostId]?.name
            if (prior == null) {
                changes.add(
                    "Create \"${profile.name}\": ${endpointText(profile.user, profile.host, profile.port)}, " +
                        "${loginText(profile.auth)} login" +
                        (if (jumpName != null) ", via jump host \"$jumpName\"" else ", direct") +
                        (if (profile.defaultDir.isNotEmpty()) ", directory ${profile.defaultDir}" else "") + ".",
                )
            } else {
                val parts = ArrayList<String>()
                val oldEndpoint = endpointText(prior.user, prior.host, prior.port)
                val newEndpoint = endpointText(profile.user, profile.host, profile.port)
                if (oldEndpoint != newEndpoint) {
                    parts.add("endpoint $oldEndpoint → $newEndpoint")
                }
                parts.add("${loginText(profile.auth)} login kept (saved credential is reused)")
                val oldJump = existing.firstOrNull { it.id == prior.jumpHostId }?.name
                when {
                    jumpName != null && jumpName != oldJump ->
                        parts.add("jump host ${oldJump?.let { "\"$it\"" } ?: "none"} → \"$jumpName\"")
                    jumpName == null && oldJump != null ->
                        parts.add("jump host \"$oldJump\" → none (direct)")
                    jumpName != null -> parts.add("jump host \"$jumpName\" kept")
                }
                if (profile.defaultDir != prior.defaultDir) {
                    parts.add(
                        "directory ${prior.defaultDir.ifEmpty { "(home)" }} → " +
                            profile.defaultDir.ifEmpty { "(home)" },
                    )
                }
                if (profile.jumpNote.isNotEmpty() && profile.jumpNote != prior.jumpNote) {
                    parts.add("note: ${profile.jumpNote}")
                }
                changes.add("Update \"${profile.name}\": " + parts.joinToString("; ") + ".")
                if (oldEndpoint != newEndpoint) {
                    warnings.add(
                        "\"${profile.name}\": endpoint changes $oldEndpoint → $newEndpoint but its saved " +
                            "${loginText(profile.auth)} credential is kept and will be sent to the new " +
                            "endpoint. Its trusted host key, approval grants and last test are reset; " +
                            "Test it and confirm the new fingerprint before use.",
                    )
                }
            }
        }

        return Plan(
            saves = staged.values.filter { it.id !in skipped },
            created = created.coerceAtLeast(0),
            updated = updated.coerceAtLeast(0),
            warnings = warnings,
            changes = changes,
        )
    }
}
