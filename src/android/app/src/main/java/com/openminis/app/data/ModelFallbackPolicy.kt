package com.openminis.app.data

import android.content.Context
import com.openminis.app.data.model.LLMError

/**
 * [batch1-fallback] Which provider failures may move a turn to the next
 * model, and the user-configured ordered chain they move along.
 *
 * The safety rule, stated once: fallback retries only the provider
 * REQUEST. It is decided where a request failed, before any tool call from
 * that request ran (streamed-but-unexecuted tool calls are discarded with
 * the failed attempt), and tool calls from earlier requests are already in
 * the conversation history as results — they are never replayed. So a
 * fallback can never double-apply a side effect; the worst case is the new
 * model answering the same history differently.
 *
 * Error classes:
 * - Always fall back: quota / rate limit, provider 5xx, auth or
 *   model-unavailable (another entry is another credential/endpoint),
 *   certificate failure on that host.
 * - Fall back only when the user opted into cross-model routing — an
 *   explicit chain below, or a group's "always" strategy: timeout and
 *   network errors. Under the old group default these stay on the same
 *   model (a dead phone network is not fixed by switching), which keeps
 *   existing group behaviour unchanged.
 * - Never fall back: prompt/user errors (400/413/422, context overflow,
 *   content policy), cancellation. Another model would be sent the same
 *   refused request, and a cancelled turn is the user's decision.
 * Tool errors are not provider errors at all: they return to the same
 * model as tool results and never reach this classifier.
 */
object ModelFallbackPolicy {

    enum class Kind {
        QUOTA_RATE_LIMIT, SERVER_5XX, TIMEOUT, NETWORK,
        AUTH_OR_MODEL_UNAVAILABLE, PROMPT_OR_USER, CANCELLED, UNKNOWN,
    }

    data class Decision(val kind: Kind, val shouldFallback: Boolean, val reason: String)

    /** "name (exact-id)", or just the id when the name already is the id. Never strips a suffix. */
    fun modelLabel(displayName: String, modelId: String): String =
        if (displayName.isBlank() || displayName == modelId) modelId else "$displayName ($modelId)"

    private val QUOTA_WORDS = listOf(
        "quota", "rate limit", "rate_limit", "insufficient balance", "insufficient_balance",
        "insufficient credits", "insufficient_quota", "billing", "overloaded",
        "no_available", "model_not_found", "model not found", "capacity",
    )
    private val PROMPT_WORDS = listOf(
        "context length", "context_length", "maximum context", "too many tokens",
        "content policy", "content_policy", "invalid request", "invalid_request",
        "prompt is too long", "request too large", "payload too large",
    )
    private val TIMEOUT_WORDS = listOf(
        "timeout", "timed out", "no response from server", "idle for",
        "empty response", "connection dropped", "deadline",
    )

    fun classify(
        error: Throwable?,
        explicitChain: Boolean,
        strategyAlways: Boolean,
    ): Decision {
        val optedIn = explicitChain || strategyAlways
        return when (error) {
            is LLMError.RateLimited ->
                Decision(Kind.QUOTA_RATE_LIMIT, true, "Rate limited / quota")
            is LLMError.InvalidApiKey ->
                Decision(Kind.AUTH_OR_MODEL_UNAVAILABLE, true, "Invalid API key")
            is LLMError.CertificateError ->
                Decision(Kind.AUTH_OR_MODEL_UNAVAILABLE, true, "Certificate not trusted (${error.host})")
            is LLMError.Cancelled ->
                Decision(Kind.CANCELLED, false, "Cancelled")
            is LLMError.NetworkError ->
                Decision(Kind.NETWORK, optedIn, "Network error")
            is LLMError.TransientError -> when {
                error.isHttpServerError ->
                    Decision(Kind.SERVER_5XX, true, "Provider ${error.httpServerErrorStatus}")
                TIMEOUT_WORDS.any { error.detail.lowercase().contains(it) } ->
                    Decision(Kind.TIMEOUT, optedIn, "Timed out")
                else -> Decision(Kind.UNKNOWN, optedIn, "Transient error")
            }
            is LLMError.ProviderError -> {
                val detail = error.detail.lowercase()
                val status = error.httpStatus
                    ?: Regex("""^\[(\d{3})\]""").find(error.detail)?.groupValues?.get(1)?.toIntOrNull()
                when {
                    PROMPT_WORDS.any { detail.contains(it) } || status in setOf(400, 413, 422) ->
                        Decision(Kind.PROMPT_OR_USER, false, "Request refused (${status ?: "prompt"})")
                    status != null && status in 500..599 ->
                        Decision(Kind.SERVER_5XX, true, "Provider $status")
                    status == 429 || QUOTA_WORDS.any { detail.contains(it) } ->
                        Decision(Kind.QUOTA_RATE_LIMIT, true, "Rate limited / quota")
                    status in setOf(401, 403, 404, 408, 409, 425) ->
                        Decision(
                            Kind.AUTH_OR_MODEL_UNAVAILABLE, true,
                            if (status == 408) "Provider timed out (408)" else "Provider refused this model ($status)",
                        )
                    else -> Decision(Kind.UNKNOWN, optedIn, "Provider error")
                }
            }
            is LLMError.DecodingError ->
                Decision(Kind.UNKNOWN, strategyAlways, "Decoding error")
            else -> Decision(Kind.UNKNOWN, strategyAlways, error?.message?.take(80) ?: "Unknown error")
        }
    }
}

/**
 * The user's ordered fallback chain: model ENTRY ids in the order to try.
 * Entry ids, not model ids, so two providers serving the same exact model
 * id stay distinct and the exact id (suffix and all) is whatever the entry
 * carries — nothing here rewrites a model name. Stored in
 * SharedPreferences: no Room migration, and removing an entry from the
 * chain never deletes the model (a manual model in the chain is only ever
 * unlisted, and a chain row whose entry vanished elsewhere is shown as
 * missing so the user can remove the row).
 */
object ModelFallbackChain {
    const val PREFS = "model_fallback_chain"
    const val KEY_ENTRY_IDS = "entry_ids"
    const val MAX_ENTRIES = 10

    /** One entry id per line; ids never contain a newline. Pure. */
    fun encode(entryIds: List<String>): String =
        entryIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_ENTRIES).joinToString("\n")

    fun decode(raw: String?): List<String> =
        raw.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_ENTRIES)

    /** Pure list edits, so the Settings UI and tests share one behaviour. */
    fun added(chain: List<String>, entryId: String): List<String> =
        if (entryId.isBlank() || entryId in chain || chain.size >= MAX_ENTRIES) chain else chain + entryId

    fun removed(chain: List<String>, entryId: String): List<String> = chain.filter { it != entryId }

    fun moved(chain: List<String>, entryId: String, delta: Int): List<String> {
        val from = chain.indexOf(entryId)
        val to = from + delta
        if (from < 0 || to !in chain.indices) return chain
        return chain.toMutableList().apply { add(to, removeAt(from)) }
    }

    fun load(context: Context): List<String> = try {
        decode(
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ENTRY_IDS, null),
        )
    } catch (_: Exception) {
        emptyList()
    }

    fun save(context: Context, entryIds: List<String>) {
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_ENTRY_IDS, encode(entryIds)).apply()
        } catch (_: Exception) {
        }
    }

    fun isConfigured(context: Context): Boolean = load(context).isNotEmpty()
}
