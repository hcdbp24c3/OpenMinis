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
 * shell command's environment or one web_fetch header — and exact copies are
 * scrubbed from tool output before the model or the transcript sees them.
 *
 * Storage split, same shape as GitVault:
 *  - metadata (name, kind, host binding, timestamps) in plain prefs, so the
 *    list is cheap and a keystore reset can never hide what exists;
 *  - the secret payload in an [EncryptedPrefsFactory] store, additionally
 *    sealed with this vault's own Android Keystore AES-256-GCM key, so even
 *    the factory's plain-text fallback (keystore orphaned after a device
 *    transfer) only ever holds ciphertext.
 *
 * The vault is NOT materialised into the sandbox filesystem (unlike Git
 * vault's ~/.git-credentials): there is no file for file_read or a shell
 * command to cat. The only way out is app-side injection into an approved
 * command/fetch, and that is a deliberate, honest limit: an approved command
 * can print its own environment, which is why use is approval-gated,
 * host-bound where a host is named, and output-scrubbed. The user can close
 * that limit in Settings › Secure vault: strict mode asks approval on every
 * use, and turning shell use off leaves only host-bound web_fetch headers.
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

@Serializable
data class VaultEntry(
    val id: String,
    /** Human name the user and agent refer to ("Coolify API key"). Unique, case-insensitive. */
    val name: String,
    val kind: VaultKind = VaultKind.API_KEY,
    /**
     * Host this credential may be sent to ("api.example.com", "*.example.com").
     * Empty = not host-bound (shell env use still needs approval). A bound
     * entry is refused for web_fetch to any other host.
     */
    val host: String = "",
    /** Deleted by the app after its first successful use. */
    val useOnce: Boolean = false,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val lastUsedAtMs: Long = 0L,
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

    /** This vault's own Keystore key, created on first use. */
    fun keystoreKey(alias: String = KEY_ALIAS): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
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

    const val KEY_ALIAS = "openminis_secure_vault"
}

/**
 * Exact-value scrubbing. Pattern redaction (SecretRedactor) cannot know a
 * vault value's shape; this removes the literal value wherever a tool result
 * echoes it. Values shorter than [MIN_SCRUB_LENGTH] are left alone — scrubbing
 * "1234" would mangle ordinary output, and such a value is not a credential.
 */
object VaultScrubber {
    const val MIN_SCRUB_LENGTH = 6
    const val MASK = "[VAULT-SECRET]"

    fun scrub(text: String, values: Collection<String>): String {
        if (text.isEmpty()) return text
        var out = text
        // Longest first, so a value that contains another is removed whole.
        for (value in values.filter { it.length >= MIN_SCRUB_LENGTH }.sortedByDescending { it.length }) {
            if (out.contains(value)) out = out.replace(value, MASK)
        }
        return out
    }
}

/**
 * Values injected during this process, remembered only so tool output can be
 * scrubbed of their exact text. In-memory only; never persisted or logged.
 */
object VaultSessionSecrets {
    private val values = java.util.Collections.synchronizedSet(HashSet<String>())

    fun register(secret: VaultSecret) {
        if (secret.secret.length >= VaultScrubber.MIN_SCRUB_LENGTH) values.add(secret.secret)
        if (secret.username.length >= VaultScrubber.MIN_SCRUB_LENGTH) values.add(secret.username)
    }

    fun scrub(text: String): String {
        if (values.isEmpty()) return text
        return VaultScrubber.scrub(text, synchronized(values) { values.toList() })
    }

    internal fun clearForTest() = values.clear()
}

/**
 * The store. Backend seams (metadata prefs, sealed-secret prefs, key) are
 * constructor parameters so unit tests run the whole store over fakes; the
 * Android facade below wires the real ones.
 */
class SecureVaultStore(
    private val metadata: SharedPreferences,
    private val secrets: SharedPreferences,
    private val keyProvider: () -> SecretKey,
    private val clock: () -> Long = System::currentTimeMillis,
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

    /** Create or replace by name (case-insensitive). Returns the stored entry. */
    fun put(
        name: String,
        kind: VaultKind,
        host: String,
        secret: VaultSecret,
        useOnce: Boolean = false,
    ): VaultEntry = synchronized(lock) {
        val now = clock()
        val existing = entries().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
        val entry = VaultEntry(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = name.trim(),
            kind = kind,
            host = normalizeHost(host),
            useOnce = useOnce,
            createdAtMs = existing?.createdAtMs ?: now,
            updatedAtMs = now,
            lastUsedAtMs = existing?.lastUsedAtMs ?: 0L,
        )
        writeEntries(entries().filterNot { it.id == entry.id } + entry)
        secrets.edit()
            .putString(entry.id, VaultCrypto.seal(keyProvider(), json.encodeToString(secret)))
            .commit()
        entry
    }

    /** Replace only the secret payload of an existing entry (Settings "replace"). */
    fun replaceSecret(id: String, secret: VaultSecret): Boolean = synchronized(lock) {
        val entry = entry(id) ?: return false
        secrets.edit()
            .putString(entry.id, VaultCrypto.seal(keyProvider(), json.encodeToString(secret)))
            .commit()
        writeEntries(entries().map {
            if (it.id == entry.id) it.copy(updatedAtMs = clock()) else it
        })
        true
    }

    fun delete(idOrRefOrName: String): Boolean = synchronized(lock) {
        val entry = entry(idOrRefOrName) ?: return false
        writeEntries(entries().filterNot { it.id == entry.id })
        secrets.edit().remove(entry.id).commit()
        true
    }

    /**
     * The secret for [entry], or null when it cannot be opened (keystore key
     * gone after a transfer, entry deleted). Callers must treat null as
     * "ask the user again", never as an empty credential.
     */
    fun secret(entry: VaultEntry): VaultSecret? {
        val sealed = secrets.getString(entry.id, null) ?: return null
        val plain = VaultCrypto.open(keyProvider(), sealed) ?: return null
        return runCatching { json.decodeFromString<VaultSecret>(plain) }.getOrNull()
    }

    fun markUsed(entry: VaultEntry) = synchronized(lock) {
        writeEntries(entries().map {
            if (it.id == entry.id) it.copy(lastUsedAtMs = clock()) else it
        })
    }

    // ── use policy (Settings › Secure vault toggles) ────────────────────────
    // Stored in the metadata prefs (already backup-excluded with the rest of
    // the vault), read fresh at every use so a toggle takes effect at once —
    // including mid-conversation, over grants already given.

    /**
     * Strict mode: every vault use asks approval, not just the first per
     * conversation. Default off — the shipped first-use-per-conversation
     * behaviour.
     */
    var strictMode: Boolean
        get() = metadata.getBoolean(KEY_STRICT_MODE, false)
        set(value) = synchronized(lock) {
            metadata.edit().putBoolean(KEY_STRICT_MODE, value).commit()
            Unit
        }

    /**
     * May a credential be injected into a shell command's environment?
     * Default on (shipped behaviour). Off closes the honest limit named at
     * the top of this file — an approved command can print its own
     * environment — leaving only host-bound web_fetch header injection,
     * where the value never enters an agent-controlled process.
     */
    var shellAllowed: Boolean
        get() = metadata.getBoolean(KEY_ALLOW_SHELL, true)
        set(value) = synchronized(lock) {
            metadata.edit().putBoolean(KEY_ALLOW_SHELL, value).commit()
            Unit
        }

    private fun writeEntries(list: List<VaultEntry>) {
        metadata.edit().putString(KEY_ENTRIES, json.encodeToString(list)).commit()
    }

    companion object {
        const val KEY_ENTRIES = "entries"
        const val KEY_STRICT_MODE = "strict_mode"
        const val KEY_ALLOW_SHELL = "allow_shell"

        /** "https://API.Example.com:8443/path" -> "api.example.com"; "*.example.com" stays. */
        fun normalizeHost(raw: String): String {
            var host = raw.trim().lowercase()
            if (host.isEmpty()) return ""
            host = host.substringAfter("://", host)
            host = host.substringBefore('/').substringBefore('?').substringBefore('#')
            host = host.substringAfter('@', host)
            // Strip a port, but keep a wildcard prefix intact.
            val colon = host.lastIndexOf(':')
            if (colon > 0 && host.substring(colon + 1).all { it.isDigit() }) {
                host = host.substring(0, colon)
            }
            return host.trim().trimEnd('.')
        }

        /**
         * May an entry bound to [boundHost] be sent to [targetHost]?
         * Unbound entries may go anywhere the user approves; bound ones match
         * exactly or by "*.domain" wildcard (subdomains only, not the apex —
         * the same rule GitVault uses).
         */
        fun hostAllowed(boundHost: String, targetHost: String): Boolean {
            val bound = normalizeHost(boundHost)
            if (bound.isEmpty()) return true
            val target = normalizeHost(targetHost)
            if (target.isEmpty()) return false
            return if (bound.startsWith("*.")) {
                val suffix = bound.substring(1) // ".example.com"
                target.endsWith(suffix) && target.length > suffix.length
            } else {
                target == bound
            }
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
            ).also { store = it }
        }
}
