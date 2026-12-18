package com.openminis.app.ui.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [T-port-fold-tools] The block a list row draws, or null for rows that are
 * not one of a message's blocks (header, typing, usage, error, ...). An
 * assistant text block is drawn as one or more markdown fragments, all
 * belonging to the same block.
 */
internal fun FlatChatItem.foldBlockId(): String? = when (this) {
    is FlatChatItem.AssistantToolUse -> block.id
    is FlatChatItem.AssistantThinking -> block.id
    is FlatChatItem.AssistantMarkdownBlock -> parentBlockId
    is FlatChatItem.AssistantText -> block.id
    else -> null
}

/** The message a block row belongs to, without the defensive `#n` key suffix. */
internal fun FlatChatItem.foldMessageId(): String? = when (this) {
    is FlatChatItem.AssistantToolUse -> messageId
    is FlatChatItem.AssistantThinking -> messageId
    is FlatChatItem.AssistantMarkdownBlock -> messageId
    is FlatChatItem.AssistantText -> messageId
    else -> null
}?.substringBefore('#')

/** How many of an opened run's tool calls show before "Show remaining N tools". */
internal const val TOOL_GROUP_REVEAL_LIMIT = 20

/**
 * [T-port-fold-tools] Replace each folded run's rows with one
 * [FlatChatItem.AssistantToolGroup] row, placed where its first member was.
 * An [expanded] run keeps its members after the group row, so tapping the
 * row opens it in place. Rows of other blocks are passed through untouched
 * (same instances), so LazyColumn sees no change for them. With no runs the
 * input list itself is returned.
 *
 * An opened run is chunked: its first [revealLimit] tool calls show, plus
 * every failed call wherever it sits (chronological order kept), and a
 * [FlatChatItem.AssistantToolGroupMore] row after the last member reveals
 * the rest. A run in [revealedAll] shows every member. Thinking and note
 * rows show while they fall inside the first-[revealLimit] span, and the
 * thinking/note rows immediately before a beyond-limit failed call show
 * with it - the failure without the reasoning that led into it is half a
 * story.
 */
internal fun applyToolFolds(
    rows: List<FlatChatItem>,
    runsByMessage: Map<String, List<ToolFoldPlanner.FoldedRun>>,
    expanded: Set<String>,
    revealedAll: Set<String> = emptySet(),
    revealLimit: Int = TOOL_GROUP_REVEAL_LIMIT,
): List<FlatChatItem> {
    if (runsByMessage.isEmpty()) return rows
    val runOfBlock = HashMap<String, HashMap<String, ToolFoldPlanner.FoldedRun>>()
    for ((mid, runs) in runsByMessage) {
        val byBlock = runOfBlock.getOrPut(mid) { HashMap() }
        for (run in runs) for (id in run.memberIds) byBlock[id] = run
    }
    fun runOf(row: FlatChatItem): ToolFoldPlanner.FoldedRun? {
        val bid = row.foldBlockId() ?: return null
        val mid = row.foldMessageId() ?: return null
        return runOfBlock[mid]?.get(bid)
    }
    // Which member rows of each chunked run show, and what stays behind the
    // "Show remaining" row. Only opened, not-yet-revealed runs are chunked.
    class Chunk {
        var toolsSeen = 0
        var hiddenTools = 0
        var hiddenRows = 0
        var lastMemberIndex = -1
        val visible = HashSet<Int>()
    }
    val chunks = HashMap<String, Chunk>()
    // Nothing opened (the common case): no chunk pass at all.
    val chunkedKeys = if (expanded.isEmpty()) emptySet() else expanded - revealedAll
    val chunkRows: Iterable<IndexedValue<FlatChatItem>> =
        if (chunkedKeys.isEmpty()) emptyList() else rows.withIndex()
    // Member rows of chunked runs, in order, so the pass below can look
    // back from a failed call to the thinking/note rows before it.
    val chunkMembers = ArrayList<Pair<Int, String>>()
    for ((index, row) in chunkRows) {
        val run = runOf(row) ?: continue
        if (run.key !in chunkedKeys) continue
        val chunkKey = "${row.foldMessageId()}\u0000${run.key}"
        val chunk = chunks.getOrPut(chunkKey) { Chunk() }
        chunk.lastMemberIndex = index
        chunkMembers.add(index to chunkKey)
        val tool = row as? FlatChatItem.AssistantToolUse
        val failed = tool != null &&
            (tool.block.toolStatus == ToolBlockStatus.FAILED ||
                tool.block.toolStatus == ToolBlockStatus.TIMEOUT)
        if (chunk.toolsSeen < revealLimit || failed) {
            chunk.visible.add(index)
            if (failed && chunk.toolsSeen >= revealLimit) {
                // The thinking/note rows immediately before this failure
                // show with it (contiguous member rows of the same run).
                var j = chunkMembers.size - 2
                while (j >= 0) {
                    val (prevIndex, prevKey) = chunkMembers[j]
                    if (prevKey != chunkKey) break
                    if (rows[prevIndex] is FlatChatItem.AssistantToolUse) break
                    chunk.visible.add(prevIndex)
                    j -= 1
                }
            }
        }
        if (tool != null) chunk.toolsSeen += 1
    }
    // Hidden counts from the final visible set: the look-back above can
    // un-hide rows the forward pass had already passed.
    for ((index, chunkKey) in chunkMembers) {
        val chunk = chunks.getValue(chunkKey)
        if (index !in chunk.visible) {
            chunk.hiddenRows += 1
            if (rows[index] is FlatChatItem.AssistantToolUse) chunk.hiddenTools += 1
        }
    }
    val emitted = HashSet<String>()
    val out = ArrayList<FlatChatItem>(rows.size)
    for ((index, row) in rows.withIndex()) {
        val run = runOf(row)
        if (run == null) {
            out.add(row)
            continue
        }
        val messageId = (row.foldMessageId() ?: "")
        val isExpanded = run.key in expanded
        if (emitted.add("$messageId\u0000${run.key}")) {
            out.add(
                FlatChatItem.AssistantToolGroup(
                    messageId = messageId,
                    runKey = run.key,
                    toolCount = run.group.toolCount,
                    failedCount = run.group.failedCount,
                    durationMs = run.durationMs,
                    expanded = isExpanded,
                    thinkingCount = run.group.thinkingCount,
                ),
            )
        }
        if (!isExpanded) continue
        val chunk = chunks["$messageId\u0000${run.key}"]
        if (chunk == null || index in chunk.visible) out.add(row)
        if (chunk != null && index == chunk.lastMemberIndex && chunk.hiddenRows > 0) {
            out.add(
                FlatChatItem.AssistantToolGroupMore(
                    messageId = messageId,
                    runKey = run.key,
                    // The label counts tools; only notes/thinking hidden
                    // (a trailing remark) falls back to the row count.
                    hiddenCount = if (chunk.hiddenTools > 0) chunk.hiddenTools else chunk.hiddenRows,
                ),
            )
        }
    }
    return out
}

/**
 * [T-port-fold-tools] One chat's folding state: the setting, which runs the
 * user has opened, which runs have been folded once, and whether the user is
 * browsing (scrolled up). [changes] ticks whenever an input that is not part
 * of the message list changes, so the list pipeline re-folds.
 *
 * Called from the list pipeline's collector, one call at a time.
 */
internal class ToolFoldController {
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private val _expanded = MutableStateFlow<Set<String>>(emptySet())
    val expanded: StateFlow<Set<String>> = _expanded.asStateFlow()

    /**
     * Opened runs whose chunk the user has fully revealed ("Show remaining
     * N tools"). Reset when the run collapses, so reopening starts chunked.
     * Read only by [fold]; [changes] ticks on every edit.
     */
    private var revealedAll: Set<String> = emptySet()

    @Volatile var enabled: Boolean = false
        set(value) { if (field != value) { field = value; bump() } }

    /** True while the user is scrolled up, reading. */
    @Volatile var browsing: Boolean = false
        set(value) { if (field != value) { field = value; bump() } }

    /** Runs folded at least once: they stay folded (no hold-back). */
    private val foldedOnce = HashSet<String>()

    /**
     * [PAR-261117-01] The runs the last [fold] put on the list, by message and
     * key: a live run's fold grows as tools finish, and while the user reads
     * above it is kept as shown ([ToolFoldPlanner.holdsGrowth]).
     */
    private var shownRuns: Map<String, Map<String, ToolFoldPlanner.FoldedRun>> = emptyMap()

    /**
     * The rows the last [fold] call published. Their keys are only collected
     * when a hold-back check needs them (scrolled up, a run not folded yet),
     * not on every streaming tick.
     */
    private var shownRows: List<FlatChatItem> = emptyList()

    private class Cached(
        val fingerprint: ToolFoldPlanner.PlanFingerprint,
        val runs: List<ToolFoldPlanner.FoldedRun>,
    )
    private val planCache = HashMap<String, Cached>()

    /** [PAR-261101-04] The runs of the last [fold], keys numbered across the conversation. */
    private var numberedRuns: Map<String, List<ToolFoldPlanner.FoldedRun>> = emptyMap()

    /**
     * [PAR-261117-01] Where this chat's inserted prompts are shown (see
     * [QueuedDisplayOrder]). Lives here because this controller is the one
     * per-chat object the list pipeline already holds.
     */
    val queuedOrder = QueuedDisplayOrderTracker()

    /** [PAR-261117-01] The progress-report folds of this chat (see [ProgressFoldRules]). */
    val progress = ProgressFoldController(onToggle = ::bump)

    fun toggle(runKey: String) {
        if (runKey in _expanded.value) {
            _expanded.value = _expanded.value - runKey
            revealedAll = revealedAll - runKey
        } else {
            _expanded.value = _expanded.value + runKey
        }
        bump()
    }

    /** "Show remaining N tools" was tapped: the whole run shows. */
    fun revealAll(runKey: String) {
        if (runKey in revealedAll && runKey in _expanded.value) return
        revealedAll = revealedAll + runKey
        _expanded.value = _expanded.value + runKey
        bump()
    }

    /**
     * The header's "N failed" was tapped: open the run chunked, which keeps
     * every failed call visible. An already-open run is left as it is (the
     * caller scrolls to the first failure either way).
     */
    fun expandFailed(runKey: String) {
        if (runKey in _expanded.value) return
        _expanded.value = _expanded.value + runKey
        bump()
    }

    /** The first failed tool block of a run, for scroll-to-failure. */
    fun firstFailedBlockId(messageId: String, runKey: String): String? =
        numberedRuns[messageId]?.firstOrNull { it.key == runKey }?.failedIds?.firstOrNull()

    private fun bump() { _changes.value = _changes.value + 1 }

    /**
     * [T-in-chat-search] Opens [runKey] without toggling (a search result in
     * a folded run must open it, never close an open one). iOS:
     * expandedToolGroups.insert(run.key).
     */
    fun expand(runKey: String) {
        // Fully revealed, not just chunked: the searched row must be on the
        // list for the jump to land on it, wherever in the run it sits.
        if (runKey in _expanded.value && runKey in revealedAll) return
        _expanded.value = _expanded.value + runKey
        revealedAll = revealedAll + runKey
        bump()
    }

    /** [T-in-chat-search] The folded run of [messageId] that holds block [blockId], if any. */
    fun runKeyContaining(messageId: String, blockId: String): String? =
        numberedRuns[messageId]?.firstOrNull { blockId in it.memberIds }?.key

    /**
     * The message's runs, planned once per [ToolFoldPlanner.PlanFingerprint].
     * Keyed on the fingerprint, not the block list's identity: a live
     * message republishes a fresh list on every tick, and identity missed
     * every time, replanning (and re-hashing the first tool's input) per
     * publish. Internal for the cache tests.
     */
    internal fun runsFor(message: ChatMessage): List<ToolFoldPlanner.FoldedRun> {
        val fingerprint = ToolFoldPlanner.planFingerprint(message)
        val c = planCache[message.id]
        if (c != null && c.fingerprint == fingerprint) return c.runs
        val runs = ToolFoldPlanner.foldedRuns(message)
        planCache[message.id] = Cached(fingerprint, runs)
        return runs
    }

    /**
     * Fold [rows], built from [messages] (with the live overlay applied to the
     * message(s) in [live], which take precedence by id).
     */
    fun fold(allRows: List<FlatChatItem>, messages: List<ChatMessage>, live: List<ChatMessage>): List<FlatChatItem> {
        // [PAR-261117-01] A sub agent's earlier progress reports leave the
        // list first; that fold does not depend on the tool-fold setting.
        val rows = progress.apply(allRows)
        if (!enabled) {
            shownRows = emptyList()
            return rows
        }
        val liveById = if (live.isEmpty()) emptyMap() else live.associateBy { it.id }
        val accepted = HashMap<String, List<ToolFoldPlanner.FoldedRun>>()
        var rowKeys: Set<String>? = null
        val occurrences = HashMap<String, Int>()
        val numbered = HashMap<String, List<ToolFoldPlanner.FoldedRun>>()
        for (m in messages) {
            // [T-fold-live-turn] The live copy first: during a turn the stored
            // message has no tool blocks yet (they stream into the overlay), so
            // checking the stored one never folded a running task until it ended.
            val message = liveById[m.id] ?: m
            if (message.role != "assistant" || message.toolBlocks.size < ToolFoldPlanner.MINIMUM_TOOL_COUNT) continue
            val runs = ToolFoldPlanner.numbered(runsFor(message), occurrences)
            if (runs.isEmpty()) continue
            numbered[message.id] = runs
            val shownHere = shownRuns[message.id]
            val kept = runs.mapNotNull { planned ->
                // A shown fold that would take in more rows stays as shown.
                val shown = shownHere?.get(planned.key)
                val run = if (shown != null && message.isStreaming &&
                    ToolFoldPlanner.holdsGrowth(browsing, shown.memberIds.size, planned.memberIds.size)
                ) shown else planned
                val held = ToolFoldPlanner.holdsBack(
                    browsing = browsing,
                    alreadyFolded = run.key in foldedOnce,
                    inRunningMessage = message.isStreaming,
                ) {
                    val keys = rowKeys ?: shownRows.mapTo(HashSet(shownRows.size)) { it.key }.also { rowKeys = it }
                    "tool:${message.id}:${run.firstToolId}" in keys &&
                        "toolgroup:${message.id}:${run.key}" !in keys
                }
                if (!held) foldedOnce.add(run.key)
                run.takeUnless { held }
            }
            if (kept.isNotEmpty()) accepted[message.id] = kept
        }
        numberedRuns = numbered
        shownRuns = accepted.mapValues { (_, runs) -> runs.associateBy { it.key } }
        // Bound the caches to this conversation as it stands: plans of
        // messages no longer present and fold-once keys of runs no longer
        // planned are dropped instead of accumulating for the chat's life.
        // (shownRuns/numberedRuns are replaced wholesale above.)
        planCache.keys.retainAll(messages.mapTo(HashSet(messages.size)) { it.id })
        val currentRunKeys = numbered.values.flatMapTo(HashSet()) { runs -> runs.map { it.key } }
        foldedOnce.retainAll(currentRunKeys)
        val out = applyToolFolds(rows, accepted, _expanded.value, revealedAll)
        shownRows = out
        return out
    }
}

/**
 * [PAR-261117-01] Which progress reports of this chat are folded away and
 * which jobs the user unfolded. Owned by the chat's [ToolFoldController], so
 * it lives and re-plans with the same list pipeline.
 */
internal class ProgressFoldController(private val onToggle: () -> Unit) {
    /** The newest report of each folded run, by row key. Read by the cards. */
    private val foldsState = androidx.compose.runtime.mutableStateOf<Map<String, ProgressFoldRules.Fold>>(emptyMap())
    var folds: Map<String, ProgressFoldRules.Fold>
        get() = foldsState.value
        private set(value) { foldsState.value = value }

    private var expanded: Set<String> = emptySet()

    fun toggle(job: String) {
        expanded = if (job in expanded) expanded - job else expanded + job
        onToggle()
    }

    /** [rows] without the earlier reports of folded runs. */
    fun apply(rows: List<FlatChatItem>): List<FlatChatItem> {
        var any = false
        val planRows = rows.map { row ->
            val cb = (row as? FlatChatItem.AgentCallbackCard)?.callback
            val kind = cb?.kind
            val isProgress = kind == com.openminis.app.agent.jobs.AgentCallback.Kind.PROGRESS
            any = any || isProgress
            ProgressFoldRules.Row(
                id = row.key,
                progressJob = if (isProgress) cb?.jobId else null,
                endsJob = if (kind == com.openminis.app.agent.jobs.AgentCallback.Kind.FINISHED ||
                    kind == com.openminis.app.agent.jobs.AgentCallback.Kind.INTERRUPTED
                ) cb?.jobId else null,
            )
        }
        if (!any) {
            if (folds.isNotEmpty()) folds = emptyMap()
            return rows
        }
        val plan = ProgressFoldRules.plan(planRows, expanded)
        if (plan.folds != folds) folds = plan.folds
        return if (plan.hidden.isEmpty()) rows else rows.filter { it.key !in plan.hidden }
    }
}
