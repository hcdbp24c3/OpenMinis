package com.openminis.app.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * [batch2-permissions] Permission presets and remembered safe categories.
 *
 * Presets only ever *reduce* prompts for things the user opted into — except
 * [Preset.FULL_ACCESS], which the user must select deliberately and which skips
 * shell approvals altogether. The three ordinary presets keep "ask before
 * risky commands" on. What differs:
 *  - [Preset.STRICT]: ask before anything that is not read-only.
 *  - [Preset.BALANCED]: ask before risky and network commands; ordinary
 *    local writes run (the historical default, plus the network prompt).
 *  - [Preset.TRUSTED]: ask before anything that is not read-only, except the
 *    safe categories below (build / test / lint), which run without asking.
 *    A project can revoke a category (rule editor), and that revocation wins
 *    over the preset default.
 *  - [Preset.FULL_ACCESS]: an explicit opt-out that skips every shell approval,
 *    including risky, network and vault-env commands. It is never a default:
 *    a fresh install has no stored preset and reads as BALANCED / CUSTOM.
 *    It does not waive the vault's own approval mode: First-use/Strict
 *    still ask in VaultRequestCenter. Never-ask vault mode asks nothing
 *    for shell use either — the Allow-in-shell toggle is that gate — so a
 *    vault_env command is judged on the command alone.
 *
 * Guardrails, enforced in [decide] and [categoryCovers] on every command:
 *  - DANGEROUS commands ([CommandRisk]) are never covered by a category, a
 *    project grant or a session remember;
 *  - a command carrying vault_env bindings always prompts, even read-only,
 *    unless the vault is in Never-ask mode (then the Allow-in-shell
 *    toggle is the gate and the command is judged on its own risk);
 *  - network commands (curl, git push/pull, package installs…) are never
 *    covered by a category and prompt whenever a preset is in force;
 *  - chained commands are covered only when every part is read-only or in an
 *    enabled category, and shell syntax a prefix cannot vouch for
 *    (redirection, substitution) is never covered — same rule as [ShellGrants].
 *
 * "Remember for this session" grants live in memory only and die with the
 * process; project grants and category choices persist per project directory.
 */
object PermissionRules {
    const val PREFS = "permission_rules"
    private const val KEY_PRESET = "preset"
    private const val KEY_PROMPT_NETWORK = "prompt_network"
    private const val KEY_CATEGORIES = "categories_by_project"

    enum class Preset { STRICT, BALANCED, TRUSTED, CUSTOM, FULL_ACCESS }

    enum class Category { BUILD, TEST, LINT, GIT_LOCAL }

    /** Categories [Preset.TRUSTED] enables before any per-project choice. */
    val TRUSTED_DEFAULT_CATEGORIES: Set<Category> = setOf(Category.BUILD, Category.TEST, Category.LINT)

    // ------------------------------------------------------------------ pure

    /** What a preset sets. FULL_ACCESS is the explicit opt-out from approvals. */
    data class PresetSettings(
        val confirmRisky: Boolean,
        val confirmChanges: Boolean,
        val promptNetwork: Boolean,
        val defaultCategories: Set<Category>,
    )

    fun settingsFor(preset: Preset): PresetSettings? = when (preset) {
        Preset.STRICT -> PresetSettings(true, true, true, emptySet())
        Preset.BALANCED -> PresetSettings(true, false, true, emptySet())
        Preset.TRUSTED -> PresetSettings(true, true, true, TRUSTED_DEFAULT_CATEGORIES)
        Preset.CUSTOM -> null
        Preset.FULL_ACCESS -> PresetSettings(false, false, false, TRUSTED_DEFAULT_CATEGORIES)
    }

    /**
     * The preset the current switches amount to. [stored] is the last preset
     * the user applied; manual switch changes that no longer match it read as
     * [Preset.CUSTOM] instead of pretending the preset still holds.
     */
    fun effectivePreset(
        stored: Preset?,
        confirmRisky: Boolean,
        confirmChanges: Boolean,
        promptNetwork: Boolean,
    ): Preset {
        if (stored == null || stored == Preset.CUSTOM) {
            // [audit-p0a] Never applied a preset: the defaults ARE balanced,
            // network prompt included. A stored network-off reads CUSTOM,
            // not BALANCED — the label must not promise a prompt that the
            // switches do not deliver.
            return if (confirmRisky && !confirmChanges && promptNetwork) Preset.BALANCED else Preset.CUSTOM
        }
        val s = settingsFor(stored) ?: return Preset.CUSTOM
        return if (s.confirmRisky == confirmRisky && s.confirmChanges == confirmChanges &&
            s.promptNetwork == promptNetwork
        ) {
            stored
        } else {
            Preset.CUSTOM
        }
    }

    private val NETWORK_HEADS = setOf(
        "curl", "wget", "ssh", "scp", "sftp", "rsync", "nc", "ncat", "netcat",
        "telnet", "ftp", "aria2c", "ping",
        // Package runners fetch what they run.
        "npx", "bunx", "pipx", "uvx",
    )
    private val NETWORK_SUBS: Map<String, Set<String>> = mapOf(
        "git" to setOf("push", "pull", "fetch", "clone", "ls-remote"),
        "npm" to setOf("install", "i", "publish", "update", "exec", "ci"),
        "pnpm" to setOf("install", "i", "publish", "update", "add", "dlx", "fetch"),
        "yarn" to setOf("install", "publish", "add", "upgrade", "dlx"),
        "bun" to setOf("install", "publish", "add", "x", "update"),
        "pip" to setOf("install", "download"),
        "pip3" to setOf("install", "download"),
        "uv" to setOf("sync", "add", "pip", "tool", "lock"),
        "cargo" to setOf("publish", "install", "fetch", "update", "add"),
        "go" to setOf("get", "install", "download"),
        "apt" to setOf("install", "update", "upgrade"),
        "apt-get" to setOf("install", "update", "upgrade"),
        "apk" to setOf("add", "update", "upgrade", "fetch"),
        "gh" to setOf("release", "pr", "issue", "api", "repo", "gist", "search", "run"),
        "docker" to setOf("pull", "push", "build", "buildx", "login"),
        "podman" to setOf("pull", "push", "build", "login"),
        "kubectl" to setOf("apply", "delete", "create", "exec", "port-forward", "cp", "rollout"),
        "terraform" to setOf("apply", "destroy", "init", "plan", "import"),
        "helm" to setOf("install", "upgrade", "uninstall", "repo", "dependency", "pull"),
        "dotnet" to setOf("restore", "publish", "nuget", "tool"),
        "flutter" to setOf("pub", "upgrade"),
        "composer" to setOf("install", "update", "require"),
        "gem" to setOf("install", "update", "push"),
        "bundle" to setOf("install", "update"),
        "poetry" to setOf("install", "update", "add", "publish", "lock"),
    )

    /**
     * Flags that consume the following word, per tool, so the sub-command is
     * found past them: `git -C . push` and `npm --prefix /tmp install` are
     * network commands, not commands named `.` / `/tmp`. [audit-p0a]
     */
    private val SUB_VALUE_FLAGS: Map<String, Set<String>> = mapOf(
        "git" to setOf("-C", "-c", "--git-dir", "--work-tree", "--namespace", "--exec-path", "--super-prefix"),
        "npm" to setOf("--prefix", "--registry", "--cache", "--userconfig", "--globalconfig"),
        "pnpm" to setOf("--prefix", "--registry", "--store-dir", "-C", "--dir"),
        "yarn" to setOf("--cwd", "--registry", "--cache-folder"),
        "bun" to setOf("--cwd"),
        "pip" to setOf("--index-url", "--extra-index-url", "--target", "-t", "--prefix", "--cache-dir", "-r", "--requirement", "-c", "--constraint"),
        "pip3" to setOf("--index-url", "--extra-index-url", "--target", "-t", "--prefix", "--cache-dir", "-r", "--requirement", "-c", "--constraint"),
        "uv" to setOf("--directory", "--project", "--cache-dir", "--python", "-p"),
        "cargo" to setOf("--config", "--manifest-path", "--target-dir", "--color", "-Z"),
        "go" to setOf("-C"),
        "apt" to setOf("-o", "--option", "-c", "--config-file"),
        "apt-get" to setOf("-o", "--option", "-c", "--config-file"),
        "apk" to setOf("--repository", "-X", "--keys-dir", "--cache-dir"),
        "gh" to setOf("-R", "--repo", "--hostname"),
        "docker" to setOf("--context", "-H", "--host", "--config", "--log-level"),
        "podman" to setOf("--connection", "--url", "--log-level"),
        "kubectl" to setOf("--context", "--kubeconfig", "-n", "--namespace", "--server", "--cluster", "--user", "--token", "--as"),
        "terraform" to setOf("-chdir"),
        "helm" to setOf("--kubeconfig", "--kube-context", "-n", "--namespace", "--repository-config", "--registry-config"),
        "dotnet" to setOf("--source", "-s"),
        "composer" to setOf("-d", "--working-dir"),
        "poetry" to setOf("-C", "--directory", "-P", "--project"),
    )

    /** First positional word of [args], skipping flags and their values. */
    internal fun subcommandOf(head: String, args: List<String>): String? {
        val valueFlags = SUB_VALUE_FLAGS[head].orEmpty()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "--" -> return args.getOrNull(i + 1)
                a in valueFlags -> i += 2
                a.contains('=') && a.substringBefore('=') in valueFlags -> i++
                // Attached short-flag value: `-C.` / `-cfoo=bar` / `-Rowner/repo`.
                a.length > 2 && !a.startsWith("--") && a.substring(0, 2) in valueFlags -> i++
                a.startsWith("-") && a.length > 1 -> i++
                // rustup toolchain selector: `cargo +nightly install`.
                head == "cargo" && a.startsWith("+") -> i++
                else -> return a
            }
        }
        return null
    }

    /**
     * True when any part of [command] reaches the network or a remote.
     * Judged on the unwrapped segment ([CommandRisk.unwrap]): assignments
     * and wrappers (`env curl`, `sudo curl`, `FOO=bar curl`, `timeout 5
     * curl`, `xargs curl`) do not hide the command that runs, flag values
     * do not pose as the sub-command, and shell/`find -exec`/substitution
     * payloads are judged recursively. [audit-p0a]
     */
    fun isNetworkCommand(command: String): Boolean {
        for (segment in CommandRisk.splitSegments(command)) {
            if (segment.isEmpty()) continue
            for (payload in CommandRisk.payloadCommands(segment)) {
                if (isNetworkCommand(payload)) return true
            }
            val words = CommandRisk.unwrap(segment)?.words ?: continue
            if (words.isEmpty()) continue
            val head = words[0].substringAfterLast('/')
            if (head in NETWORK_HEADS) return true
            // `python -m pip install …` is pip.
            if ((head.startsWith("python") || head == "py") &&
                words.getOrNull(1) == "-m" && words.getOrNull(2) in setOf("pip", "pip3")
            ) {
                val sub = subcommandOf("pip", words.drop(3))
                if (sub != null && sub in NETWORK_SUBS.getValue("pip")) return true
                continue
            }
            val subs = NETWORK_SUBS[head] ?: continue
            val sub = subcommandOf(head, words.drop(1))?.lowercase()
            if (sub != null && sub in subs) return true
            // `git submodule update` fetches; `git submodule status` does not.
            if (head == "git" && sub == "submodule") {
                val rest = words.drop(1)
                val idx = rest.indexOf("submodule")
                val second = if (idx >= 0) subcommandOf("git", rest.drop(idx + 1)) else null
                if (second in setOf("update", "add", "sync", "foreach")) return true
            }
        }
        return false
    }

    /**
     * [audit-p0a] The safe category one segment belongs to, or null. The
     * WHOLE segment must be of the safe form: every task/goal/target named
     * must belong to the same category (`./gradlew test publish`,
     * `mvn test deploy` are not TEST), no flag may redirect the tool at
     * another project or inject code (`--init-script`, `-C /other`,
     * `--prefix`, `--config`, `-p plugin`), lint must not rewrite
     * (`eslint --fix`, `ruff check --fix`, `cargo fmt`), and the head must
     * be the bare tool or the project's own wrapper — `/tmp/evil/pytest`
     * is not pytest. Anything doubtful returns null and the user is asked.
     */
    internal fun categoryOfSegment(rawWords: List<String>): Category? {
        val unwrapped = CommandRisk.unwrap(rawWords) ?: return null
        if (unwrapped.privileged || unwrapped.wrapped || unwrapped.dangerousEnv) return null
        val words = unwrapped.words
        if (words.isEmpty()) return null
        val head = words[0]
        val name = head.removePrefix("./")
        // Bare tool name, or this project's own ./gradlew / ./mvnw wrapper.
        // `./pytest` is a local script, not pytest; `/tmp/evil/pytest`
        // likewise. No other path heads.
        if (name.contains('/') || head.contains("..")) return null
        if (head.startsWith("./") && name !in setOf("gradlew", "mvnw")) return null
        if (!head.startsWith("./") && name in setOf("gradlew", "mvnw")) return null
        val args = words.drop(1)

        fun hasFlag(vararg names: String): Boolean =
            args.any { a -> names.any { a == it || a.startsWith("$it=") || (it.length == 2 && a.startsWith(it) && a.length > 2 && !a.startsWith("--")) } }

        /** Positional words, skipping flags and the values of [valueFlags]. */
        fun positionals(valueFlags: Set<String> = emptySet()): List<String> {
            val out = ArrayList<String>()
            var i = 0
            while (i < args.size) {
                val a = args[i]
                when {
                    // Words after `--` are the tool's payload (script args,
                    // test-binary args), not more tasks/scripts.
                    a == "--" -> break
                    a in valueFlags -> i++
                    a.contains('=') && a.substringBefore('=') in valueFlags -> Unit
                    a.length > 2 && !a.startsWith("--") && a.substring(0, 2) in valueFlags -> Unit
                    a.startsWith("-") && a.length > 1 -> Unit
                    else -> out.add(a)
                }
                i++
            }
            return out
        }

        /**
         * True when a redirecting flag points outside this project tree:
         * an absolute path (containment cannot be proven here), `~`, or a
         * `..` escape. A relative sub-directory stays inside the tree the
         * category was enabled for.
         */
        fun redirectsElsewhere(vararg names: String): Boolean {
            var i = 0
            while (i < args.size) {
                val a = args[i]
                for (n in names) {
                    val value = when {
                        a == n -> args.getOrNull(i + 1)
                        a.startsWith("$n=") -> a.substringAfter('=')
                        n.length == 2 && a.startsWith(n) && a.length > 2 && !a.startsWith("--") ->
                            a.substring(2)
                        else -> null
                    }
                    if (value != null && value != "." && value != "./" &&
                        (value.startsWith("/") || value.startsWith("~") ||
                            value.split('/').contains(".."))
                    ) {
                        return true
                    }
                }
                i++
            }
            return false
        }

        fun singleCategory(cats: List<Category?>): Category? {
            if (cats.isEmpty() || cats.any { it == null }) return null
            val distinct = cats.toSet()
            return if (distinct.size == 1) distinct.single() else null
        }

        return when (name) {
            "gradlew", "gradle" -> {
                if (hasFlag("--init-script", "-I", "-c", "--settings-file", "--gradle-user-home", "-g")) {
                    return null
                }
                if (redirectsElsewhere("-p", "--project-dir")) return null
                val tasks = positionals(
                    setOf("-x", "--exclude-task", "-p", "--project-dir", "-D", "--tests", "--test"),
                ).map { it.substringAfterLast(':').lowercase() }
                singleCategory(tasks.map { task ->
                    when {
                        task == "test" || task == "check" || task == "connectedcheck" ||
                            Regex("^test[a-z0-9]*unittest$").matches(task) ||
                            Regex("^connected[a-z0-9]*test$").matches(task) -> Category.TEST
                        task == "lint" || Regex("^lint[a-z0-9]*$").matches(task) -> Category.LINT
                        task == "build" || task == "assemble" ||
                            Regex("^assemble[a-z0-9]*$").matches(task) ||
                            Regex("^bundle[a-z0-9]*$").matches(task) ||
                            task == "compilekotlin" || task == "compilejava" -> Category.BUILD
                        else -> null
                    }
                })
            }
            "npm", "pnpm", "yarn", "bun" -> {
                if (redirectsElsewhere("--prefix", "-C", "--dir", "--cwd") ||
                    hasFlag("-g", "--global")
                ) {
                    return null
                }
                if (hasFlag("--config", "--userconfig", "--globalconfig")) return null
                val pos = positionals(setOf("--prefix", "-C", "--dir", "--cwd", "--registry"))
                when (pos.firstOrNull()?.lowercase()) {
                    "test" -> if (pos.size == 1) Category.TEST else null
                    "build" -> if (pos.size == 1) Category.BUILD else null
                    "lint" -> if (pos.size == 1) Category.LINT else null
                    "run" -> {
                        // Exactly one script, of a known-safe name. Args
                        // after `--` go to the script; a config flag among
                        // them can load code, so refuse those.
                        if (pos.size != 2) return null
                        if (args.any { it == "--config" || it.startsWith("--config=") }) return null
                        when (pos[1].lowercase()) {
                            "build" -> Category.BUILD
                            "test" -> Category.TEST
                            "lint", "check", "typecheck" -> Category.LINT
                            else -> null
                        }
                    }
                    else -> null
                }
            }
            "cargo" -> {
                if (hasFlag("--config")) return null
                if (redirectsElsewhere("--manifest-path", "--target-dir")) return null
                val pos = positionals(
                    setOf("--manifest-path", "--target-dir", "--color", "--jobs", "-j", "--features", "-F", "--package", "-p", "--target", "--profile", "--message-format"),
                )
                val sub = pos.firstOrNull()?.lowercase() ?: return null
                if (pos.size > 1 && "--" !in args) return null
                when (sub) {
                    "build", "check" -> Category.BUILD
                    "test" -> Category.TEST
                    // clippy --fix rewrites; fmt rewrites unless --check.
                    "clippy" -> if (hasFlag("--fix", "--allow-dirty", "--allow-staged")) null else Category.LINT
                    "fmt" -> if (hasFlag("--check")) Category.LINT else null
                    else -> null
                }
            }
            "go" -> {
                if (hasFlag("-exec", "-toolexec", "-overlay")) return null
                if (redirectsElsewhere("-C", "-o")) return null
                when (positionals(setOf("-o", "-tags", "-run", "-count", "-timeout", "-ldflags", "-gcflags", "-C"))
                    .firstOrNull()?.lowercase()) {
                    "build" -> Category.BUILD
                    "test" -> Category.TEST
                    "vet" -> Category.LINT
                    else -> null
                }
            }
            "mvn", "mvnw" -> {
                if (hasFlag("-s", "--settings", "-gs", "--global-settings", "-t", "--toolchains")) return null
                if (redirectsElsewhere("-f", "--file")) return null
                val goals = positionals(setOf("-f", "--file", "-P", "-D", "-pl", "--projects"))
                    .map { it.substringAfterLast(':').lowercase() }
                singleCategory(goals.map { goal ->
                    when (goal) {
                        "test", "surefire" -> Category.TEST
                        "compile", "package", "verify", "test-compile" -> Category.BUILD
                        else -> null
                    }
                })
            }
            "make", "just" -> {
                if (redirectsElsewhere("-C", "--working-directory", "-f", "--justfile", "--makefile")) {
                    return null
                }
                if (hasFlag("--command", "--evaluate", "-E")) return null
                val targets = positionals(setOf("-C", "-f", "-j", "--jobs", "--working-directory", "--justfile"))
                if (targets.any { it.contains('=') }) return null
                singleCategory(targets.map { target ->
                    when (target.lowercase()) {
                        "build", "all" -> Category.BUILD
                        "test", "check" -> Category.TEST
                        "lint" -> Category.LINT
                        else -> null
                    }
                })
            }
            "pytest" -> {
                // -p loads a plugin (code); -o/--override-ini and -c point
                // at config that can do the same.
                if (hasFlag("-p", "-o", "--override-ini", "-c", "--config-file", "--rootdir")) null
                else Category.TEST
            }
            "jest", "vitest" -> {
                if (hasFlag("--config", "-c", "--setupFiles", "--setupFilesAfterEnv", "--globalSetup")) null
                else Category.TEST
            }
            "eslint" -> {
                if (hasFlag("--fix", "--config", "-c", "--rulesdir", "--plugin")) null else Category.LINT
            }
            "ruff" -> {
                val sub = positionals().firstOrNull()?.lowercase()
                when {
                    sub == "check" && !hasFlag("--fix", "--fix-only", "--unsafe-fixes", "--config") -> Category.LINT
                    sub == "format" && hasFlag("--check") -> Category.LINT
                    else -> null
                }
            }
            "flake8" -> if (hasFlag("--config", "--isolated")) null else Category.LINT
            "golangci-lint" -> {
                val sub = positionals().firstOrNull()?.lowercase()
                if (sub == "run" && !hasFlag("--fix", "--config", "-c")) Category.LINT else null
            }
            "flutter", "dotnet" -> {
                if (hasFlag("--source", "-s")) return null
                val pos = positionals(setOf("--filter", "--name", "-n", "--configuration", "-c", "--framework", "-f", "--runtime", "-r"))
                val sub = pos.firstOrNull()?.lowercase() ?: return null
                // A project path argument must stay inside this tree.
                if (pos.drop(1).any { it.startsWith("/") || it.split('/').contains("..") }) return null
                when (sub) {
                    "build" -> Category.BUILD
                    "test" -> Category.TEST
                    "analyze" -> Category.LINT
                    else -> null
                }
            }
            "git" -> {
                // -c config / -C elsewhere / --git-dir elsewhere: not this
                // project's local git.
                if (hasFlag("-c", "--config-env")) return null
                if (redirectsElsewhere("-C", "--git-dir", "--work-tree")) return null
                val pos = positionals(setOf("-C", "--git-dir", "--work-tree", "--namespace"))
                when (pos.firstOrNull()?.lowercase()) {
                    "add", "commit" -> Category.GIT_LOCAL
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun segmentIsReadOnly(words: List<String>): Boolean {
        // [audit-p0a] `cd /tmp/other && ./gradlew test`: the category was
        // enabled for this project, and a cd out of the tree spends it
        // elsewhere. A relative sub-directory cd stays inside.
        if (ShellGrants.segmentEscapesProject(words)) return false
        return CommandRisk.classify(words.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" })
            .level == CommandRisk.Level.READ_ONLY
    }

    /**
     * True when every part of [command] is read-only or in an enabled
     * category. Never true for a dangerous or network command, or one with
     * syntax a category cannot vouch for.
     */
    fun categoryCovers(command: String, enabled: Set<Category>): Boolean {
        if (enabled.isEmpty()) return false
        if (ShellGrants.hasUnmatchableSyntax(command)) return false
        if (CommandRisk.classify(command).level == CommandRisk.Level.DANGEROUS) return false
        if (isNetworkCommand(command)) return false
        val segments = CommandRisk.splitSegments(command)
        if (segments.isEmpty()) return false
        var usedCategory = false
        for (segment in segments) {
            val category = categoryOfSegment(segment)
            when {
                category != null && category in enabled -> usedCategory = true
                segmentIsReadOnly(segment) -> Unit
                else -> return false
            }
        }
        return usedCategory
    }

    /**
     * The one prompt decision, shared by every shell entry point.
     * [covered] = a project grant, session remember or enabled category
     * covers the command (each already refuses dangerous/network/vault).
     */
    fun needsPrompt(
        level: CommandRisk.Level,
        confirmRisky: Boolean,
        confirmChanges: Boolean,
        promptNetwork: Boolean,
        isNetwork: Boolean,
        hasVaultEnv: Boolean,
        covered: Boolean,
        bypass: Boolean = false,
        // Vault Never-ask mode: vault_env alone forces no prompt (the
        // Allow-in-shell toggle already gated it); the command is
        // judged on its own risk/network rules below.
        vaultPromptWaived: Boolean = false,
    ): Boolean {
        // [T-full-access-preset] Only an explicitly selected FULL_ACCESS preset
        // reaches here, and it waives this shell prompt. It does not waive
        // the vault's own approval: an explicitly chosen First-use/Strict
        // vault mode still asks in VaultRequestCenter after this check.
        if (bypass) return false
        // A secret is about to enter the process: always ask, whatever
        // else — except Never-ask, where the user already opted out of
        // vault prompts and the shell toggle is the gate.
        if (hasVaultEnv && !vaultPromptWaived) return true
        return when (level) {
            CommandRisk.Level.READ_ONLY -> false
            CommandRisk.Level.DANGEROUS -> confirmRisky || confirmChanges
            CommandRisk.Level.NORMAL -> when {
                // [audit-p0a] Network first: a grant/category/session
                // remember must never waive the network prompt.
                isNetwork && promptNetwork -> true
                covered -> false
                else -> confirmChanges
            }
        }
    }

    // ------------------------------------------------------- category storage

    internal fun encodeCategories(map: Map<String, Set<Category>>): String {
        val root = JSONObject()
        for ((dir, cats) in map) {
            val array = JSONArray()
            for (c in cats) array.put(c.name)
            root.put(dir, array)
        }
        return root.toString()
    }

    internal fun decodeCategories(raw: String?): Map<String, Set<Category>> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val root = JSONObject(raw)
            val out = HashMap<String, Set<Category>>()
            for (dir in root.keys()) {
                val array = root.optJSONArray(dir) ?: continue
                val cats = HashSet<Category>()
                for (i in 0 until array.length()) {
                    runCatching { Category.valueOf(array.optString(i)) }.getOrNull()?.let { cats.add(it) }
                }
                // An explicitly empty set is a revocation, kept as-is.
                out[dir] = cats
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * Categories in force for [dir]: the project's own choice when it has
     * one (even empty — a revocation), else the preset's defaults.
     */
    fun effectiveCategories(
        projectChoice: Set<Category>?,
        preset: Preset,
    ): Set<Category> = projectChoice ?: (settingsFor(preset)?.defaultCategories ?: emptySet())

    // ---------------------------------------------------------- session grants

    private val _sessionGrants = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val sessionGrants: StateFlow<Map<String, List<String>>> = _sessionGrants.asStateFlow()

    /**
     * [audit-p0a] A session remember belongs to one conversation AND one
     * place (project directory, or the SSH grant key for a host): approving
     * `npm run build` in project A must not silence the prompt in project B
     * or on a remote host. The map key is `sessionId + NUL + scope`; the
     * settings list shows both halves and revokes by the whole key.
     */
    internal fun sessionKey(sessionId: String, scope: String): String =
        sessionId + "\u0000" + scope.trim().trimEnd('/').ifEmpty { "/" }

    fun addSessionGrant(sessionId: String, scope: String, prefix: String) {
        if (sessionId.isEmpty() || scope.isBlank() || !ShellGrants.isGrantable(prefix)) return
        val key = sessionKey(sessionId, scope)
        val current = _sessionGrants.value[key].orEmpty()
        if (prefix in current || current.size >= ShellGrants.MAX_PER_PROJECT) return
        _sessionGrants.value = _sessionGrants.value + (key to current + prefix)
    }

    fun sessionGrantsFor(sessionId: String, scope: String): List<String> =
        _sessionGrants.value[sessionKey(sessionId, scope)].orEmpty()

    /** Revoke by the full map key, as the settings list holds it. */
    fun removeSessionGrant(key: String, prefix: String) {
        val after = _sessionGrants.value[key].orEmpty().filter { it != prefix }
        _sessionGrants.value = if (after.isEmpty()) {
            _sessionGrants.value - key
        } else {
            _sessionGrants.value + (key to after)
        }
    }

    /**
     * Drop every session remember whose scope starts with [scopePrefix]
     * (SSH scopes are `ssh:<profileId>:<dir>`), across all conversations.
     * Used when a host's endpoint changes or it is deleted (audit S-C3).
     */
    fun clearSessionGrantsForScopePrefix(scopePrefix: String) {
        _sessionGrants.value = _sessionGrants.value.filterKeys { key ->
            val scope = key.substringAfter("\u0000", "")
            !scope.startsWith(scopePrefix)
        }
    }

    fun clearSessionGrants(sessionId: String) {
        _sessionGrants.value = _sessionGrants.value.filterKeys {
            it != sessionId && !it.startsWith(sessionId + "\u0000")
        }
    }

    // ---------------------------------------------------------------- storage

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun storedPreset(context: Context): Preset? = try {
        prefs(context).getString(KEY_PRESET, null)?.let { runCatching { Preset.valueOf(it) }.getOrNull() }
    } catch (_: Exception) {
        null
    }

    fun promptNetwork(context: Context): Boolean = try {
        // [audit-p0a] Default ON: a fresh install is labelled BALANCED, and
        // BALANCED promises a prompt before network commands. Defaulting
        // off let `git push` run silently under that label.
        prefs(context).getBoolean(KEY_PROMPT_NETWORK, true)
    } catch (_: Exception) {
        true
    }

    fun setPromptNetwork(context: Context, on: Boolean) {
        try {
            prefs(context).edit().putBoolean(KEY_PROMPT_NETWORK, on).apply()
        } catch (_: Exception) {
        }
        _version.value = _version.value + 1
    }

    /** Apply a preset: writes the two shell switches and the network prompt. */
    fun applyPreset(context: Context, preset: Preset) {
        val settings = settingsFor(preset) ?: return
        ShellApproval.setConfirmRisky(context, settings.confirmRisky)
        ShellApproval.setConfirmChanges(context, settings.confirmChanges)
        try {
            prefs(context).edit()
                .putString(KEY_PRESET, preset.name)
                .putBoolean(KEY_PROMPT_NETWORK, settings.promptNetwork)
                .apply()
        } catch (_: Exception) {
        }
        _version.value = _version.value + 1
    }

    fun currentPreset(context: Context): Preset = effectivePreset(
        storedPreset(context),
        ShellApproval.confirmRisky(context),
        ShellApproval.confirmChanges(context),
        promptNetwork(context),
    )

    fun categoryChoices(context: Context): Map<String, Set<Category>> = try {
        decodeCategories(prefs(context).getString(KEY_CATEGORIES, null))
    } catch (_: Exception) {
        emptyMap()
    }

    /** The project's explicit choice, or null when it follows the preset. */
    fun categoryChoice(context: Context, dir: String): Set<Category>? =
        categoryChoices(context)[dir.trim().trimEnd('/').ifEmpty { "/" }]

    fun setCategoryChoice(context: Context, dir: String, categories: Set<Category>) {
        val key = dir.trim().trimEnd('/').ifEmpty { "/" }
        val updated = categoryChoices(context) + (key to categories)
        try {
            prefs(context).edit().putString(KEY_CATEGORIES, encodeCategories(updated)).apply()
        } catch (_: Exception) {
        }
        _version.value = _version.value + 1
    }

    /** Drop the project's choice so it follows the preset again. */
    fun clearCategoryChoice(context: Context, dir: String) {
        val key = dir.trim().trimEnd('/').ifEmpty { "/" }
        val updated = categoryChoices(context) - key
        try {
            prefs(context).edit().putString(KEY_CATEGORIES, encodeCategories(updated)).apply()
        } catch (_: Exception) {
        }
        _version.value = _version.value + 1
    }

    /** Categories in force for a project directory right now. */
    fun categoriesFor(context: Context, dir: String): Set<Category> =
        effectiveCategories(categoryChoice(context, dir), currentPreset(context))
}
