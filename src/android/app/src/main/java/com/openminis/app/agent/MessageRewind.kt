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
 * A turn that changed nothing has no checkpoint of its own. Its start
 * state is the next checkpoint's ([Resolution.Next]), or the current
 * files when no later turn changed anything ([Resolution.Current]) —
 * but ONLY when that is known, not assumed. [audit-p0b] A missing
 * checkpoint used to be read as "that turn changed nothing", which is
 * false when the checkpoint was pruned (only the newest
 * [MAX_CHECKPOINTS_PER_SESSION] are kept), the snapshot failed or timed
 * out, snapshots were off that turn, or the turn's only mutation was a
 * worktree merge landing without one. Those cases are recorded as gaps
 * (and pruning is recorded too, with the point coverage started), and
 * resolution answers [Resolution.Unknown] — files are not restored and
 * the dialog says why — instead of restoring a later state and calling
 * it the same. Barring edits made outside the app, which no checkpoint
 * can see. The confirm dialog says which case applies before anything
 * is restored.
 *
 * Restoring is destructive to the shared project directory (both branches
 * point at the same project), so the restore script first snapshots the
 * current state under `refs/minis/rewind-safety/<timestamp>` and refuses
 * to proceed if that safety snapshot fails. [audit-p0b] Every step's
 * result is checked and the restored tree is verified against the
 * checkpoint before success is reported; a failure partway says so and
 * names the safety snapshot. The safety snapshot is recorded for the
 * fork the user lands in (the shadow repo is copied AFTER the restore
 * pins it) and can be restored from the prompts sheet there. Ignored
 * files are never touched, exactly like the turn revert.
 */
object MessageRewind {
    const val PREFS = "message_rewind"
    const val MAX_CHECKPOINTS_PER_SESSION = 60
    const val MAX_GAPS_PER_SESSION = 200
    const val MAX_SAFETIES_PER_SESSION = 10
    const val TIMEOUT_MS = 60_000L

    const val MARK_SAFETY = "MINIS_REWIND_SAFETY"
    const val MARK_RESTORED = "MINIS_REWIND_RESTORED"
    const val MARK_NO_CHECKPOINT = "MINIS_REWIND_NO_CHECKPOINT"
    const val MARK_FAILED = "MINIS_REWIND_FAILED"
    const val MARK_COPIED = "MINIS_REWIND_COPIED"
    const val MARK_DETAIL = "MINIS_REWIND_DETAIL"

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
        /**
         * [audit-p0b] The start state cannot be known: a checkpoint that
         * would prove it is missing (pruned, snapshot failed/off, a
         * mutation landed without one, or the turn predates tracking).
         * Files are NOT restored; [reason] is shown to the user.
         */
        data class Unknown(val reason: String) : Resolution()

        val checkpointOrNull: Checkpoint?
            get() = when (this) {
                is Exact -> checkpoint
                is Next -> checkpoint
                else -> null
            }
    }

    /** [audit-p0b] A mutation that landed without a checkpoint. */
    data class Gap(val userMessageId: String?, val reason: String, val atMs: Long)

    /** [audit-p0b] A pre-restore safety snapshot, restorable from the UI. */
    data class Safety(val ref: String, val dir: String, val atMs: Long)

    /**
     * [audit-p0b] What is known about checkpoint coverage for one chat:
     * tracking started at [coverageFrom] (null = never recorded, e.g. a
     * chat from before coverage existed), checkpoints up to
     * [prunedThrough] were dropped by the cap, [gaps] mutated without a
     * checkpoint, [safeties] can be restored. The *Unknown flags mark a
     * recorded point whose message is not in this chat (a fork), so its
     * position cannot be placed — inference stays off.
     */
    data class Meta(
        val coverageFrom: String? = null,
        val coverageUnknown: Boolean = false,
        val prunedThrough: String? = null,
        val prunedUnknown: Boolean = false,
        val gaps: List<Gap> = emptyList(),
        val safeties: List<Safety> = emptyList(),
    )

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
     *
     * [audit-p0b] [gaps] pairs each recorded gap with its message's
     * index (-2 when the message is gone, so the gap cannot be placed),
     * [coverageIndex] is the index tracking started at (null = never
     * recorded, -2 = recorded but not in this chat), and
     * [prunedThroughIndex] the index of the newest pruned checkpoint
     * (null = nothing pruned, -2 = pruned at an unplaceable point).
     * [Resolution.Next] / [Resolution.Current] are inferences — "no
     * turn in between changed files" — and are only made when coverage
     * proves them; otherwise [Resolution.Unknown].
     */
    fun resolve(
        targetIndex: Int,
        indexed: List<Pair<Int, Checkpoint>>,
        gaps: List<Pair<Int, String>> = emptyList(),
        coverageIndex: Int? = null,
        prunedThroughIndex: Int? = null,
    ): Resolution {
        val usable = indexed.filter { it.first >= 0 }.sortedBy { it.first }
        usable.firstOrNull { it.first == targetIndex }?.let { return Resolution.Exact(it.second) }
        val coverageOk = coverageIndex != null && coverageIndex >= 0 && targetIndex >= coverageIndex
        fun unknownWhy(): String = when {
            prunedThroughIndex != null && (prunedThroughIndex < 0 || prunedThroughIndex >= targetIndex) ->
                "this turn's checkpoint was pruned (only the newest " +
                    "$MAX_CHECKPOINTS_PER_SESSION checkpoints are kept)"
            gaps.any { it.first < 0 || it.first >= targetIndex } ->
                gaps.firstOrNull { it.first < 0 || it.first >= targetIndex }?.second
                    ?: "a turn changed files without a checkpoint"
            !coverageOk ->
                "this turn predates checkpoint tracking for this chat"
            else -> "no checkpoint proves what the files looked like then"
        }
        val next = usable.firstOrNull { it.first > targetIndex }
        if (next != null) {
            val prunedBetween = prunedThroughIndex != null &&
                (prunedThroughIndex < 0 || prunedThroughIndex >= targetIndex)
            val gapBetween = gaps.any {
                it.first < 0 || (it.first >= targetIndex && it.first < next.first)
            }
            return if (coverageOk && !prunedBetween && !gapBetween) {
                Resolution.Next(next.second)
            } else {
                Resolution.Unknown(unknownWhy())
            }
        }
        if (usable.isEmpty() && gaps.isEmpty() && prunedThroughIndex == null) {
            return Resolution.NoCheckpoint
        }
        val prunedAfter = prunedThroughIndex != null &&
            (prunedThroughIndex < 0 || prunedThroughIndex >= targetIndex)
        val gapAfter = gaps.any { it.first < 0 || it.first >= targetIndex }
        return if (coverageOk && !prunedAfter && !gapAfter) {
            Resolution.Current
        } else {
            Resolution.Unknown(unknownWhy())
        }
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
     *
     * [audit-p0b] No step's failure is swallowed: a failed stage aborts
     * before anything is destroyed, a failed removal/rewrite reports
     * failure (with the safety ref, which holds the pre-restore state),
     * and success is only reported after the tree is verified to match
     * the checkpoint. The old script ignored `git add` and `xargs rm`
     * results and could report "restored" with files left behind, or
     * fail halfway after deleting.
     */
    fun restoreScript(sessionId: String, dir: String, ref: String, safety: String): String {
        val qRef = SessionProject.shellQuote(ref)
        val qSafety = SessionProject.shellQuote(safety)
        return ShadowGit.preamble(sessionId, dir) +
            "git rev-parse -q --verify $qRef >/dev/null 2>&1 || { echo $MARK_NO_CHECKPOINT; exit 0; }\n" +
            "if [ ! -d \"\$GIT_DIR\" ]; then echo $MARK_NO_CHECKPOINT; exit 0; fi\n" +
            "detail=\"\$GIT_DIR/minis-restore-detail\"; added=\"\$GIT_DIR/minis-restore-added0\"\n" +
            "fail() { echo $MARK_FAILED; echo $MARK_DETAIL; " +
            "echo \"\$1\"; head -n 20 \"\$detail\" 2>/dev/null; rm -f \"\$detail\" \"\$added\"; exit 0; }\n" +
            // Safety first: never destroy the current state unpinned.
            "git add -A . >/dev/null 2>\"\$detail\" || fail 'could not stage the current files for the safety snapshot; nothing was restored'\n" +
            "t=\$(git write-tree 2>\"\$detail\") || fail 'could not snapshot the current files; nothing was restored'\n" +
            "c=\$(git commit-tree \"\$t\" -m rewind-safety 2>\"\$detail\") || fail 'could not snapshot the current files; nothing was restored'\n" +
            "git update-ref $qSafety \"\$c\" 2>\"\$detail\" || fail 'could not pin the safety snapshot; nothing was restored'\n" +
            "echo \"$MARK_SAFETY $safety \$c\"\n" +
            "git diff --cached --no-renames --name-only --diff-filter=A -z $qRef > \"\$added\" 2>\"\$detail\" || " +
            "fail 'could not list files added since the checkpoint; nothing was restored'\n" +
            "if [ -s \"\$added\" ]; then xargs -0 rm -f -- < \"\$added\" 2>\"\$detail\" || " +
            "fail 'could not remove every file added since the checkpoint; the restore stopped partway'; fi\n" +
            "git read-tree $qRef 2>\"\$detail\" || fail 'could not read the checkpoint tree; the restore stopped partway'\n" +
            "git checkout-index -a -f 2>\"\$detail\" || fail 'could not rewrite every file from the checkpoint; the restore stopped partway'\n" +
            // Verify: stage what is actually there now and compare with
            // the checkpoint. Ignored files stay invisible to this,
            // exactly as they were invisible to the restore.
            "git add -A . >/dev/null 2>\"\$detail\" || fail 'the restore could not be verified'\n" +
            "git diff --cached --quiet $qRef 2>/dev/null; rc=\$?\n" +
            "if [ \"\$rc\" -ne 0 ]; then\n" +
            "  git diff --cached --no-renames --name-only $qRef > \"\$detail\" 2>/dev/null\n" +
            "  fail 'the restore is incomplete; these paths still differ from the checkpoint:'\nfi\n" +
            "rm -f \"\$detail\" \"\$added\"\n" +
            "echo $MARK_RESTORED\n"
    }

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
        val detailLines = ArrayList<String>()
        var inDetail = false
        for (line in output.lines()) {
            val t = line.trim()
            if (t.startsWith("$MARK_SAFETY ")) {
                safety = t.removePrefix("$MARK_SAFETY ").trim().substringBefore(' ')
            }
            if (inDetail && !t.startsWith("MINIS_REWIND_")) {
                if (t.isNotEmpty()) detailLines.add(t)
                continue
            }
            inDetail = t == MARK_DETAIL
        }
        val detail = detailLines.joinToString("\n").take(600)
        val safetyNote = safety?.let {
            " Safety snapshot $it holds the files as they were before the restore."
        }.orEmpty()
        return when {
            output.lines().any { it.trim() == MARK_RESTORED } ->
                RestoreOutcome(true, safety, "restored")
            output.lines().any { it.trim() == MARK_NO_CHECKPOINT } ->
                RestoreOutcome(false, safety, "checkpoint no longer exists in the shadow repository")
            else -> RestoreOutcome(
                false, safety,
                (detail.ifEmpty { "restore failed" }) + safetyNote,
            )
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

    // [audit-p0b] Coverage / gaps / pruned point / safety snapshots,
    // beside the checkpoint list under "<session>:meta".
    private fun metaKey(sessionId: String) = "$sessionId:meta"

    fun meta(context: Context, sessionId: String): Meta = try {
        val raw = prefs(context).getString(metaKey(sessionId), null)
        if (raw.isNullOrBlank()) Meta() else decodeMeta(JSONObject(raw))
    } catch (_: Exception) {
        Meta()
    }

    internal fun encodeMeta(meta: Meta): String = JSONObject()
        .put("coverage_from", meta.coverageFrom ?: JSONObject.NULL)
        .put("coverage_unknown", meta.coverageUnknown)
        .put("pruned_through", meta.prunedThrough ?: JSONObject.NULL)
        .put("pruned_unknown", meta.prunedUnknown)
        .put("gaps", JSONArray().apply {
            meta.gaps.forEach { g ->
                put(JSONObject()
                    .put("message_id", g.userMessageId ?: JSONObject.NULL)
                    .put("reason", g.reason)
                    .put("at_ms", g.atMs))
            }
        })
        .put("safeties", JSONArray().apply {
            meta.safeties.forEach { sf ->
                put(JSONObject().put("ref", sf.ref).put("dir", sf.dir).put("at_ms", sf.atMs))
            }
        })
        .toString()

    internal fun decodeMeta(o: JSONObject): Meta {
        fun optId(key: String): String? =
            if (o.isNull(key)) null else o.optString(key, "").ifEmpty { null }
        val gapsArr = o.optJSONArray("gaps")
        val gaps = if (gapsArr == null) emptyList() else (0 until gapsArr.length()).mapNotNull { i ->
            val g = gapsArr.optJSONObject(i) ?: return@mapNotNull null
            Gap(
                userMessageId = if (g.isNull("message_id")) null
                    else g.optString("message_id", "").ifEmpty { null },
                reason = g.optString("reason", "a turn changed files without a checkpoint"),
                atMs = g.optLong("at_ms", 0L),
            )
        }
        val safArr = o.optJSONArray("safeties")
        val safeties = if (safArr == null) emptyList() else (0 until safArr.length()).mapNotNull { i ->
            val sf = safArr.optJSONObject(i) ?: return@mapNotNull null
            val ref = sf.optString("ref", "")
            val dir = sf.optString("dir", "")
            if (ref.isEmpty() || dir.isEmpty()) null
            else Safety(ref, dir, sf.optLong("at_ms", 0L))
        }
        return Meta(
            coverageFrom = optId("coverage_from"),
            coverageUnknown = o.optBoolean("coverage_unknown", false),
            prunedThrough = optId("pruned_through"),
            prunedUnknown = o.optBoolean("pruned_unknown", false),
            gaps = gaps,
            safeties = safeties,
        )
    }

    @Synchronized
    private fun putMeta(context: Context, sessionId: String, meta: Meta) {
        try {
            prefs(context).edit().putString(metaKey(sessionId), encodeMeta(meta)).apply()
        } catch (_: Exception) {
        }
    }

    /** [audit-p0b] Tracking is active from this message on (first one wins). */
    @Synchronized
    fun recordCoverage(context: Context, sessionId: String, userMessageId: String?) {
        if (sessionId.isEmpty() || userMessageId.isNullOrEmpty()) return
        val current = meta(context, sessionId)
        if (current.coverageFrom != null || current.coverageUnknown) return
        putMeta(context, sessionId, current.copy(coverageFrom = userMessageId))
    }

    /**
     * [audit-p0b] A mutation landed without a checkpoint (snapshot
     * failed, snapshots off, no project directory, a worktree merge).
     * Rewind inference across this point is off from now on.
     */
    @Synchronized
    fun recordGap(context: Context, sessionId: String, userMessageId: String?, reason: String) {
        if (sessionId.isEmpty()) return
        val current = meta(context, sessionId)
        if (current.gaps.any { it.userMessageId == userMessageId && it.reason == reason }) return
        val gaps = (current.gaps + Gap(userMessageId, reason, System.currentTimeMillis()))
            .takeLast(MAX_GAPS_PER_SESSION)
        putMeta(context, sessionId, current.copy(gaps = gaps))
    }

    /** [audit-p0b] A safety snapshot the user can restore from this chat. */
    @Synchronized
    fun recordSafety(context: Context, sessionId: String, safety: Safety) {
        if (sessionId.isEmpty()) return
        val current = meta(context, sessionId)
        val safeties = (current.safeties.filter { it.ref != safety.ref } + safety)
            .takeLast(MAX_SAFETIES_PER_SESSION)
        putMeta(context, sessionId, current.copy(safeties = safeties))
    }

    fun safeties(context: Context, sessionId: String): List<Safety> =
        meta(context, sessionId).safeties

    @Synchronized
    fun record(context: Context, sessionId: String, checkpoint: Checkpoint) {
        try {
            val before = checkpoints(context, sessionId)
            val next = prune(before + checkpoint)
            prefs(context).edit().putString(sessionId, encode(next)).apply()
            // [audit-p0b] Pruning is recorded, so rewind to a pruned
            // turn answers Unknown instead of restoring the oldest
            // checkpoint still kept and calling it the same state.
            val keptIds = next.map { it.userMessageId }.toSet()
            val dropped = before.filter { it.userMessageId !in keptIds }
            if (dropped.isNotEmpty()) {
                val current = meta(context, sessionId)
                putMeta(
                    context, sessionId,
                    current.copy(prunedThrough = dropped.last().userMessageId, prunedUnknown = false),
                )
            }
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
            // [audit-p0b] Coverage/gaps/pruned point carry over remapped;
            // a point whose message is not in the fork becomes "unknown
            // position", which keeps inference off rather than guessing.
            // Safety snapshots carry as-is: the fork's shadow repo copy
            // holds their refs, so they stay restorable from the fork.
            val from = meta(context, fromSessionId)
            fun remap(id: String?): Pair<String?, Boolean> = when {
                id == null -> null to false
                idMap[id] != null -> idMap[id] to false
                else -> null to true
            }
            val (coverage, coverageUnknown) = remap(from.coverageFrom)
            val (pruned, prunedUnknown) = remap(from.prunedThrough)
            val existing = meta(context, toSessionId)
            putMeta(
                context, toSessionId,
                Meta(
                    coverageFrom = coverage ?: existing.coverageFrom,
                    coverageUnknown = from.coverageUnknown || coverageUnknown,
                    prunedThrough = pruned ?: existing.prunedThrough,
                    prunedUnknown = from.prunedUnknown || prunedUnknown,
                    gaps = from.gaps.mapNotNull { g ->
                        val id = g.userMessageId ?: return@mapNotNull g
                        idMap[id]?.let { g.copy(userMessageId = it) }
                    },
                    safeties = (from.safeties + existing.safeties)
                        .distinctBy { it.ref }
                        .takeLast(MAX_SAFETIES_PER_SESSION),
                ),
            )
        } catch (_: Exception) {
        }
    }

    fun forget(context: Context, sessionId: String) {
        try {
            prefs(context).edit().remove(sessionId).remove(metaKey(sessionId)).apply()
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
