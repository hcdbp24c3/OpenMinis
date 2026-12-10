package com.openminis.app.agent

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.PRootKernel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/**
 * [T-coding-m14-hooks] Finds the hook files, decides which are in force, and
 * runs their commands in the sandbox.
 *
 * A hook is code the app executes WITHOUT asking each time, so where it may
 * come from is narrow:
 *  1. `File(context.filesDir, "hooks.d")/` + any `*.json`: the app's private
 *     directory. The sandbox cannot see it (it is outside the rootfs and the
 *     bind mounts), so the agent cannot write there; only the app does (the
 *     Plugins screen, after the user enabled that plugin's hooks). Each file
 *     can be switched off in Settings.
 *  2. `<project>/.minis/hooks.json`: inside the workspace, so the agent (or a
 *     cloned repository) can create or change it. It is therefore INERT until
 *     the user approves its exact text once; the approval is pinned to the
 *     SHA-256 of that text, so any edit makes it inert again.
 *
 * Never for a sub agent, never while plan mode is on, never when the master
 * switch is off. Nothing is logged except counts and exit codes.
 */
object HookEngine {
    const val PREFS = "agent_hooks"
    const val KEY_ENABLED = "hooks.enabled"
    const val KEY_DISABLED_FILES = "hooks.user.disabled"
    const val KEY_APPROVED = "hooks.project.approved"
    const val KEY_DECLINED = "hooks.project.declined"

    const val USER_DIR_NAME = "hooks.d"
    const val PROJECT_FILE = ".minis/hooks.json"
    const val MAX_USER_FILES = 30

    /** Most hooks run for one event; the rest are skipped (and logged). */
    const val MAX_PER_EVENT = 4

    private const val TAG = "HookEngine"
    private const val CACHE_MS = 2_000L

    enum class Kind { USER, PROJECT }
    enum class ProjectState { APPROVED, DECLINED, PENDING }

    /** One hook file as the settings and the review dialog show it. */
    data class Source(
        val kind: Kind,
        /** File name for a user-level file; project directory for a project file. */
        val key: String,
        /** The file's own `source` label, or "" when it has none. */
        val label: String,
        val specs: List<HookSpec>,
        /** Whether its hooks run right now (master switch aside). */
        val active: Boolean,
        val hash: String,
    )

    data class Outcome(val spec: HookSpec, val exitCode: Int, val timedOut: Boolean, val output: String)

    private val _version = MutableStateFlow(0)

    /** Bumped whenever an approval or a switch changes, so the UI re-reads. */
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun changed() {
        cache = null
        _version.value = _version.value + 1
    }

    // ------------------------------------------------------------ settings

    fun isEnabled(context: Context): Boolean = try {
        prefs(context).getBoolean(KEY_ENABLED, true)
    } catch (_: Exception) {
        false
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        try {
            prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        } catch (_: Exception) {
        }
        changed()
    }

    fun userDir(context: Context): File = File(context.applicationContext.filesDir, USER_DIR_NAME)

    private fun disabledFiles(context: Context): Set<String> = try {
        prefs(context).getStringSet(KEY_DISABLED_FILES, emptySet())?.toSet() ?: emptySet()
    } catch (_: Exception) {
        emptySet()
    }

    fun setUserFileEnabled(context: Context, fileName: String, enabled: Boolean) {
        try {
            val next = disabledFiles(context).toMutableSet()
            if (enabled) next.remove(fileName) else next.add(fileName)
            prefs(context).edit().putStringSet(KEY_DISABLED_FILES, next).apply()
        } catch (_: Exception) {
        }
        changed()
    }

    private fun readMap(context: Context, key: String): Map<String, String> = try {
        val raw = prefs(context).getString(key, null)
        if (raw.isNullOrEmpty()) {
            emptyMap()
        } else {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, String>()
            for (k in obj.keys()) out[k] = obj.optString(k, "")
            out
        }
    } catch (_: Exception) {
        emptyMap()
    }

    private fun writeMap(context: Context, key: String, map: Map<String, String>) {
        try {
            val obj = JSONObject()
            for ((k, v) in map) obj.put(k, v)
            prefs(context).edit().putString(key, obj.toString()).apply()
        } catch (_: Exception) {
        }
    }

    /** Project directory -> the content hash the user approved. */
    fun approvedProjects(context: Context): Map<String, String> = readMap(context, KEY_APPROVED)

    fun projectState(context: Context, dir: String, hash: String): ProjectState = when {
        approvedProjects(context)[dir] == hash -> ProjectState.APPROVED
        readMap(context, KEY_DECLINED)[dir] == hash -> ProjectState.DECLINED
        else -> ProjectState.PENDING
    }

    /** The user read this exact text and allows it to run for [dir]. */
    fun approveProject(context: Context, dir: String, hash: String) {
        writeMap(context, KEY_APPROVED, approvedProjects(context) + (dir to hash))
        writeMap(context, KEY_DECLINED, readMap(context, KEY_DECLINED) - dir)
        changed()
    }

    /** The user saw this exact text and does not want it; it is not offered again until it changes. */
    fun declineProject(context: Context, dir: String, hash: String) {
        writeMap(context, KEY_APPROVED, approvedProjects(context) - dir)
        writeMap(context, KEY_DECLINED, readMap(context, KEY_DECLINED) + (dir to hash))
        changed()
    }

    fun revokeProject(context: Context, dir: String) {
        writeMap(context, KEY_APPROVED, approvedProjects(context) - dir)
        writeMap(context, KEY_DECLINED, readMap(context, KEY_DECLINED) - dir)
        changed()
    }

    // ------------------------------------------------------------- loading

    private fun readCapped(file: File): String? = try {
        if (!file.isFile || file.length() > HookConfig.MAX_FILE_CHARS * 4L) null else file.readText(Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    /** Every `*.json` in the app's private hooks directory, by file name. */
    fun userSources(context: Context): List<Source> = try {
        val disabled = disabledFiles(context)
        val files = userDir(context).listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedBy { it.name }?.take(MAX_USER_FILES) ?: emptyList()
        files.mapNotNull { file ->
            val text = readCapped(file) ?: return@mapNotNull null
            Source(
                kind = Kind.USER,
                key = file.name,
                label = HookConfig.sourceOf(text),
                specs = HookConfig.parse(text),
                active = file.name !in disabled,
                hash = HookConfig.contentHash(text),
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** The raw text of the conversation's project hook file with its directory, or null when there is none. */
    fun projectFile(context: Context, fsSessionId: String): Pair<String, String>? = try {
        val dir = if (fsSessionId.isEmpty()) null else SessionProject.get(context, fsSessionId)
        if (dir == null) {
            null
        } else {
            val host = PRootKernel.resolveSessionHostPath(fsSessionId, dir.trimEnd('/') + "/" + PROJECT_FILE, context)
            val text = if (host == null) null else readCapped(host)
            if (text.isNullOrBlank()) null else dir to text
        }
    } catch (_: Exception) {
        null
    }

    /** The project's hook file as a [Source]; active only while its exact text is approved. */
    fun projectSource(context: Context, fsSessionId: String): Source? {
        val (dir, text) = projectFile(context, fsSessionId) ?: return null
        val specs = HookConfig.parse(text)
        if (specs.isEmpty()) return null
        val hash = HookConfig.contentHash(text)
        return Source(
            kind = Kind.PROJECT,
            key = dir,
            label = HookConfig.sourceOf(text),
            specs = specs,
            active = projectState(context, dir, hash) == ProjectState.APPROVED,
            hash = hash,
        )
    }

    private class Cached(val key: String, val at: Long, val specs: List<HookSpec>)

    @Volatile
    private var cache: Cached? = null

    /** The hooks in force for a conversation. Read from disk at most every [CACHE_MS]. */
    fun activeSpecs(context: Context, fsSessionId: String): List<HookSpec> {
        if (!isEnabled(context)) return emptyList()
        val now = System.currentTimeMillis()
        val hit = cache
        if (hit != null && hit.key == fsSessionId && now - hit.at in 0L until CACHE_MS) return hit.specs
        val specs = ArrayList<HookSpec>()
        for (source in userSources(context)) if (source.active) specs.addAll(source.specs)
        projectSource(context, fsSessionId)?.let { if (it.active) specs.addAll(it.specs) }
        cache = Cached(fsSessionId, now, specs)
        return specs
    }

    // ------------------------------------------------------------- running

    /** True when hooks may run at all for this caller. Cheap; call before building a payload. */
    fun mayRun(context: Context, fsSessionId: String, isSubAgent: Boolean): Boolean {
        if (isSubAgent || fsSessionId.isEmpty()) return false
        if (!isEnabled(context)) return false
        if (PlanMode.isOn(context, fsSessionId)) return false
        return true
    }

    /** The hooks that would fire; empty in the normal case (no hook files). */
    fun matching(context: Context, fsSessionId: String, isSubAgent: Boolean, event: String, toolName: String?): List<HookSpec> {
        if (!mayRun(context, fsSessionId, isSubAgent)) return emptyList()
        return HookConfig.select(activeSpecs(context, fsSessionId), event, toolName)
    }

    /** The script handed to the shell: environment, working directory, then the user's command. Pure. */
    fun script(spec: HookSpec, toolName: String?, dir: String, inputPath: String): String = buildString {
        append("export MINIS_HOOK_EVENT=").append(SessionProject.shellQuote(spec.event)).append('\n')
        append("export MINIS_HOOK_TOOL=").append(SessionProject.shellQuote(toolName ?: "")).append('\n')
        append("export MINIS_HOOK_INPUT=").append(SessionProject.shellQuote(inputPath)).append('\n')
        append("export MINIS_PROJECT_DIR=").append(SessionProject.shellQuote(dir)).append('\n')
        append("cd ").append(SessionProject.shellQuote(dir)).append(" 2>/dev/null || cd /root\n")
        append(spec.command)
    }

    /**
     * Runs [specs] one after another for [event] and returns what each did.
     * [payload] is written to a file the command can read (its path is in
     * `MINIS_HOOK_INPUT`) and deleted afterwards. A hook that could not be
     * started, or that the user stopped, is left out of the result. Output is
     * masked like any command output before it is returned.
     */
    suspend fun run(
        context: Context,
        sessionId: String,
        fsSessionId: String,
        specs: List<HookSpec>,
        toolName: String?,
        payload: JSONObject,
        stopAtFirstFailure: Boolean,
    ): List<Outcome> {
        if (specs.isEmpty()) return emptyList()
        val dir = SessionProject.get(context, fsSessionId) ?: SessionProject.DEFAULT_DIR
        val hostDir = File(context.applicationContext.filesDir, "minis-sessions/$fsSessionId/offloads/hooks")
        val name = "input-" + System.nanoTime() + ".json"
        val hostFile = File(hostDir, name)
        val guestPath = "/var/minis/offloads/hooks/$name"
        val wrote = try {
            hostDir.mkdirs()
            hostFile.writeText(payload.toString())
            true
        } catch (_: Exception) {
            false
        }
        val out = ArrayList<Outcome>()
        try {
            if (specs.size > MAX_PER_EVENT) {
                AppLogger.info(TAG, "[hooks] ${specs.size} hooks match ${specs[0].event}; running the first $MAX_PER_EVENT")
            }
            for (spec in specs.take(MAX_PER_EVENT)) {
                val result = ExecutionCoordinator.execute(
                    sessionId = sessionId,
                    command = script(spec, toolName, dir, if (wrote) guestPath else ""),
                    timeout = spec.timeoutSeconds * 1000L,
                    fsSessionId = fsSessionId,
                )
                val timedOut = result.exitCode == 124
                val cancelled = result.output.startsWith("[Cancelled]")
                AppLogger.info(
                    TAG,
                    "[hooks] ${spec.event} tool=${toolName ?: "-"} exit=${result.exitCode} timedOut=$timedOut " +
                        "cancelled=$cancelled ms=${result.durationMs} outChars=${result.output.length}",
                )
                // Not started (negative status) or stopped by the user: not a verdict.
                if (cancelled || result.exitCode < 0) continue
                val masked = HarnessOutput.forModel(context, result.output)
                out.add(Outcome(spec, result.exitCode, timedOut, masked))
                if (stopAtFirstFailure && result.exitCode != 0 && !timedOut) break
            }
        } finally {
            try {
                hostFile.delete()
            } catch (_: Exception) {
            }
        }
        return out
    }
}
