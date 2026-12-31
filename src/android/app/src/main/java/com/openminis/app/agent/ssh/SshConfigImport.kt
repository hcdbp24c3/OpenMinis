package com.openminis.app.agent.ssh

import org.json.JSONArray
import org.json.JSONObject

/**
 * Import/export of SSH host definitions, ported from dsh-ssh 0.4.0.
 *
 * Two sources, one shape ([Entry]):
 *  - an OpenSSH client config (`~/.ssh/config` text the user pastes — a phone
 *    has no such file to scan): only Host/HostName/Port/User/IdentityFile/
 *    ProxyJump are read, wildcard and negated patterns are skipped, Match
 *    blocks end a host, Include is not followed. IdentityFile is a path on
 *    some other machine: only its file NAME is kept, as a hint for picking
 *    the matching Git vault key. No secret material is ever read.
 *  - this app's own export JSON, which contains no secret either (a password
 *    never leaves the encrypted store; a key is referenced by vault id).
 *
 * [planImport] merges by name (exact, case/whitespace-normalized): an
 * existing host keeps its id and its stored secret, a new host whose auth
 * cannot be carried over (password, or a vault key this phone does not have)
 * is created as password login with nothing stored yet, with a warning to
 * finish it in Settings. A ProxyJump reference is resolved against the final
 * host list; a host whose jump host cannot be resolved is SKIPPED with a
 * warning rather than imported as a direct connection it is not.
 *
 * Pure and unit-tested. No regex with literal braces (ICU).
 */
object SshConfigImport {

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
    )

    data class Plan(
        /** Profiles to save (creates and updates), jump links resolved. */
        val saves: List<SshHostProfile>,
        val created: Int,
        val updated: Int,
        val warnings: List<String>,
    )

    // ------------------------------------------------------------ ssh_config

    fun parseSshConfig(text: String): List<Entry> {
        val entries = ArrayList<Entry>()
        var current: Entry? = null
        var seen = HashSet<String>()
        fun flush() {
            current?.let { entries.add(it) }
            current = null
            seen = HashSet()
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
                "host" -> {
                    flush()
                    val patterns = value.split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val usable = patterns.filter { p -> p.none { it == '*' || it == '?' || it == '!' } }
                    if (usable.isEmpty()) continue
                    current = Entry(name = usable[0], host = usable[0])
                }
                "match" -> flush()
                else -> {
                    val c = current ?: continue
                    if (!seen.add(keyword)) continue // first value wins (OpenSSH)
                    current = when (keyword) {
                        "hostname" -> c.copy(host = value.split(Regex("\\s+"))[0])
                        "port" -> value.toIntOrNull()?.takeIf { it in 1..65535 }
                            ?.let { c.copy(port = it) } ?: c
                        "user" -> c.copy(user = value.split(Regex("\\s+"))[0])
                        "identityfile" -> c.copy(
                            identityFileName = value.trim('"').substringAfterLast('/').substringAfterLast('\\'),
                        )
                        "proxyjump" -> c.copy(jumpRef = value)
                        else -> c
                    }
                }
            }
        }
        flush()
        return entries
    }

    // ---------------------------------------------------------------- export

    const val EXPORT_FORMAT = "openminis-ssh-hosts"

    /** Portable host definitions. No password, no key material, ever. */
    fun exportJson(hosts: List<SshHostProfile>): String {
        val byId = hosts.associateBy { it.id }
        val arr = JSONArray()
        for (p in hosts) {
            arr.put(
                JSONObject()
                    .put("name", p.name)
                    .put("host", p.host)
                    .put("port", p.port)
                    .put("user", p.user)
                    .put("auth", p.auth)
                    .put("vaultKeyId", if (p.auth == SshHostProfile.AUTH_KEY) p.vaultKeyId else "")
                    .put("defaultDir", p.defaultDir)
                    .put("jumpHost", byId[p.jumpHostId]?.name ?: ""),
            )
        }
        return JSONObject()
            .put("format", EXPORT_FORMAT)
            .put("version", 1)
            .put("hosts", arr)
            .toString(2)
    }

    /** Entries from an export JSON text (the wrapped form or a bare array), or null. */
    fun parseExportJson(text: String): List<Entry>? {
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
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Entry(
                    name = o.optString("name", ""),
                    host = SshProfileRules.normalizeHost(o.optString("host", "")),
                    port = o.optInt("port", 22),
                    user = o.optString("user", ""),
                    auth = o.optString("auth", ""),
                    vaultKeyId = o.optString("vaultKeyId", ""),
                    defaultDir = o.optString("defaultDir", ""),
                    jumpRef = o.optString("jumpHost", ""),
                ),
            )
        }
        return out
    }

    /** Pasted text of either kind: JSON when it looks like JSON, else ssh_config. */
    fun parseAny(text: String): List<Entry> {
        val trimmed = text.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            parseExportJson(trimmed)?.let { return it }
        }
        return parseSshConfig(text)
    }

    // ----------------------------------------------------------------- merge

    /**
     * Merge [entries] into [existing]. [vaultKeyIds] are the Git vault SSH
     * keys this phone actually has; [newId] mints profile ids. Nothing is
     * saved here — the caller saves [Plan.saves] and shows the warnings.
     */
    fun planImport(
        existing: List<SshHostProfile>,
        entries: List<Entry>,
        vaultKeyIds: Set<String>,
        newId: () -> String,
    ): Plan {
        val warnings = ArrayList<String>()
        val byName = LinkedHashMap<String, SshHostProfile>()
        for (p in existing) byName[SshHostResolver.normalizeRef(p.name)] = p
        val staged = LinkedHashMap<String, SshHostProfile>() // id -> profile
        val jumpRefs = LinkedHashMap<String, String>() // profile id -> reference
        var created = 0
        var updated = 0

        for (entry in entries) {
            val name = entry.name.trim()
            val host = SshProfileRules.normalizeHost(entry.host)
            val prior = byName[SshHostResolver.normalizeRef(name)]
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
                            "choose a key or set a password in Settings before connecting.",
                    )
                    entry.identityFileName.isNotEmpty() -> warnings.add(
                        "\"$name\" used key file ${entry.identityFileName} in the config: " +
                            "add that key to the Git vault and select it in Settings before connecting.",
                    )
                    else -> warnings.add(
                        "\"$name\" imported without a login secret: set a password or choose a key in Settings before connecting.",
                    )
                }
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
                jumpHostId = prior?.jumpHostId ?: "",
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
            byName[SshHostResolver.normalizeRef(profile.name)] = profile
            if (entry.jumpRef.isNotBlank()) jumpRefs[profile.id] = entry.jumpRef.trim()
            if (prior == null) created++ else updated++
        }

        // Resolve jump references against the final list (existing + staged).
        val finalById = LinkedHashMap<String, SshHostProfile>()
        for (p in existing) finalById[p.id] = p
        for ((id, p) in staged) finalById[id] = p
        val skipped = HashSet<String>()
        for ((id, ref) in jumpRefs) {
            val profile = staged[id] ?: continue
            // A comma chain "a,b" connects through a, then b: the single
            // jump link we can store is the last hop, b.
            val hops = ref.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val target = hops.lastOrNull().orEmpty()
            if (hops.size > 1) {
                warnings.add(
                    "\"${profile.name}\" had a multi-hop ProxyJump ($ref): only the last hop is recorded; " +
                        "set that hop's own jump host to rebuild the chain.",
                )
            }
            val resolved = when (val r = SshHostResolver.resolve(finalById.values.toList(), target)) {
                is SshHostResolver.Result.Found -> r.profile
                else -> null
            }
            if (resolved == null || resolved.id == id) {
                warnings.add(
                    "\"${profile.name}\" skipped: its jump host \"$target\" is not a saved or imported host. " +
                        "Import or add the jump host first, then import again.",
                )
                skipped.add(id)
                if (existing.none { it.id == id }) created-- else updated--
                continue
            }
            val linked = profile.copy(jumpHostId = resolved.id)
            staged[id] = linked
            finalById[id] = linked
        }
        // A chain that loops or runs too deep is refused per host.
        for ((id, profile) in staged.toMap()) {
            if (id in skipped || profile.jumpHostId.isEmpty()) continue
            val chain = SshHostResolver.jumpChain(finalById.values.toList(), profile)
            if (chain is SshHostResolver.Chain.Bad) {
                warnings.add("\"${profile.name}\" skipped: ${chain.message}")
                skipped.add(id)
                if (existing.none { it.id == id }) created-- else updated--
            }
        }

        return Plan(
            saves = staged.values.filter { it.id !in skipped },
            created = created.coerceAtLeast(0),
            updated = updated.coerceAtLeast(0),
            warnings = warnings,
        )
    }
}
