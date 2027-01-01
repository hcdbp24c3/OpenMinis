package com.openminis.app.agent.ssh

import org.json.JSONArray
import org.json.JSONObject

/**
 * [T-coding-m15-ssh] One saved SSH host: where `shell_execute` and the file
 * tools run when a conversation is switched from the local sandbox to it.
 *
 * Nothing secret lives here. A key is referenced by the id of a Git Vault SSH
 * key entry, or pasted directly for this host; a password and a pasted key
 * (with its passphrase) are kept in the encrypted store of [SshHostStore]
 * under the profile id. So a profile can be shown, logged-by-accident or
 * exported without leaking a credential.
 */
data class SshHostProfile(
    val id: String,
    /** The label the user and the model see. Not the address. */
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    val auth: String = AUTH_KEY,
    /** Id of a Git Vault entry of kind SSH_KEY; used when [auth] is [AUTH_KEY].
     *  Empty for [AUTH_PASTED_KEY]: that key lives in the encrypted store. */
    val vaultKeyId: String = "",
    /** Where commands start on the host; empty = the remote home directory. */
    val defaultDir: String = "",
    /**
     * Id of another saved host to connect through (ProxyJump), or empty for a
     * direct connection. The reference is by stable id, so renaming either
     * host keeps the binding. The jump host may itself jump, forming a chain
     * of up to [SshHostResolver.MAX_JUMP_HOPS] hops that SshRunner connects
     * through with a generated OpenSSH config; a broken chain or an
     * untrusted hop refuses rather than silently connecting directly.
     */
    val jumpHostId: String = "",
    /**
     * What an import could not fully represent about the jump topology,
     * shown in Settings so the information is not silently lost (audit
     * S-T7). Empty for a plain direct or single-hop host, and for a
     * multi-hop ProxyJump rebuilt as a chain.
     */
    val jumpNote: String = "",
) {
    companion object {
        const val AUTH_KEY = "key"
        /** Private key pasted for this host, stored encrypted by [SshHostStore]. */
        const val AUTH_PASTED_KEY = "pasted-key"
        const val AUTH_PASSWORD = "password"
    }
}

/** Pure rules for a profile: what is accepted, and how it is stored. */
object SshProfileRules {
    // Free-form label, dsh-ssh style ("US 6-8 (107.175.127.199)"); the id is
    // the stable identity, so renaming never loses a binding.
    const val NAME_MAX = 80
    const val HOST_MAX = 253
    const val USER_MAX = 64
    const val DIR_MAX = 512
    const val MAX_PROFILES = 30

    private val HOST_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]*$")
    private val USER_REGEX = Regex("^[A-Za-z0-9_][A-Za-z0-9_.@-]*$")
    private val ID_REGEX = Regex("^[A-Za-z0-9-]{1,64}$")

    fun normalizeHost(raw: String): String {
        var h = raw.trim()
        // An IPv6 literal pasted with brackets; ssh wants it bare.
        if (h.startsWith("[") && h.endsWith("]") && h.length > 2) h = h.substring(1, h.length - 1)
        return h
    }

    fun hostError(host: String): String? = when {
        host.isEmpty() -> "Enter the host name or IP address."
        host.length > HOST_MAX -> "The host name is too long."
        host.contains("://") || host.contains('/') -> "Enter only the host name, without ssh:// or a path."
        host.contains('@') -> "Enter only the host name; the user goes in its own field."
        !HOST_REGEX.matches(host) -> "The host may contain only letters, digits, dots, dashes and colons."
        // A colon only makes sense inside an IPv6 literal; "host:22" in
        // this field would otherwise fail late inside ssh (audit S-N8).
        host.contains(':') && !isIpv6Literal(host) ->
            "Enter only the host name; the port goes in its own field."
        else -> null
    }

    /** Loose IPv6 shape: hex groups, dots (v4 tail) and at least two colons. */
    fun isIpv6Literal(host: String): Boolean {
        if (host.count { it == ':' } < 2) return false
        if (host.startsWith(":") && !host.startsWith("::")) return false
        if (host.endsWith(":") && !host.endsWith("::")) return false
        if (host.contains(":::")) return false
        return host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }

    fun userError(user: String): String? = when {
        user.isEmpty() -> "Enter the user name to log in as."
        user.length > USER_MAX -> "The user name is too long."
        !USER_REGEX.matches(user) -> "The user name may contain only letters, digits, dot, dash, underscore and @."
        else -> null
    }

    fun portError(port: Int): String? =
        if (port in 1..65535) null else "The port must be between 1 and 65535."

    /**
     * True for a character that can spoof a name/label in a dialog, a tool
     * result or a log: C0/C1 controls (tab included), DEL, bidi overrides
     * and isolates, zero-width and BOM marks (audit S-N7).
     */
    fun isSpoofingChar(c: Char): Boolean =
        c.code < 0x20 || c.code in 0x7f..0x9f ||
            c.code in 0x202a..0x202e || c.code in 0x2066..0x2069 ||
            c == '\u200e' || c == '\u200f' || c == '\ufeff' || c == '\u00ad'

    /** [text] with spoofing characters removed and whitespace collapsed. */
    fun cleanDisplayText(text: String): String =
        text.map { if (it.isWhitespace()) ' ' else it }.filter { !isSpoofingChar(it) }.joinToString("").replace(Regex("\\s+"), " ").trim()

    fun nameError(name: String): String? = when {
        name.isBlank() -> "Give the host a name."
        name.length > NAME_MAX -> "The name is too long (maximum $NAME_MAX characters)."
        name.any { it == '"' || isSpoofingChar(it) } ->
            "The name must be one line without quotes or control characters."
        else -> null
    }

    /**
     * Why [dir] cannot be a remote directory, or null when it can. Empty is
     * allowed (the remote home). Same shape as the local project rule: it is
     * spliced into a shell script, so a mangled value is refused, not escaped.
     */
    fun dirError(dir: String): String? = when {
        dir.isEmpty() -> null
        !dir.startsWith("/") -> "The directory must be an absolute path on the host (starting with /)."
        dir.length > DIR_MAX -> "The directory path is too long."
        dir.any { isSpoofingChar(it) } -> "The directory must be a single-line path."
        dir.split('/').any { it == ".." } -> "The directory must not contain '..' segments."
        else -> null
    }

    /** Trailing slashes dropped; `/` stays `/`; blank stays blank. */
    fun normalizeDir(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        if (t.all { it == '/' }) return "/"
        return t.trimEnd('/')
    }

    /** Every problem with [p], first one first; empty when it can be saved. */
    fun errors(p: SshHostProfile): List<String> {
        val out = ArrayList<String>()
        if (!ID_REGEX.matches(p.id)) out.add("Internal error: bad profile id.")
        nameError(p.name)?.let { out.add(it) }
        hostError(p.host)?.let { out.add(it) }
        portError(p.port)?.let { out.add(it) }
        userError(p.user)?.let { out.add(it) }
        when (p.auth) {
            SshHostProfile.AUTH_KEY -> if (p.vaultKeyId.isBlank()) out.add("Choose an SSH key from the Git vault.")
            // Presence of the pasted key itself is checked where the
            // encrypted store is reachable (editor / runner), not here:
            // an imported host may legitimately wait for its key paste.
            SshHostProfile.AUTH_PASTED_KEY -> Unit
            SshHostProfile.AUTH_PASSWORD -> Unit
            else -> out.add("Choose how to log in: key or password.")
        }
        dirError(p.defaultDir)?.let { out.add(it) }
        if (p.jumpNote.length > 300 || p.jumpNote.any { isSpoofingChar(it) }) {
            out.add("Internal error: bad jump note.")
        }
        if (p.jumpHostId.isNotEmpty()) {
            if (!ID_REGEX.matches(p.jumpHostId)) out.add("Internal error: bad jump host id.")
            if (p.jumpHostId == p.id) out.add("A host cannot be its own jump host.")
        }
        return out
    }

    fun isValid(p: SshHostProfile): Boolean = errors(p).isEmpty()

    /**
     * The other profile already using [p]'s name, or null. Names are unique
     * (dsh-ssh rule): the name is how the user and the model refer to a host,
     * so two hosts answering to one name would make every reference a guess.
     * Comparison ignores case and repeated whitespace. Renaming a host to its
     * own name (same id) is not a conflict.
     */
    fun nameConflict(existing: List<SshHostProfile>, p: SshHostProfile): SshHostProfile? {
        val wanted = SshHostResolver.normalizeRef(p.name)
        if (wanted.isEmpty()) return null
        return existing.firstOrNull { it.id != p.id && SshHostResolver.normalizeRef(it.name) == wanted }
    }

    /** `user@host` or `user@host:port` for the settings list. Never sent to the model. */
    fun address(p: SshHostProfile): String =
        if (p.port == 22) "${p.user}@${p.host}" else "${p.user}@${p.host}:${p.port}"

    // ----------------------------------------------------------------- json

    fun toJson(p: SshHostProfile): JSONObject = JSONObject()
        .put("id", p.id)
        .put("name", p.name)
        .put("host", p.host)
        .put("port", p.port)
        .put("user", p.user)
        .put("auth", p.auth)
        .put("vaultKeyId", p.vaultKeyId)
        .put("defaultDir", p.defaultDir)
        .put("jumpHostId", p.jumpHostId)
        .put("jumpNote", p.jumpNote)

    fun fromJson(o: JSONObject): SshHostProfile? {
        val p = SshHostProfile(
            id = o.optString("id", ""),
            // A legacy name with control/bidi characters is cleaned, not
            // dropped with the whole host (audit S-N7).
            name = cleanDisplayText(o.optString("name", "")),
            host = o.optString("host", ""),
            port = o.optInt("port", 22),
            user = o.optString("user", ""),
            auth = o.optString("auth", SshHostProfile.AUTH_KEY),
            vaultKeyId = o.optString("vaultKeyId", ""),
            defaultDir = o.optString("defaultDir", ""),
            jumpHostId = o.optString("jumpHostId", ""),
            jumpNote = cleanDisplayText(o.optString("jumpNote", "")).take(300),
        )
        // A stored profile that no longer passes the rules is dropped, never repaired:
        // its fields go into a shell script.
        return if (isValid(p)) p else null
    }

    fun encode(list: List<SshHostProfile>): String {
        val arr = JSONArray()
        for (p in list) arr.put(toJson(p))
        return arr.toString()
    }

    fun decode(raw: String?): List<SshHostProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<SshHostProfile>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val p = fromJson(o) ?: continue
                if (out.none { it.id == p.id }) out.add(p)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
