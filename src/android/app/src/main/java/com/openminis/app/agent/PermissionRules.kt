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
 * Presets only ever *reduce* prompts for things the user opted into; there is
 * deliberately no approval-skipping / bypass preset. Every preset keeps
 * "ask before risky commands" on. What differs:
 *  - [Preset.STRICT]: ask before anything that is not read-only.
 *  - [Preset.BALANCED]: ask before risky and network commands; ordinary
 *    local writes run (the historical default, plus the network prompt).
 *  - [Preset.TRUSTED]: ask before anything that is not read-only, except the
 *    safe categories below (build / test / lint), which run without asking.
 *    A project can revoke a category (rule editor), and that revocation wins
 *    over the preset default.
 *
 * Guardrails, enforced in [decide] and [categoryCovers] on every command:
 *  - DANGEROUS commands ([CommandRisk]) are never covered by a category, a
 *    project grant or a session remember;
 *  - a command carrying vault_env bindings always prompts, even read-only —
 *    a secret is about to enter the process;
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

    enum class Preset { STRICT, BALANCED, TRUSTED, CUSTOM }

    enum class Category { BUILD, TEST, LINT, GIT_LOCAL }

    /** Categories [Preset.TRUSTED] enables before any per-project choice. */
    val TRUSTED_DEFAULT_CATEGORIES: Set<Category> = setOf(Category.BUILD, Category.TEST, Category.LINT)

    // ------------------------------------------------------------------ pure

    /** What a preset sets. Risky prompts are on in every preset. */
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
            // Never applied a preset: the historical defaults are BALANCED
            // except that network commands did not prompt.
            return if (confirmRisky && !confirmChanges && !promptNetwork) Preset.BALANCED else Preset.CUSTOM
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
    )
    private val NETWORK_SUBS: Map<String, Set<String>> = mapOf(
        "git" to setOf("push", "pull", "fetch", "clone", "ls-remote"),
        "npm" to setOf("install", "i", "publish", "update"),
        "pnpm" to setOf("install", "i", "publish", "update", "add"),
        "yarn" to setOf("install", "publish", "add", "upgrade"),
        "bun" to setOf("install", "publish", "add"),
        "pip" to setOf("install", "download"),
        "pip3" to setOf("install", "download"),
        "uv" to setOf("sync", "add", "pip"),
        "cargo" to setOf("publish", "install", "fetch", "update"),
        "go" to setOf("get", "install"),
        "apt" to setOf("install", "update", "upgrade"),
        "apt-get" to setOf("install", "update", "upgrade"),
        "apk" to setOf("add", "update", "upgrade"),
        "gh" to setOf("release", "pr", "issue", "api"),
        "docker" to setOf("pull", "push"),
        "podman" to setOf("pull", "push"),
        "kubectl" to setOf("apply", "delete", "create"),
        "terraform" to setOf("apply", "destroy"),
        "helm" to setOf("install", "upgrade", "uninstall"),
    )

    /** True when any part of [command] reaches the network or a remote. */
    fun isNetworkCommand(command: String): Boolean {
        for (segment in CommandRisk.splitSegments(command)) {
            if (segment.isEmpty()) continue
            val head = segment[0].substringAfterLast('/')
            if (head in NETWORK_HEADS) return true
            val subs = NETWORK_SUBS[head] ?: continue
            val sub = segment.drop(1).firstOrNull { !it.startsWith("-") }
            if (sub != null && sub in subs) return true
        }
        return false
    }

    /** The safe category one segment belongs to, or null. */
    internal fun categoryOfSegment(words: List<String>): Category? {
        if (words.isEmpty()) return null
        val head = words[0]
        val name = head.removePrefix("./").substringAfterLast('/')
        val args = words.drop(1)
        val sub = args.firstOrNull { !it.startsWith("-") }?.lowercase()
        return when (name) {
            "gradlew", "gradle" -> when {
                sub == null -> null
                sub.startsWith("test") || sub == "check" || sub == "connectedcheck" -> Category.TEST
                sub.startsWith("lint") -> Category.LINT
                sub.startsWith("assemble") || sub == "build" || sub.startsWith("bundle") ||
                    sub == "compilekotlin" || sub == "compilejava" -> Category.BUILD
                else -> null
            }
            "npm", "pnpm", "yarn", "bun" -> when {
                sub == "test" -> Category.TEST
                sub == "run" -> when (args.getOrNull(args.indexOfFirst { !it.startsWith("-") } + 1)?.lowercase()) {
                    "build" -> Category.BUILD
                    "test" -> Category.TEST
                    "lint", "check", "typecheck" -> Category.LINT
                    else -> null
                }
                sub == "build" -> Category.BUILD
                sub == "lint" -> Category.LINT
                else -> null
            }
            "cargo" -> when (sub) {
                "build", "check" -> Category.BUILD
                "test" -> Category.TEST
                "clippy", "fmt" -> Category.LINT
                else -> null
            }
            "go" -> when (sub) {
                "build" -> Category.BUILD
                "test" -> Category.TEST
                "vet" -> Category.LINT
                else -> null
            }
            "mvn", "mvnw" -> when (sub) {
                "package", "compile", "verify" -> Category.BUILD
                "test" -> Category.TEST
                else -> null
            }
            "make", "just" -> when (sub) {
                "build", "all" -> Category.BUILD
                "test", "check" -> Category.TEST
                "lint" -> Category.LINT
                else -> null
            }
            "pytest", "jest", "vitest" -> Category.TEST
            "eslint", "ruff", "flake8", "golangci-lint" -> Category.LINT
            "flutter", "dotnet" -> when (sub) {
                "build" -> Category.BUILD
                "test" -> Category.TEST
                "analyze" -> Category.LINT
                else -> null
            }
            "git" -> if (sub == "add" || sub == "commit") Category.GIT_LOCAL else null
            else -> null
        }
    }

    private fun segmentIsReadOnly(words: List<String>): Boolean =
        CommandRisk.classify(words.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" })
            .level == CommandRisk.Level.READ_ONLY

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
    ): Boolean {
        // A secret is about to enter the process: always ask, whatever else.
        if (hasVaultEnv) return true
        return when (level) {
            CommandRisk.Level.READ_ONLY -> false
            CommandRisk.Level.DANGEROUS -> confirmRisky || confirmChanges
            CommandRisk.Level.NORMAL -> when {
                covered -> false
                isNetwork && promptNetwork -> true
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

    /** Remember [prefix] for this conversation only; same validity as a project grant. */
    fun addSessionGrant(sessionId: String, prefix: String) {
        if (sessionId.isEmpty() || !ShellGrants.isGrantable(prefix)) return
        val current = _sessionGrants.value[sessionId].orEmpty()
        if (prefix in current || current.size >= ShellGrants.MAX_PER_PROJECT) return
        _sessionGrants.value = _sessionGrants.value + (sessionId to current + prefix)
    }

    fun sessionGrantsFor(sessionId: String): List<String> = _sessionGrants.value[sessionId].orEmpty()

    fun removeSessionGrant(sessionId: String, prefix: String) {
        val after = sessionGrantsFor(sessionId).filter { it != prefix }
        _sessionGrants.value = if (after.isEmpty()) {
            _sessionGrants.value - sessionId
        } else {
            _sessionGrants.value + (sessionId to after)
        }
    }

    fun clearSessionGrants(sessionId: String) {
        _sessionGrants.value = _sessionGrants.value - sessionId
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
        prefs(context).getBoolean(KEY_PROMPT_NETWORK, false)
    } catch (_: Exception) {
        false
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
