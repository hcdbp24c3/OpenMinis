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
    /**
     * Key of the sealed payload in the secrets store. Empty = the entry
     * id itself (entries as first created, and every entry from older
     * versions). Replacing the secret writes the new sealed payload
     * under a fresh versioned key first and only then commits metadata
     * pointing at it, so a crash mid-replace leaves the old metadata
     * with the old secret — never new binding with old value or the
     * reverse. The superseded key is removed after the commit (and
     * swept at store open if a crash beat the removal).
     */
    val secretKey: String = "",
) {
    /** Where this entry's sealed payload lives. */
    val sealedKey: String get() = secretKey.ifEmpty { id }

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
 * URL-safe, padded and unpadded, wrapped, newline-appended), base32,
 * base58, URL/form encoding (upper and lower percent hex,
 * percent-encode-every-byte, mixed-case percent via pattern), hex
 * (mixed case via pattern), quoted-printable, HTML entities,
 * JSON/unicode-escaped, and the reversed string. Derived forms beyond
 * base64/URL-encoding register only for secrets of at least
 * [DERIVED_MIN_BYTES] bytes: the hex of a 3-char secret is a
 * common-looking string and masking it would corrupt unrelated output;
 * the reversed form additionally needs a digit, symbol or mixed case, so
 * a plain lowercase word's reverse (a real word itself) is not masked.
 * A value split, hashed, or transformed further is not caught — scrubbing
 * is a safety net over output, not a boundary against the command itself.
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
            // Capped: 36 wrapped copies of a multi-KB form are pure
            // registration-time memory/CPU; the exact and unwrapped
            // encoded forms above still cover a large secret.
            if (b64.length <= MAX_WRAPPED_FORM_CHARS) {
                for (form in listOf(b64, b64.trimEnd('='))) {
                    for (width in listOf(32, 40, 48, 56, 64, 76, 80, 100, 120)) {
                        out += wrapColumns(form, width, "\n")
                        out += wrapColumns(form, width, "\r\n")
                    }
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
            // Less common encodings a command or a server echo may emit.
            // Each is a distinctive, self-delimiting form of the whole
            // value, so masking it does not touch ordinary output.
            val b32 = base32Encode(bytes, hexAlphabet = false)
            val b32Hex = base32Encode(bytes, hexAlphabet = true)
            for (form in listOf(b32, b32Hex)) {
                out += form
                out += form.trimEnd('=')
                out += form.lowercase()
                out += form.lowercase().trimEnd('=')
            }
            // base58 is O(n^2); past the cap its form is not registered
            // (a >1 KiB secret's base58 echo is not a realistic leak
            // shape, and registration runs on the settings save path).
            if (bytes.size <= MAX_BASE58_BYTES) out += base58Encode(bytes)
            out += quotedPrintableForms(bytes)
            out += htmlEntityForms(value)
            // Full \uXXXX for every character (ensure_ascii only escapes
            // some): distinctive at this length, never ordinary text.
            for (upper in listOf(false, true)) {
                out += value.map { ch ->
                    val hex = "%04x".format(ch.code)
                    "\\u" + if (upper) hex.uppercase() else hex
                }.joinToString("")
            }
            if (reversedWorthScrubbing(value)) out += value.reversed()
        }
        return out.filter { it.isNotEmpty() }.sortedByDescending { it.length }
    }

    /**
     * Canonical forms matched whitespace-insensitively, so base64 wrapped
     * at an arbitrary width or hex grouped with spaces still masks.
     * Compiled patterns; no literal braces, safe for Android's ICU regex.
     */
    fun flexiblePatterns(value: String): List<Regex> {
        val forms = flexiblePatternsWithForms(value)
        if (forms.isEmpty()) return emptyList()
        val cacheKey = sha256Hex(value.toByteArray(Charsets.UTF_8))
        synchronized(patternCache) {
            patternListCache[cacheKey]?.let { return it }
            val list = forms.map { it.second }
            patternListCache[cacheKey] = list
            return list
        }
    }

    /**
     * [flexiblePatterns] paired with the canonical form each pattern
     * matches, so the scrub prefilter can probe for the form's prefix
     * before paying for a regex scan (see [Prepared]).
     */
    internal fun flexiblePatternsWithForms(value: String): List<Pair<String, Regex>> {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size < DERIVED_MIN_BYTES) return emptyList()
        // Compiling a pattern per scrub call was pure repeated CPU on
        // every tool output line; cache by the value's hash (never the
        // value itself as a key), bounded so a long process cannot grow
        // it without limit.
        val cacheKey = sha256Hex(bytes)
        synchronized(patternCache) {
            patternCache[cacheKey]?.let { return it }
        }
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        // The newline-appended form (`echo $KEY | base64`) wrapped at an
        // arbitrary width is covered the same way.
        val eolB64 = java.util.Base64.getEncoder()
            .encodeToString((value + "\n").toByteArray(Charsets.UTF_8))
        val b32 = base32Encode(bytes, hexAlphabet = false)
        val forms = listOf(
            b64, b64.trimEnd('='),
            java.util.Base64.getUrlEncoder().encodeToString(bytes),
            eolB64, eolB64.trimEnd('='),
            b32, b32.trimEnd('='), b32.lowercase().trimEnd('='),
        ).distinct().filter { it.length in 12..MAX_FLEXIBLE_FORM_CHARS }
            .let { base ->
                if (bytes.size <= MAX_BASE58_BYTES) {
                    (base + base58Encode(bytes)).distinct()
                        .filter { it.length in 12..MAX_FLEXIBLE_FORM_CHARS }
                } else {
                    base
                }
            }
        val patterns = ArrayList<Pair<String, Regex>>()
        patterns += forms.sortedByDescending { it.length }.map { form ->
            form to Regex(
                form.map { Regex.escape(it.toString()) }.joinToString("[ \\t\\r\\n]*"),
            )
        }
        // Mixed-case hex and mixed-case percent-every-byte: each hex
        // digit matches either case, whitespace may intervene. No
        // literal braces, safe for Android's ICU regex.
        if (hex.length in 12..MAX_FLEXIBLE_FORM_CHARS) {
            patterns += hex to Regex(
                hex.map { ch ->
                    if (ch in 'a'..'f') "[${ch}${ch.uppercaseChar()}]" else ch.toString()
                }.joinToString("[ \\t\\r\\n]*"),
            )
        }
        val percentEvery = bytes.joinToString("") { "%%%02x".format(it.toInt() and 0xff) }
        if (percentEvery.length in 12..MAX_FLEXIBLE_FORM_CHARS) {
            patterns += percentEvery to Regex(
                percentEvery.map { ch ->
                    if (ch in 'a'..'f') "[${ch}${ch.uppercaseChar()}]"
                    else Regex.escape(ch.toString())
                }.joinToString("[ \\t\\r\\n]*"),
            )
        }
        synchronized(patternCache) {
            if (patternCache.size >= MAX_CACHED_PATTERN_SETS) {
                patternCache.clear()
                patternListCache.clear()
            }
            patternCache[cacheKey] = patterns
        }
        return patterns
    }

    /**
     * Longest encoded form matched whitespace-insensitively. Literal
     * wrapped variants cover common widths beyond this; the cap keeps a
     * multi-KB secret's pattern compile/scan cost bounded.
     */
    const val MAX_FLEXIBLE_FORM_CHARS = 2048

    /** Largest secret whose base58 form is registered (O(n^2) encode). */
    const val MAX_BASE58_BYTES = 1024

    /** Largest base64 form whose wrapped literal copies are registered. */
    const val MAX_WRAPPED_FORM_CHARS = 8192
    private const val MAX_CACHED_PATTERN_SETS = 64
    private val patternCache = HashMap<String, List<Pair<String, Regex>>>()
    private val patternListCache = HashMap<String, List<Regex>>()

    internal fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Test seam: how many pattern sets are cached. */
    internal fun cachedPatternSetsForTest(): Int =
        synchronized(patternCache) { patternCache.size }

    fun scrub(text: String, values: Collection<String>): String {
        if (text.isEmpty() || values.isEmpty()) return text
        val variants = values.flatMap { variants(it) }.distinct()
            .sortedByDescending { it.length }
        val patterns = values.flatMap { flexiblePatternsWithForms(it) }
        return Prepared(variants, patterns).scrub(text)
    }

    /**
     * A prepared scrub set: literal [variants] (longest first) plus
     * flexible [patterns] with their canonical forms, behind a cheap
     * single-pass prefilter.
     *
     * Scrubbing runs on every tool result and every live shell line,
     * and since scrub-after-restart the set holds every stored entry,
     * so the old shape — a `contains` per variant and a regex scan per
     * pattern, per line — was O(entries x output). Instead, each
     * variant/pattern contributes a short probe (its first
     * [PROBE_CHARS] non-whitespace characters, lowercased) to an
     * Aho-Corasick automaton. One pass over the text's whitespace-free
     * lowercase skeleton finds every probe that could match: a literal
     * variant present in the text has its probe in the skeleton, and a
     * whitespace-tolerant pattern match likewise has its form's probe
     * there (mixed-case hex/percent forms probe lowercase). Only
     * candidates then pay for the exact `contains`/regex work, so an
     * ordinary line costs one skeleton build plus one automaton pass,
     * however many entries are registered. Coverage is unchanged: the
     * probe is a necessary condition for every form, never a filter
     * that can drop a real match. After a replacement the scan repeats
     * (bounded), so a form assembled by an earlier mask joining two
     * halves is still caught, as the sequential scan caught it.
     */
    internal class Prepared(
        private val variants: List<String>,
        private val patterns: List<Pair<String, Regex>>,
    ) {
        /** Candidate ids: variant index, or variants.size + pattern index. */
        private val alwaysCandidates: List<Int>
        private val automaton: ProbeAutomaton

        init {
            val probes = ArrayList<Pair<String, Int>>()
            val always = ArrayList<Int>()
            fun addProbe(form: String, id: Int) {
                // Per-char lowercase, exactly as the skeleton is built:
                // String.lowercase() can expand a char (e.g. dotted
                // capital I) into two, which the skeleton never does,
                // and the probe would then never hit.
                val probe = form.filter { !it.isWhitespace() }
                    .map { it.lowercaseChar() }.joinToString("")
                    .take(PROBE_CHARS)
                if (probe.isEmpty()) always += id else probes += probe to id
            }
            variants.forEachIndexed { index, variant -> addProbe(variant, index) }
            patterns.forEachIndexed { index, (form, _) ->
                addProbe(form, variants.size + index)
            }
            alwaysCandidates = always
            automaton = ProbeAutomaton(probes)
        }

        val isEmpty: Boolean get() = variants.isEmpty() && patterns.isEmpty()

        fun scrub(text: String): String {
            if (text.isEmpty() || isEmpty) return text
            var out = text
            repeat(MAX_SCRUB_PASSES) {
                val candidates = candidatesIn(out)
                if (candidates.isEmpty()) return out
                var changed = false
                // Variants longest-first (the list order), as before.
                for (index in variants.indices) {
                    if (index !in candidates) continue
                    val variant = variants[index]
                    if (out.contains(variant)) {
                        out = out.replace(variant, MASK)
                        changed = true
                    }
                }
                for (index in patterns.indices) {
                    if (variants.size + index !in candidates) continue
                    val replaced = patterns[index].second.replace(out, MASK)
                    if (replaced != out) {
                        out = replaced
                        changed = true
                    }
                }
                if (!changed) return out
            }
            return out
        }

        private fun candidatesIn(text: String): Set<Int> {
            val skeleton = StringBuilder(text.length)
            for (ch in text) {
                if (!ch.isWhitespace()) skeleton.append(ch.lowercaseChar())
            }
            val found = HashSet(alwaysCandidates)
            automaton.scan(skeleton) { found += it }
            return found
        }

        companion object {
            /** Probe length: long enough to be rare, short enough to hit. */
            const val PROBE_CHARS = 12
            private const val MAX_SCRUB_PASSES = 3
        }
    }

    /**
     * Aho-Corasick over probe strings: one pass reports every probe id
     * whose text occurs in the scanned skeleton. Built once per
     * [Prepared] set (registration time), scanned per output line.
     */
    internal class ProbeAutomaton(probes: List<Pair<String, Int>>) {
        private val next = ArrayList<HashMap<Char, Int>>()
        private val fail = ArrayList<Int>()
        private val output = ArrayList<List<Int>>()

        init {
            next += HashMap()
            fail += 0
            output.add(emptyList())
            for ((probe, id) in probes) {
                var node = 0
                for (ch in probe) {
                    val child = next[node][ch]
                    node = if (child != null) {
                        child
                    } else {
                        next[node][ch] = next.size
                        next += HashMap()
                        fail += 0
                        output.add(emptyList())
                        next.size - 1
                    }
                }
                output[node] = output[node] + id
            }
            // Failure links, breadth-first; outputs inherit through them
            // so a probe that is a suffix of another still reports.
            val queue = ArrayDeque<Int>()
            for ((_, child) in next[0]) {
                fail[child] = 0
                queue.addLast(child)
            }
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (output[fail[node]].isNotEmpty()) {
                    output[node] = output[node] + output[fail[node]]
                }
                for ((ch, child) in next[node]) {
                    var f = fail[node]
                    while (f != 0 && ch !in next[f]) f = fail[f]
                    fail[child] = next[f][ch] ?: 0
                    queue.addLast(child)
                }
            }
        }

        fun scan(text: CharSequence, onHit: (Int) -> Unit) {
            var node = 0
            for (ch in text) {
                while (node != 0 && ch !in next[node]) node = fail[node]
                node = next[node][ch] ?: 0
                for (id in output[node]) onHit(id)
            }
        }
    }

    /**
     * The reversed string is only masked when it cannot be an ordinary
     * word: a digit, a symbol, or mixed case present. "stressed" ->
     * "desserts" stays readable; a token-like secret's reverse does not.
     */
    internal fun reversedWorthScrubbing(value: String): Boolean =
        value.length >= DERIVED_MIN_BYTES &&
            value.reversed() != value &&
            (value.any { it.isDigit() } ||
                value.any { !it.isLetterOrDigit() } ||
                (value.any { it.isUpperCase() } && value.any { it.isLowerCase() }))

    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val BASE32HEX_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
    private const val BASE58_ALPHABET =
        "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    /** RFC 4648 base32, padded. */
    internal fun base32Encode(bytes: ByteArray, hexAlphabet: Boolean): String {
        val alphabet = if (hexAlphabet) BASE32HEX_ALPHABET else BASE32_ALPHABET
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(alphabet[(buffer shr bits) and 0x1f])
            }
        }
        if (bits > 0) out.append(alphabet[(buffer shl (5 - bits)) and 0x1f])
        while (out.length % 8 != 0) out.append('=')
        return out.toString()
    }

    /**
     * Bitcoin-alphabet base58; leading zero bytes become leading '1's.
     * O(n^2) in the input, so callers cap registration at
     * [MAX_BASE58_BYTES]; the digit buffer is a preallocated [IntArray]
     * (no boxing) sized by the log58(256) expansion bound.
     */
    internal fun base58Encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        var zeros = 0
        while (zeros < bytes.size && bytes[zeros].toInt() == 0) zeros++
        val digits = IntArray((bytes.size - zeros) * 138 / 100 + 2)
        var digitCount = 0
        for (i in zeros until bytes.size) {
            var carry = bytes[i].toInt() and 0xff
            for (j in 0 until digitCount) {
                carry += digits[j] shl 8
                digits[j] = carry % 58
                carry /= 58
            }
            while (carry > 0) {
                digits[digitCount++] = carry % 58
                carry /= 58
            }
        }
        val out = StringBuilder(zeros + digitCount)
        repeat(zeros) { out.append('1') }
        for (j in digitCount - 1 downTo 0) out.append(BASE58_ALPHABET[digits[j]])
        return out.toString()
    }

    /**
     * Quoted-printable forms: =XX (upper/lower hex) for every byte that
     * is not printable ASCII, space kept or =20, plus the soft-line-break
     * wrap at 75 columns mail tools emit.
     */
    internal fun quotedPrintableForms(bytes: ByteArray): List<String> {
        val forms = LinkedHashSet<String>()
        for (upper in listOf(true, false)) {
            for (encodeSpace in listOf(false, true)) {
                val sb = StringBuilder()
                for (byte in bytes) {
                    val b = byte.toInt() and 0xff
                    val printable = b in 33..126 && b != '='.code
                    when {
                        printable -> sb.append(b.toChar())
                        b == ' '.code && !encodeSpace -> sb.append(' ')
                        upper -> sb.append("=%02X".format(b))
                        else -> sb.append("=%02x".format(b))
                    }
                }
                val form = sb.toString()
                forms += form
                if (form.length > 75) {
                    forms += form.chunked(75).joinToString("=\n")
                    forms += form.chunked(75).joinToString("=\r\n")
                }
            }
        }
        return forms.toList()
    }

    /**
     * HTML-entity forms: every character as a decimal/hex entity, and
     * the specials-only escaping a template engine emits.
     */
    internal fun htmlEntityForms(value: String): List<String> {
        val forms = LinkedHashSet<String>()
        forms += value.map { "&#${it.code};" }.joinToString("")
        forms += value.map { "&#x${it.code.toString(16)};" }.joinToString("")
        forms += value.map { "&#x${it.code.toString(16).uppercase()};" }.joinToString("")
        val specials = StringBuilder()
        for (ch in value) {
            when (ch) {
                '&' -> specials.append("&amp;")
                '<' -> specials.append("&lt;")
                '>' -> specials.append("&gt;")
                '"' -> specials.append("&quot;")
                '\'' -> specials.append("&#39;")
                else -> specials.append(ch)
            }
        }
        forms += specials.toString()
        return forms.toList()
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
 * Values remembered only so tool output can be scrubbed of them and
 * their encoded forms. In-memory only; never persisted or logged.
 * Variants and flexible patterns are prepared once at registration,
 * since scrubbing runs on live shell lines.
 *
 * Registration happens on use, and also ahead of any use: when an entry
 * is created/replaced, and for every stored entry when the store opens
 * in a fresh process ([SecureVaultStore.registerAllForScrub]). That
 * closes the restart gap — a server echoing a credential before its
 * first use in this process is masked — without persisting anything
 * new: the values are opened from the same sealed store they already
 * live in, held only in this process's memory, exactly as a use would
 * hold them. The limit is stated plainly: an entry deleted (including
 * a consumed use-once entry) before the restart is not scrubbed after
 * it, because nothing about it is retained on disk for scrubbing; in
 * the process that used it, its variants stay registered until exit.
 */
object VaultSessionSecrets {
    private val lock = Any()
    private val variants = LinkedHashSet<String>()
    private val patterns = ArrayList<Pair<String, Regex>>()
    private val registered = HashSet<String>()

    /**
     * The prepared scrub set (variants + patterns + probe automaton).
     * Registration only marks it dirty; the rebuild (sort + automaton)
     * happens once on the next scrub, so registering every stored
     * entry at store open is not O(entries^2) rebuilds, and scrubbing
     * a line never re-sorts, re-copies or recompiles anything.
     */
    private var prepared: VaultScrubber.Prepared =
        VaultScrubber.Prepared(emptyList(), emptyList())
    private var preparedDirty = false

    fun register(secret: VaultSecret) = register(secret, preUse = false)

    /**
     * Register ahead of any use (store open / entry saved). Short exact
     * values are held back here: masking every occurrence of a 4-char
     * secret in all output from the moment it is saved would corrupt
     * ordinary text, so pre-use registration keeps only variants of at
     * least [VaultScrubber.DERIVED_MIN_BYTES] characters (the encoded
     * forms, which are distinctive). A real use registers everything,
     * exact value at any length, as before.
     */
    fun registerPreUse(secret: VaultSecret) = register(secret, preUse = true)

    private fun register(secret: VaultSecret, preUse: Boolean) {
        registerValue(secret.secret, preUse)
        // The username alone is NOT registered: it is an identifier
        // (often an email), not a secret, and masking it corrupted
        // ordinary output — `git log`, `git config user.email`, any
        // line naming the account — from the moment the app opened,
        // before the entry was ever used. Only the password and forms
        // containing it are scrubbed. (A username identical to the
        // password is covered by the password registration itself.)
        // The basic-auth combo, whose base64 is what an Authorization
        // header carries.
        if (secret.username.isNotEmpty() && secret.secret.isNotEmpty()) {
            registerValue("${secret.username}:${secret.secret}", preUse)
        }
    }

    private fun registerValue(value: String, preUse: Boolean) {
        if (value.isEmpty()) return
        synchronized(lock) {
            // A pre-use registration must not block the fuller use-time
            // one, so the two are tracked separately.
            if (!registered.add((if (preUse) "pre:" else "use:") + value)) return
            val forms = VaultScrubber.variants(value)
            variants += if (preUse) {
                forms.filter { it.length >= VaultScrubber.DERIVED_MIN_BYTES }
            } else {
                forms
            }
            patterns += VaultScrubber.flexiblePatternsWithForms(value)
            preparedDirty = true
        }
    }

    fun scrub(text: String): String {
        val current = synchronized(lock) {
            if (preparedDirty) {
                prepared = VaultScrubber.Prepared(
                    variants.sortedByDescending { it.length },
                    patterns.toList(),
                )
                preparedDirty = false
            }
            prepared
        }
        return current.scrub(text)
    }

    internal fun clearForTest() {
        synchronized(lock) {
            variants.clear()
            patterns.clear()
            registered.clear()
            prepared = VaultScrubber.Prepared(emptyList(), emptyList())
            preparedDirty = false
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

    /**
     * Parsed entries, or null when the stored metadata JSON is corrupt.
     * Corrupt is NOT empty: treating it as empty let the next put
     * overwrite the metadata and orphan every sealed secret. Mutations
     * refuse while corrupt (see [requireMetadataIntactLocked]); the raw
     * text is quarantined under a backup key for recovery.
     */
    private fun readEntriesLocked(): List<VaultEntry>? {
        val raw = metadata.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<VaultEntry>>(raw) }.getOrNull()
    }

    fun entries(): List<VaultEntry> = readEntriesLocked() ?: emptyList()

    /** True when the metadata JSON does not parse (see [readEntriesLocked]). */
    fun metadataCorrupt(): Boolean = readEntriesLocked() == null

    /**
     * Preserve a corrupt metadata blob under a quarantine key (once per
     * distinct blob) and audit it, so a later repair — or a future
     * version that can parse it — still has the original. Returns true
     * when the metadata is corrupt. Never touches the sealed secrets.
     */
    fun quarantineCorruptMetadata(): Boolean = synchronized(lock) {
        quarantineCorruptMetadataLocked()
    }

    private fun quarantineCorruptMetadataLocked(): Boolean {
        val raw = metadata.getString(KEY_ENTRIES, null) ?: return false
        if (runCatching { json.decodeFromString<List<VaultEntry>>(raw) }.isSuccess) {
            return false
        }
        val quarantineKey = KEY_ENTRIES_QUARANTINE_PREFIX +
            VaultScrubber.sha256Hex(raw.toByteArray(Charsets.UTF_8)).take(16)
        if (!metadata.contains(quarantineKey)) {
            // Audit only when the copy landed: a failing commit must
            // not mint a fresh "quarantined" event on every attempt.
            if (metadata.edit().putString(quarantineKey, raw).commit()) {
                recordAuditLocked("store_corrupt", null, "settings", "quarantined")
            }
        }
        return true
    }

    /**
     * Mutations call this first: while the metadata is corrupt, writing
     * a fresh entries list would orphan every sealed secret, so the
     * write is refused with a clear error and nothing is overwritten.
     */
    private fun requireMetadataIntactLocked() {
        if (quarantineCorruptMetadataLocked()) {
            throw IllegalStateException(
                "The vault metadata is corrupted and was quarantined; " +
                    "nothing was overwritten. Stored credentials are " +
                    "preserved but unavailable until the metadata is repaired.",
            )
        }
    }

    fun entry(idOrRefOrName: String): VaultEntry? {
        val trimmed = idOrRefOrName.trim()
        // The ref prefix is case-insensitive everywhere it is accepted
        // ("Vault:<id>" from a model that capitalised it is the same ref).
        val needle = if (trimmed.startsWith(VaultEntry.REF_PREFIX, ignoreCase = true)) {
            trimmed.substring(VaultEntry.REF_PREFIX.length)
        } else {
            trimmed
        }
        if (needle.isEmpty()) return null
        val all = entries()
        return all.firstOrNull { it.id == needle }
            ?: all.firstOrNull { it.name.equals(needle, ignoreCase = true) }
    }

    /**
     * Size/entry limits, refused with a clear error instead of letting
     * an unbounded secret or entry count make every scrub and list
     * crawl. Generous for real credentials (a PEM key fits easily).
     */
    private fun requireWithinLimits(name: String, secret: VaultSecret?) {
        require(name.length <= MAX_NAME_CHARS) {
            "A vault entry name may be at most $MAX_NAME_CHARS characters."
        }
        if (secret != null) {
            require(secret.secret.toByteArray(Charsets.UTF_8).size <= MAX_SECRET_BYTES) {
                "That secret is too large for the vault " +
                    "(at most ${MAX_SECRET_BYTES / 1024} KiB)."
            }
            require(secret.username.toByteArray(Charsets.UTF_8).size <= MAX_USERNAME_BYTES) {
                "That username is too large for the vault " +
                    "(at most ${MAX_USERNAME_BYTES / 1024} KiB)."
            }
        }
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
        requireMetadataIntactLocked()
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "A vault entry needs a name." }
        requireWithinLimits(trimmed, secret)
        require(entries().size < MAX_ENTRIES) {
            "The vault already holds $MAX_ENTRIES entries; delete one first."
        }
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
        // Sealed payload first, metadata second: a crash between them
        // leaves an orphan sealed blob (swept at store open), never a
        // listed entry with no secret. A failed commit rolls back.
        if (!secrets.edit().putString(entry.id, sealed).commit()) {
            throw IllegalStateException("Could not store the credential; nothing was saved.")
        }
        if (!writeEntries(entries() + entry)) {
            secrets.edit().remove(entry.id).commit()
            throw IllegalStateException("Could not store the credential; nothing was saved.")
        }
        // Scrub registration is best-effort after the commit: a
        // failure here must not report a saved entry as failed.
        runCatching { VaultSessionSecrets.registerPreUse(secret) }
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
        requireMetadataIntactLocked()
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
        requireWithinLimits(trimmed, merged)
        // A replaced secret goes under a fresh versioned key; metadata
        // pointing at it commits second, the old key is removed last.
        // A crash anywhere leaves old-metadata+old-secret or
        // new-metadata+new-secret, never a mix.
        val newSecretKey = if (merged != null) {
            existing.id + "#v" + clock() + "-" + UUID.randomUUID().toString().take(8)
        } else {
            existing.secretKey
        }
        val entry = existing.copy(
            name = trimmed,
            kind = kind,
            host = binding,
            useOnce = useOnce,
            updatedAtMs = clock(),
            claimedAtMs = if (merged != null) 0L else existing.claimedAtMs,
            secretKey = newSecretKey,
        )
        if (merged != null) {
            val sealed = VaultCrypto.seal(currentKey(), json.encodeToString(merged))
            if (!secrets.edit().putString(newSecretKey, sealed).commit()) {
                throw IllegalStateException("Could not store the credential; nothing was changed.")
            }
        }
        if (!writeEntries(all.map { if (it.id == id) entry else it })) {
            if (merged != null) secrets.edit().remove(newSecretKey).commit()
            throw IllegalStateException("Could not store the credential; nothing was changed.")
        }
        if (merged != null) {
            if (existing.sealedKey != newSecretKey) {
                secrets.edit().remove(existing.sealedKey).commit()
            }
            // Scrub registration is best-effort after the commit: a
            // failure here must not report a saved entry as failed.
            runCatching { VaultSessionSecrets.registerPreUse(merged) }
        }
        recordAuditLocked(event = "updated", entry = entry, scope = "settings", result = "ok")
        entry
    }

    /** Replace only the secret payload of an existing entry (Settings "replace"). */
    fun replaceSecret(id: String, secret: VaultSecret): Boolean = synchronized(lock) {
        requireMetadataIntactLocked()
        val entry = entry(id) ?: return false
        if (claimActive(entry)) return false
        requireWithinLimits(entry.name, secret)
        val newSecretKey = entry.id + "#v" + clock() + "-" +
            UUID.randomUUID().toString().take(8)
        val sealed = VaultCrypto.seal(currentKey(), json.encodeToString(secret))
        if (!secrets.edit().putString(newSecretKey, sealed).commit()) return false
        val written = writeEntries(entries().map {
            if (it.id == entry.id) {
                it.copy(updatedAtMs = clock(), claimedAtMs = 0L, secretKey = newSecretKey)
            } else {
                it
            }
        })
        if (!written) {
            secrets.edit().remove(newSecretKey).commit()
            return false
        }
        if (entry.sealedKey != newSecretKey) {
            secrets.edit().remove(entry.sealedKey).commit()
        }
        // Scrub registration is best-effort after the commit: a
        // failure here must not report a saved entry as failed.
        runCatching { VaultSessionSecrets.registerPreUse(secret) }
        recordAuditLocked(event = "updated", entry = entry, scope = "settings", result = "ok")
        true
    }

    /** True while a use-once claim is live (younger than the claim TTL). */
    fun claimActive(entry: VaultEntry): Boolean =
        entry.claimedAtMs > 0 && clock() - entry.claimedAtMs < USE_ONCE_CLAIM_TTL_MS

    fun delete(idOrRefOrName: String): Boolean = synchronized(lock) {
        // Corrupt metadata: quarantine and refuse (false), never throw
        // into a use-once settle path and never overwrite the blob.
        if (quarantineCorruptMetadataLocked()) return false
        val entry = entry(idOrRefOrName) ?: return false
        // Metadata first: a crash after it leaves an orphan sealed blob
        // (swept at open), never a listed entry whose secret is gone
        // but which still looks usable. Session scrub variants stay
        // registered in this process (see VaultSessionSecrets).
        if (!writeEntries(entries().filterNot { it.id == entry.id })) return false
        val editor = secrets.edit().remove(entry.sealedKey)
        if (entry.sealedKey != entry.id) editor.remove(entry.id)
        editor.commit()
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
        val sealed = secrets.getString(entry.sealedKey, null) ?: return null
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
        // Best-effort stamp; a failed write must not fail the use.
        writeEntries(entries().map {
            if (it.id == entry.id) it.copy(lastUsedAtMs = clock()) else it
        })
        Unit
    }

    /**
     * Register every stored entry's value for output scrubbing, ahead
     * of any use in this process (the restart gap: a server echoing a
     * credential before its first use must still be masked). Opens the
     * sealed payloads in memory only — nothing new is persisted, and an
     * entry that cannot be opened is skipped, not fatal. Also sweeps
     * orphan sealed blobs (crash between sealed-write and metadata
     * commit, or after a delete) when the metadata is intact.
     * Returns how many entries were registered.
     */
    fun registerAllForScrub(): Int = synchronized(lock) {
        if (quarantineCorruptMetadataLocked()) return 0
        val all = entries()
        sweepOrphanSecretsLocked(all)
        var registered = 0
        for (entry in all) {
            val secret = runCatching { secret(entry) }.getOrNull() ?: continue
            runCatching { VaultSessionSecrets.registerPreUse(secret) }
            registered++
        }
        registered
    }

    /**
     * Sealed blobs quarantined by the last sweep instead of deleted
     * (see [sweepOrphanSecretsLocked]); 0 when there are none. The
     * settings screen surfaces this so an empty-looking vault with
     * preserved blobs does not read as "everything is gone".
     */
    @Volatile
    private var orphanQuarantineCount = 0

    fun quarantinedOrphanCount(): Int = orphanQuarantineCount

    /**
     * Remove sealed blobs no entry points at (crash between sealed
     * write and metadata commit, or after a delete) — but only the
     * small, expected kind. When the metadata is empty while blobs
     * exist, or orphans outnumber live entries by more than
     * [ORPHAN_SWEEP_SLACK], the likelier story is a one-sided restore
     * or reset metadata: exactly when the blobs are the only copy of
     * the credentials. Those are quarantined in place (never deleted,
     * never copied) and audited once per distinct orphan set, so a
     * repair can still recover them. Internal
     * EncryptedSharedPreferences keyset keys are never orphans: the
     * library's getAll() already excludes them, and the name check
     * here is the second line — sweeping a keyset would orphan every
     * secret in the store.
     */
    private fun sweepOrphanSecretsLocked(all: List<VaultEntry>) {
        val live = all.map { it.sealedKey }.toSet()
        val orphans = runCatching { secrets.all.keys }.getOrDefault(emptySet())
            .filter { it !in live && !isInternalSecretsKey(it) }
        if (orphans.isEmpty()) {
            orphanQuarantineCount = 0
            return
        }
        val suspicious = all.isEmpty() || orphans.size > live.size + ORPHAN_SWEEP_SLACK
        if (suspicious) {
            orphanQuarantineCount = orphans.size
            val marker = VaultScrubber.sha256Hex(
                orphans.sorted().joinToString("\n").toByteArray(Charsets.UTF_8),
            ).take(16)
            if (metadata.getString(KEY_ORPHAN_QUARANTINE, null) != marker &&
                metadata.edit().putString(KEY_ORPHAN_QUARANTINE, marker).commit()
            ) {
                recordAuditLocked(
                    "store_orphan", null, "settings", "quarantined",
                    target = "x${orphans.size}",
                )
            }
            return
        }
        orphanQuarantineCount = 0
        val editor = secrets.edit()
        orphans.forEach { editor.remove(it) }
        if (editor.commit()) {
            if (metadata.contains(KEY_ORPHAN_QUARANTINE)) {
                metadata.edit().remove(KEY_ORPHAN_QUARANTINE).commit()
            }
            recordAuditLocked(
                "store_orphan", null, "settings", "swept",
                target = "x${orphans.size}",
            )
        }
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
        // The claim must be durable before the secret opens; if the
        // write fails, refuse the use rather than run unclaimed.
        val written = writeEntries(entries().map {
            if (it.id == entry.id) it.copy(claimedAtMs = now) else it
        })
        if (!written) return -1L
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

    // Audit-flood state (in memory only): repeatable, model-triggerable
    // events are coalesced so ~500 malformed fetches cannot evict the
    // real history or commit to disk 500 times. See recordAuditLocked.
    private val noisyAuditLastWriteMs = HashMap<String, Long>()
    private var noisyAuditWindowStartMs: Long? = null
    private var noisyAuditWritesInWindow = 0
    private var suppressedNoisyAudits = 0

    private fun recordAuditLocked(
        event: String,
        entry: VaultEntry?,
        scope: String,
        result: String,
        approvalMode: VaultApprovalMode? = null,
        target: String = "",
    ) {
        val now = clock()
        if (event in NOISY_AUDIT_EVENTS) {
            // One write per identical noisy event per window, and a
            // global cap per window however the keys vary; the rest
            // are counted and summarised on the next written event.
            // Real uses/changes are never coalesced.
            val windowStart = noisyAuditWindowStartMs
            if (windowStart == null || now - windowStart >= NOISY_AUDIT_WINDOW_MS) {
                noisyAuditWindowStartMs = now
                noisyAuditWritesInWindow = 0
            }
            val key = listOf(event, scope, result, entry?.ref.orEmpty(), target)
                .joinToString("|")
            val lastSame = noisyAuditLastWriteMs[key]
            if ((lastSame != null && now - lastSame < NOISY_AUDIT_WINDOW_MS) ||
                noisyAuditWritesInWindow >= MAX_NOISY_AUDIT_WRITES_PER_WINDOW
            ) {
                suppressedNoisyAudits++
                return
            }
            noisyAuditLastWriteMs[key] = now
            noisyAuditWritesInWindow++
            if (noisyAuditLastWriteMs.size > 64) {
                noisyAuditLastWriteMs.entries.removeIf {
                    now - it.value >= NOISY_AUDIT_WINDOW_MS
                }
            }
        }
        val raw = metadata.getString(KEY_AUDIT, null)
        val all = if (raw == null) {
            emptyList()
        } else {
            runCatching { json.decodeFromString<List<VaultAuditEvent>>(raw) }
                .getOrDefault(emptyList())
        }
        val additions = ArrayList<VaultAuditEvent>()
        if (suppressedNoisyAudits > 0) {
            additions += VaultAuditEvent(
                atMs = now,
                event = "audit_suppressed",
                scope = "settings",
                result = "coalesced",
                target = "x$suppressedNoisyAudits",
            )
            suppressedNoisyAudits = 0
        }
        additions += VaultAuditEvent(
            atMs = now,
            event = event,
            entryName = entry?.name.orEmpty(),
            entryRef = entry?.ref.orEmpty(),
            scope = scope,
            result = result,
            approvalMode = approvalMode?.wire.orEmpty(),
            target = target,
        )
        metadata.edit()
            .putString(KEY_AUDIT, json.encodeToString(retainAuditEvents(all + additions)))
            .commit()
    }

    /**
     * Retention with a quota: noisy events keep at most
     * [MAX_NOISY_AUDIT_RETAINED] of the [MAX_AUDIT_EVENTS] slots, so
     * even a flood that varies its keys cannot push real uses and
     * changes out of the ledger. Order is preserved.
     */
    internal fun retainAuditEvents(events: List<VaultAuditEvent>): List<VaultAuditEvent> {
        if (events.size <= MAX_AUDIT_EVENTS &&
            events.count { it.event in NOISY_AUDIT_EVENTS } <= MAX_NOISY_AUDIT_RETAINED
        ) {
            return events
        }
        // Plain events get every slot the noisy quota does not use.
        val noisyTotal = events.count { it.event in NOISY_AUDIT_EVENTS }
        val plainCap = MAX_AUDIT_EVENTS - minOf(noisyTotal, MAX_NOISY_AUDIT_RETAINED)
        var noisyKept = 0
        var plainKept = 0
        val keep = BooleanArray(events.size)
        for (index in events.indices.reversed()) {
            if (events[index].event in NOISY_AUDIT_EVENTS) {
                if (noisyKept < MAX_NOISY_AUDIT_RETAINED) {
                    keep[index] = true
                    noisyKept++
                }
            } else if (plainKept < plainCap) {
                keep[index] = true
                plainKept++
            }
        }
        return events.filterIndexed { index, _ -> keep[index] }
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
        // Corrupt metadata reads as an empty entry list; rotating on
        // that reading would commit a fresh alias and delete the old
        // Keystore key with zero entries re-sealed — every stored
        // secret lost permanently. Refuse, quarantine, touch nothing.
        if (quarantineCorruptMetadataLocked()) {
            recordAuditLocked("rotate_failed", null, "settings", "corrupt")
            return RotateResult(
                0,
                "The vault metadata is corrupted and was quarantined, so " +
                    "nothing was rotated and the current key was kept. " +
                    "Stored credentials are preserved but unavailable " +
                    "until the metadata is repaired.",
            )
        }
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
                editor.putString(entry.sealedKey, VaultCrypto.seal(newKey, json.encodeToString(secret)))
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
        val aliasCommitted = metadata.edit()
            .putString(KEY_KEY_ALIAS, newAlias)
            .remove(KEY_ROTATE_JOURNAL)
            .commit()
        if (!aliasCommitted) {
            // Journal and old key stay: recovery can still roll forward.
            // Deleting the old key here would orphan every entry.
            recordAuditLocked("rotate_failed", null, "settings", "failed")
            return RotateResult(
                0,
                "Rotation could not be committed; the old key was kept " +
                    "and recovery will finish it on next open.",
            )
        }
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
        // Same fail-closed rule as rotateKey: with corrupt metadata
        // the entry list reads empty, and committing the new alias +
        // deleting the old key would lose every secret. Quarantine
        // the metadata, keep the journal and both keys, recover later.
        if (quarantineCorruptMetadataLocked()) return false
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
            val sealed = secrets.getString(entry.sealedKey, null)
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
            editor.putString(entry.sealedKey, resealed)
            changed = true
        }
        if (changed && !editor.commit()) return false
        val aliasCommitted = metadata.edit()
            .putString(KEY_KEY_ALIAS, newAlias)
            .remove(KEY_ROTATE_JOURNAL)
            .commit()
        // Old key is deleted only after the alias commit lands.
        if (!aliasCommitted) return false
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

    /**
     * Commit the entries list; false when the write did not land.
     * Refuses outright while the stored metadata is corrupt, so no
     * caller (markUsed, claim, …) can overwrite the quarantined blob
     * with a list derived from reading it as empty.
     */
    private fun writeEntries(list: List<VaultEntry>): Boolean {
        if (readEntriesLocked() == null) return false
        return metadata.edit().putString(KEY_ENTRIES, json.encodeToString(list)).commit()
    }

    companion object {
        const val KEY_ENTRIES = "entries"
        const val KEY_STRICT_MODE = "strict_mode"
        const val KEY_APPROVAL_MODE = "approval_mode"
        const val KEY_ALLOW_SHELL = "allow_shell"
        const val KEY_AUDIT = "audit"
        const val KEY_KEY_ALIAS = "key_alias"
        const val KEY_ROTATE_JOURNAL = "rotate_journal"
        const val MAX_AUDIT_EVENTS = 500
        const val KEY_ENTRIES_QUARANTINE_PREFIX = "entries_quarantine_"
        const val KEY_ORPHAN_QUARANTINE = "orphan_quarantine"
        /**
         * Orphans beyond live entries + this slack read as a
         * one-sided restore, not crash leftovers, and are quarantined
         * instead of swept (see sweepOrphanSecretsLocked).
         */
        const val ORPHAN_SWEEP_SLACK = 2

        /**
         * Model-triggerable audit events subject to coalescing and a
         * retention quota, so a flood cannot evict real history.
         */
        val NOISY_AUDIT_EVENTS = setOf(
            "use_denied", "list", "redirect", "rotate_failed",
            "store_corrupt", "store_orphan",
        )
        const val NOISY_AUDIT_WINDOW_MS: Long = 60_000L
        const val MAX_NOISY_AUDIT_WRITES_PER_WINDOW = 20
        const val MAX_NOISY_AUDIT_RETAINED = 100

        /**
         * EncryptedSharedPreferences' own keyset keys. Its getAll()
         * already excludes them; this name check is the second line
         * so a sweep can never delete the keyset and orphan every
         * sealed secret in the store.
         */
        internal fun isInternalSecretsKey(key: String): Boolean =
            key.startsWith("__androidx_security_crypto") ||
                key.contains("keyset", ignoreCase = true)

        /** Generous bounds: a PEM key fits, a runaway paste does not. */
        const val MAX_SECRET_BYTES = 16 * 1024
        const val MAX_USERNAME_BYTES = 1024
        const val MAX_NAME_CHARS = 200
        const val MAX_ENTRIES = 200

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
                // Scrub-after-restart first: register stored values for
                // output scrubbing before any use, quarantine corrupt
                // metadata, sweep/quarantine orphan sealed blobs. In
                // memory only. Then roll an interrupted key rotation
                // forward — it fail-closes on corrupt metadata, so the
                // quarantine above always lands before it can act.
                runCatching { it.registerAllForScrub() }
                runCatching { it.recoverRotate() }
                store = it
            }
        }
}
