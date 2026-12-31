package com.openminis.app.data.vault

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.openminis.app.util.EncryptedPrefsFactory
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [T-secure-vault] On-device credential vault the agent can ask into.
 *
 * The model never sees a value: it calls `vault_request`, the user types the
 * secret into an app dialog, and the tool result carries only a reference
 * (`vault:<id>`). The value is used by the app itself — injected into one
 * shell command's environment or one web_fetch header — and copies (exact
 * and common encoded forms) are scrubbed from tool output before the model
 * or the transcript sees them.
 *
 * Storage split, same shape as GitVault:
 *  - metadata (name, kind, host binding, timestamps, audit ledger) in plain
 *    prefs, so the list is cheap and a keystore reset can never hide what
 *    exists;
 *  - the secret payload in an [EncryptedPrefsFactory] store, additionally
 *    sealed with this vault's own Android Keystore AES-256-GCM key, so even
 *    the factory's plain-text fallback (keystore orphaned after a device
 *    transfer) only ever holds ciphertext.
 *
 * The vault is NOT materialised into the sandbox filesystem (unlike Git
 * vault's ~/.git-credentials): there is no file for file_read or a shell
 * command to cat. The only way out is app-side injection into one command
 * or fetch, and that is a deliberate, honest limit: a command can print its
 * own environment. Origin binding therefore pins web_fetch only — it does
 * not constrain a shell command, which is why shell use of a bound entry
 * asks once per conversation even in Never-ask mode, and why an entry with
 * no binding at all is refused for web_fetch (there is no origin it is
 * known to belong to). Use is output-scrubbed, audited, and blocked for
 * sub agents and headless runs. Approval is the user's choice in
 * Settings › Secure vault (see [VaultApprovalMode]): Never ask by default
 * for a new vault, First use or Strict opt-in, and an explicitly chosen
 * First-use/Strict mode is not waived by the FULL_ACCESS preset. Turning
 * shell use off leaves only origin-bound web_fetch headers.
 */
enum class VaultKind(val wire: String) {
    API_KEY("api_key"),
    PASSWORD("password"),
    LOGIN("login"), // username + password
    TOKEN("token"),
    ;

    companion object {
        fun fromWire(wire: String?): VaultKind =
            entries.firstOrNull { it.wire == wire?.trim()?.lowercase() } ?: API_KEY
    }
}

/**
 * When using an already-stored entry asks the user (dsh-vault parity).
 * Boundaries that are not approval — origin binding, scrubbing, audit,
 * sub-agent block, Allow-in-shell off, use-once — hold in every mode.
 */
enum class VaultApprovalMode(val wire: String) {
    /** Existing entries are used at once; only a missing entry prompts (fill form). Default. */
    NEVER("never"),

    /** First use per conversation + entry + scope asks; later uses proceed. */
    FIRST_USE("first-use"),

    /** Every use asks; an approval covers that one use only. */
    STRICT("strict"),
    ;

    companion object {
        fun fromWire(wire: String?): VaultApprovalMode? =
            entries.firstOrNull { it.wire == wire?.trim()?.lowercase() }
    }
}

@Serializable
data class VaultEntry(
    val id: String,
    /** Human name the user and agent refer to ("Coolify API key"). Unique, case-insensitive. */
    val name: String,
    val kind: VaultKind = VaultKind.API_KEY,
    /**
     * Where this credential may be sent by web_fetch. Either an origin
     * binding ("https://api.example.com", "https://api.example.com:8443",
     * "https://<star>.example.com" — scheme + host + port all pinned) or a
     * legacy host-only binding ("api.example.com", "<star>.example.com" —
     * host pinned, https only, as stored by older versions).
     * Empty = not bound: web_fetch refuses it outright (bind an origin in
     * Settings first); shell use is still possible under the approval
     * mode, because a binding never constrained shell commands anyway.
     * Pre-bind an origin when creating the entry to pin it before any use.
     */
    val host: String = "",
    /** Deleted by the app after its first dispatched use. */
    val useOnce: Boolean = false,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val lastUsedAtMs: Long = 0L,
    /**
     * Use-once claim stamp: set atomically when a use starts so a parallel
     * second use is refused instead of both succeeding. Cleared when the
     * secret is replaced; a claim older than the store's TTL is treated as
     * abandoned (the process died mid-use) and may be reclaimed.
     */
    val claimedAtMs: Long = 0L,
) {
    /** The reference the model uses. Carries no secret material. */
    val ref: String get() = "$REF_PREFIX$id"

    companion object {
        const val REF_PREFIX = "vault:"
    }
}

/** The secret payload. Never serialised into tool output, logs or metadata. */
@Serializable
data class VaultSecret(
    val username: String = "",
    val secret: String = "",
)

/** One audit-ledger line. Metadata only — never a value, never command text. */
@Serializable
data class VaultAuditEvent(
    val atMs: Long,
    /** use, use_denied, created, updated, deleted, rotate, rotate_failed, protection. */
    val event: String,
    val entryName: String = "",
    val entryRef: String = "",
    /** shell, fetch, settings, request. */
    val scope: String = "",
    /** allowed, denied, ok, failed, or the new protection value. */
    val result: String = "",
    /** Approval mode in force for a use (never / first-use / strict). */
    val approvalMode: String = "",
    /** Fetch target origin or shell env name. Never a value. */
    val target: String = "",
)

/**
 * A fetch target's origin: scheme + host + effective port. [host] is
 * stored unbracketed even for IPv6 literals ("2001:db8::1"), matching
 * OkHttp's `url.host`; brackets are added back only when rendering.
 */
data class VaultOrigin(val scheme: String, val host: String, val port: Int) {
    override fun toString(): String {
        val shown = if (host.contains(':')) "[$host]" else host
        return if (port == defaultPort(scheme)) {
            "$scheme://$shown"
        } else {
            "$scheme://$shown:$port"
        }
    }

    companion object {
        fun defaultPort(scheme: String): Int = if (scheme == "http") 80 else 443

        /** Host comparison form: lowercase, no brackets, no trailing dot. */
        fun normalizeHostName(host: String): String =
            host.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')

        /** Parse an http(s) URL into its origin, or null when it has none. */
        fun ofUrl(url: String): VaultOrigin? = runCatching {
            val uri = java.net.URI(url.trim())
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.let { normalizeHostName(it) } ?: return null
            if (host.isEmpty()) return null
            val port = if (uri.port > 0) uri.port else defaultPort(scheme)
            VaultOrigin(scheme, host, port)
        }.getOrNull()
    }
}

/** AES-256-GCM seal/open. Pure given a key, so unit tests drive it directly. */
object VaultCrypto {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    /** Base64(iv || ciphertext). A fresh IV per seal, from the cipher. */
    fun seal(key: SecretKey, plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == IV_BYTES) { "unexpected GCM IV size ${iv.size}" }
        val sealed = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return java.util.Base64.getEncoder().encodeToString(iv + sealed)
    }

    /** Null on any failure (wrong key, tampered, malformed) — never partial plaintext. */
    fun open(key: SecretKey, encoded: String): String? = runCatching {
        val raw = java.util.Base64.getDecoder().decode(encoded)
        require(raw.size > IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE, key,
            GCMParameterSpec(TAG_BITS, raw.copyOfRange(0, IV_BYTES)),
        )
        String(cipher.doFinal(raw.copyOfRange(IV_BYTES, raw.size)), Charsets.UTF_8)
    }.getOrNull()

    /** True when a Keystore key already exists under [alias]. */
    fun keyExists(alias: String): Boolean = runCatching {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias)
    }.getOrDefault(false)

    /**
     * This vault's own Keystore key for [alias]. Created on first use only
     * when [createIfMissing]: a caller that knows entries are sealed under
     * this alias must pass false, so a lost alias fails loudly instead of
     * silently minting a fresh key that opens nothing already stored.
     */
    fun keystoreKey(alias: String = KEY_ALIAS, createIfMissing: Boolean = true): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!createIfMissing) {
            throw IllegalStateException(
                "The vault's Keystore key ($alias) is missing; stored credentials " +
                    "cannot be opened on this device.",
            )
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    /** Remove a Keystore key (the old alias after a committed rotation). */
    fun deleteKey(alias: String) {
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }

    const val KEY_ALIAS = "openminis_secure_vault"
}

/**
 * Scrubbing of values a use injected: the exact value at any length, plus
 * the encoded forms a command commonly emits — base64 (standard and
 * URL-safe, padded and unpadded, wrapped), URL/form encoding (upper and
 * lower percent hex, percent-encode-every-byte), hex, and JSON-escaped.
 * Derived forms beyond base64/URL-encoding register only for secrets of at
 * least [DERIVED_MIN_BYTES] bytes: the hex of a 3-char secret is a
 * common-looking string and masking it would corrupt unrelated output.
 * A value transformed further (reversed, split, hashed) is not caught.
 */
object VaultScrubber {
    const val MASK = "[VAULT-SECRET]"
    const val DERIVED_MIN_BYTES = 8

    /** Kept for callers that still name the old floor; exact values now scrub at any length. */
    const val MIN_SCRUB_LENGTH = 6

    /** Every literal form of [value] that must not reach output, longest first. */
    fun variants(value: String): List<String> {
        if (value.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        out += value
        val bytes = value.toByteArray(Charsets.UTF_8)
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val b64Url = java.util.Base64.getUrlEncoder().encodeToString(bytes)
        out += b64
        out += b64Url
        out += b64.trimEnd('=')
        out += b64Url.trimEnd('=')
        // `echo $KEY | base64` encodes the trailing newline too, which is
        // a different string from base64(secret) whenever the length is
        // not a multiple of three. Cover both line endings, both alphabets.
        for (suffix in listOf("\n", "\r\n")) {
            val withEol = (value + suffix).toByteArray(Charsets.UTF_8)
            val eolB64 = java.util.Base64.getEncoder().encodeToString(withEol)
            val eolUrl = java.util.Base64.getUrlEncoder().encodeToString(withEol)
            out += eolB64
            out += eolB64.trimEnd('=')
            out += eolUrl
            out += eolUrl.trimEnd('=')
        }
        out += percentEncode(value, form = false, upperHex = true)
        if (bytes.size >= DERIVED_MIN_BYTES) {
            // Wrapped base64 at the widths common tools emit. The flexible
            // patterns cover arbitrary widths for forms up to their cap;
            // these literal wraps keep longer secrets covered too.
            for (form in listOf(b64, b64.trimEnd('='))) {
                for (width in listOf(32, 40, 48, 56, 64, 76, 80, 100, 120)) {
                    out += wrapColumns(form, width, "\n")
                    out += wrapColumns(form, width, "\r\n")
                }
            }
            val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            out += hex
            out += hex.uppercase()
            out += percentEncode(value, form = true, upperHex = true)
            out += percentEncode(value, form = false, upperHex = false)
            out += percentEncode(value, form = true, upperHex = false)
            out += bytes.joinToString("") { "%%%02x".format(it.toInt() and 0xff) }
            out += bytes.joinToString("") { "%%%02X".format(it.toInt() and 0xff) }
            out += jsonEscapedForms(value)
        }
        return out.filter { it.isNotEmpty() }.sortedByDescending { it.length }
    }

    /**
     * Canonical forms matched whitespace-insensitively, so base64 wrapped
     * at an arbitrary width or hex grouped with spaces still masks.
     * Compiled patterns; no literal braces, safe for Android's ICU regex.
     */
    fun flexiblePatterns(value: String): List<Regex> {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size < DERIVED_MIN_BYTES) return emptyList()
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        // The newline-appended form (`echo $KEY | base64`) wrapped at an
        // arbitrary width is covered the same way.
        val eolB64 = java.util.Base64.getEncoder()
            .encodeToString((value + "\n").toByteArray(Charsets.UTF_8))
        val forms = listOf(
            b64, b64.trimEnd('='),
            java.util.Base64.getUrlEncoder().encodeToString(bytes),
            eolB64, eolB64.trimEnd('='),
            hex, hex.uppercase(),
        ).distinct().filter { it.length in 12..512 }
        return forms.sortedByDescending { it.length }.map { form ->
            Regex(form.map { Regex.escape(it.toString()) }.joinToString("[ \\t\\r\\n]*"))
        }
    }

    fun scrub(text: String, values: Collection<String>): String {
        if (text.isEmpty() || values.isEmpty()) return text
        val variants = values.flatMap { variants(it) }.distinct()
            .sortedByDescending { it.length }
        val patterns = values.flatMap { flexiblePatterns(it) }
        return scrubPrepared(text, variants, patterns)
    }

    internal fun scrubPrepared(
        text: String,
        variants: List<String>,
        patterns: List<Regex>,
    ): String {
        if (text.isEmpty()) return text
        var out = text
        for (variant in variants) {
            if (out.contains(variant)) out = out.replace(variant, MASK)
        }
        for (pattern in patterns) {
            out = pattern.replace(out, MASK)
        }
        return out
    }

    private fun wrapColumns(text: String, width: Int, eol: String): String =
        text.chunked(width).joinToString(eol)

    private fun percentEncode(value: String, form: Boolean, upperHex: Boolean): String {
        val sb = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val b = byte.toInt() and 0xff
            val ch = b.toChar()
            val unreserved = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~' ||
                (form && ch == '*')
            when {
                unreserved -> sb.append(ch)
                form && ch == ' ' -> sb.append('+')
                upperHex -> sb.append("%%%02X".format(b))
                else -> sb.append("%%%02x".format(b))
            }
        }
        return sb.toString()
    }

    private fun jsonEscapedForms(value: String): List<String> {
        val forms = LinkedHashSet<String>()
        // Simple escapes: \" \\ \n \r \t and \uXXXX for other controls.
        val simple = StringBuilder()
        for (ch in value) {
            when (ch) {
                '"' -> simple.append("\\\"")
                '\\' -> simple.append("\\\\")
                '\n' -> simple.append("\\n")
                '\r' -> simple.append("\\r")
                '\t' -> simple.append("\\t")
                else -> if (ch.code < 0x20) {
                    simple.append("\\u%04x".format(ch.code))
                } else {
                    simple.append(ch)
                }
            }
        }
        forms += simple.toString()
        // ensure_ascii style: \uXXXX for quote/backslash/control/non-ASCII.
        for (upper in listOf(false, true)) {
            val sb = StringBuilder()
            for (ch in value) {
                if (ch == '"' || ch == '\\' || ch.code < 0x20 || ch.code > 0x7e) {
                    val hex = "%04x".format(ch.code)
                    sb.append("\\u").append(if (upper) hex.uppercase() else hex)
                } else {
                    sb.append(ch)
                }
            }
            forms += sb.toString()
        }
        return forms.toList()
    }
}

/**
 * Values injected during this process, remembered only so tool output can
 * be scrubbed of them and their encoded forms. In-memory only; never
 * persisted or logged. Variants and flexible patterns are prepared once at
 * registration, since scrubbing runs on live shell lines.
 */
object VaultSessionSecrets {
    private val lock = Any()
    private val variants = LinkedHashSet<String>()
    private val patterns = ArrayList<Regex>()
    private val registered = HashSet<String>()

    fun register(secret: VaultSecret) {
        registerValue(secret.secret)
        // A login username is metadata, but a long one (an email) is still
        // worth masking; a short common word ("admin") is not.
        if (secret.username.length >= VaultScrubber.MIN_SCRUB_LENGTH) {
            registerValue(secret.username)
        }
        // The basic-auth combo, whose base64 is what an Authorization
        // header carries.
        if (secret.username.isNotEmpty() && secret.secret.isNotEmpty()) {
            registerValue("${secret.username}:${secret.secret}")
        }
    }

    private fun registerValue(value: String) {
        if (value.isEmpty()) return
        synchronized(lock) {
            if (!registered.add(value)) return
            variants += VaultScrubber.variants(value)
            patterns += VaultScrubber.flexiblePatterns(value)
        }
    }

    fun scrub(text: String): String {
        val prepared: Pair<List<String>, List<Regex>>
        synchronized(lock) {
            if (variants.isEmpty()) return text
            prepared = variants.sortedByDescending { it.length } to patterns.toList()
        }
        return VaultScrubber.scrubPrepared(text, prepared.first, prepared.second)
    }

    internal fun clearForTest() {
        synchronized(lock) {
            variants.clear()
            patterns.clear()
            registered.clear()
        }
    }
}

/**
 * The store. Backend seams (metadata prefs, sealed-secret prefs, key) are
 * constructor parameters so unit tests run the whole store over fakes; the
 * Android facade below wires the real ones. [keyForAlias] enables key
 * rotation (a fresh Keystore alias per rotation); without it the store
 * seals under [keyProvider] only and rotation is unavailable.
 */
class SecureVaultStore(
    private val metadata: SharedPreferences,
    private val secrets: SharedPreferences,
    private val keyProvider: () -> SecretKey,
    private val clock: () -> Long = System::currentTimeMillis,
    private val keyForAlias: ((String) -> SecretKey)? = null,
    private val deleteKeyAlias: ((String) -> Unit)? = null,
    /**
     * Whether a Keystore alias still exists, when the platform can say.
     * With it, a vanished current alias while entries exist fails loudly
     * instead of silently minting a key that opens nothing stored.
     */
    private val keyExists: ((String) -> Boolean)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    fun entries(): List<VaultEntry> {
        val raw = metadata.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<VaultEntry>>(raw) }.getOrDefault(emptyList())
    }

    fun entry(idOrRefOrName: String): VaultEntry? {
        val needle = idOrRefOrName.trim().removePrefix(VaultEntry.REF_PREFIX)
        if (needle.isEmpty()) return null
        val all = entries()
        return all.firstOrNull { it.id == needle }
            ?: all.firstOrNull { it.name.equals(needle, ignoreCase = true) }
    }

    /**
     * Create a new entry. A name that already exists (case-insensitive)
     * is refused with [IllegalArgumentException] instead of silently
     * overwriting that entry's secret, binding and use-once state —
     * editing goes through [update]/[replaceSecret], where the user can
     * see what they are replacing. An unparseable binding is refused the
     * same way rather than degraded to a legacy host. Keystore failures
     * propagate as exceptions for the caller to surface; nothing is
     * written before the seal succeeds.
     */
    fun put(
        name: String,
        kind: VaultKind,
        host: String,
        secret: VaultSecret,
        useOnce: Boolean = false,
        auditScope: String = "settings",
    ): VaultEntry = synchronized(lock) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "A vault entry needs a name." }
        val binding = normalizeBinding(host)
            ?: throw IllegalArgumentException(
                "That bound origin is not valid. Use https://api.example.com or a bare host.",
            )
        require(entries().none { it.name.equals(trimmed, ignoreCase = true) }) {
            "Another credential already uses the name \"$trimmed\"."
        }
        // First entry in a vault that never configured an approval mode:
        // stamp the Never-ask default now, so the legacy migration in
        // [approvalMode] never mistakes this new vault for a pre-mode one.
        stampApprovalModeIfUnconfiguredLocked(entriesExist = entries().isNotEmpty())
        val now = clock()
        val entry = VaultEntry(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            kind = kind,
            host = binding,
            useOnce = useOnce,
            createdAtMs = now,
            updatedAtMs = now,
        )
        val sealed = VaultCrypto.seal(currentKey(), json.encodeToString(secret))
        writeEntries(entries() + entry)
        secrets.edit().putString(entry.id, sealed).commit()
        recordAuditLocked(
            event = "created",
            entry = entry, scope = auditScope, result = "ok",
        )
        entry
    }

    /**
     * Edit an existing entry in place (Settings editor): the id — and so
     * the agent's reference — survives a rename, a null [secret] keeps the
     * sealed payload untouched (no open, so it works even if the key is
     * gone), and renaming onto another entry's name is refused instead of
     * overwriting it. Null when the entry is gone or the name collides.
     */
    fun update(
        id: String,
        name: String,
        kind: VaultKind,
        host: String,
        secret: VaultSecret?,
        useOnce: Boolean,
    ): VaultEntry? = synchronized(lock) {
        val all = entries()
        val existing = all.firstOrNull { it.id == id } ?: return null
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        if (all.any { it.id != id && it.name.equals(trimmed, ignoreCase = true) }) return null
        // An unparseable binding is refused, never degraded to a legacy host.
        val binding = normalizeBinding(host) ?: return null
        // Replacing the value under an in-flight use-once claim would
        // reset the claim and let a parallel use dispatch the new value.
        if (secret != null && claimActive(existing)) return null
        // Login merge: a blank username keeps the stored one, and a blank
        // secret with a typed username keeps the stored password — the
        // editor starts both fields empty, so blank means "unchanged".
        val merged = if (secret != null && kind == VaultKind.LOGIN &&
            (secret.username.isEmpty() || secret.secret.isEmpty())
        ) {
            val old = secret(existing)
            if (old == null) {
                secret
            } else {
                VaultSecret(
                    username = secret.username.ifEmpty { old.username },
                    secret = secret.secret.ifEmpty { old.secret },
                )
            }
        } else {
            secret
        }
        val entry = existing.copy(
            name = trimmed,
            kind = kind,
            host = binding,
            useOnce = useOnce,
            updatedAtMs = clock(),
            claimedAtMs = if (merged != null) 0L else existing.claimedAtMs,
        )
        if (merged != null) {
            val sealed = VaultCrypto.seal(currentKey(), json.encodeToString(merged))
            secrets.edit().putString(entry.id, sealed).commit()
        }
        writeEntries(all.map { if (it.id == id) entry else it })
        recordAuditLocked(event = "updated", entry = entry, scope = "settings", result = "ok")
        entry
    }

    /** Replace only the secret payload of an existing entry (Settings "replace"). */
    fun replaceSecret(id: String, secret: VaultSecret): Boolean = synchronized(lock) {
        val entry = entry(id) ?: return false
        if (claimActive(entry)) return false
        val sealed = VaultCrypto.seal(currentKey(), json.encodeToString(secret))
        secrets.edit().putString(entry.id, sealed).commit()
        writeEntries(entries().map {
            if (it.id == entry.id) it.copy(updatedAtMs = clock(), claimedAtMs = 0L) else it
        })
        recordAuditLocked(event = "updated", entry = entry, scope = "settings", result = "ok")
        true
    }

    /** True while a use-once claim is live (younger than the claim TTL). */
    fun claimActive(entry: VaultEntry): Boolean =
        entry.claimedAtMs > 0 && clock() - entry.claimedAtMs < USE_ONCE_CLAIM_TTL_MS

    fun delete(idOrRefOrName: String): Boolean = synchronized(lock) {
        val entry = entry(idOrRefOrName) ?: return false
        writeEntries(entries().filterNot { it.id == entry.id })
        secrets.edit().remove(entry.id).commit()
        recordAuditLocked(event = "deleted", entry = entry, scope = "settings", result = "ok")
        true
    }

    /**
     * The secret for [entry], or null when it cannot be opened (keystore
     * key gone after a transfer, entry deleted). Callers must treat null
     * as "ask the user again", never as an empty credential. During a
     * rotation journal window both aliases are tried, so a crash
     * mid-rotate never orphans an entry.
     */
    fun secret(entry: VaultEntry): VaultSecret? {
        val sealed = secrets.getString(entry.id, null) ?: return null
        val keys = ArrayList<SecretKey>()
        // A Keystore failure (key invalidated, alias gone) reads as
        // "cannot open", never as a crash on the use path.
        runCatching { keys += currentKey() }
        rotateJournal()?.let { (oldAlias, newAlias) ->
            keyForAlias?.let { forAlias ->
                // Never mint a replacement for a journal alias that is
                // gone: it would open nothing and hide the loss.
                for (alias in listOf(newAlias, oldAlias)) {
                    if (keyExists?.invoke(alias) == false) continue
                    runCatching { keys += forAlias(alias) }
                }
            }
        }
        for (key in keys) {
            val plain = VaultCrypto.open(key, sealed) ?: continue
            return runCatching { json.decodeFromString<VaultSecret>(plain) }.getOrNull()
        }
        return null
    }

    fun markUsed(entry: VaultEntry) = synchronized(lock) {
        writeEntries(entries().map {
            if (it.id == entry.id) it.copy(lastUsedAtMs = clock()) else it
        })
    }

    // ── use-once claim ──────────────────────────────────────────────────────

    /**
     * Atomically claim a use-once entry for one use. Returns a claim token
     * (> 0) the caller holds until the use is dispatched, 0 when the entry
     * is not use-once (nothing to claim), or -1 when the entry is gone or
     * already claimed by a parallel use — that second use must be refused,
     * not run with the same credential. A claim older than
     * [USE_ONCE_CLAIM_TTL_MS] is abandoned and may be reclaimed.
     */
    fun claimUseOnce(entry: VaultEntry): Long = synchronized(lock) {
        val current = entries().firstOrNull { it.id == entry.id } ?: return -1L
        if (!current.useOnce) return 0L
        val now = clock()
        if (current.claimedAtMs > 0 && now - current.claimedAtMs < USE_ONCE_CLAIM_TTL_MS) {
            return -1L
        }
        writeEntries(entries().map {
            if (it.id == entry.id) it.copy(claimedAtMs = now) else it
        })
        now
    }

    /** Release a claim whose use never dispatched (approval denied, open failed). */
    fun releaseUseOnceClaim(entry: VaultEntry, token: Long) {
        if (token <= 0L) return
        synchronized(lock) {
            writeEntries(entries().map {
                if (it.id == entry.id && it.claimedAtMs == token) {
                    it.copy(claimedAtMs = 0L)
                } else {
                    it
                }
            })
        }
    }

    // ── audit ledger ────────────────────────────────────────────────────────

    /** Newest first, at most [limit]. Metadata only, never values. */
    fun auditEvents(limit: Int = 100): List<VaultAuditEvent> {
        val raw = metadata.getString(KEY_AUDIT, null) ?: return emptyList()
        val all = runCatching {
            json.decodeFromString<List<VaultAuditEvent>>(raw)
        }.getOrDefault(emptyList())
        return all.takeLast(limit).reversed()
    }

    fun recordAudit(
        event: String,
        entry: VaultEntry?,
        scope: String,
        result: String,
        approvalMode: VaultApprovalMode? = null,
        target: String = "",
    ) = synchronized(lock) {
        recordAuditLocked(event, entry, scope, result, approvalMode, target)
    }

    private fun recordAuditLocked(
        event: String,
        entry: VaultEntry?,
        scope: String,
        result: String,
        approvalMode: VaultApprovalMode? = null,
        target: String = "",
    ) {
        val raw = metadata.getString(KEY_AUDIT, null)
        val all = if (raw == null) {
            emptyList()
        } else {
            runCatching { json.decodeFromString<List<VaultAuditEvent>>(raw) }
                .getOrDefault(emptyList())
        }
        val next = (all + VaultAuditEvent(
            atMs = clock(),
            event = event,
            entryName = entry?.name.orEmpty(),
            entryRef = entry?.ref.orEmpty(),
            scope = scope,
            result = result,
            approvalMode = approvalMode?.wire.orEmpty(),
            target = target,
        )).takeLast(MAX_AUDIT_EVENTS)
        metadata.edit().putString(KEY_AUDIT, json.encodeToString(next)).commit()
    }

    // ── key rotation ────────────────────────────────────────────────────────

    /** Outcome of [rotateKey]: entries re-sealed, or why nothing changed. */
    data class RotateResult(val rotated: Int, val error: String? = null)

    private fun currentAlias(): String =
        metadata.getString(KEY_KEY_ALIAS, null)?.takeIf { it.isNotBlank() }
            ?: VaultCrypto.KEY_ALIAS

    private fun currentKey(): SecretKey {
        val alias = currentAlias()
        // Entries sealed under an alias that no longer exists: fail
        // loudly instead of letting keyForAlias mint a fresh key that
        // silently orphans everything already stored. With no entries
        // there is nothing to orphan, so first creation proceeds.
        if (keyExists?.invoke(alias) == false && entries().isNotEmpty()) {
            throw IllegalStateException(
                "The vault's Keystore key is missing; stored credentials " +
                    "cannot be opened on this device.",
            )
        }
        return keyForAlias?.invoke(alias) ?: keyProvider()
    }

    /** (oldAlias, newAlias) while a rotation is in flight, else null. */
    private fun rotateJournal(): Pair<String, String>? {
        val raw = metadata.getString(KEY_ROTATE_JOURNAL, null) ?: return null
        val parts = raw.split('\n')
        return if (parts.size == 2 && parts.all { it.isNotBlank() }) {
            parts[0] to parts[1]
        } else {
            null
        }
    }

    /**
     * Re-seal every entry under a fresh Keystore key. All-or-nothing from
     * the caller's side: every value is opened first (any failure aborts
     * before a single write), then a journal naming both aliases is
     * committed before the re-sealed values, so a crash anywhere leaves
     * the vault readable under one alias or the other and
     * [recoverRotate] rolls it forward. The old key is deleted only after
     * the new alias is committed and the journal cleared.
     */
    fun rotateKey(): RotateResult = synchronized(lock) {
        val forAlias = keyForAlias
            ?: return RotateResult(0, "Key rotation is not available in this build.")
        recoverRotateLocked()
        val all = entries()
        val opened = ArrayList<Pair<VaultEntry, VaultSecret>>()
        for (entry in all) {
            val secret = secret(entry)
                ?: return RotateResult(
                    0,
                    "Entry \"${entry.name}\" cannot be opened with the current key, " +
                        "so nothing was rotated. Replace it, then rotate again.",
                ).also {
                    recordAuditLocked("rotate_failed", entry, "settings", "failed")
                }
            opened += entry to secret
        }
        val oldAlias = currentAlias()
        val newAlias = "${VaultCrypto.KEY_ALIAS}_${clock()}_" +
            UUID.randomUUID().toString().take(8)
        val newKey = runCatching { forAlias(newAlias) }.getOrElse {
            return RotateResult(0, "Could not create a new Keystore key; nothing was rotated.")
        }
        val journalOk = metadata.edit()
            .putString(KEY_ROTATE_JOURNAL, "$oldAlias\n$newAlias")
            .commit()
        if (!journalOk) {
            deleteKeyAlias?.invoke(newAlias)
            return RotateResult(0, "Could not start rotation; nothing was rotated.")
        }
        val editor = secrets.edit()
        val sealedAll = runCatching {
            for ((entry, secret) in opened) {
                editor.putString(entry.id, VaultCrypto.seal(newKey, json.encodeToString(secret)))
            }
        }.isSuccess
        if (!sealedAll) {
            // Journal stays: recovery rolls forward per entry, or aborts
            // keeping the old key if something cannot be opened.
            recoverRotateLocked()
            return RotateResult(0, "Rotation was interrupted and recovered; check the audit list.")
        }
        if (!editor.commit()) {
            // Journal stays: recovery rolls forward per entry.
            recoverRotateLocked()
            return RotateResult(0, "Rotation was interrupted and recovered; check the audit list.")
        }
        metadata.edit()
            .putString(KEY_KEY_ALIAS, newAlias)
            .remove(KEY_ROTATE_JOURNAL)
            .commit()
        if (oldAlias != newAlias) deleteKeyAlias?.invoke(oldAlias)
        recordAuditLocked("rotate", null, "settings", "ok")
        RotateResult(opened.size)
    }

    /**
     * Finish an interrupted rotation, if any: every entry that still
     * opens under the old alias is re-sealed under the new one, then the
     * new alias becomes current and the old key is deleted. Safe to call
     * on every store open; a no-op without a journal.
     */
    fun recoverRotate(): Boolean = synchronized(lock) { recoverRotateLocked() }

    private fun recoverRotateLocked(): Boolean {
        val (oldAlias, newAlias) = rotateJournal() ?: return false
        val forAlias = keyForAlias ?: return false
        val newKey = runCatching { forAlias(newAlias) }.getOrNull() ?: return false
        // A missing old alias is not recreated: entries still sealed
        // under it are unopenable, and recovery must say so instead of
        // committing the new alias and deleting the old key's record.
        val oldKey = if (keyExists?.invoke(oldAlias) == false) {
            null
        } else {
            runCatching { forAlias(oldAlias) }.getOrNull()
        }
        val editor = secrets.edit()
        var changed = false
        for (entry in entries()) {
            val sealed = secrets.getString(entry.id, null)
            if (sealed == null || VaultCrypto.open(newKey, sealed) != null) {
                if (sealed != null) continue
                // No sealed payload at all: already broken, and deleting
                // the old key cannot make it worse — but do not paper
                // over it by declaring recovery complete.
                recordAuditLocked("rotate_failed", entry, "settings", "failed")
                return false
            }
            val plain = oldKey?.let { VaultCrypto.open(it, sealed) }
            if (plain == null) {
                // Opens under neither key. Keep the journal and the old
                // key: a transient failure must not become permanent
                // loss. The user can replace/delete the entry, after
                // which recovery can finish.
                recordAuditLocked("rotate_failed", entry, "settings", "failed")
                return false
            }
            val resealed = runCatching { VaultCrypto.seal(newKey, plain) }.getOrNull()
                ?: return false
            editor.putString(entry.id, resealed)
            changed = true
        }
        if (changed && !editor.commit()) return false
        metadata.edit()
            .putString(KEY_KEY_ALIAS, newAlias)
            .remove(KEY_ROTATE_JOURNAL)
            .commit()
        if (oldAlias != newAlias) deleteKeyAlias?.invoke(oldAlias)
        recordAuditLocked("rotate", null, "settings", "recovered")
        return true
    }

    // ── use policy (Settings › Secure vault) ────────────────────────────────
    // Stored in the metadata prefs (already backup-excluded with the rest of
    // the vault), read fresh at every use so a change takes effect at once —
    // including mid-conversation, over grants already given.

    /**
     * Approval mode. An explicitly configured mode always wins and is
     * never rewritten by migration. When nothing was ever configured,
     * the effective mode is decided once and stamped into prefs:
     *  - a legacy strict toggle that was on becomes
     *    [VaultApprovalMode.STRICT]; a toggle present but off means the
     *    user lived with the old first-use default, so it becomes
     *    [VaultApprovalMode.FIRST_USE] — upgrading must not silently
     *    drop the prompt they had;
     *  - no toggle but entries already stored (a vault from before
     *    approval modes existed) likewise keeps FIRST_USE;
     *  - a genuinely new, empty vault gets the [VaultApprovalMode.NEVER]
     *    default: existing entries are used without asking, and only a
     *    missing entry prompts (the fill form). [put] stamps the same
     *    decision when the first entry is created, so a new vault is
     *    never mistaken for a legacy one on the next read.
     * Change it any time in Settings › Secure vault › Protection; the
     * current mode is shown there.
     */
    var approvalMode: VaultApprovalMode
        get() = synchronized(lock) {
            VaultApprovalMode.fromWire(metadata.getString(KEY_APPROVAL_MODE, null))
                ?: stampApprovalModeIfUnconfiguredLocked(entries().isNotEmpty())
        }
        set(value) = synchronized(lock) {
            val previous = approvalMode
            metadata.edit()
                .putString(KEY_APPROVAL_MODE, value.wire)
                // Mirror for a downgrade: an older build reads the toggle.
                .putBoolean(KEY_STRICT_MODE, value == VaultApprovalMode.STRICT)
                .commit()
            if (previous != value) {
                recordAuditLocked("protection", null, "settings", "approval:${value.wire}")
            }
            Unit
        }

    /**
     * Decide and persist the approval mode for a vault that never
     * configured one (see [approvalMode]). Caller holds [lock]. Returns
     * the mode now in force; an already-configured mode is returned
     * untouched.
     */
    private fun stampApprovalModeIfUnconfiguredLocked(
        entriesExist: Boolean,
    ): VaultApprovalMode {
        VaultApprovalMode.fromWire(metadata.getString(KEY_APPROVAL_MODE, null))
            ?.let { return it }
        val decided = when {
            metadata.contains(KEY_STRICT_MODE) ->
                if (metadata.getBoolean(KEY_STRICT_MODE, false)) {
                    VaultApprovalMode.STRICT
                } else {
                    VaultApprovalMode.FIRST_USE
                }
            entriesExist -> VaultApprovalMode.FIRST_USE
            else -> VaultApprovalMode.NEVER
        }
        metadata.edit()
            .putString(KEY_APPROVAL_MODE, decided.wire)
            .putBoolean(KEY_STRICT_MODE, decided == VaultApprovalMode.STRICT)
            .commit()
        return decided
    }

    /** Legacy shim: strict on/off. Setting false selects Never ask. */
    var strictMode: Boolean
        get() = approvalMode == VaultApprovalMode.STRICT
        set(value) {
            approvalMode = if (value) VaultApprovalMode.STRICT else VaultApprovalMode.NEVER
        }

    /**
     * May a credential be injected into a shell command's environment?
     * Default on. Off closes the honest limit named at the top of this
     * file — a command can print its own environment — leaving only
     * origin-bound web_fetch header injection, where the value never
     * enters an agent-controlled process.
     */
    var shellAllowed: Boolean
        get() = metadata.getBoolean(KEY_ALLOW_SHELL, true)
        set(value) = synchronized(lock) {
            val previous = shellAllowed
            metadata.edit().putBoolean(KEY_ALLOW_SHELL, value).commit()
            if (previous != value) {
                recordAuditLocked(
                    "protection", null, "settings",
                    if (value) "shell:on" else "shell:off",
                )
            }
            Unit
        }

    private fun writeEntries(list: List<VaultEntry>) {
        metadata.edit().putString(KEY_ENTRIES, json.encodeToString(list)).commit()
    }

    companion object {
        const val KEY_ENTRIES = "entries"
        const val KEY_STRICT_MODE = "strict_mode"
        const val KEY_APPROVAL_MODE = "approval_mode"
        const val KEY_ALLOW_SHELL = "allow_shell"
        const val KEY_AUDIT = "audit"
        const val KEY_KEY_ALIAS = "key_alias"
        const val KEY_ROTATE_JOURNAL = "rotate_journal"
        const val MAX_AUDIT_EVENTS = 200

        /**
         * How long a use-once claim blocks a parallel use. Must outlive
         * the longest dispatched use: a shell command may run 60 minutes
         * (the shell_execute timeout cap), plus bash install/queue time
         * between resolving and starting. A shorter TTL let a parallel
         * call reclaim and dispatch the same credential mid-run.
         */
        const val USE_ONCE_CLAIM_TTL_MS: Long = 75 * 60_000L

        /** "https://API.Example.com:8443/path" -> "api.example.com"; "*.example.com" stays. */
        fun normalizeHost(raw: String): String {
            var host = raw.trim().lowercase()
            if (host.isEmpty()) return ""
            host = host.substringAfter("://", host)
            host = host.substringBefore('/').substringBefore('?').substringBefore('#')
            host = host.substringAfter('@', host)
            if (host.startsWith("[")) {
                // Bracketed IPv6 literal: keep the brackets, drop any port.
                val close = host.indexOf(']')
                if (close > 0) host = host.substring(0, close + 1)
                return host
            }
            // Strip a port, but keep a wildcard prefix intact.
            val colon = host.lastIndexOf(':')
            if (colon > 0 && host.substring(colon + 1).all { it.isDigit() }) {
                host = host.substring(0, colon)
            }
            return host.trim().trimEnd('.')
        }

        /** A parsed binding: scheme/port null = legacy host-only. */
        data class Binding(val scheme: String?, val host: String, val port: Int?)

        /**
         * Parse a binding as typed in Settings or passed to vault_request.
         * "https://api.example.com[:port]" pins scheme + host + port (the
         * default port when omitted); a bare "api.example.com" /
         * "*.example.com" is a legacy host-only binding (host pinned,
         * https only); a bare "api.example.com:8443" pins
         * https + that port. Null when the text is not a usable binding
         * (bad scheme, userinfo, spaces, out-of-range port, empty host) —
         * callers refuse it instead of storing something that never
         * matches. Empty input parses to an unbound binding.
         */
        fun parseBinding(raw: String): Binding? {
            var text = raw.trim().lowercase()
            if (text.isEmpty()) return Binding(null, "", null)
            var scheme: String? = null
            if (text.contains("://")) {
                scheme = text.substringBefore("://")
                if (scheme != "http" && scheme != "https") return null
                text = text.substringAfter("://")
            }
            text = text.substringBefore('/').substringBefore('?').substringBefore('#')
            if (text.isEmpty() || text.contains('@') || text.any { it.isWhitespace() }) {
                return null
            }
            var port: Int? = null
            var host: String
            if (text.startsWith("[")) {
                val close = text.indexOf(']')
                if (close <= 0) return null
                host = text.substring(0, close + 1)
                val rest = text.substring(close + 1)
                if (rest.isNotEmpty()) {
                    if (!rest.startsWith(":")) return null
                    port = rest.substring(1).toIntOrNull() ?: return null
                }
                if (!host.contains(':')) return null
            } else {
                val colon = text.lastIndexOf(':')
                if (colon > 0) {
                    val portText = text.substring(colon + 1)
                    if (portText.isEmpty() || !portText.all { it.isDigit() }) return null
                    port = portText.toIntOrNull() ?: return null
                    host = text.substring(0, colon)
                    // A bare host:port pins https, like an explicit origin.
                    if (scheme == null) scheme = "https"
                } else {
                    host = text
                }
            }
            host = host.trimEnd('.')
            if (port != null && port !in 1..65535) return null
            if (!isValidBindingHost(host)) return null
            return Binding(scheme, host, port)
        }

        private fun isValidBindingHost(host: String): Boolean {
            if (host.isEmpty() || host.length > 253) return false
            if (host.startsWith("[") && host.endsWith("]")) {
                return host.contains(':')
            }
            val bare = host.removePrefix("*.")
            if (bare.isEmpty() || bare.contains('*')) return false
            if (bare.all { it.isDigit() || it == '.' }) {
                val octets = bare.split('.')
                return octets.size == 4 &&
                    octets.all { it.isNotEmpty() && (it.toIntOrNull() ?: 256) in 0..255 }
            }
            return bare.split('.').all { label ->
                label.isNotEmpty() && label.length <= 63 &&
                    label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                    label.all { it.isLetterOrDigit() || it == '-' || it == '_' }
            }
        }

        /**
         * Canonical stored form of a binding, or null when invalid.
         * Origin bindings store "scheme://host" plus ":port" only when
         * non-default; matching fills the default port back in, so the
         * port is pinned either way.
         */
        fun normalizeBinding(raw: String): String? {
            val binding = parseBinding(raw) ?: return null
            if (binding.host.isEmpty()) return ""
            val scheme = binding.scheme ?: return binding.host
            val port = binding.port
            return if (port == null || port == VaultOrigin.defaultPort(scheme)) {
                "$scheme://${binding.host}"
            } else {
                "$scheme://${binding.host}:$port"
            }
        }

        private fun hostMatches(boundHost: String, targetHost: String): Boolean {
            val target = VaultOrigin.normalizeHostName(targetHost)
            if (target.isEmpty()) return false
            return if (boundHost.startsWith("*.")) {
                val suffix = boundHost.substring(1) // ".example.com"
                target.endsWith(suffix) && target.length > suffix.length
            } else {
                // Binding hosts keep IPv6 brackets; targets do not.
                target == VaultOrigin.normalizeHostName(boundHost)
            }
        }

        /**
         * May an entry bound to [bound] be sent to [target] by web_fetch?
         * An unbound entry may be sent nowhere: without a binding there
         * is no origin the credential is known to belong to, and
         * Never-ask must not turn that into "any public origin". A
         * legacy host-only binding pins the host and reads https-only
         * (never plaintext http, whatever port https is on); an origin
         * binding pins scheme + host + port exactly. Wildcards cover
         * subdomains only, not the apex.
         */
        fun originAllowed(bound: String, target: VaultOrigin): Boolean {
            val binding = parseBinding(bound) ?: return false
            if (binding.host.isEmpty()) return false
            if (!hostMatches(binding.host, target.host)) return false
            val scheme = binding.scheme ?: return target.scheme == "https"
            if (scheme != target.scheme) return false
            val port = binding.port ?: VaultOrigin.defaultPort(scheme)
            return port == target.port
        }

        /**
         * True when [bound] explicitly pins scheme + port and [target]
         * is exactly that origin — the only case where web_fetch may use
         * a non-standard port (the user bound that port on purpose).
         * A legacy host-only binding pins neither, so it never qualifies.
         */
        fun bindingPinsOrigin(bound: String, target: VaultOrigin): Boolean {
            val binding = parseBinding(bound) ?: return false
            val scheme = binding.scheme ?: return false
            if (scheme != target.scheme) return false
            if (!hostMatches(binding.host, target.host)) return false
            val port = binding.port ?: VaultOrigin.defaultPort(scheme)
            return port == target.port
        }

        /**
         * Host-only view of [originAllowed], kept for callers that only
         * know a host: an origin binding still answers by its host here,
         * so prefer [originAllowed] wherever the scheme/port are known.
         * Unbound answers false, matching [originAllowed].
         */
        fun hostAllowed(boundHost: String, targetHost: String): Boolean {
            val binding = parseBinding(boundHost) ?: return false
            if (binding.host.isEmpty()) return false
            return hostMatches(binding.host, normalizeHost(targetHost))
        }
    }
}

/** Android facade: one store per process over the real prefs + Keystore key. */
object SecureVault {
    const val PREFS = "secure_vault"
    const val SECRETS = "secure_vault_secrets"

    @Volatile
    private var store: SecureVaultStore? = null

    fun store(context: Context): SecureVaultStore =
        store ?: synchronized(this) {
            store ?: SecureVaultStore(
                metadata = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
                secrets = EncryptedPrefsFactory.safeCreate(context, SECRETS),
                keyProvider = { VaultCrypto.keystoreKey() },
                keyForAlias = { alias -> VaultCrypto.keystoreKey(alias) },
                deleteKeyAlias = { alias -> VaultCrypto.deleteKey(alias) },
                keyExists = { alias -> VaultCrypto.keyExists(alias) },
            ).also {
                // Roll an interrupted key rotation forward before any use.
                runCatching { it.recoverRotate() }
                store = it
            }
        }
}
