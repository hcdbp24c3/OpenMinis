package com.openminis.app.agent

/**
 * [T-coding-m2-approval] Sorts a shell command into one of three buckets so the
 * approval gate can decide whether to stop and ask.
 *
 * Pure string work, no Android types — unit-tested on the JVM.
 *
 * This is a tripwire, not a sandbox. It reads the command the way a careful
 * person would skim it: it does not expand variables, follow scripts or resolve
 * aliases, so a determined command can slip past. Its job is to catch the
 * mistakes a model actually makes (a recursive delete aimed at the wrong place,
 * a forced push, a piped installer) and to keep plainly harmless commands from
 * nagging.
 *
 * Deliberately NOT built on ShellTimeoutPolicy.quickPrefixes: that list answers
 * "is this fast", and contains rm / mv / cp / chmod.
 */
object CommandRisk {

    enum class Level { READ_ONLY, NORMAL, DANGEROUS }

    data class Verdict(val level: Level, val reason: String? = null)

    private val READ_ONLY_COMMANDS = setOf(
        "ls", "cat", "head", "tail", "rg", "grep", "egrep", "fgrep", "pwd", "wc",
        "stat", "file", "which", "whoami", "id", "uname", "date", "env",
        "printenv", "du", "df", "tree", "sort", "uniq", "cut", "tr", "nl",
        "basename", "dirname", "realpath", "readlink", "true", "false", "test",
        "[", "cd", "echo", "printf", "diff", "cmp", "md5sum", "sha1sum",
        "sha256sum", "hexdump", "xxd", "strings", "ps", "free", "uptime",
        "type", "command", "less", "more",
    )

    private val READ_ONLY_GIT = setOf(
        "status", "diff", "log", "show", "blame", "rev-parse", "ls-files",
        "ls-tree", "describe", "shortlog", "grep", "cat-file", "reflog",
        "version", "--version", "help",
    )

    private val PROTECTED_DIRS = setOf(
        "/", "/root", "/home", "/etc", "/usr", "/var", "/bin", "/sbin", "/lib",
        "/opt", "/var/minis", "/var/minis/mounts", "/var/minis/shared",
        "/var/minis/workspace", "/var/minis/skills",
    )

    private const val NO_QUOTE = '\u0000'

    private val SHELLS = setOf("sh", "bash", "ash", "zsh", "dash")

    fun classify(command: String): Verdict {
        val segments = splitSegments(command)
        if (segments.isEmpty()) return Verdict(Level.NORMAL)

        for (segment in segments) {
            dangerReason(segment)?.let { return Verdict(Level.DANGEROUS, it) }
            // [audit-p0a] `sh -c 'rm -rf /'` / `eval …` / `find -exec rm …`:
            // the payload is a command too, judge it as one.
            for (payload in payloadCommands(segment)) {
                val inner = classify(payload)
                if (inner.level == Level.DANGEROUS) return inner
            }
        }
        pipedInstallerReason(command)?.let { return Verdict(Level.DANGEROUS, it) }

        // Redirection and command substitution can write or run anything, so a
        // command that uses either is never called read-only. Process
        // substitution (`<(…)`, `>(…)`) runs a command the same way.
        if (command.contains('>') || command.contains('`') || command.contains("$(") ||
            command.contains("<(") || command.contains(">(")
        ) {
            return Verdict(Level.NORMAL)
        }
        return if (segments.all { isReadOnly(it) }) Verdict(Level.READ_ONLY) else Verdict(Level.NORMAL)
    }

    /**
     * [audit-p0a] Command strings a segment runs indirectly: a shell's `-c`
     * payload, `eval`'s joined arguments, `find -exec/-execdir/-ok`
     * payloads, and command/process substitution in an argument. Empty for
     * an ordinary segment.
     */
    internal fun payloadCommands(rawWords: List<String>): List<String> {
        val words = unwrap(rawWords)?.words ?: return emptyList()
        if (words.isEmpty()) return emptyList()
        val cmd = name(words[0])
        val args = words.drop(1)
        val out = ArrayList<String>()
        // Command/process substitution in an argument runs a command too:
        // `cat <(curl …)`, `X=$(curl …) ls`. Quoted text handed to echo/rg
        // is just text.
        if (cmd !in setOf("echo", "printf", "rg", "grep", "egrep", "fgrep")) {
            for (word in rawWords) {
                for (marker in listOf("$(", "<(", ">(")) {
                    val at = word.indexOf(marker)
                    if (at >= 0) {
                        val inner = word.substring(at + 2).substringBeforeLast(')')
                        if (inner.isNotBlank()) out.add(inner)
                    }
                }
            }
        }
        when {
            cmd in SHELLS || cmd == "fish" -> {
                var i = 0
                while (i < args.size) {
                    val a = args[i]
                    if (a == "-c" || (a.startsWith("-") && !a.startsWith("--") && a.contains('c'))) {
                        args.getOrNull(i + 1)?.let { out.add(it) }
                        break
                    }
                    if (!a.startsWith("-")) break
                    i++
                }
            }
            cmd == "eval" -> if (args.isNotEmpty()) out.add(args.joinToString(" "))
            cmd == "find" -> {
                var i = 0
                while (i < args.size) {
                    if (args[i] in setOf("-exec", "-execdir", "-ok", "-okdir")) {
                        val payload = ArrayList<String>()
                        var j = i + 1
                        while (j < args.size && args[j] != ";" && args[j] != "+") {
                            if (args[j] != "{}") payload.add(args[j])
                            j++
                        }
                        if (payload.isNotEmpty()) {
                            out.add(payload.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" })
                        }
                        i = j
                    }
                    i++
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------- tokenizing

    /**
     * Split on `;`, `&&`, `||`, `|`, `&` and newlines that sit outside quotes,
     * then split each piece into words. Quotes are removed; nothing is expanded.
     */
    internal fun splitSegments(command: String): List<List<String>> {
        val segments = ArrayList<List<String>>()
        var words = ArrayList<String>()
        val word = StringBuilder()
        var hasWord = false
        var quote = NO_QUOTE
        var i = 0

        fun endWord() {
            if (hasWord) words.add(word.toString())
            word.setLength(0)
            hasWord = false
        }

        fun endSegment() {
            endWord()
            if (words.isNotEmpty()) segments.add(words)
            words = ArrayList()
        }

        while (i < command.length) {
            val c = command[i]
            if (quote != NO_QUOTE) {
                if (c == quote) {
                    quote = NO_QUOTE
                } else if (c == '\\' && quote == '"' && i + 1 < command.length) {
                    i++
                    word.append(command[i])
                } else {
                    word.append(c)
                }
            } else if (c == '\'' || c == '"') {
                quote = c
                hasWord = true
            } else if (c == '\\' && i + 1 < command.length) {
                i++
                word.append(command[i])
                hasWord = true
            } else if (c == ';' || c == '\n' || c == '|' || c == '&') {
                endSegment()
            } else if (c == ' ' || c == '\t' || c == '\r') {
                endWord()
            } else {
                word.append(c)
                hasWord = true
            }
            i++
        }
        endSegment()
        return segments
    }

    /**
     * [audit-p0a] One segment with leading `VAR=value` assignments and
     * command wrappers (`sudo`, `env`, `timeout 5`, `xargs`, …) peeled off,
     * so the classifiers judge the command that actually runs instead of the
     * wrapper's name. [envNames] are the variables set in front of it;
     * [privileged] is true when sudo/doas is in the chain.
     */
    internal class Unwrapped(
        val words: List<String>,
        val envNames: Set<String>,
        val privileged: Boolean,
        val wrapped: Boolean,
    ) {
        /** A variable in front that changes what the command loads. */
        val dangerousEnv: Boolean get() = envNames.any { it in DANGEROUS_ENV }
    }

    /** Variables that change what a following command loads or where it looks. */
    private val DANGEROUS_ENV = setOf(
        "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "LD_DEBUG", "DYLD_INSERT_LIBRARIES",
        "DYLD_LIBRARY_PATH", "DYLD_FALLBACK_LIBRARY_PATH", "PATH", "IFS", "HOME",
        "BASH_ENV", "ENV", "ZDOTDIR", "NODE_OPTIONS", "PYTHONSTARTUP", "PYTHONPATH",
        "RUBYOPT", "PERL5OPT", "GIT_DIR", "GIT_WORK_TREE", "GIT_CONFIG", "GIT_CONFIG_GLOBAL",
        "GIT_CONFIG_SYSTEM", "GIT_EXEC_PATH", "GIT_TEMPLATE_DIR", "GIT_SSH", "GIT_SSH_COMMAND",
        "GIT_PAGER", "PAGER", "LESSOPEN", "LESSCLOSE", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS",
        "GRADLE_OPTS", "MAVEN_OPTS", "NPM_CONFIG_PREFIX", "CARGO_HOME", "RUSTC_WRAPPER",
    )

    internal fun isAssignment(word: String): Boolean {
        val eq = word.indexOf('=')
        return eq > 0 && word[0] != '-' &&
            word.substring(0, eq).all { it.isLetterOrDigit() || it == '_' } &&
            !word[0].isDigit()
    }

    /**
     * Peel assignments and known wrappers. Null when a wrapper is present but
     * its inner command cannot be located (e.g. `sudo -i`, `env` with an
     * unknown flag): the caller must not vouch for such a segment.
     */
    internal fun unwrap(rawWords: List<String>): Unwrapped? {
        var words = rawWords
        val envNames = HashSet<String>()
        var privileged = false
        var wrapped = false
        var guard = 0
        while (words.isNotEmpty() && guard++ < 16) {
            val head = name(words[0])
            val args = words.drop(1)
            when {
                isAssignment(words[0]) -> {
                    envNames.add(words[0].substringBefore('='))
                    words = args
                }
                head == "sudo" || head == "doas" -> {
                    privileged = true
                    wrapped = true
                    words = skipWrapperFlags(
                        args,
                        valueFlags = setOf("-u", "-g", "-h", "-p", "-C", "-T", "-t", "-D", "-R", "--user", "--group", "--host", "--prompt", "--chdir"),
                        boolFlags = setOf("-n", "-E", "-H", "-S", "-b", "-k", "-K", "-v", "-l", "-A", "-B", "-e", "-P", "-a", "--non-interactive", "--preserve-env", "--set-home", "--stdin", "--background", "--askpass"),
                    ) ?: return null
                    // `sudo -i/-s` (or bare sudo) opens a shell: no inner command to judge.
                    if (words.isEmpty()) return null
                }
                head == "env" -> {
                    wrapped = true
                    var i = 0
                    var ok = true
                    while (i < args.size) {
                        val a = args[i]
                        when {
                            a == "--" -> { i++; break }
                            a == "-i" || a == "-" || a == "-0" || a == "--ignore-environment" || a == "--null" -> i++
                            a == "-u" || a == "--unset" || a == "-C" || a == "--chdir" -> i += 2
                            a.startsWith("--unset=") || a.startsWith("--chdir=") -> i++
                            a.startsWith("-u") && a.length > 2 -> i++
                            isAssignment(a) -> { envNames.add(a.substringBefore('=')); i++ }
                            a.startsWith("-") -> { ok = false; break }
                            else -> break
                        }
                    }
                    if (!ok) return null
                    // Bare `env` (or only assignments) prints the environment.
                    words = if (i >= args.size) listOf(words[0]) else args.subList(i, args.size)
                    if (words.size == 1 && name(words[0]) == "env") break
                }
                head == "nohup" || head == "setsid" -> {
                    wrapped = true
                    words = skipWrapperFlags(args, emptySet(), setOf("-c", "-w", "--ctty", "--wait")) ?: return null
                    if (words.isEmpty()) return null
                }
                head == "time" -> {
                    wrapped = true
                    words = skipWrapperFlags(args, setOf("-o", "-f", "--output", "--format"), setOf("-p", "-v", "-a", "--verbose", "--append", "--portability")) ?: return null
                    if (words.isEmpty()) return null
                }
                head == "nice" -> {
                    wrapped = true
                    var rest = skipWrapperFlags(args, setOf("-n", "--adjustment"), emptySet()) ?: return null
                    if (rest.isNotEmpty() && Regex("^-[0-9]+$").matches(rest[0])) rest = rest.drop(1)
                    words = rest
                    if (words.isEmpty()) return null
                }
                head == "timeout" -> {
                    wrapped = true
                    val rest = skipWrapperFlags(
                        args,
                        valueFlags = setOf("-k", "-s", "--kill-after", "--signal"),
                        boolFlags = setOf("--foreground", "--preserve-status", "-v", "--verbose"),
                    ) ?: return null
                    // First positional is the duration, the rest is the command.
                    if (rest.size < 2) return null
                    words = rest.drop(1)
                }
                head == "stdbuf" -> {
                    wrapped = true
                    words = skipWrapperFlags(args, setOf("-i", "-o", "-e", "--input", "--output", "--error"), emptySet()) ?: return null
                    if (words.isEmpty()) return null
                }
                head == "ionice" -> {
                    wrapped = true
                    words = skipWrapperFlags(args, setOf("-c", "-n", "-p", "-P", "-u", "--class", "--classdata"), setOf("-t", "--ignore")) ?: return null
                    if (words.isEmpty()) return null
                }
                head == "taskset" -> {
                    wrapped = true
                    val rest = skipWrapperFlags(args, setOf("-c", "-p", "--cpu-list", "--pid"), setOf("-a", "-v", "--all-tasks", "--verbose")) ?: return null
                    // `taskset -c 0 cmd` (mask consumed as flag value) or `taskset MASK cmd`.
                    words = when {
                        rest.isEmpty() -> return null
                        args.any { it == "-c" || it.startsWith("--cpu-list") } -> rest
                        rest.size >= 2 -> rest.drop(1)
                        else -> return null
                    }
                }
                head == "flock" -> {
                    wrapped = true
                    var i = 0
                    var payload: String? = null
                    while (i < args.size) {
                        val a = args[i]
                        when {
                            a == "-c" || a == "--command" -> { payload = args.getOrNull(i + 1); i += 2 }
                            a == "-w" || a == "--timeout" || a == "-E" || a == "--conflict-exit-code" -> i += 2
                            a.startsWith("-") -> i++
                            else -> break
                        }
                    }
                    words = when {
                        payload != null -> splitSegments(payload).firstOrNull() ?: return null
                        i < args.size - 1 -> args.subList(i + 1, args.size)
                        else -> return null
                    }
                }
                head == "command" -> {
                    // `command -v/-V name` only reports; keep it as the head.
                    if (args.any { it == "-v" || it == "-V" }) break
                    wrapped = true
                    words = skipWrapperFlags(args, emptySet(), setOf("-p")) ?: return null
                    if (words.isEmpty()) return null
                }
                head == "exec" -> {
                    wrapped = true
                    words = skipWrapperFlags(args, setOf("-a"), setOf("-c", "-l")) ?: return null
                    if (words.isEmpty()) return null
                }
                head == "xargs" -> {
                    wrapped = true
                    val rest = skipWrapperFlags(
                        args,
                        valueFlags = setOf("-I", "-L", "-n", "-P", "-s", "-d", "-a", "-E", "-e", "--replace", "--max-lines", "--max-args", "--max-procs", "--max-chars", "--delimiter", "--arg-file", "--eof"),
                        boolFlags = setOf("-0", "-r", "-t", "-p", "-x", "--null", "--no-run-if-empty", "--verbose", "--interactive", "--exit", "--open-tty", "-o"),
                    ) ?: return null
                    // No command named: xargs runs echo.
                    words = rest.ifEmpty { listOf("echo") }
                }
                head == "watch" -> {
                    wrapped = true
                    val rest = skipWrapperFlags(
                        args,
                        valueFlags = setOf("-n", "--interval"),
                        boolFlags = setOf("-d", "-t", "-g", "-e", "-b", "-c", "-x", "--differences", "--no-title", "--chgexit", "--errexit", "--beep", "--color", "--exec"),
                    ) ?: return null
                    if (rest.isEmpty()) return null
                    words = rest
                }
                head == "busybox" -> {
                    wrapped = true
                    if (args.isEmpty()) return null
                    words = args
                }
                head == "parallel" -> {
                    wrapped = true
                    val rest = skipWrapperFlags(
                        args,
                        valueFlags = setOf("-j", "--jobs", "-k", "--keep-order", "--tag", "--timeout"),
                        boolFlags = setOf("--bar", "--eta", "--progress", "-v", "--verbose", "--dry-run", "--will-cite", "--no-notice", "-0", "--null"),
                    ) ?: return null
                    if (rest.isEmpty()) return null
                    words = rest
                }
                else -> break
            }
        }
        return Unwrapped(words, envNames, privileged, wrapped)
    }

    /**
     * Drop wrapper flags: [valueFlags] consume the next word (or carry `=v` /
     * an attached value), [boolFlags] stand alone, `--` ends flags. Null on an
     * unknown flag — guessing where the inner command starts is how wrappers
     * smuggle commands past the classifiers.
     */
    private fun skipWrapperFlags(
        args: List<String>,
        valueFlags: Set<String>,
        boolFlags: Set<String>,
    ): List<String>? {
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "--" -> return args.subList(i + 1, args.size)
                !a.startsWith("-") || a == "-" -> return args.subList(i, args.size)
                a in valueFlags -> i += 2
                a in boolFlags -> i++
                a.contains('=') && a.substringBefore('=') in valueFlags -> i++
                // Attached value: `-uuser`, `-n5`, `-k5s`.
                a.length > 2 && a.substring(0, 2) in valueFlags && !a.startsWith("--") -> i++
                // Clustered booleans: `-nE`.
                !a.startsWith("--") && a.length > 2 &&
                    a.substring(1).all { "-$it" in boolFlags } -> i++
                else -> return null
            }
        }
        return emptyList()
    }

    /** Drop leading `VAR=value` assignments and wrappers such as sudo / env. */
    private fun stripPrefix(words: List<String>): List<String> =
        unwrap(words)?.words ?: words

    private fun name(word: String): String = word.substringAfterLast('/')

    private fun hasShortFlag(args: List<String>, flag: Char): Boolean =
        args.any { it.length >= 2 && it[0] == '-' && it[1] != '-' && it.indexOf(flag) > 0 }

    // ---------------------------------------------------------------- danger

    private fun dangerReason(rawWords: List<String>): String? {
        val words = stripPrefix(rawWords)
        if (words.isEmpty()) return null
        val cmd = name(words[0])
        val args = words.drop(1)

        when (cmd) {
            "rm" -> {
                val recursive = hasShortFlag(args, 'r') || hasShortFlag(args, 'R') ||
                    args.contains("--recursive")
                if (recursive) {
                    val target = args.firstOrNull { !it.startsWith("-") && isBroadTarget(it) }
                    if (target != null) return "recursive delete of $target"
                }
            }
            "git" -> gitDangerReason(args)?.let { return it }
            "dd" -> if (args.any { it.startsWith("of=/dev/") }) return "dd writing to a device"
            "chmod", "chown" -> {
                val recursive = hasShortFlag(args, 'R') || args.contains("--recursive")
                val target = args.firstOrNull { !it.startsWith("-") && isBroadTarget(it) }
                if (recursive && target != null) return "recursive $cmd of $target"
            }
            "find" -> if (args.contains("-delete")) return "find -delete"
            "shred", "wipefs" -> return cmd
        }
        if (cmd.startsWith("mkfs")) return cmd
        return null
    }

    private fun gitDangerReason(args: List<String>): String? {
        // Skip `-C dir` / `-c key=value` so the subcommand is found.
        var i = 0
        while (i < args.size && args[i].startsWith("-")) {
            i += if ((args[i] == "-C" || args[i] == "-c") && i + 1 < args.size) 2 else 1
        }
        if (i >= args.size) return null
        val sub = args[i]
        val rest = args.drop(i + 1)
        return when (sub) {
            "push" -> if (rest.any { it == "-f" || it == "--force" || it.startsWith("--force-with-lease") || it == "--mirror" || it == "--delete" || (it.startsWith("+") && it.length > 1) }) {
                "git push that rewrites or deletes remote history"
            } else {
                null
            }
            "reset" -> if (rest.contains("--hard")) "git reset --hard" else null
            "clean" -> if (rest.any { it.startsWith("-") && !it.startsWith("--") && it.contains('f') } && !rest.any { it == "-n" || it == "--dry-run" || (it.startsWith("-") && !it.startsWith("--") && it.contains('n')) }) {
                "git clean (deletes untracked files)"
            } else {
                null
            }
            "checkout", "restore" -> if (rest.contains(".") || rest.contains(":/")) "git $sub that discards local changes" else null
            "stash" -> if (rest.firstOrNull() == "drop" || rest.firstOrNull() == "clear") "git stash ${rest.first()}" else null
            "branch" -> if (rest.contains("-D")) "git branch -D" else null
            "filter-branch", "filter-repo" -> "git $sub"
            else -> null
        }
    }

    /** A delete target wide enough that a typo is expensive. */
    internal fun isBroadTarget(raw: String): Boolean {
        if (raw.isEmpty()) return false
        if (raw == "*" || raw == "." || raw == ".." || raw == "~" || raw == "\$HOME" || raw == "\${HOME}") return true
        var path = raw
        val wildcardAll = path.endsWith("/*")
        if (wildcardAll) path = path.dropLast(2)
        while (path.length > 1 && path.endsWith("/")) path = path.dropLast(1)
        if (path.isEmpty()) return true                       // "/*" or "/"
        if (path == "." || path == ".." || path == "~" || path == "\$HOME" || path == "\${HOME}") return true
        if (path in PROTECTED_DIRS) return true
        // One level under a mount or the shared area is a whole project.
        for (root in listOf("/var/minis/mounts/", "/var/minis/shared/")) {
            if (path.startsWith(root) && !path.substring(root.length).contains('/')) return true
        }
        return false
    }

    private val PIPED_INSTALLER = Regex(
        """\b(curl|wget)\b[^|;&\n]*\|\s*(sudo\s+)?(sh|bash|ash|zsh|dash)\b""",
    )

    private fun pipedInstallerReason(command: String): String? =
        if (PIPED_INSTALLER.containsMatchIn(command)) "download piped straight into a shell" else null

    // -------------------------------------------------------------- read-only

    /** Directories whose binaries a bare read-only name may resolve to. */
    private val TRUSTED_BIN_DIRS = setOf("/bin", "/usr/bin", "/sbin", "/usr/sbin", "/usr/local/bin")

    /**
     * [audit-p0a] Read-only is a property of the whole segment, not its head:
     * `sort in -o out`, `uniq in out`, `rg --pre cmd`, `git log --output=f`,
     * `sudo cat …` and `LD_PRELOAD=… ls` all used to pass on the head alone.
     */
    private fun isReadOnly(rawWords: List<String>): Boolean {
        val unwrapped = unwrap(rawWords) ?: return false
        val words = unwrapped.words
        // An assignment-only segment (`PATH=/tmp && …`) changes the shell
        // the next segment runs in; it is not inspection.
        if (words.isEmpty()) return false
        // sudo/doas reads files the user may not be able to (shadow, keys).
        if (unwrapped.privileged) return false
        val cmd = name(words[0])
        val args = words.drop(1)
        // A path head is some specific binary, not the system tool of that
        // name: `/tmp/evil/ls` is not `ls`. `./ls` likewise.
        if (words[0].contains('/') && words[0].substringBeforeLast('/') !in TRUSTED_BIN_DIRS) {
            return false
        }
        if (cmd != "env" && unwrapped.dangerousEnv) return false
        if (cmd in SHELLS || cmd == "fish" || cmd == "eval") return false
        if (cmd == "git") return isReadOnlyGit(args)
        if (cmd == "find") {
            return args.none {
                it == "-delete" || it == "-exec" || it == "-execdir" || it == "-ok" ||
                    it == "-okdir" || it.startsWith("-fprint") || it == "-fls"
            }
        }
        if (cmd !in READ_ONLY_COMMANDS) return false
        return readOnlyArgsOk(cmd, args)
    }

    /** Per-command argument rules for the read-only list. */
    private fun readOnlyArgsOk(cmd: String, args: List<String>): Boolean {
        fun hasLong(vararg names: String): Boolean =
            args.any { a -> names.any { a == it || a.startsWith("$it=") } }
        fun hasShort(flag: Char): Boolean = hasShortFlag(args, flag)
        fun positionals(valueFlags: Set<String> = emptySet()): List<String> {
            val out = ArrayList<String>()
            var i = 0
            var flagsDone = false
            while (i < args.size) {
                val a = args[i]
                when {
                    flagsDone -> out.add(a)
                    a == "--" -> flagsDone = true
                    a in valueFlags -> i++
                    a.startsWith("-") && a.length > 1 && a != "-" -> Unit
                    else -> out.add(a)
                }
                i++
            }
            return out
        }
        return when (cmd) {
            // sort -o/--output writes; --compress-program runs a command.
            "sort" -> !hasShort('o') && !hasLong("--output", "--compress-program")
            // uniq INPUT OUTPUT overwrites OUTPUT.
            "uniq" -> positionals(setOf("-f", "-s", "-w", "--skip-fields", "--skip-chars", "--check-chars")).size <= 1
            // rg --pre runs a preprocessor per file.
            "rg" -> !hasLong("--pre", "--pre-glob", "--hostname-bin")
            // tree -o writes the listing to a file.
            "tree" -> !hasShort('o')
            // xxd IN OUT writes OUT.
            "xxd" -> positionals(setOf("-c", "-g", "-l", "-o", "-s", "--cols", "--groupsize", "--len", "--seek")).size <= 1
            // date -s / a positional sets the clock.
            "date" -> !hasShort('s') && !hasLong("--set") &&
                positionals(setOf("-d", "-f", "-r", "--date", "--file", "--reference"))
                    .all { it.startsWith("+") }
            // less/more -o logs to a file; the pager itself is inspection.
            "less", "more" -> !hasShort('o') && !hasShort('O')
            // file --compile writes a magic database.
            "file" -> !hasShort('C') && !hasLong("--compile")
            // command -v/-V only reports; `command cmd` was unwrapped above.
            "command" -> args.any { it == "-v" || it == "-V" }
            else -> true
        }
    }

    private fun isReadOnlyGit(args: List<String>): Boolean {
        var i = 0
        while (i < args.size && args[i].startsWith("-")) {
            val a = args[i]
            when {
                a == "--version" || a == "--help" -> return true
                // -c sets config for this run: core.pager / fsmonitor /
                // diff.external turn a "read" into a command. -p/--paginate
                // runs the pager. Neither is inspection.
                a == "-c" || a.startsWith("-c") && a.length > 2 ||
                    a == "-p" || a == "--paginate" || a.startsWith("--config-env") -> return false
                a == "-C" -> i += 2
                a.startsWith("--git-dir") || a.startsWith("--work-tree") ||
                    a.startsWith("--namespace") || a == "--bare" ||
                    a == "--no-pager" || a == "--literal-pathspecs" -> i++
                else -> return false
            }
        }
        if (i >= args.size) return false
        val sub = args[i]
        if (sub !in READ_ONLY_GIT) return false
        val rest = args.drop(i + 1)
        // --output writes the result to a file; --ext-diff/--textconv run
        // external drivers; git grep -O<cmd> opens matches in a command.
        if (rest.any {
                it == "--output" || it.startsWith("--output=") ||
                    it == "--ext-diff" || it == "--textconv" || it == "--filters" ||
                    it == "-O" || (it.startsWith("-O") && it.length > 2 && sub == "grep") ||
                    it.startsWith("--open-files-in-pager")
            }
        ) {
            return false
        }
        // reflog expire/delete rewrite history; bare/show only read.
        if (sub == "reflog") {
            val first = rest.firstOrNull { !it.startsWith("-") }
            if (first != null && first != "show") return false
        }
        return true
    }
}
