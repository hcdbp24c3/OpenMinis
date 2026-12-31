package com.openminis.app.tools

import android.content.Context
import com.openminis.app.agent.vault.VaultRequestCenter
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.vault.SecureVault
import com.openminis.app.data.vault.SecureVaultStore
import com.openminis.app.data.vault.VaultEntry
import com.openminis.app.data.vault.VaultKind
import com.openminis.app.data.vault.VaultOrigin
import org.json.JSONArray
import org.json.JSONObject

/**
 * [T-secure-vault] `vault_request` / `vault_list`: how the agent asks for a
 * credential without ever seeing it.
 *
 * The contract the description teaches: never ask the user to paste a secret
 * into chat, never put one in a command or a file. Call vault_request, get a
 * reference (`vault:<id>`), then use the reference — `shell_execute`'s
 * `vault_env` binds it to an environment variable for one command, and a
 * web_fetch header value of `vault:<id>` (or `Bearer vault:<id>`) is
 * substituted by the app for that origin only. Results carry metadata only.
 */
object VaultTools {
    const val REQUEST_NAME = "vault_request"
    const val LIST_NAME = "vault_list"

    fun requestDefinition(): AgentToolDefinition = AgentToolDefinition(
        name = REQUEST_NAME,
        description = "Ask the user for a credential (API key, password, login, token) through the app's " +
            "secure vault dialog. The value goes straight into encrypted on-device storage: you NEVER " +
            "see it, it never enters this conversation, and the result gives you only a reference like " +
            "`vault:<id>` plus the entry name. Use this whenever a task needs a credential the user has " +
            "not already provided in the vault — NEVER ask the user to paste a secret into chat, and " +
            "never write a secret into a command, a file, or memory.\n\n" +
            "To USE the reference: pass shell_execute `vault_env` as a JSON object mapping an " +
            "environment variable name to the reference, e.g. {\"API_KEY\":\"vault:<id>\"}, then read " +
            "\$API_KEY in that one command; or set a web_fetch header value to the reference (or " +
            "\"Bearer vault:<id>\") and the app substitutes it for that origin. An existing entry " +
            "is used without asking by default; the user may have set first-use or strict " +
            "approval in Settings, in which case use asks, naming the entry. The user can also " +
            "turn shell use off entirely in " +
            "Settings; then vault_env is refused and only origin-bound web_fetch headers work. " +
            "If an entry with the suggested " +
            "name already exists, its reference is returned at once without bothering the user. " +
            "Check vault_list first when you are unsure what is already stored.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary shown to the user. Use the same language as the user."),
            "purpose" to AgentToolParam("string", "Why you need this credential, one or two sentences shown to the user in the dialog (e.g. 'Deploy the site to Coolify from this chat'). Be specific; the user decides from this."),
            "name" to AgentToolParam("string", "Suggested entry name, short and recognisable (e.g. 'Coolify API key'). If an entry with this name already exists, its reference is returned immediately."),
            "kind" to AgentToolParam("string", "What to ask for: api_key, password, login (username + password), or token.", enumValues = listOf("api_key", "password", "login", "token")),
            "host" to AgentToolParam("string", "Optional origin this credential belongs to, e.g. 'https://api.example.com' or 'https://api.example.com:8443' (scheme, host and port are pinned; a bare 'api.example.com' pins the host only). When set, the app refuses to send it anywhere else. Set it whenever the credential is for one service."),
        ),
        required = listOf("tool_title", "purpose", "name"),
        propertyOrdering = listOf("tool_title", "purpose", "name", "kind", "host"),
    )

    fun listDefinition(): AgentToolDefinition = AgentToolDefinition(
        name = LIST_NAME,
        description = "List the secure vault's entries — names, kinds, host bindings and references " +
            "only, never values. Check here before vault_request so you reuse a credential the user " +
            "already stored instead of asking again.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary shown to the user. Use the same language as the user."),
        ),
        required = listOf("tool_title"),
        propertyOrdering = listOf("tool_title"),
    )

    suspend fun executeRequest(
        argsJson: String,
        context: Context,
        sessionId: String?,
        isSubAgent: Boolean,
    ): ToolExecutionResult {
        val args = runCatching { JSONObject(argsJson) }.getOrNull()
            ?: return ToolExecutionResult("Error: arguments were not a JSON object", false, toolTitle = REQUEST_NAME)
        val title = args.optString("tool_title", REQUEST_NAME)
        if (isSubAgent) {
            return ToolExecutionResult(
                "Error: a sub agent cannot ask the user for a credential. Report what is " +
                    "needed to the parent agent, which can call vault_request.",
                false, toolTitle = title,
            )
        }
        val purpose = args.optString("purpose", "").trim()
        val name = args.optString("name", "").trim()
        if (purpose.isEmpty() || name.isEmpty()) {
            return ToolExecutionResult(
                "Error: `purpose` and `name` are required. Say why you need the credential " +
                    "and suggest a short entry name.",
                false, toolTitle = title,
            )
        }
        val host = SecureVaultStore.normalizeBinding(args.optString("host", ""))
            ?: return ToolExecutionResult(
                "Error: `host` must be an origin like 'https://api.example.com' " +
                    "(or a bare host like 'api.example.com'). It was not stored.",
                false, toolTitle = title,
            )
        val request = VaultRequestCenter.Request(
            sessionId = sessionId,
            purpose = purpose,
            suggestedName = name,
            kind = VaultKind.fromWire(args.optString("kind", "api_key")),
            host = host,
        )
        return when (val outcome = VaultRequestCenter.request(context, SecureVault.store(context), request)) {
            is VaultRequestCenter.Outcome.Saved -> ToolExecutionResult(
                entryJson(outcome.entry, if (outcome.alreadyExisted) "already_exists" else "saved"),
                true, toolTitle = title,
            )
            VaultRequestCenter.Outcome.Cancelled -> ToolExecutionResult(
                JSONObject()
                    .put("status", "cancelled")
                    .put(
                        "message",
                        "The user did not provide the credential. Do not ask again in a loop " +
                            "and do not ask them to paste it into chat; explain what is blocked " +
                            "and ask how to proceed.",
                    )
                    .toString(),
                false, toolTitle = title,
            )
        }
    }

    fun executeList(
        argsJson: String,
        context: Context,
        isSubAgent: Boolean = false,
    ): ToolExecutionResult {
        val title = runCatching { JSONObject(argsJson).optString("tool_title", LIST_NAME) }
            .getOrDefault(LIST_NAME)
        // Sub agents get nothing, not even names — in every approval mode.
        if (isSubAgent) {
            return ToolExecutionResult(
                "Error: a sub agent cannot list the secure vault. Report what is " +
                    "needed to the parent agent, which can call vault_list.",
                false, toolTitle = title,
            )
        }
        val store = SecureVault.store(context)
        val entries = store.entries()
        val array = JSONArray()
        for (entry in entries) array.put(JSONObject(entryJson(entry, "stored")))
        return ToolExecutionResult(
            JSONObject()
                .put("entries", array)
                .put("count", entries.size)
                // The user's use policy, so the agent plans around it instead
                // of discovering it from a refusal.
                .put("approval_mode", store.approvalMode.wire)
                .put("strict_mode", store.strictMode)
                .put("shell_allowed", store.shellAllowed)
                .toString(),
            true, toolTitle = title,
        )
    }

    /** Metadata-only JSON for one entry. No secret material, by construction. */
    internal fun entryJson(entry: VaultEntry, status: String): String =
        JSONObject()
            .put("status", status)
            .put("vault_ref", entry.ref)
            .put("name", entry.name)
            .put("kind", entry.kind.wire)
            .put("host", entry.host)
            .put("use_once", entry.useOnce)
            .put(
                "usage",
                "shell_execute vault_env {\"ENV_NAME\":\"${entry.ref}\"} or a web_fetch " +
                    "header value \"${entry.ref}\" / \"Bearer ${entry.ref}\".",
            )
            .toString()

    // ── shell env binding ───────────────────────────────────────────────────

    private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /**
     * Names a vault binding may never take over. A secret-looking name
     * (API_KEY, GH_TOKEN) is the point of a binding and stays allowed;
     * what is refused is overriding a variable that controls execution
     * or the sandbox itself — PATH/LD_PRELOAD-style hijack, interpreter
     * option injection, CA-bundle redirection, app-internal markers.
     * (The shell inherits no host process environment, so there is no
     * pass-through allowlist to police here; the user's standing sandbox
     * variables are theirs.)
     */
    private val RESERVED_ENV_NAMES = setOf(
        "PATH", "HOME", "SHELL", "USER", "LOGNAME", "TMPDIR", "TERM", "TZ",
        "LANG", "LANGUAGE", "PWD", "OLDPWD", "HOSTNAME", "IFS", "CDPATH",
        "BASH_ENV", "ENV", "ZDOTDIR",
        "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT",
        "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS",
        "NODE_OPTIONS", "NODE_EXTRA_CA_CERTS",
        "PYTHONPATH", "PYTHONHOME", "PYTHONSTARTUP", "PYTHONBREAKPOINT",
        "RUBYOPT", "RUBYLIB", "PERL5OPT", "PERL5LIB",
        "GIT_SSH", "GIT_SSH_COMMAND", "GIT_ASKPASS", "SSH_ASKPASS",
        "SSL_CERT_FILE", "SSL_CERT_DIR", "REQUESTS_CA_BUNDLE", "CURL_CA_BUNDLE",
    )
    private val RESERVED_ENV_PREFIXES = listOf(
        "LD_", "DYLD_", "LC_", "GIT_CONFIG_", "PROOT_", "MINIS_", "OPENMINIS_",
    )

    /** Non-null when [envName] may not receive a vault value. */
    internal fun envNameRefusal(envName: String): String? {
        val upper = envName.uppercase()
        return if (upper in RESERVED_ENV_NAMES ||
            RESERVED_ENV_PREFIXES.any { upper.startsWith(it) }
        ) {
            "Error: `vault_env` name \"$envName\" is reserved: a vault value may " +
                "not override a variable that controls execution or the sandbox. " +
                "Bind it to a credential name instead, e.g. \"API_KEY\"."
        } else {
            null
        }
    }

    /**
     * Parse shell_execute's `vault_env`: a JSON object (or JSON-in-a-string)
     * mapping ENV_NAME -> "vault:<id-or-name>". For a login entry the
     * username goes to `<ENV_NAME>_USERNAME` alongside the secret.
     * Returns the bindings, or an error message for the model.
     */
    internal fun parseVaultEnv(args: JSONObject): Pair<Map<String, String>, String?> {
        if (!args.has("vault_env") || args.isNull("vault_env")) return emptyMap<String, String>() to null
        val node: JSONObject = when (val raw = args.opt("vault_env")) {
            is JSONObject -> raw
            is String -> {
                if (raw.isBlank()) return emptyMap<String, String>() to null
                runCatching { JSONObject(raw) }.getOrNull()
                    ?: return emptyMap<String, String>() to
                        "Error: `vault_env` must be a JSON object mapping an environment " +
                        "variable name to a vault reference, e.g. {\"API_KEY\":\"vault:<id>\"}."
            }
            else -> return emptyMap<String, String>() to
                "Error: `vault_env` must be a JSON object mapping an environment " +
                "variable name to a vault reference, e.g. {\"API_KEY\":\"vault:<id>\"}."
        }
        val out = LinkedHashMap<String, String>()
        val keys = node.keys()
        while (keys.hasNext()) {
            val envName = keys.next()
            if (!ENV_NAME.matches(envName)) {
                return emptyMap<String, String>() to
                    "Error: `vault_env` key \"$envName\" is not a valid environment variable name."
            }
            envNameRefusal(envName)?.let { return emptyMap<String, String>() to it }
            val ref = node.optString(envName, "").trim()
            if (!ref.startsWith(VaultEntry.REF_PREFIX)) {
                return emptyMap<String, String>() to
                    "Error: `vault_env` value for $envName must be a vault reference " +
                    "(\"vault:<id>\" from vault_request/vault_list), never a literal secret."
            }
            out[envName] = ref
        }
        // A login entry also sets <NAME>_USERNAME; a second binding under
        // that name would be silently overwritten by the username.
        for (envName in out.keys) {
            if ((envName + "_USERNAME") in out) {
                return emptyMap<String, String>() to
                    "Error: `vault_env` binds both $envName and ${envName}_USERNAME; " +
                    "a login entry sets ${envName}_USERNAME itself. Rename one binding."
            }
        }
        return out to null
    }

    /** Resolved injection for one shell command, plus the entries to consume after it runs. */
    class ShellInjection(
        val env: Map<String, String>,
        val entries: List<VaultEntry>,
    )

    /**
     * The refusal when the user has shell use turned off. One text for the
     * early check (before the command's own approval dialog) and the
     * enforcement in [resolveShellEnv], so the agent reads the same rule
     * either way.
     */
    internal const val SHELL_DISABLED_ERROR =
        "Error: vault use in shell commands is turned off in Settings > Secure vault " +
            "(\"Allow vault in shell commands\" is off), so `vault_env` was refused and " +
            "nothing was injected. A credential may only be sent as an origin-bound " +
            "web_fetch header, where the value never enters a command's environment. " +
            "Do not work around this; use web_fetch, or ask the user to turn shell " +
            "use back on."

    /**
     * Non-null when [bindings] must be refused because shell use is off.
     * Checked before the shell approval dialog so the user is not asked to
     * approve a command that will then be refused; [resolveShellEnv]
     * re-checks at injection time regardless.
     */
    fun shellUseRefusal(context: Context, bindings: Map<String, String>): String? =
        if (bindings.isNotEmpty() && !SecureVault.store(context).shellAllowed) {
            SHELL_DISABLED_ERROR
        } else {
            null
        }

    /**
     * Resolve `vault_env` bindings to actual env values, under the approval mode per
     * entry. The values exist only in the returned map, handed to the shell
     * process environment — never written into the command text.
     */
    suspend fun resolveShellEnv(
        context: Context,
        sessionId: String?,
        bindings: Map<String, String>,
        commandCaption: String,
        isSubAgent: Boolean,
    ): Pair<ShellInjection?, String?> =
        resolveShellEnv(
            SecureVault.store(context), sessionId, bindings, commandCaption, isSubAgent,
            bypass = com.openminis.app.agent.PermissionRules.currentPreset(context) ==
                com.openminis.app.agent.PermissionRules.Preset.FULL_ACCESS,
        )

    internal suspend fun resolveShellEnv(
        store: SecureVaultStore,
        sessionId: String?,
        bindings: Map<String, String>,
        commandCaption: String,
        isSubAgent: Boolean,
        bypass: Boolean = false,
    ): Pair<ShellInjection?, String?> {
        if (bindings.isEmpty()) return ShellInjection(emptyMap(), emptyList()) to null
        if (!store.shellAllowed) return null to SHELL_DISABLED_ERROR
        val env = LinkedHashMap<String, String>()
        val used = ArrayList<VaultEntry>()
        // One resolution per entry per command: the same entry bound to
        // two names is one use (and one use-once claim), not two.
        val resolved = HashMap<String, com.openminis.app.data.vault.VaultSecret>()
        for ((envName, ref) in bindings) {
            val entry = store.entry(ref)
                ?: return null to "Error: no vault entry for reference \"$ref\". " +
                    "Call vault_list to see what exists, or vault_request to ask the user."
            val secret = resolved[entry.id] ?: run {
                val (fresh, error) = VaultRequestCenter.resolveForUse(
                    store = store,
                    sessionId = sessionId,
                    entry = entry,
                    scope = "shell env \$$envName",
                    detail = "Injected as \$$envName into one shell command: $commandCaption",
                    target = null,
                    isSubAgent = isSubAgent,
                    bypass = bypass,
                    scopeKind = "shell",
                    auditTarget = envName,
                )
                if (error != null || fresh == null) {
                    return null to (error ?: "Error: vault use refused.")
                }
                resolved[entry.id] = fresh
                used += entry
                fresh
            }
            env[envName] = secret.secret
            if (secret.username.isNotEmpty()) env[envName + "_USERNAME"] = secret.username
        }
        return ShellInjection(env, used) to null
    }

    fun consumeShellInjection(context: Context, injection: ShellInjection?) {
        if (injection == null) return
        val store = SecureVault.store(context)
        injection.entries.forEach { VaultRequestCenter.consumeIfUseOnce(store, it) }
    }

    // ── web_fetch header binding ────────────────────────────────────────────

    private val HEADER_REF = Regex("vault:([A-Za-z0-9\\-]{8,}|[^\\s]+)")

    /** True when any header value carries a vault reference. */
    internal fun headersUseVault(headers: Map<String, String>): Boolean =
        headers.values.any { HEADER_REF.containsMatchIn(it) }

    /** [audit-p0a] Names of headers carrying a vault reference (bound to one host). */
    internal fun vaultHeaderNames(headers: Map<String, String>): Set<String> =
        headers.filterValues { HEADER_REF.containsMatchIn(it) }.keys

    /**
     * Substitute `vault:<ref>` inside header values (whole value or after a
     * scheme like `Bearer `), enforcing the entry's origin binding against
     * the fetch target and the approval mode per entry+origin. Returns the
     * resolved headers plus entries to consume, or an error for the model.
     * The unresolved headers (references only) are what may be
     * cached/logged.
     */
    suspend fun resolveFetchHeaders(
        context: Context,
        sessionId: String?,
        headers: Map<String, String>,
        target: VaultOrigin,
        isSubAgent: Boolean,
    ): Triple<Map<String, String>?, List<VaultEntry>, String?> =
        resolveFetchHeaders(
            SecureVault.store(context), sessionId, headers, target, isSubAgent,
            bypass = com.openminis.app.agent.PermissionRules.currentPreset(context) ==
                com.openminis.app.agent.PermissionRules.Preset.FULL_ACCESS,
        )

    internal suspend fun resolveFetchHeaders(
        store: SecureVaultStore,
        sessionId: String?,
        headers: Map<String, String>,
        target: VaultOrigin,
        isSubAgent: Boolean,
        bypass: Boolean = false,
    ): Triple<Map<String, String>?, List<VaultEntry>, String?> {
        if (!headersUseVault(headers)) return Triple(headers, emptyList(), null)
        val used = ArrayList<VaultEntry>()
        val out = LinkedHashMap<String, String>()
        // One resolution per entry per fetch: the same reference in two
        // headers is one use (and one use-once claim), not two.
        val resolvedSecrets = HashMap<String, com.openminis.app.data.vault.VaultSecret>()
        for ((name, value) in headers) {
            var resolved = value
            for (match in HEADER_REF.findAll(value)) {
                val ref = match.value
                val entry = store.entry(ref)
                    ?: return Triple(
                        null, emptyList(),
                        "Error: no vault entry for reference \"$ref\" in header $name. " +
                            "Call vault_list or vault_request first.",
                    )
                val secret = resolvedSecrets[entry.id] ?: run {
                    val (fresh, error) = VaultRequestCenter.resolveForUse(
                        store = store,
                        sessionId = sessionId,
                        entry = entry,
                        scope = "web_fetch header $name to $target",
                        detail = "Sent as the $name header to $target only.",
                        target = target,
                        isSubAgent = isSubAgent,
                        bypass = bypass,
                        scopeKind = "fetch",
                        auditTarget = target.toString(),
                    )
                    if (error != null || fresh == null) {
                        return Triple(null, emptyList(), error ?: "Error: vault use refused.")
                    }
                    resolvedSecrets[entry.id] = fresh
                    used += entry
                    fresh
                }
                resolved = resolved.replace(ref, secret.secret)
            }
            out[name] = resolved
        }
        return Triple(out, used, null)
    }
}
