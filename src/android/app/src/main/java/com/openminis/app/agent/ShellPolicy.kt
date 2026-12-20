package com.openminis.app.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The single shell approval policy. There are no permission presets and no
 * switch that turns approval off:
 *  - read-only commands run without asking;
 *  - everything else — ordinary writes, DANGEROUS commands, network
 *    commands, and any command carrying vault_env bindings — asks first;
 *  - the only way a non-read-only command runs unasked is a remembered safe
 *    grant the user explicitly opted into: a per-project "always allow"
 *    prefix ([ShellGrants]) or a remember-for-this-chat prefix (below).
 *    Grants never cover dangerous, network or vault-env commands.
 */
object ShellPolicy {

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
     * The one prompt decision, shared by every shell entry point.
     * [covered] = a project grant or session remember covers the command
     * (each already refuses dangerous/network/vault).
     */
    fun needsPrompt(
        level: CommandRisk.Level,
        isNetwork: Boolean,
        hasVaultEnv: Boolean,
        covered: Boolean,
    ): Boolean {
        // A secret is about to enter the process, or the command reaches
        // the network: always ask, whatever else. A grant never waives
        // either prompt.
        if (hasVaultEnv || isNetwork) return true
        return when (level) {
            CommandRisk.Level.READ_ONLY -> false
            // Dangerous commands are never covered.
            CommandRisk.Level.DANGEROUS -> true
            CommandRisk.Level.NORMAL -> !covered
        }
    }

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

    fun clearSessionGrants(sessionId: String) {
        _sessionGrants.value = _sessionGrants.value.filterKeys {
            it != sessionId && !it.startsWith(sessionId + "\u0000")
        }
    }
}
