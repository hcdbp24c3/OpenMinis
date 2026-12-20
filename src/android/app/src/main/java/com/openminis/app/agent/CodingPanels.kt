package com.openminis.app.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [T-coding-m10-panels] One place to ask the chat screen to open a coding
 * panel: the turn's "Review changes" sheet, the Git sheet, or the todo card.
 *
 * The panels used to open only from chips the user had to find. A request can
 * now come from the `show_panel` tool (any model), from the /changes, /git and
 * /todo slash commands, or from a chip. The UI owning a panel collects
 * [request], opens when the request is for its session and panel, and calls
 * [consume] so the same request is not replayed after a recomposition.
 *
 * Pure Kotlin on purpose: no Android types, nothing persisted. A request that
 * nobody shows (the chat is not on screen) is simply replaced by the next one.
 */
object CodingPanels {
    const val CHANGES = "changes"
    const val GIT = "git"
    const val TODO = "todo"
    // [batch2-build] Build & Test dashboard.
    const val BUILD = "build"
    // [batch3-nav] Message navigation: the user prompts of this chat.
    const val PROMPTS = "prompts"

    val ALL: List<String> = listOf(CHANGES, GIT, TODO, BUILD, PROMPTS)

    data class Request(val sessionId: String, val panel: String, val seq: Long)

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    /** Sessions that asked for a panel at least once: their coding bar stays visible. */
    private val _touched = MutableStateFlow<Set<String>>(emptySet())
    val touched: StateFlow<Set<String>> = _touched.asStateFlow()

    private var counter = 0L

    /** The canonical panel name for what a model or user typed, or null. */
    fun normalize(raw: String?): String? {
        val key = raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_') ?: return null
        return when (key) {
            CHANGES, "change", "review", "review_changes", "diff", "turn_changes" -> CHANGES
            GIT, "git_panel", "source_control", "scm" -> GIT
            TODO, "todos", "todo_list", "tasks", "task_list", "plan" -> TODO
            BUILD, "build_test", "tests", "test_panel", "dashboard" -> BUILD
            PROMPTS, "prompt", "messages", "message_nav", "history", "user_prompts" -> PROMPTS
            else -> null
        }
    }

    /** Human label of a canonical panel name, for tool results and toasts. */
    fun label(panel: String): String = when (panel) {
        CHANGES -> "Review changes"
        GIT -> "Git"
        TODO -> "Todo list"
        BUILD -> "Build & Test"
        PROMPTS -> "Message navigation"
        else -> panel
    }

    /**
     * Asks the UI to open [panel] (any spelling [normalize] accepts) for
     * [sessionId]. False when the session id is blank or the panel is unknown.
     */
    @Synchronized
    fun open(sessionId: String, panel: String?): Boolean {
        val name = normalize(panel) ?: return false
        if (sessionId.isBlank()) return false
        counter += 1
        _touched.value = _touched.value + sessionId
        _request.value = Request(sessionId, name, counter)
        return true
    }

    /** Marks request [seq] as shown. A newer request is left alone. */
    @Synchronized
    fun consume(seq: Long) {
        if (_request.value?.seq == seq) _request.value = null
    }

    /** Whether [sessionId] ever asked for a panel in this process. */
    fun isTouched(sessionId: String): Boolean = sessionId in _touched.value

    /**
     * A brand-new chat gets its real id on first send: carries the "touched"
     * mark and a not-yet-shown request over from [oldId] to [newId].
     */
    @Synchronized
    fun rename(oldId: String, newId: String) {
        if (oldId.isBlank() || newId.isBlank() || oldId == newId) return
        if (oldId in _touched.value) _touched.value = _touched.value - oldId + newId
        val pending = _request.value
        if (pending != null && pending.sessionId == oldId) _request.value = pending.copy(sessionId = newId)
    }

    /** Forgets a deleted conversation. */
    @Synchronized
    fun forget(sessionId: String) {
        _touched.value = _touched.value - sessionId
        if (_request.value?.sessionId == sessionId) _request.value = null
    }
}
