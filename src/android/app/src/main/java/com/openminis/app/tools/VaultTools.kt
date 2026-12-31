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

    /**
     * Vault use needs a user who can answer: a headless/scheduled run
     * gets no vault access at all, even in Never-ask mode, matching the
     * gate on vault_request.
     */
    internal const val HEADLESS_ERROR =
        "Error: the secure vault is not available in this run (no user is " +
            "present to approve or fill a credential). Nothing was used. " +
            "Do not ask for the secret in chat and do not work around this; " +
            "report what is needed so the user can run it interactively."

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
            "\"Bearer vault:<id>\") and the app substitutes it for that origin; a login entry " +
            "in Authorization (reference alone or \"Basic vault:<id>\") is sent as HTTP Basic. web_fetch only " +
            "sends an entry to its bound origin, and an entry with no binding cannot be sent " +
            "by web_fetch at all — always pass `host` when the credential belongs to one " +
            "service. An existing entry " +
            "is used without asking by default; the user may have set first-use or strict " +
            "approval in Settings, in which case use asks, naming the entry, and shell use " +
            "of a bound entry asks once per conversation (the binding does not limit a " +
            "shell command). The user can also " +
            "turn shell use off entirely in " +
            "Settings; then vault_env is refused and only origin-bound web_fetch headers work. " +
            "If an entry with the suggested " +
            "name already exists with the same kind and origin, its reference is returned " +
            "at once without bothering the user; a same-name entry for a different kind or " +
            "origin is refused, never overwritten. " +
            "Check vault_list first when you are unsure what is already stored.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary shown to the user. Use the same language as the user."),
            "purpose" to AgentToolParam("string", "Why you need this credential, one or two sentences shown to the user in the dialog (e.g. 'Deploy the site to Coolify from this chat'). Be specific; the user decides from this."),
            "name" to AgentToolParam("string", "Suggested entry name, short and recognisable (e.g. 'Coolify API key'). If an entry with this name already exists, its reference is returned immediately."),
            "kind" to AgentToolParam("string", "What to ask for: api_key, password, login (username + password), or token.", enumValues = listOf("api_key", "password", "login", "token")),
            "host" to AgentToolParam("string", "Origin this credential belongs to, e.g. 'https://api.example.com' or 'https://api.example.com:8443' (scheme, host and port are pinned; a bare 'api.example.com' pins the host, https only). The app refuses to send it anywhere else by web_fetch, and an entry with no binding cannot be sent by web_fetch at all. Set it whenever the credential is for one service."),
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
            is VaultRequestCenter.Outcome.Conflict -> ToolExecutionResult(
                "Error: " + outcome.reason,
                false, toolTitle = title,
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
        // False in a headless/scheduled run: no user is present, so the
        // vault is not offered there at all, names included.
        userPresent: Boolean = true,
    ): ToolExecutionResult {
        val title = runCatching { JSONObject(argsJson).optString("tool_title", LIST_NAME) }
            .getOrDefault(LIST_NAME)
        val store = SecureVault.store(context)
        // Sub agents get nothing, not even names — in every approval mode.
        if (isSubAgent || !userPresent) {
            store.recordAudit(
                event = "list", entry = null, scope = "list", result = "denied",
            )
            return ToolExecutionResult(
                if (isSubAgent) {
                    "Error: a sub agent cannot list the secure vault. Report what is " +
                        "needed to the parent agent, which can call vault_list."
                } else {
                    HEADLESS_ERROR
                },
                false, toolTitle = title,
            )
        }
        store.recordAudit(event = "list", entry = null, scope = "list", result = "ok")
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
        // Variables a seemingly harmless command interprets as config or
        // code: pagers/editors, shell startup hooks, tool config homes,
        // repo/tool redirection, agent sockets.
        "LESSOPEN", "LESSCLOSE", "PAGER", "MANPAGER", "EDITOR", "VISUAL",
        "BROWSER", "PS4", "PROMPT_COMMAND", "SHELLOPTS", "BASHOPTS",
        "OPENSSL_CONF", "OPENSSL_ENGINES", "CURL_HOME", "WGETRC",
        "GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY",
        "DOCKER_HOST", "DOCKER_CONFIG", "KUBECONFIG", "SSH_AUTH_SOCK",
        "GNUPGHOME", "INPUTRC",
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
            if (!ref.startsWith(VaultEntry.REF_PREFIX, ignoreCase = true)) {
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
    /**
     * Resolved injection for one shell command. Settle it exactly once:
     * [consumeShellInjection] after the command actually started, or
     * [releaseShellInjection] when it never did (stopped while preparing,
     * approval of a later step refused). Use-once entries are deleted
     * only on dispatch.
     */
    class ShellInjection(
        val env: Map<String, String>,
        val uses: List<VaultRequestCenter.ResolvedUse>,
    ) {
        val entries: List<VaultEntry> get() = uses.map { it.entry }
    }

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
     * Human line for the shell approval dialog naming which entries go
     * into which variables — metadata only, resolved without opening any
     * secret. The origin binding does not limit a shell command, and the
     * dialog says so where a bound entry is involved.
     */
    fun shellApprovalDetail(context: Context, bindings: Map<String, String>): String? {
        if (bindings.isEmpty()) return null
        val store = SecureVault.store(context)
        val parts = bindings.map { (envName, ref) ->
            val entry = store.entry(ref)
            if (entry == null) {
                "uses a vault secret as \$$envName"
            } else if (entry.host.isNotBlank()) {
                "uses vault entry \"${entry.name}\" as \$$envName " +
                    "(bound to ${entry.host} for web_fetch; that binding does " +
                    "not limit this shell command)"
            } else {
                "uses vault entry \"${entry.name}\" as \$$envName"
            }
        }
        return parts.joinToString("; ")
    }

    /**
     * Resolve `vault_env` bindings to actual env values, under the approval mode per
     * entry. The values exist only in the returned map, handed to the shell
     * process environment — never written into the command text. If any
     * binding fails after earlier ones resolved, the earlier uses are
     * released undispatched (claim freed, audit "failed") instead of
     * being left claimed.
     */
    suspend fun resolveShellEnv(
        context: Context,
        sessionId: String?,
        bindings: Map<String, String>,
        commandCaption: String,
        isSubAgent: Boolean,
        userPresent: Boolean = true,
    ): Pair<ShellInjection?, String?> =
        resolveShellEnv(
            SecureVault.store(context), sessionId, bindings, commandCaption, isSubAgent,
            bypass = com.openminis.app.agent.PermissionRules.currentPreset(context) ==
                com.openminis.app.agent.PermissionRules.Preset.FULL_ACCESS,
            userPresent = userPresent,
        )

    internal suspend fun resolveShellEnv(
        store: SecureVaultStore,
        sessionId: String?,
        bindings: Map<String, String>,
        commandCaption: String,
        isSubAgent: Boolean,
        bypass: Boolean = false,
        userPresent: Boolean = true,
    ): Pair<ShellInjection?, String?> {
        if (bindings.isEmpty()) return ShellInjection(emptyMap(), emptyList()) to null
        if (!userPresent && !isSubAgent) return null to HEADLESS_ERROR
        if (!store.shellAllowed) return null to SHELL_DISABLED_ERROR
        val env = LinkedHashMap<String, String>()
        val uses = ArrayList<VaultRequestCenter.ResolvedUse>()
        // One resolution per entry per command: the same entry bound to
        // two names is one use (and one use-once claim), not two.
        val resolved = HashMap<String, VaultRequestCenter.ResolvedUse>()
        try {
            for ((envName, ref) in bindings) {
                val entry = store.entry(ref)
                    ?: run {
                        uses.forEach { VaultRequestCenter.releaseUndispatched(store, it) }
                        return null to "Error: no vault entry for reference \"$ref\". " +
                            "Call vault_list to see what exists, or vault_request to ask the user."
                    }
                val use = resolved[entry.id] ?: run {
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
                        uses.forEach { VaultRequestCenter.releaseUndispatched(store, it) }
                        return null to (error ?: "Error: vault use refused.")
                    }
                    resolved[entry.id] = fresh
                    uses += fresh
                    fresh
                }
                env[envName] = use.secret.secret
                if (use.secret.username.isNotEmpty()) {
                    env[envName + "_USERNAME"] = use.secret.username
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Stop during a later approval: nothing dispatched yet.
            uses.forEach { VaultRequestCenter.releaseUndispatched(store, it) }
            throw e
        } catch (e: Exception) {
            uses.forEach { VaultRequestCenter.releaseUndispatched(store, it) }
            return null to "Error: vault use failed (${e.message ?: e.javaClass.simpleName}). " +
                "Nothing was injected."
        }
        return ShellInjection(env, uses) to null
    }

    /** The command started with the injection: consume use-once entries. */
    fun consumeShellInjection(context: Context, injection: ShellInjection?) {
        if (injection == null) return
        val store = SecureVault.store(context)
        injection.uses.forEach { VaultRequestCenter.markDispatched(store, it) }
    }

    /** The command never started: release claims, keep use-once entries. */
    fun releaseShellInjection(context: Context, injection: ShellInjection?) {
        if (injection == null) return
        val store = SecureVault.store(context)
        injection.uses.forEach { VaultRequestCenter.releaseUndispatched(store, it) }
    }

    // ── web_fetch header binding ────────────────────────────────────────────

    /**
     * A vault reference inside a header value: the `vault:` prefix in any
     * case ("Vault:<id>" is the same ref), then an id or a spaceless
     * entry name. The character set is bounded so trailing punctuation
     * ("vault:<id>,") is not swallowed into the ref, and trailing
     * `.`/`-`/`_` are trimmed back off by [headerRefMatches] so a
     * sentence-final period ("Bearer vault:<id>.") is not either. A
     * name containing spaces is referenced by id (vault_list shows both).
     */
    private val HEADER_REF = Regex("(?i:vault:)([A-Za-z0-9][A-Za-z0-9._\\-]*)")

    /** One reference as written (trailing punctuation trimmed) + its range. */
    internal class HeaderRefMatch(val value: String, val range: IntRange)

    /**
     * References in [value], with trailing `.`/`-`/`_` punctuation
     * trimmed from each match: those characters are legal inside an id
     * or name, but at the end they are far more often sentence
     * punctuation the model added than part of the reference, and
     * swallowing them made the lookup fail. The trimmed characters
     * stay in the header value, outside the substituted span.
     */
    internal fun headerRefMatches(value: String): List<HeaderRefMatch> =
        HEADER_REF.findAll(value).map { match ->
            var end = match.range.last
            // Keep at least the first id/name character.
            val floor = match.range.first + VaultEntry.REF_PREFIX.length
            while (end > floor && value[end] in "._-") end--
            HeaderRefMatch(value.substring(match.range.first, end + 1), match.range.first..end)
        }.toList()

    /** Any `vault:`-looking text, well-formed or not. */
    private val VAULT_LIKE = Regex("(?i)vault:")

    /**
     * True when any header value carries vault-looking text. Deliberately
     * wider than [HEADER_REF]: a malformed reference ("vault:" with
     * nothing after it, "Vault: <id>") must take the vault path and fail
     * with a clear error, never be sent literally as a header value or
     * ride the page cache as an ordinary header.
     */
    internal fun headersUseVault(headers: Map<String, String>): Boolean =
        headers.values.any { VAULT_LIKE.containsMatchIn(it) }

    /** [audit-p0a] Names of headers carrying a vault reference (bound to one host). */
    internal fun vaultHeaderNames(headers: Map<String, String>): Set<String> =
        headers.filterValues { VAULT_LIKE.containsMatchIn(it) }.keys

    /** References in one header value, in order, exactly as written. */
    internal fun headerRefs(value: String): List<String> =
        headerRefMatches(value).map { it.value }

    /**
     * Non-null when [value] contains vault-looking text that is not a
     * well-formed reference — the caller refuses instead of sending it.
     */
    internal fun malformedRefError(headerName: String, value: String): String? {
        val wellFormed = headerRefMatches(value).map { it.range }
        for (match in VAULT_LIKE.findAll(value)) {
            if (wellFormed.none { match.range.first in it }) {
                return "Error: malformed vault reference in header $headerName. " +
                    "Use \"vault:<id>\" (from vault_list/vault_request), " +
                    "optionally after a scheme like \"Bearer \". Nothing was sent."
            }
        }
        return null
    }

    /**
     * A header value after substitution must be sendable: visible ASCII
     * plus tab only. A secret containing CR/LF (header splitting) or
     * non-ASCII is refused with a clear error here instead of an opaque
     * OkHttp rejection — and never silently mangled.
     */
    internal fun headerValueError(headerName: String, value: String): String? {
        val bad = value.firstOrNull { it != '\t' && (it.code < 0x20 || it.code > 0x7e) }
            ?: return null
        val what = when (bad) {
            '\r', '\n' -> "a line break"
            else -> "a non-ASCII/control character"
        }
        return "Error: the value for header $headerName contains $what after " +
            "vault substitution, so it cannot be sent as an HTTP header. " +
            "Nothing was sent. Use vault_env in shell_execute for such a value."
    }

    /** base64(username:password) for HTTP Basic, UTF-8 (RFC 7617). */
    internal fun basicAuthValue(username: String, password: String): String =
        "Basic " + java.util.Base64.getEncoder()
            .encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

    /**
     * Non-null when a login cannot be sent as HTTP Basic without
     * silently failing at the server: RFC 7617 forbids `:` in the
     * username (the server would split at the wrong colon), and a
     * non-ASCII username/password has no agreed charset — servers
     * decoding ISO-8859-1 reject UTF-8 bytes with an opaque 401.
     * Refused with the reason instead of sent to fail quietly.
     */
    internal fun basicAuthError(entryName: String, username: String, password: String): String? =
        when {
            username.contains(':') ->
                "Error: vault entry \"$entryName\" has a username containing ':', " +
                    "which HTTP Basic cannot represent (RFC 7617). Nothing was " +
                    "sent. Use vault_env in shell_execute for this login."
            username.any { it.code > 0x7e } || password.any { it.code > 0x7e } ->
                "Error: vault entry \"$entryName\" has a non-ASCII username or " +
                    "password, which HTTP Basic cannot encode unambiguously " +
                    "(no charset is declared, so servers may decode it as " +
                    "ISO-8859-1 and reject it). Nothing was sent. Use " +
                    "vault_env in shell_execute for this login."
            else -> null
        }

    /**
     * Resolved fetch headers plus the uses to settle. [allowedOrigin] is
     * non-null only when every used entry explicitly pins this exact
     * origin (scheme + host + port): the one case where the fetch guard
     * may allow a non-standard port, because the user bound that port.
     */
    class FetchResolution(
        val headers: Map<String, String>?,
        val uses: List<VaultRequestCenter.ResolvedUse>,
        val error: String?,
        val allowedOrigin: VaultOrigin? = null,
    ) {
        val entries: List<VaultEntry> get() = uses.map { it.entry }
    }

    /**
     * Substitute `vault:<ref>` inside header values (whole value or after a
     * scheme like `Bearer `), enforcing the entry's origin binding against
     * the fetch target and the approval mode per entry+origin. An unbound
     * entry is refused. If any reference fails after earlier ones
     * resolved, the earlier uses are released undispatched. The
     * unresolved headers (references only) are what may be cached/logged.
     */
    suspend fun resolveFetchHeaders(
        context: Context,
        sessionId: String?,
        headers: Map<String, String>,
        target: VaultOrigin,
        isSubAgent: Boolean,
        userPresent: Boolean = true,
        method: String = "",
        path: String = "",
    ): FetchResolution =
        resolveFetchHeaders(
            SecureVault.store(context), sessionId, headers, target, isSubAgent,
            bypass = com.openminis.app.agent.PermissionRules.currentPreset(context) ==
                com.openminis.app.agent.PermissionRules.Preset.FULL_ACCESS,
            userPresent = userPresent,
            method = method,
            path = path,
        )

    internal suspend fun resolveFetchHeaders(
        store: SecureVaultStore,
        sessionId: String?,
        headers: Map<String, String>,
        target: VaultOrigin,
        isSubAgent: Boolean,
        bypass: Boolean = false,
        userPresent: Boolean = true,
        method: String = "",
        path: String = "",
    ): FetchResolution {
        if (!headersUseVault(headers)) return FetchResolution(headers, emptyList(), null)
        if (!userPresent && !isSubAgent) {
            return FetchResolution(null, emptyList(), HEADLESS_ERROR)
        }
        val uses = ArrayList<VaultRequestCenter.ResolvedUse>()
        val out = LinkedHashMap<String, String>()
        // One resolution per entry per fetch: the same reference in two
        // headers is one use (and one use-once claim), not two.
        val resolvedUses = HashMap<String, VaultRequestCenter.ResolvedUse>()
        fun fail(error: String): FetchResolution {
            uses.forEach { VaultRequestCenter.releaseUndispatched(store, it) }
            return FetchResolution(null, emptyList(), error)
        }
        fun failAudited(error: String): FetchResolution {
            store.recordAudit(
                event = "use_denied", entry = null, scope = "fetch",
                result = "denied", target = target.toString(),
            )
            return fail(error)
        }
        try {
            for ((name, value) in headers) {
                // Malformed vault-looking text is refused, never sent
                // literally and never cached as an ordinary header.
                malformedRefError(name, value)?.let { return failAudited(it) }
                val matches = headerRefMatches(value)
                if (matches.isEmpty()) {
                    headerValueError(name, value)?.let { return failAudited(it) }
                    out[name] = value
                    continue
                }
                // Resolve every reference first (one use per entry),
                // then build the value by scanning the ORIGINAL text
                // once: substituted secret text is never re-scanned, so
                // a secret that happens to contain another entry's ref
                // cannot trigger a second, chained substitution.
                val resolvedMatches =
                    ArrayList<Pair<HeaderRefMatch, VaultRequestCenter.ResolvedUse>>()
                for (match in matches) {
                    val ref = match.value
                    val entry = store.entry(ref)
                        ?: return failAudited(
                            "Error: no vault entry for reference \"$ref\" in header $name. " +
                                "Call vault_list or vault_request first. Nothing was sent.",
                        )
                    val use = resolvedUses[entry.id] ?: run {
                        val where = buildString {
                            append("Sent as the $name header to $target only.")
                            if (method.isNotBlank()) append(" Method: $method.")
                            if (path.isNotBlank()) append(" Path: ${path.take(200)}")
                        }
                        val (fresh, error) = VaultRequestCenter.resolveForUse(
                            store = store,
                            sessionId = sessionId,
                            entry = entry,
                            scope = "web_fetch header $name to $target",
                            detail = where,
                            target = target,
                            isSubAgent = isSubAgent,
                            bypass = bypass,
                            scopeKind = "fetch",
                            auditTarget = target.toString(),
                        )
                        if (error != null || fresh == null) {
                            return fail(error ?: "Error: vault use refused.")
                        }
                        resolvedUses[entry.id] = fresh
                        uses += fresh
                        fresh
                    }
                    resolvedMatches += match to use
                }
                val isAuthorization = name.equals("Authorization", ignoreCase = true)
                val loginUse = resolvedMatches.firstOrNull {
                    it.second.entry.kind == VaultKind.LOGIN
                }?.second
                val resolved: String = if (isAuthorization && loginUse != null) {
                    // A login entry in Authorization means HTTP Basic:
                    // the whole value is the ref, or "Basic <ref>", and
                    // the app builds base64(username:password) bound to
                    // this origin. "Bearer <login ref>" would send the
                    // bare password as a token — refused with the fix.
                    // Trailing sentence punctuation is not part of the
                    // ref (see headerRefMatches), so it does not stop
                    // the whole-value / Basic forms matching either.
                    val trimmed = value.trim().trimEnd('.', '-', '_')
                    val onlyRef = resolvedMatches.size == 1 &&
                        trimmed.equals(resolvedMatches[0].first.value, ignoreCase = true)
                    val basicRef = resolvedMatches.size == 1 &&
                        Regex("(?i)Basic\\s+" + Regex.escape(resolvedMatches[0].first.value))
                            .matches(trimmed)
                    val basicError = basicAuthError(
                        loginUse.entry.name,
                        loginUse.secret.username,
                        loginUse.secret.secret,
                    )
                    when {
                        basicError != null && (onlyRef || basicRef) ->
                            return failAudited(basicError)
                        loginUse.secret.username.isEmpty() -> return failAudited(
                            "Error: vault entry \"${loginUse.entry.name}\" is a login " +
                                "with no username, so HTTP Basic cannot be built. " +
                                "Nothing was sent.",
                        )
                        onlyRef || basicRef -> basicAuthValue(
                            loginUse.secret.username, loginUse.secret.secret,
                        )
                        else -> return failAudited(
                            "Error: vault entry \"${loginUse.entry.name}\" is a login " +
                                "(username + password). In an Authorization header use " +
                                "the reference alone or \"Basic <reference>\" and the app " +
                                "builds HTTP Basic for the bound origin; a login cannot " +
                                "be sent as a Bearer token or embedded in other text. " +
                                "Nothing was sent.",
                        )
                    }
                } else {
                    // Ordinary substitution (a login entry in a
                    // non-Authorization header contributes its password,
                    // as before). Single scan over the original value.
                    val builder = StringBuilder()
                    var cursor = 0
                    for ((match, use) in resolvedMatches) {
                        builder.append(value, cursor, match.range.first)
                        builder.append(use.secret.secret)
                        cursor = match.range.last + 1
                    }
                    builder.append(value, cursor, value.length)
                    builder.toString()
                }
                headerValueError(name, resolved)?.let { return failAudited(it) }
                out[name] = resolved
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            uses.forEach { VaultRequestCenter.releaseUndispatched(store, it) }
            throw e
        } catch (e: Exception) {
            return fail(
                "Error: vault use failed (${e.message ?: e.javaClass.simpleName}). " +
                    "Nothing was sent.",
            )
        }
        val allowedOrigin = target.takeIf {
            uses.isNotEmpty() && uses.all {
                SecureVaultStore.bindingPinsOrigin(it.entry.host, target)
            }
        }
        return FetchResolution(out, uses, null, allowedOrigin)
    }
}
