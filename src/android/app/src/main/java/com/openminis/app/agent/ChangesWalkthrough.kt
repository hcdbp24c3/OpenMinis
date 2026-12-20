package com.openminis.app.agent

/**
 * [batch1-walkthrough] State for stepping through a turn's changed files
 * one at a time in Review changes: next/previous, accept (mark reviewed —
 * the file itself is untouched), revert (the caller runs the existing
 * shadow-git per-file revert, then records it here), and progress.
 *
 * Pure and immutable so the stepping rules are unit-tested without
 * Compose. [paths] is the order captured when the walkthrough starts; a
 * reverted file leaves the live diff list but keeps its place here, marked
 * reverted, so "file 2 of 5" never renumbers under the user.
 */
data class ChangesWalkthrough(
    val paths: List<String>,
    val index: Int = 0,
    val accepted: Set<String> = emptySet(),
    val reverted: Set<String> = emptySet(),
) {
    val current: String? get() = paths.getOrNull(index)
    val reviewedCount: Int get() = paths.count { it in accepted || it in reverted }
    val isDone: Boolean get() = paths.isNotEmpty() && reviewedCount == paths.size
    val canPrevious: Boolean get() = index > 0
    val canNext: Boolean get() = index < paths.size - 1

    fun next(): ChangesWalkthrough =
        if (canNext) copy(index = index + 1) else this

    fun previous(): ChangesWalkthrough =
        if (canPrevious) copy(index = index - 1) else this

    fun goTo(path: String): ChangesWalkthrough {
        val at = paths.indexOf(path)
        return if (at >= 0) copy(index = at) else this
    }

    /** Mark the current file reviewed and advance to the next unreviewed one. */
    fun acceptCurrent(): ChangesWalkthrough {
        val path = current ?: return this
        if (path in reverted) return advance(copy(accepted = accepted - path))
        return advance(copy(accepted = accepted + path))
    }

    /** Record that the current file was reverted (by the caller's revert), then advance. */
    fun markCurrentReverted(): ChangesWalkthrough {
        val path = current ?: return this
        return advance(copy(accepted = accepted - path, reverted = reverted + path))
    }

    /** Undo an accept/revert mark for the current file without moving. */
    fun unmarkCurrent(): ChangesWalkthrough {
        val path = current ?: return this
        return copy(accepted = accepted - path, reverted = reverted - path)
    }

    /**
     * Advance to the next unreviewed file after the current one, wrapping
     * to an earlier unreviewed file when the tail is done; stay put when
     * everything is reviewed.
     */
    private fun advance(state: ChangesWalkthrough): ChangesWalkthrough {
        val order = (state.index + 1 until state.paths.size) + (0..state.index)
        val target = order.firstOrNull { at ->
            val p = state.paths[at]
            p !in state.accepted && p !in state.reverted
        }
        return if (target == null) state else state.copy(index = target)
    }

    companion object {
        fun start(paths: List<String>): ChangesWalkthrough =
            ChangesWalkthrough(paths.distinct())
    }
}
