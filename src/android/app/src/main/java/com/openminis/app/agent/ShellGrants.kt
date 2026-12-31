package com.openminis.app.agent

import android.content.Context
import org.json.JSONArray

/**
 * [T-coding-m13-grants] "Always allow this command in this project".
 *
 * With "Ask before any command that changes things" switched on, every build,
 * test run and `git add` stops for a tap. A grant is a command prefix (one or
 * two words, such as `./gradlew test` or `git add`) the user chose to stop
 * being asked about, for one project directory.
 *
 * Guardrails, all enforced here and again every time a command is matched:
 *  - a grant never covers a command [CommandRisk] calls DANGEROUS — those are
 *    classified first and always ask;
 *  - a command with redirection, command substitution, a backtick or a
 *    here-document is never covered, and neither is one that sets variables or
 *    goes through sudo / env in front of the command;
 *  - every part of a chained command (`a && b | c`) must be read-only or
 *    covered on its own;
 *  - shells, script interpreters, download and remote tools, and commands that
 *    delete, move or change permissions cannot be granted at all; tools with
 *    sub-commands (git, npm, gradle …) are granted per sub-command, never whole;
 *  - a grant belongs to one project directory. A conversation without a
 *    project is never offered one.
 * A stored grant that the rules no longer accept is ignored, so editing the
 * preferences file cannot widen what is allowed.
 *
 * Revoke: Settings › Agent Tools › Remembered shell approvals.
 */
object ShellGrants {
    const val PREFS = "shell_grants"
    const val MAX_PER_PROJECT = 50

    /** Never grantable, whatever follows. */
    private val NEVER: Set<String> = setOf(
        // shells and things that run text as code
        "sh", "bash", "ash", "zsh", "dash", "fish", "eval", "exec", "source", ".", "busybox",
        "python", "python2", "python3", "node", "nodejs", "deno", "perl", "ruby", "php", "lua", "tclsh",
        "npx", "bunx", "pipx", "uvx",
        // wrappers that run another command
        "sudo", "su", "doas", "env", "xargs", "nohup", "time", "timeout", "nice", "watch", "find", "parallel",
        // deleting, moving, permissions, raw writes
        "rm", "rmdir", "mv", "cp", "dd", "shred", "truncate", "chmod", "chown", "chgrp", "ln", "tee", "sed", "awk",
        "install", "mkfs", "mount", "umount",
        // network and remote
        "curl", "wget", "ssh", "scp", "sftp", "rsync", "nc", "ncat", "netcat", "telnet", "ftp",
        // processes
        "kill", "pkill", "killall", "reboot", "shutdown",
    )

    /** Granted per sub-command only: the second word is part of the prefix. */
    private val NEEDS_SUBCOMMAND: Set<String> = setOf(
        "git", "gh", "npm", "pnpm", "yarn", "bun", "cargo", "go", "gradle", "gradlew", "./gradlew",
        "mvn", "mvnw", "./mvnw", "make", "just", "docker", "podman", "kubectl", "pip", "pip3", "uv",
        "apk", "apt", "apt-get", "dotnet", "flutter", "dart", "composer", "bundle", "gem", "rake",
        "poetry", "swift", "zig", "terraform", "helm", "adb",
    )

    /** git sub-commands that are never granted: they publish, discard or rewrite. */
    private val GIT_NEVER: Set<String> = setOf(
        "push", "reset", "clean", "rebase", "filter-branch", "filter-repo", "config", "gc", "prune",
        "checkout", "restore", "stash", "branch", "remote", "submodule", "worktree", "update-ref",
    )

    /** Sub-commands of any tool that run arbitrary code or packages. */
    private val SUB_NEVER: Set<String> = setOf("exec", "dlx", "x", "eval", "shell", "sh", "bash")

    private val HEAD_WORD = Regex("^(\\./)?[A-Za-z0-9][A-Za-z0-9._+-]*$")
    private val SUB_WORD = Regex("^[A-Za-z][A-Za-z0-9:_.-]*$")

    // ------------------------------------------------------------------ pure

    /** True when [command] uses shell features a prefix cannot vouch for. */
    internal fun hasUnmatchableSyntax(command: String): Boolean =
        command.contains('>') || command.contains('<') || command.contains('`') || command.contains("$(") ||
            command.contains("\${") || command.contains('\u0000')

    /** Tools whose `run` takes a script name that is part of the grant. */
    private val RUN_TOOLS: Set<String> = setOf("npm", "pnpm", "yarn", "bun")

    /** A stored or proposed grant, as words; null when the rules do not accept it. */
    internal fun grantWords(grant: String): List<String>? {
        val words = grant.trim().split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 3) return null
        val head = words[0]
        if (!HEAD_WORD.matches(head)) return null
        val name = head.removePrefix("./")
        if (head in NEVER || name in NEVER) return null
        if (name.startsWith("mkfs")) return null
        // [audit-p0a] A grant never covers a network command, so a network
        // prefix is not grantable at all: `npm install`, `gh api`,
        // `terraform destroy`, `docker pull` ask every time.
        if (PermissionRules.isNetworkCommand(words.joinToString(" "))) return null
        val needsSub = head in NEEDS_SUBCOMMAND || name in NEEDS_SUBCOMMAND
        if (needsSub) {
            // [audit-p0a] `npm run` alone would widen to every script,
            // `npm run deploy` included: the script name is part of the
            // grant, and a bare `npm run` grant is refused.
            if (name in RUN_TOOLS && words.getOrNull(1) == "run") {
                if (words.size != 3) return null
                val script = words[2]
                if (!SUB_WORD.matches(script)) return null
                return words
            }
            if (words.size != 2) return null
            val sub = words[1]
            if (!SUB_WORD.matches(sub) || sub in SUB_NEVER) return null
            if (name == "git" && sub in GIT_NEVER) return null
            return words
        }
        // A plain command is granted by its name alone.
        return if (words.size == 1) words else null
    }

    fun isGrantable(grant: String): Boolean = grantWords(grant) != null

    /** The grant that would cover one command segment, or null when it cannot have one. */
    internal fun prefixForSegment(words: List<String>): String? {
        if (words.isEmpty()) return null
        val head = words[0]
        val name = head.removePrefix("./")
        val candidate = if (head in NEEDS_SUBCOMMAND || name in NEEDS_SUBCOMMAND) {
            if (words.size < 2) return null
            if (name in RUN_TOOLS && words[1] == "run") {
                // The script name is part of the prefix (see grantWords).
                if (words.size < 3) return null
                head + " run " + words[2]
            } else {
                head + " " + words[1]
            }
        } else {
            head
        }
        return if (grantWords(candidate) != null) candidate else null
    }

    private fun quoteWord(word: String): String = "'" + word.replace("'", "'\\''") + "'"

    /**
     * [audit-p0a] True when a segment changes directory out of the project
     * tree a grant/category belongs to: an absolute path, `~`, `..`, or a
     * bare `cd` (home). A relative sub-directory stays inside.
     */
    internal fun segmentEscapesProject(words: List<String>): Boolean {
        val unwrapped = CommandRisk.unwrap(words)?.words ?: return true
        if (unwrapped.isEmpty()) return false
        val head = unwrapped[0].substringAfterLast('/')
        if (head != "cd" && head != "pushd") return false
        val target = unwrapped.drop(1).firstOrNull { !it.startsWith("-") } ?: return true
        return target.startsWith("/") || target.startsWith("~") ||
            target.split('/').contains("..") || target == "-"
    }

    private fun segmentIsReadOnly(words: List<String>): Boolean {
        if (segmentEscapesProject(words)) return false
        return CommandRisk.classify(words.joinToString(" ") { quoteWord(it) }).level ==
            CommandRisk.Level.READ_ONLY
    }

    /**
     * [audit-p0a] Task runners take more work as extra positional words:
     * a `./gradlew test` grant must not cover `./gradlew test publish`,
     * nor `make build` cover `make build deploy`. True when [words] names
     * work beyond the granted prefix. Flags and their known values are not
     * work; an unknown flag's following bare word is treated as work
     * (conservative: the user is asked).
     */
    private val TASK_RUNNERS: Set<String> = setOf(
        "gradlew", "gradle", "mvn", "mvnw", "make", "just",
    )
    private val TASK_VALUE_FLAGS: Set<String> = setOf(
        "--tests", "--test", "-x", "--exclude-task", "-p", "--project-dir",
        "-P", "-D", "-pl", "--projects", "-j", "--jobs", "-C", "-f",
        "--working-directory", "--justfile", "--file",
    )

    private fun namesExtraWork(words: List<String>, grant: List<String>): Boolean {
        val name = words[0].removePrefix("./").substringAfterLast('/')
        if (name !in TASK_RUNNERS) return false
        var i = grant.size
        while (i < words.size) {
            val a = words[i]
            when {
                a == "--" -> return i + 1 < words.size
                a in TASK_VALUE_FLAGS -> i += 2
                a.contains('=') -> i++
                a.startsWith("-") && a.length > 1 -> i++
                else -> return true
            }
        }
        return false
    }

    private fun segmentMatches(words: List<String>, grants: List<List<String>>): Boolean {
        for (grant in grants) {
            if (words.size < grant.size) continue
            var same = true
            for (i in grant.indices) {
                if (words[i] != grant[i]) {
                    same = false
                    break
                }
            }
            if (same && !namesExtraWork(words, grant)) return true
        }
        return false
    }

    /**
     * True when [command] may run without asking because of [grants].
     * Never true for a DANGEROUS command, whatever the grants say.
     */
    fun isCovered(command: String, grants: Collection<String>): Boolean {
        if (grants.isEmpty()) return false
        if (hasUnmatchableSyntax(command)) return false
        if (CommandRisk.classify(command).level == CommandRisk.Level.DANGEROUS) return false
        // [audit-p0a] Network commands ask every time; no grant covers one,
        // however the grant was stored.
        if (PermissionRules.isNetworkCommand(command)) return false
        val valid = grants.mapNotNull { grantWords(it) }
        if (valid.isEmpty()) return false
        val segments = CommandRisk.splitSegments(command)
        if (segments.isEmpty()) return false
        var usedGrant = false
        for (segment in segments) {
            if (segmentMatches(segment, valid)) {
                usedGrant = true
            } else if (!segmentIsReadOnly(segment)) {
                return false
            }
        }
        return usedGrant
    }

    /**
     * The grant to offer in the approval dialog for [command], or null when
     * none should be offered: a DANGEROUS command, unmatchable syntax, or more
     * than one part that would each need its own grant.
     */
    fun suggest(command: String, grants: Collection<String> = emptyList()): String? {
        if (hasUnmatchableSyntax(command)) return null
        if (CommandRisk.classify(command).level != CommandRisk.Level.NORMAL) return null
        // [audit-p0a] Never offer to remember a network command.
        if (PermissionRules.isNetworkCommand(command)) return null
        val valid = grants.mapNotNull { grantWords(it) }
        var suggestion: String? = null
        for (segment in CommandRisk.splitSegments(command)) {
            if (segmentMatches(segment, valid) || segmentIsReadOnly(segment)) continue
            val prefix = prefixForSegment(segment) ?: return null
            if (suggestion != null && suggestion != prefix) return null
            suggestion = prefix
        }
        return suggestion
    }

    /** Stored form of a grant list: a JSON array of strings. */
    internal fun encode(grants: List<String>): String {
        val array = JSONArray()
        for (g in grants) array.put(g)
        return array.toString()
    }

    internal fun decode(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            val out = ArrayList<String>()
            for (i in 0 until array.length()) {
                val g = array.optString(i, "").trim()
                if (g.isNotEmpty() && isGrantable(g) && g !in out) out.add(g)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** [existing] plus [grant], normalised; unchanged when the grant is not acceptable or the list is full. */
    internal fun withGrant(existing: List<String>, grant: String): List<String> {
        val words = grantWords(grant) ?: return existing
        val normal = words.joinToString(" ")
        if (normal in existing || existing.size >= MAX_PER_PROJECT) return existing
        return existing + normal
    }

    // --------------------------------------------------------------- storage

    private val _version = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Bumped on every change, so the settings list can re-read. */
    val version: kotlinx.coroutines.flow.StateFlow<Int> get() = _version

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(dir: String): String = dir.trim().trimEnd('/').ifEmpty { "/" }

    fun list(context: Context, dir: String): List<String> =
        try {
            decode(prefs(context).getString(key(dir), null))
        } catch (_: Exception) {
            emptyList()
        }

    fun add(context: Context, dir: String, grant: String) {
        try {
            val before = list(context, dir)
            val after = withGrant(before, grant)
            if (after.size == before.size) return
            prefs(context).edit().putString(key(dir), encode(after)).apply()
            _version.value = _version.value + 1
        } catch (_: Exception) {
        }
    }

    fun remove(context: Context, dir: String, grant: String) {
        try {
            val after = list(context, dir).filter { it != grant }
            val editor = prefs(context).edit()
            if (after.isEmpty()) editor.remove(key(dir)) else editor.putString(key(dir), encode(after))
            editor.apply()
            _version.value = _version.value + 1
        } catch (_: Exception) {
        }
    }

    /** Every project with grants, sorted by directory. */
    fun all(context: Context): List<Pair<String, List<String>>> =
        try {
            val out = ArrayList<Pair<String, List<String>>>()
            for ((dir, value) in prefs(context).all) {
                val grants = decode(value as? String)
                if (grants.isNotEmpty()) out.add(dir to grants)
            }
            out.sortedBy { it.first }
        } catch (_: Exception) {
            emptyList()
        }

    /**
     * Drop every grant stored under a key starting with [prefix] (the SSH
     * grant keys are `ssh:<profileId>:<dir>`). Used when a host's endpoint
     * changes or it is deleted: a grant approved for one machine must not
     * silently cover another (audit S-C3/S-T5). Returns how many project
     * keys were removed.
     */
    fun clearForKeyPrefix(context: Context, prefix: String): Int {
        return try {
            val editor = prefs(context).edit()
            var removed = 0
            for (key in prefs(context).all.keys) {
                if (key.startsWith(prefix)) {
                    editor.remove(key)
                    removed++
                }
            }
            if (removed > 0) {
                editor.apply()
                _version.value = _version.value + 1
            }
            removed
        } catch (_: Exception) {
            0
        }
    }

    fun clearAll(context: Context) {
        try {
            prefs(context).edit().clear().apply()
            _version.value = _version.value + 1
        } catch (_: Exception) {
        }
    }
}
