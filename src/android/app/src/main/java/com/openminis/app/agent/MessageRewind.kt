package com.openminis.app.agent

import android.content.Context
import com.openminis.app.sandbox.ExecutionCoordinator
import org.json.JSONArray
import org.json.JSONObject

/**
 * [batch4-rewind] Message rewind: pick an old user message, fork the chat
 * to just before it, and restore the project files to that turn's
 * checkpoint. The original chat stays untouched as the other branch.
 *
 * Checkpoints ride on [ShadowGit]: the lazy per-turn snapshot (taken
 * before the turn's first file-changing tool) is additionally pinned
 * under `refs/minis/checkpoints/<messageId>` in the session's shadow
 * repository and recorded here, keyed by the user message that started
 * the turn. No Room schema change — records are SharedPreferences JSON,
 * capped per session.
 *
 * A turn that changed nothing has no checkpoint of its own. That is fine:
 * the files at its start are the files at the start of the next
 * checkpointed turn ([Resolution.Next]), or the current files when no
 * later turn changed anything ([Resolution.Current]) — barring edits made
 * outside the app, which no checkpoint can see. The confirm dialog says
 * which case applies before anything is restored.
 *
 * Restoring is destructive to the shared project directory (both branches
 * point at the same project), so the restore script first snapshots the
 * current state under `refs/minis/rewind-safety/<timestamp>` and refuses
 * to proceed if that safety snapshot fails. Ignored files are never
 * touched, exactly like the turn revert.
 */
object MessageRewind {
    const val PREFS = "message_rewind"
    const val MAX_CHECKPOINTS_PER_SESSION = 60
    const val TIMEOUT_MS = 60_000L

    const val MARK_SAFETY = "MINIS_REWIND_SAFETY"
    const val MARK_RESTORED = "MINIS_REWIND_RESTORED"
    const val MARK_NO_CHECKPOINT = "MINIS_REWIND_NO_CHECKPOINT"
    const val MARK_FAILED = "MINIS_REWIND_FAILED"
    const val MARK_COPIED = "MINIS_REWIND_COPIED"

    data class Checkpoint(
        val userMessageId: String,
        val dir: String,
        val commit: String,
        val ref: String,
        val atMs: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("message_id", userMessageId)
            .put("dir", dir)
            .put("commit", commit)
            .put("ref", ref)
            .put("at_ms", atMs)

        companion object {
            fun fromJson(o: JSONObject): Checkpoint? {
                val id = o.optString("message_id", "")
                val dir = o.optString("dir", "")
                val ref = o.optString("ref", "")
                if (id.isEmpty() || dir.isEmpty() || ref.isEmpty()) return null
                return Checkpoint(id, dir, o.optString("commit", ""), ref, o.optLong("at_ms", 0L))
            }
        }
    }

    /** How a rewind target's file state can be reached. */
    sealed class Resolution {
        /** The target turn's own checkpoint. */
        data class Exact(val checkpoint: Checkpoint) : Resolution()
        /** The target turn changed nothing; the next checkpoint is its start state. */
        data class Next(val checkpoint: Checkpoint) : Resolution()
        /** No later turn changed files; current files already are the start state. */
        object Current : Resolution()
        /** No checkpoints at all for this chat (old chat, shadow off, no project). */
        object NoCheckpoint : Resolution()

        val checkpointOrNull: Checkpoint?
            get() = when (this) {
                is Exact -> checkpoint
                is Next -> checkpoint
                else -> null
            }
    }

    // ------------------------------------------------------------------ pure

    /** Shadow ref pinning one turn's snapshot. Message ids are UUID-shaped; sanitise anyway. */
    fun checkpointRef(userMessageId: String): String =
        "refs/minis/checkpoints/" + userMessageId
            .map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("").take(80)

    fun safetyRef(atMs: Long): String = "refs/minis/rewind-safety/$atMs"

    /**
     * Pick the checkpoint for the message at [targetIndex] in the chat's
     * message order. [indexed] pairs each checkpoint with its message's
     * index; checkpoints whose message is gone must be filtered out by
     * the caller (index < 0).
     */
    fun resolve(targetIndex: Int, indexed: List<Pair<Int, Checkpoint>>): Resolution {
        val usable = indexed.filter { it.first >= 0 }.sortedBy { it.first }
        if (usable.isEmpty()) return Resolution.NoCheckpoint
        usable.firstOrNull { it.first == targetIndex }?.let { return Resolution.Exact(it.second) }
        usable.firstOrNull { it.first > targetIndex }?.let { return Resolution.Next(it.second) }
        return Resolution.Current
    }

    /** Keep the newest [MAX_CHECKPOINTS_PER_SESSION], one per message (latest wins). */
    fun prune(checkpoints: List<Checkpoint>): List<Checkpoint> {
        val byMessage = LinkedHashMap<String, Checkpoint>()
        for (cp in checkpoints) byMessage[cp.userMessageId] = cp
        val all = byMessage.values.toList()
        return if (all.size <= MAX_CHECKPOINTS_PER_SESSION) all
        else all.takeLast(MAX_CHECKPOINTS_PER_SESSION)
    }

    fun encode(checkpoints: List<Checkpoint>): String =
        JSONArray().apply { checkpoints.forEach { put(it.toJson()) } }.toString()

    fun decode(raw: String?): List<Checkpoint> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { Checkpoint.fromJson(it) }
        }
    }

    /**
     * Restore [dir] to [ref] in the session's shadow repo, after pinning
     * the current state under [safety]. Same mechanics as the turn
     * revert: files added since are removed, the rest rewritten, ignored
     * files untouched.
     */
    fun restoreScript(sessionId: String, dir: String, ref: String, safety: String): String =
        ShadowGit.preamble(sessionId, dir) +
            "git rev-parse -q --verify " + SessionProject.shellQuote(ref) +
            " >/dev/null 2>&1 || { echo $MARK_NO_CHECKPOINT; exit 0; }\n" +
            "if [ ! -d \"\$GIT_DIR\" ]; then echo $MARK_NO_CHECKPOINT; exit 0; fi\n" +
            // Safety first: never destroy the current state unpinned.
            "git add -A . >/dev/null 2>&1\n" +
            "t=\$(git write-tree) || { echo $MARK_FAILED; exit 0; }\n" +
            "c=\$(git commit-tree \"\$t\" -m rewind-safety) || { echo $MARK_FAILED; exit 0; }\n" +
            "git update-ref " + SessionProject.shellQuote(safety) + " \"\$c\" || { echo $MARK_FAILED; exit 0; }\n" +
            "echo \"$MARK_SAFETY $safety \$c\"\n" +
            "git diff --cached --no-renames --name-only --diff-filter=A -z " +
            SessionProject.shellQuote(ref) + " | xargs -0 rm -f --\n" +
            "git read-tree " + SessionProject.shellQuote(ref) + " || { echo $MARK_FAILED; exit 0; }\n" +
            "git checkout-index -a -f || { echo $MARK_FAILED; exit 0; }\n" +
            "echo $MARK_RESTORED\n"

    /** Copy a session's shadow repo to the fork, so the fork can rewind further. */
    fun copyShadowScript(fromSessionId: String, toSessionId: String): String {
        val from = ShadowGit.gitDir(fromSessionId)
        val to = ShadowGit.gitDir(toSessionId)
        return "if [ -d " + SessionProject.shellQuote(from) + " ]; then\n" +
            "  mkdir -p " + SessionProject.shellQuote(to.substringBeforeLast('/')) + "\n" +
            "  rm -rf " + SessionProject.shellQuote(to) + "\n" +
            "  cp -a " + SessionProject.shellQuote(from) + " " + SessionProject.shellQuote(to) +
            " && echo $MARK_COPIED || echo $MARK_FAILED\n" +
            "else\n  echo $MARK_NO_CHECKPOINT\nfi\n"
    }

    data class RestoreOutcome(val restored: Boolean, val safetyRef: String?, val detail: String)

    fun parseRestore(output: String): RestoreOutcome {
        var safety: String? = null
        for (line in output.lines()) {
            val t = line.trim()
            if (t.startsWith("$MARK_SAFETY ")) {
                safety = t.removePrefix("$MARK_SAFETY ").trim().substringBefore(' ')
            }
        }
        return when {
            output.lines().any { it.trim() == MARK_RESTORED } ->
                RestoreOutcome(true, safety, "restored")
            output.lines().any { it.trim() == MARK_NO_CHECKPOINT } ->
                RestoreOutcome(false, safety, "checkpoint no longer exists in the shadow repository")
            else -> RestoreOutcome(false, safety, "restore failed")
        }
    }

    // ----------------------------------------------------------------- store

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun checkpoints(context: Context, sessionId: String): List<Checkpoint> = try {
        decode(prefs(context).getString(sessionId, null))
    } catch (_: Exception) {
        emptyList()
    }

    @Synchronized
    fun record(context: Context, sessionId: String, checkpoint: Checkpoint) {
        try {
            val next = prune(checkpoints(context, sessionId) + checkpoint)
            prefs(context).edit().putString(sessionId, encode(next)).apply()
        } catch (_: Exception) {
        }
    }

    /** Carry a fork's checkpoints over, remapping message ids onto the copies. */
    @Synchronized
    fun copyRecords(
        context: Context,
        fromSessionId: String,
        toSessionId: String,
        idMap: Map<String, String>,
    ) {
        try {
            // The copied shadow repo still pins refs under the OLD ids;
            // keep the old ref in the record so restore finds it. Only
            // the message id is remapped.
            val carried = checkpoints(context, fromSessionId).mapNotNull { cp ->
                val newId = idMap[cp.userMessageId] ?: return@mapNotNull null
                cp.copy(userMessageId = newId)
            }
            if (carried.isNotEmpty()) {
                prefs(context).edit()
                    .putString(toSessionId, encode(prune(carried))).apply()
            }
        } catch (_: Exception) {
        }
    }

    fun forget(context: Context, sessionId: String) {
        try {
            prefs(context).edit().remove(sessionId).apply()
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------- run

    suspend fun restore(
        sessionId: String,
        checkpoint: Checkpoint,
        atMs: Long = System.currentTimeMillis(),
    ): RestoreOutcome {
        val safety = safetyRef(atMs)
        return try {
            val result = ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = restoreScript(sessionId, checkpoint.dir, checkpoint.ref, safety),
                timeout = TIMEOUT_MS,
                fsSessionId = sessionId,
            )
            parseRestore(result.output)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            RestoreOutcome(false, null, e.message ?: "restore failed")
        }
    }

    /** Best-effort shadow-repo copy for a fork; false when there was nothing to copy. */
    suspend fun copyShadow(fromSessionId: String, toSessionId: String): Boolean = try {
        val result = ExecutionCoordinator.execute(
            sessionId = fromSessionId,
            command = copyShadowScript(fromSessionId, toSessionId),
            timeout = TIMEOUT_MS,
            fsSessionId = fromSessionId,
        )
        result.output.lines().any { it.trim() == MARK_COPIED }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}
