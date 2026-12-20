package com.openminis.app.ui.chat.search

import com.openminis.app.data.repository.SessionSearch
import com.openminis.app.ui.chat.FlatChatItem

/**
 * [FEAT-261112-04] The session list asks, the chat it opens answers: "land on
 * the message this search result quoted" (iOS ChatSearchJumpRequests,
 * 61e429a3e).
 *
 * One request at a time, for one chat. It is made only when a result row that
 * quotes a message is tapped; any other open clears it, so a chat opened
 * outside a search - or from a title-only result - opens where it always did.
 * A request nobody took lapses after [TTL_MS].
 */
object ChatSearchJumpRequests {
    const val TTL_MS = 20_000L

    private class Request(
        val sessionId: String,
        val terms: List<String>,
        val atMs: Long,
        // [batch3-search] The exact message the result quoted, when known.
        val messageId: String? = null,
    )

    @Volatile private var pending: Request? = null

    fun request(
        sessionId: String,
        terms: List<String>,
        nowMs: Long = System.currentTimeMillis(),
        messageId: String? = null,
    ) {
        val kept = terms.filter { it.isNotBlank() }
        pending = if (kept.isEmpty()) null else Request(sessionId, kept, nowMs, messageId)
    }

    fun clear() {
        pending = null
    }

    /** What to land on in [sessionId]: keywords, plus the exact message when known. */
    data class Landing(val terms: List<String>, val messageId: String?)

    /** The landing for [sessionId], once; null when there is no live request for it. */
    fun take(sessionId: String, nowMs: Long = System.currentTimeMillis()): Landing? {
        val r = pending ?: return null
        if (r.sessionId != sessionId) return null
        pending = null
        return if (nowMs - r.atMs <= TTL_MS) Landing(r.terms, r.messageId) else null
    }
}

/**
 * [FEAT-261112-04] Which row of an open chat a session-list result points at.
 *
 * The list quotes the NEWEST stored message that shows a keyword, and in it
 * the first hit in its text, then in a tool call's input, then in a tool's
 * name ([SessionSearch.searchSnippet]). The same order here, over the chat's
 * rows instead of the stored JSON:
 *  - a user bubble is one message;
 *  - an assistant message is cut into steps - text followed by the tool calls
 *    it made - because an agent run is stored as one row per step and the
 *    newest step is the newest message;
 *  - thinking, tool output and everything else the list does not search is
 *    never a target.
 * The keyword is the first one typed that the text holds, as the result line.
 */
internal object ChatSearchJump {
    data class Target(val rowKey: String, val term: String)

    private class Step(val messageId: String?) {
        val texts = ArrayList<Pair<FlatChatItem, String>>()
        val tools = ArrayList<FlatChatItem.AssistantToolUse>()
    }

    fun target(rows: List<FlatChatItem>, terms: List<String>, messageId: String? = null): Target? {
        val wanted = terms.filter { it.isNotEmpty() }
        if (wanted.isEmpty() || rows.isEmpty()) return null
        val steps = ArrayList<Step>()
        var step: Step? = null
        fun stepFor(messageId: String, text: Boolean): Step {
            val cur = step
            if (cur != null && cur.messageId == messageId && !(text && cur.tools.isNotEmpty())) return cur
            return Step(messageId).also { steps.add(it); step = it }
        }
        for (row in rows) {
            when (row) {
                is FlatChatItem.UserBubble -> {
                    step = null
                    steps.add(Step(null).also { it.texts.add(row to SessionSearch.shownText(row.message.content)) })
                }
                is FlatChatItem.AssistantText ->
                    stepFor(row.messageId, text = true).texts.add(row to SessionSearch.shownText(row.block.content))
                is FlatChatItem.AssistantMarkdownBlock ->
                    stepFor(row.messageId, text = true).texts.add(row to SessionSearch.shownText(row.rawText))
                is FlatChatItem.AssistantLegacyContent ->
                    stepFor(row.messageId, text = true).texts.add(row to SessionSearch.shownText(row.content))
                is FlatChatItem.AssistantToolUse -> stepFor(row.messageId, text = false).tools.add(row)
                else -> Unit
            }
        }
        // [batch3-search] The result named its message: land there even when
        // a newer message also holds a keyword (the snippet may have come
        // from the older-lookback pass). Only that step is considered; if it
        // is not loaded yet, no target — the caller loads older and retries.
        val ordered = if (messageId.isNullOrEmpty()) {
            steps.asReversed()
        } else {
            val exact = steps.filter { it.messageId == messageId }
            if (exact.isEmpty()) {
                // A user bubble's step carries no messageId (see above); its
                // row key does.
                val userRow = rows.firstOrNull {
                    it is FlatChatItem.UserBubble && it.message.id == messageId
                } as? FlatChatItem.UserBubble
                if (userRow != null) {
                    val text = SessionSearch.shownText(userRow.message.content)
                    for (term in wanted) {
                        if (text.contains(term, ignoreCase = true)) return Target(userRow.key, term)
                    }
                    return Target(userRow.key, wanted.first())
                }
                return null
            }
            exact.asReversed()
        }
        for (s in ordered) {
            for (term in wanted) {
                s.texts.firstOrNull { it.second.contains(term, ignoreCase = true) }?.let { return Target(it.first.key, term) }
            }
            for (tool in s.tools) {
                val input = tool.block.toolArgs
                for (text in SessionSearch.toolInputStrings(input) + input) {
                    SessionSearch.firstHit(text, wanted)?.let { return Target(tool.key, it) }
                }
            }
            for (tool in s.tools) {
                SessionSearch.firstHit(tool.block.toolName, wanted)?.let { return Target(tool.key, it) }
            }
        }
        // [audit-p1] The exact message is loaded but no term shows in its
        // searchable rows (the hit was in tool output, or the text changed):
        // land on that message anyway instead of loading older forever and
        // giving up. The caller highlights nothing when the term is absent.
        if (!messageId.isNullOrEmpty()) {
            val exact = steps.filter { it.messageId == messageId }
            val row = exact.firstOrNull()?.texts?.firstOrNull()?.first
                ?: exact.firstOrNull()?.tools?.firstOrNull()
            if (row != null) return Target(row.key, wanted.first())
        }
        return null
    }

    /**
     * [audit-p1] Exact-message jump with a keyword fallback: when the exact
     * id matches nothing loaded and nothing older can load (deleted message,
     * id format drift), land on the newest keyword hit instead of nowhere.
     */
    fun targetWithFallback(
        rows: List<FlatChatItem>,
        terms: List<String>,
        messageId: String?,
        canLoadOlder: Boolean,
    ): Target? {
        target(rows, terms, messageId)?.let { return it }
        if (messageId.isNullOrEmpty() || canLoadOlder) return null
        return target(rows, terms, null)
    }
}
