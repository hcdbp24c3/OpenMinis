package com.openminis.app.agent

import android.content.Context

/**
 * [T-coding-m13-redact] Masks credential-shaped text in command output before
 * the model (and the saved transcript) sees it.
 *
 * Why: debugging a gateway or a deploy means `env`, `cat .env`, `curl -v` and
 * `git remote -v`, and whatever those print is sent to the model provider and
 * kept in the conversation. The agent almost never needs the value itself; it
 * needs to know a value is there.
 *
 * Precision over recall. Only two kinds of text are masked:
 *  1. tokens with a recognisable vendor shape (a fixed prefix plus a long body),
 *     PEM private-key blocks, JSON Web Tokens, credentials inside a URL, and
 *     `Authorization` header values;
 *  2. `NAME=value` / `"name": "value"` pairs whose NAME says it is a secret
 *     (…KEY, …TOKEN, …SECRET, …PASSWORD and the like) and whose value is a
 *     literal of at least [MIN_ASSIGNED_VALUE] characters with no spaces — so
 *     `password = getPassword()` and `TOKEN=$OTHER` in source code are left
 *     alone.
 * Hashes, commit ids, UUIDs and base64 blobs without such a name are never
 * touched: a wrong mask in a build log costs more than it saves.
 *
 * This is a seat belt, not a guarantee: a secret in an unusual format passes.
 * It applies to `shell_execute` output only. Files read with file_read are NOT
 * masked, because the agent must be able to edit what it read.
 *
 * Pure string work apart from the on/off preference.
 */
object SecretRedactor {
    const val PREFS = "secret_redaction"
    const val KEY_ENABLED = "redact.shell.enabled"

    const val MASK = "[REDACTED]"

    /** Shortest literal value masked on the strength of its name alone. */
    const val MIN_ASSIGNED_VALUE = 8

    /** Output longer than this is passed through untouched rather than scanned. */
    const val MAX_SCAN_CHARS = 400_000

    data class Result(val text: String, val count: Int)

    fun isEnabled(context: Context): Boolean =
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, true)
        } catch (_: Exception) {
            true
        }

    fun setEnabled(context: Context, enabled: Boolean) {
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, enabled).apply()
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ pure

    private val PEM_BLOCK = Regex(
        "-----BEGIN ([A-Z0-9 ]*)PRIVATE KEY-----[\\s\\S]*?-----END ([A-Z0-9 ]*)PRIVATE KEY-----",
    )

    /** A PEM header whose END line was cut off (truncated output): mask to the end of the text. */
    private val PEM_OPEN = Regex(
        "-----BEGIN ([A-Z0-9 ]*)PRIVATE KEY-----(?![\\s\\S]*-----END [A-Z0-9 ]*PRIVATE KEY-----)[\\s\\S]*",
    )

    /** Vendor-shaped tokens. Each needs its prefix AND a long body, and must not sit inside a longer word. */
    private val SHAPED_TOKENS: List<Regex> = listOf(
        // OpenAI / Anthropic / OpenRouter and the many gateways that copy the "sk-" shape.
        Regex("(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_-]{20,}"),
        // GitHub: classic and fine-grained personal tokens, OAuth, app and refresh tokens.
        Regex("(?<![A-Za-z0-9_])gh[pousr]_[A-Za-z0-9]{30,}"),
        Regex("(?<![A-Za-z0-9_])github_pat_[A-Za-z0-9_]{30,}"),
        // GitLab personal access token.
        Regex("(?<![A-Za-z0-9_-])glpat-[A-Za-z0-9_-]{20,}"),
        // AWS access key id.
        Regex("(?<![A-Za-z0-9])(AKIA|ASIA)[A-Z0-9]{16}(?![A-Za-z0-9])"),
        // Google API key.
        Regex("(?<![A-Za-z0-9_-])AIza[A-Za-z0-9_-]{35}(?![A-Za-z0-9_-])"),
        // Slack tokens.
        Regex("(?<![A-Za-z0-9])xox[abprs]-[A-Za-z0-9-]{10,}"),
        // npm, Hugging Face, Stripe live keys.
        Regex("(?<![A-Za-z0-9_])npm_[A-Za-z0-9]{36}(?![A-Za-z0-9])"),
        Regex("(?<![A-Za-z0-9_])hf_[A-Za-z0-9]{30,}"),
        Regex("(?<![A-Za-z0-9_])[sr]k_live_[A-Za-z0-9]{20,}"),
        // JSON Web Token: three base64url parts, the first two starting with "eyJ".
        Regex("(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"),
    )

    /** `scheme://user:password@host` — only the password is masked. */
    private val URL_CREDENTIALS = Regex("([A-Za-z][A-Za-z0-9+.-]*://[^\\s/:@]*:)([^\\s/@]{3,})(@)")

    /** `Authorization: Bearer xyz` / `Proxy-Authorization: Basic xyz`, as curl -v and logs print them. */
    private val AUTH_HEADER = Regex(
        "((?:proxy-)?authorization\"?\\s*[:=]\\s*\"?(?:bearer|basic|token)\\s+)([A-Za-z0-9._~+/=-]{8,})",
        RegexOption.IGNORE_CASE,
    )

    /**
     * NAME=value where NAME ends in a credential word. Group 1 is everything up
     * to the value (name, separator, opening quote), group 2 the value.
     */
    private val NAMED_ASSIGNMENT = Regex(
        "(?<![A-Za-z0-9_.-])(\"?[A-Za-z0-9_.-]*(?:password|passwd|secret|token|api[_-]?key|apikey|access[_-]?key|" +
            "private[_-]?key|auth[_-]?key|secret[_-]?key|credential|credentials)\"?\\s*[:=]\\s*[\"']?)" +
            "([^\\s\"',;&]{" + MIN_ASSIGNED_VALUE + ",})",
        RegexOption.IGNORE_CASE,
    )

    private val FILE_NAME = Regex("^[A-Za-z_.-]+\\.[A-Za-z]{1,5}$")

    /**
     * True when a value found by its name alone still looks like a literal
     * secret rather than code, a path, a placeholder or a reference.
     */
    internal fun looksLikeLiteralSecret(value: String): Boolean {
        if (value.length < MIN_ASSIGNED_VALUE) return false
        if (value.contains(MASK)) return false
        // Code and references: calls, member access chains, variables, templates.
        for (c in value) {
            if (c == '(' || c == ')' || c == '{' || c == '}' || c == '$' || c == '<' || c == '>' || c == '[' || c == ']') {
                return false
            }
        }
        if (value.startsWith("/") || value.startsWith("./") || value.startsWith("~/")) return false
        if (value.contains("://")) return false
        val lower = value.lowercase()
        if (lower == "undefined" || lower == "required" || lower == "optional" || lower == "password" ||
            lower == "changeme" || lower == "redacted" || lower == "disabled" || lower == "enabled"
        ) {
            return false
        }
        if (lower.startsWith("your") || lower.startsWith("example") || lower.startsWith("placeholder")) return false
        // A run of one character (******, xxxxxxxx, --------) is already a mask.
        if (value.all { it == value[0] }) return false
        // Plain words (a dotted or camel-case identifier, a type name) are not
        // secrets; a secret literal mixes in digits or symbols.
        val hasDigit = value.any { it.isDigit() }
        val hasSymbol = value.any { !it.isLetterOrDigit() && it != '.' && it != '_' }
        if (!hasDigit && !hasSymbol) return false
        // file names: config.json, secrets.yaml …
        if (!hasDigit && FILE_NAME.matches(value)) return false
        return true
    }

    /** Mask every secret-shaped span of [text]; [Result.count] says how many. */
    fun redact(text: String): Result {
        if (text.length < 8 || text.length > MAX_SCAN_CHARS) return Result(text, 0)
        var count = 0
        var out = text

        if (out.contains("PRIVATE KEY-----")) {
            out = PEM_BLOCK.replace(out) { m ->
                count++
                "-----BEGIN ${m.groupValues[1]}PRIVATE KEY-----\n$MASK\n-----END ${m.groupValues[2]}PRIVATE KEY-----"
            }
            out = PEM_OPEN.replace(out) { m ->
                count++
                "-----BEGIN ${m.groupValues[1]}PRIVATE KEY-----\n$MASK"
            }
        }
        for (pattern in SHAPED_TOKENS) {
            out = pattern.replace(out) {
                count++
                MASK
            }
        }
        out = URL_CREDENTIALS.replace(out) { m ->
            if (m.groupValues[2] == MASK) {
                m.value
            } else {
                count++
                m.groupValues[1] + MASK + m.groupValues[3]
            }
        }
        out = AUTH_HEADER.replace(out) { m ->
            count++
            m.groupValues[1] + MASK
        }
        out = NAMED_ASSIGNMENT.replace(out) { m ->
            val value = m.groupValues[2]
            if (looksLikeLiteralSecret(value)) {
                count++
                m.groupValues[1] + MASK
            } else {
                m.value
            }
        }
        return Result(out, count)
    }

    /** The line appended to output that had something masked, so the model knows why a value is missing. */
    fun note(count: Int): String =
        "\n[$count secret-looking value" + (if (count == 1) " was" else "s were") +
            " replaced with $MASK by the app before you saw this output. Do not try to print " +
            (if (count == 1) "it" else "them") + " another way; use the variable or file that holds " +
            (if (count == 1) "it" else "them") + ".]"

    /** [text] with secrets masked and the note appended, or [text] itself when nothing matched. */
    fun apply(text: String): String {
        val result = redact(text)
        return if (result.count == 0) text else result.text + note(result.count)
    }

    // ----------------------------------------------------------------- hook

    /** The tool output to hand on: masked when the setting is on, untouched otherwise or on any failure. */
    fun forToolOutput(context: Context, output: String): String =
        try {
            if (isEnabled(context)) apply(output) else output
        } catch (_: Throwable) {
            output
        }
}
