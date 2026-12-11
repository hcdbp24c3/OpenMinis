package com.openminis.app.agent.ssh

import android.content.Context
import java.security.MessageDigest
import java.util.Base64

/**
 * [T-coding-m15-ssh] The app's own list of trusted SSH host keys.
 *
 * Trust on first use, made explicit: a host with no pinned key is probed (no
 * credential is offered during the probe), the key's SHA256 fingerprint is
 * shown to the user, and only an approved key is pinned. Every real connection
 * then runs with `StrictHostKeyChecking=yes` against a known_hosts file that
 * this object renders from the pins, so an unknown or changed key makes ssh
 * refuse before it authenticates. A changed key is never re-trusted silently:
 * the user has to "forget" the old one first.
 *
 * The pins live in the app's prefs (one entry per host:port), not in the
 * sandbox: the file inside the sandbox is a projection that is rewritten before
 * every command, so nothing a shell command does to it can add trust.
 */
object SshKnownHosts {

    /** A public host key as known_hosts stores it: algorithm + base64 blob. */
    data class HostKey(val type: String, val blob: String)

    enum class Decision { UNKNOWN, MATCH, CHANGED }

    private val TYPE_REGEX = Regex("^[A-Za-z0-9@._+-]{3,64}$")
    private val BLOB_REGEX = Regex("^[A-Za-z0-9+/]{16,8192}={0,2}$")

    // ------------------------------------------------------------------ pure

    /** `example.com` for port 22, `[example.com]:2222` otherwise — ssh's own form. */
    fun hostPattern(host: String, port: Int): String = if (port == 22) host else "[$host]:$port"

    /** Prefs key for a host:port. Host names are case-insensitive. */
    fun pinKey(host: String, port: Int): String = host.lowercase() + "|" + port

    /**
     * The key in one known_hosts line (`host type blob [comment]`), or null when
     * the line is not a plain key line (comment, marker, hashed or malformed).
     */
    fun parseLine(line: String): HostKey? {
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("#") || t.startsWith("@")) return null
        val parts = t.split(Regex("\\s+"))
        if (parts.size < 3) return null
        return keyOf(parts[1], parts[2])
    }

    fun keyOf(type: String, blob: String): HostKey? {
        if (!TYPE_REGEX.matches(type) || !BLOB_REGEX.matches(blob)) return null
        return try {
            Base64.getDecoder().decode(blob)
            HostKey(type, blob)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Every key in the text of a known_hosts file, in order, without duplicates. */
    fun parse(text: String): List<HostKey> {
        val out = ArrayList<HostKey>()
        for (line in text.lines()) {
            val k = parseLine(line) ?: continue
            if (k !in out) out.add(k)
        }
        return out
    }

    /** `SHA256:…` exactly as `ssh-keygen -l` and ssh's own prompt print it. */
    fun fingerprint(key: HostKey): String {
        val raw = try {
            Base64.getDecoder().decode(key.blob)
        } catch (_: IllegalArgumentException) {
            return ""
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /** Short algorithm name for people: `ssh-ed25519` → `ED25519`. */
    fun typeLabel(type: String): String = when {
        type == "ssh-ed25519" -> "ED25519"
        type == "ssh-rsa" || type.startsWith("rsa-sha2-") -> "RSA"
        type.startsWith("ecdsa-sha2-") -> "ECDSA"
        type == "ssh-dss" -> "DSA"
        else -> type
    }

    /**
     * How a key the server [presented] relates to the keys [pinned] for it.
     * A server may legitimately hold one key per algorithm, so a presented key
     * of an algorithm that is not pinned at all is CHANGED too: accepting it
     * would let an attacker pick any algorithm the user never verified.
     */
    fun decide(pinned: List<HostKey>, presented: HostKey): Decision = when {
        pinned.isEmpty() -> Decision.UNKNOWN
        pinned.any { it == presented } -> Decision.MATCH
        else -> Decision.CHANGED
    }

    /** known_hosts text for [pins] (pinKey → keys). Deterministic order. */
    fun render(pins: Map<String, List<HostKey>>): String {
        val sb = StringBuilder()
        for (k in pins.keys.sorted()) {
            val sep = k.lastIndexOf('|')
            if (sep <= 0) continue
            val host = k.substring(0, sep)
            val port = k.substring(sep + 1).toIntOrNull() ?: continue
            if (SshProfileRules.hostError(host) != null || SshProfileRules.portError(port) != null) continue
            for (key in pins[k].orEmpty()) {
                sb.append(hostPattern(host, port)).append(' ').append(key.type).append(' ').append(key.blob).append('\n')
            }
        }
        return sb.toString()
    }

    internal fun encodeKeys(keys: List<HostKey>): String = keys.joinToString("\n") { it.type + " " + it.blob }

    internal fun decodeKeys(raw: String?): List<HostKey> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<HostKey>()
        for (line in raw.lines()) {
            val parts = line.trim().split(' ')
            if (parts.size != 2) continue
            val k = keyOf(parts[0], parts[1]) ?: continue
            if (k !in out) out.add(k)
        }
        return out
    }

    // --------------------------------------------------------------- storage

    private const val PREFS = "ssh_known_hosts"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun pinned(context: Context, host: String, port: Int): List<HostKey> =
        decodeKeys(prefs(context).getString(pinKey(host, port), null))

    fun isPinned(context: Context, host: String, port: Int): Boolean = pinned(context, host, port).isNotEmpty()

    /** Pin [key] for the host. Called only after the user approved its fingerprint. */
    fun pin(context: Context, host: String, port: Int, key: HostKey) {
        val next = pinned(context, host, port).toMutableList()
        if (key !in next) next.add(key)
        prefs(context).edit().putString(pinKey(host, port), encodeKeys(next)).apply()
        bump()
    }

    /** The deliberate "forget host key": the next connection asks again. */
    fun forget(context: Context, host: String, port: Int) {
        prefs(context).edit().remove(pinKey(host, port)).apply()
        bump()
    }

    fun all(context: Context): Map<String, List<HostKey>> {
        val out = LinkedHashMap<String, List<HostKey>>()
        for ((k, v) in prefs(context).all) {
            val keys = decodeKeys(v as? String)
            if (keys.isNotEmpty()) out[k] = keys
        }
        return out
    }

    private val _version = kotlinx.coroutines.flow.MutableStateFlow(0)
    val version: kotlinx.coroutines.flow.StateFlow<Int> get() = _version

    private fun bump() {
        _version.value = _version.value + 1
    }
}
