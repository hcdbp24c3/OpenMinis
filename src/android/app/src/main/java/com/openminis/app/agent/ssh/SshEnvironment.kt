package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.agent.SessionProject
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [T-coding-m15-ssh] Where a conversation's tools run: the local sandbox
 * (default) or one saved SSH host.
 *
 * Stored per session in plain prefs `ssh_env`, keyed by the FS session id — the
 * PARENT's id for a sub agent, so a sub agent works where its parent works
 * without being told (same scheme as the project directory and plan mode).
 *
 * A selection that points at a profile which no longer exists reads as
 * "local": the user removed that host, and nothing may run on it.
 */
object SshEnvironment {
    private const val PREFS = "ssh_env"

    /** Paths under this prefix always mean the phone's own storage. */
    const val LOCAL_PREFIX = "/var/minis"

    /** `cwd` value that clears the remote project directory. */
    const val HOME_TOKEN = "~"

    /** Value of the `environment` argument that runs one command locally. */
    const val ARG_ENVIRONMENT = "environment"
    const val ENV_LOCAL = "local"
    const val ENV_REMOTE = "remote"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun envKey(sessionId: String) = "env|$sessionId"
    private fun dirKey(sessionId: String, profileId: String) = "dir|$sessionId|$profileId"

    private val _version = MutableStateFlow(0)

    /** Bumped whenever a selection or a remote directory changes. */
    val version: StateFlow<Int> get() = _version

    private fun bump() {
        _version.value = _version.value + 1
    }

    // --------------------------------------------------------------- storage

    /** The id stored for the session, whether or not that profile still exists. */
    fun selectedId(context: Context, sessionId: String): String? {
        if (sessionId.isEmpty()) return null
        return prefs(context).getString(envKey(sessionId), null)?.takeIf { it.isNotEmpty() }
    }

    /** The host this session runs on, or null for the local sandbox. */
    fun current(context: Context, sessionId: String): SshHostProfile? =
        SshHostStore.profile(context, selectedId(context, sessionId))

    fun isRemote(context: Context, sessionId: String): Boolean = current(context, sessionId) != null

    /** [profileId] null = back to the local sandbox. */
    fun select(context: Context, sessionId: String, profileId: String?) {
        if (sessionId.isEmpty()) return
        val e = prefs(context).edit()
        if (profileId.isNullOrEmpty()) e.remove(envKey(sessionId)) else e.putString(envKey(sessionId), profileId)
        e.apply()
        bump()
    }

    /**
     * A draft conversation gets its real id with its first message; carry the
     * environment chosen on the draft (and that host's directory) over to it.
     */
    fun adopt(context: Context, draftId: String, realId: String) {
        try {
            if (draftId.isEmpty() || realId.isEmpty() || draftId == realId) return
            val p = prefs(context)
            val id = p.getString(envKey(draftId), null)?.takeIf { it.isNotEmpty() } ?: return
            val e = p.edit().remove(envKey(draftId)).putString(envKey(realId), id)
            p.getString(dirKey(draftId, id), null)?.let {
                e.remove(dirKey(draftId, id)).putString(dirKey(realId, id), it)
            }
            e.apply()
            toldEnvironment.remove(draftId)
            bump()
        } catch (_: Exception) {
        }
    }

    /** The remote project directory of this session on this host, or null. */
    fun storedDir(context: Context, sessionId: String, profileId: String): String? =
        prefs(context).getString(dirKey(sessionId, profileId), null)?.takeIf { it.isNotEmpty() }

    fun setDir(context: Context, sessionId: String, profileId: String, dir: String?) {
        val e = prefs(context).edit()
        if (dir.isNullOrEmpty()) e.remove(dirKey(sessionId, profileId)) else e.putString(dirKey(sessionId, profileId), dir)
        e.apply()
        bump()
    }

    /**
     * Cascade of a host delete: every conversation selected onto [profileId]
     * goes back to the local sandbox, and every remembered remote directory
     * for it is dropped. Keys are `env|<session>` and `dir|<session>|<id>`.
     */
    fun forgetProfile(context: Context, profileId: String) {
        try {
            val p = prefs(context)
            val e = p.edit()
            var changed = false
            for ((key, value) in p.all) {
                val drop = (key.startsWith("env|") && value == profileId) ||
                    (key.startsWith("dir|") && key.endsWith("|" + profileId))
                if (drop) {
                    e.remove(key)
                    changed = true
                }
            }
            if (changed) {
                e.apply()
                bump()
            }
        } catch (_: Exception) {
        }
    }

    /** Where commands start: the session's remote project, else the profile's directory, else null (remote home). */
    fun effectiveDir(context: Context, sessionId: String, profile: SshHostProfile): String? =
        effectiveDir(storedDir(context, sessionId, profile.id), profile)

    // ------------------------------------------------------------------ pure

    fun effectiveDir(stored: String?, profile: SshHostProfile): String? =
        stored?.takeIf { it.isNotEmpty() } ?: profile.defaultDir.takeIf { it.isNotEmpty() }

    /** True when [path] names the phone's own storage even in a remote conversation. */
    fun isLocalPath(path: String): Boolean {
        val p = path.trim()
        return p == LOCAL_PREFIX || p.startsWith("$LOCAL_PREFIX/")
    }

    /**
     * What a `cwd` argument means on a remote host.
     *
     * @property dir where this call runs (null = remote home).
     * @property remember the directory to store after the command ran without a
     *   `cd` failure; null = store nothing.
     * @property clear true when the stored directory is to be dropped.
     */
    data class CwdResolution(
        val dir: String?,
        val remember: String? = null,
        val clear: Boolean = false,
        val error: String? = null,
    )

    fun resolveCwd(cwdArg: String?, stored: String?, profile: SshHostProfile): CwdResolution {
        val requested = SessionProject.normalize(cwdArg)
            ?: return CwdResolution(dir = effectiveDir(stored, profile))
        if (requested == HOME_TOKEN) {
            return CwdResolution(dir = profile.defaultDir.takeIf { it.isNotEmpty() }, clear = true)
        }
        if (isLocalPath(requested)) {
            return CwdResolution(
                dir = null,
                error = "Error: $requested is a path on this phone, but this conversation runs on the SSH host \"${SshHostResolver.displayName(profile)}\". " +
                    "To run a command in the local sandbox pass \"$ARG_ENVIRONMENT\": \"$ENV_LOCAL\" as well.",
            )
        }
        SessionProject.validationError(requested)?.let {
            return CwdResolution(dir = null, error = it.replace("absolute Linux path", "absolute path on the host"))
        }
        return CwdResolution(dir = requested, remember = requested)
    }

    /**
     * The key under which always-allow prefixes are stored for a remote
     * directory. It can never equal a local project directory (those start with
     * `/`), so a grant given for the sandbox never covers a remote host, a grant
     * for one host never covers another, and vice versa.
     */
    fun grantKey(profileId: String, dir: String?): String = "ssh:$profileId:" + (dir?.takeIf { it.isNotEmpty() } ?: "~")

    /** What the approval dialog shows as the place a command runs. */
    fun approvalPlace(profile: SshHostProfile, dir: String?): String =
        "SSH host \"${SshHostResolver.displayName(profile)}\" · " + (dir?.takeIf { it.isNotEmpty() } ?: "home directory")

    /**
     * The runtime-context block of a remote conversation. Label and user only:
     * no address, no port, no key name. It replaces the local project block, so
     * the model is never told about two working directories at once.
     */
    fun promptFragment(profile: SshHostProfile, dir: String?, hasProject: Boolean): String = buildString {
        append("- Environment: REMOTE. This conversation runs on the SSH host \"").append(SshHostResolver.displayName(profile))
        append("\" as user ").append(profile.user).append(", not on this phone. ")
        append("shell_execute, file_read, file_write, file_edit, file_undo, grep and glob act on that host.\n")
        append("- Remote working directory: ").append(dir?.takeIf { it.isNotEmpty() } ?: "the remote home directory")
        append(" — shell_execute starts here by default. Pass `cwd` (an absolute path on the host) to run one command elsewhere ")
        append("and make that the working directory; `cwd: \"").append(HOME_TOKEN).append("\"` resets it.\n")
        append("- Still LOCAL (this phone): every path under ").append(LOCAL_PREFIX)
        append("/ (attachments, skills, memory, offloaded context) with the file tools, and the minis-* / android-* commands, ")
        append("apk and skill scripts. To run a command in the local sandbox pass \"").append(ARG_ENVIRONMENT)
        append("\": \"").append(ENV_LOCAL).append("\" to shell_execute; without it shell_execute runs on the host.\n")
        append("- Long work on a host: ssh_job_start runs it detached on the host (it survives disconnects); ")
        append("poll with ssh_job_status and ssh_job_logs. ssh_hosts lists the saved hosts, ssh_exec runs a short ")
        append("command on a named host without switching this conversation. shell_job itself stays local-only.\n")
        append("- Not available on the host: turn_changes and the Review/Git panels (use git through shell_execute), read_image.\n")
        append("- Each remote command is a fresh, non-interactive SSH session: nothing can be typed into it ")
        append("(sudo must not need a password), and no shell state survives between calls. ")
        append("If a call reports an SSH failure, tell the user instead of retrying in a loop.")
        if (hasProject) {
            append("\n\n").append(SessionProject.CODING_GUIDANCE)
        }
    }

    /** The block for [sessionId], or null when it runs locally. Also notes what the model was told. */
    fun promptFragmentFor(context: Context, sessionId: String): String? {
        val profile = current(context, sessionId)
        toldEnvironment[sessionId] = profile?.id ?: ENV_LOCAL
        if (profile == null) return null
        val stored = storedDir(context, sessionId, profile.id)
        return promptFragment(profile, effectiveDir(stored, profile), hasProject = stored != null)
    }

    // ------------------------------------------------------- switch notice

    /**
     * What the model was last told about each session's environment (profile id
     * or "local"), noted each time the prompt is built. In memory only.
     */
    private val toldEnvironment = ConcurrentHashMap<String, String>()

    /** Pure core of [switchNotice]. [told] / [now] are a profile id or "local". */
    fun switchMessage(told: String?, now: String, nowLabel: String?): String? {
        if (told == null || told == now) return null
        val where = if (now == ENV_LOCAL) "the local sandbox on this phone" else "the SSH host \"${nowLabel.orEmpty()}\""
        return "Error: this call was NOT run. The user switched this conversation's environment while you were working: " +
            "tools now run on $where. Check that the call still makes sense there (paths and tools differ), then issue it again."
    }

    /**
     * Non-null exactly once after the user switched the environment in the
     * middle of a turn: the model wrote the call believing it would run
     * somewhere else, so it is handed back instead of being run in the wrong
     * place. The next call goes through.
     */
    fun switchNotice(context: Context, sessionId: String): String? {
        val told = toldEnvironment[sessionId] ?: return null
        val profile = current(context, sessionId)
        val now = profile?.id ?: ENV_LOCAL
        val message = switchMessage(told, now, profile?.let { SshHostResolver.displayName(it) }) ?: return null
        toldEnvironment[sessionId] = now
        return message
    }
}
