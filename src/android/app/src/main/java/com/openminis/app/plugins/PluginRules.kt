package com.openminis.app.plugins

/**
 * [T-coding-m14-plugins] Names, limits and version rules for plugins.
 *
 * Pure: no Android types, so every rule here is covered by plain JVM tests.
 */
object PluginRules {
    const val ID_MIN = 2
    const val ID_MAX = 48
    const val NAME_MAX = 60
    const val VERSION_MAX = 32
    const val DESCRIPTION_MAX = 300
    const val AUTHOR_MAX = 80
    const val HOMEPAGE_MAX = 200

    const val MAX_SKILLS = 40
    const val MAX_COMMANDS = 40
    const val MAX_AGENTS = 9
    const val MAX_MCP_SERVERS = 12
    const val MAX_HOOKS = 20
    const val MAX_HOOK_COMMAND_CHARS = 2000
    const val MAX_MANIFEST_BYTES = 128L * 1024
    const val MAX_TEXT_FILE_BYTES = 512L * 1024

    /** Separates the plugin id from the skill's own folder name in `/var/minis/skills/<plugin>--<skill>`. */
    const val SKILL_ID_SEPARATOR = "--"

    /** Lower-case words joined by single dashes. Never contains [SKILL_ID_SEPARATOR]. */
    private val ID = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")

    /** Ids a plugin may not take: they read as part of the app. */
    val RESERVED_IDS: Set<String> = setOf(
        "builtin", "built-in", "minis", "openminis", "system", "user", "project", "plugin", "plugins",
        "skill-creator", "subagent-creator",
    )

    /** Why [id] cannot be a plugin id, or null when it can. */
    fun idError(id: String?): String? {
        if (id == null || id.isEmpty()) return "The plugin has no id."
        if (id.length < ID_MIN || id.length > ID_MAX) return "The plugin id must be $ID_MIN-$ID_MAX characters."
        if (!ID.matches(id)) return "The plugin id may only use lower-case letters, digits and single dashes."
        if (id in RESERVED_IDS) return "\"$id\" is reserved and cannot be a plugin id."
        return null
    }

    /** `My Cool_Plugin!` -> `my-cool-plugin`; empty when nothing usable is left. */
    fun slug(raw: String?, max: Int = ID_MAX): String {
        if (raw == null) return ""
        val sb = StringBuilder()
        var dash = false
        for (ch in raw.trim().lowercase()) {
            val ok = (ch in 'a'..'z') || (ch in '0'..'9')
            if (ok) {
                if (dash && sb.isNotEmpty()) sb.append('-')
                dash = false
                sb.append(ch)
            } else {
                dash = true
            }
            if (sb.length >= max) break
        }
        return sb.toString().trim('-')
    }

    /** One line, control characters removed, cut to [max]. */
    fun cleanLine(raw: String?, max: Int): String {
        if (raw == null) return ""
        val sb = StringBuilder()
        for (ch in raw) {
            if (ch == '\n' || ch == '\r' || ch == '\t') sb.append(' ') else if (ch >= ' ' && ch != '\u007f') sb.append(ch)
        }
        val line = sb.toString().trim().replace(Regex(" {2,}"), " ")
        return if (line.length <= max) line else line.substring(0, max - 1).trimEnd() + "…"
    }

    /**
     * Compare two version strings part by part (`1.10.0` > `1.9`). Numeric
     * parts compare as numbers, anything else as text; a missing part is 0.
     * A leading `v` is ignored. Returns <0, 0 or >0.
     */
    fun compareVersions(a: String?, b: String?): Int {
        val pa = versionParts(a)
        val pb = versionParts(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = if (i < pa.size) pa[i] else "0"
            val y = if (i < pb.size) pb[i] else "0"
            val nx = x.toLongOrNull()
            val ny = y.toLongOrNull()
            val c = if (nx != null && ny != null) nx.compareTo(ny) else if (nx != null) 1 else if (ny != null) -1 else x.compareTo(y)
            if (c != 0) return if (c < 0) -1 else 1
        }
        return 0
    }

    private fun versionParts(v: String?): List<String> {
        val t = (v ?: "").trim().lowercase().removePrefix("v")
        if (t.isEmpty()) return emptyList()
        // Build metadata after '+' never orders versions.
        val core = t.substringBefore('+')
        return core.split('.', '-', '_').filter { it.isNotEmpty() }.map { if (it.length > 18) it.substring(0, 18) else it }
    }

    /** "1.2.0 → 1.3.0", "1.2.0 (content changed)" or "1.2.0 (no change)". */
    fun versionChange(oldVersion: String, newVersion: String, contentChanged: Boolean): String {
        val c = compareVersions(oldVersion, newVersion)
        return when {
            c != 0 && c < 0 -> "$oldVersion → $newVersion"
            c != 0 -> "$oldVersion → $newVersion (older)"
            contentChanged -> "$oldVersion (same version, content changed)"
            else -> "$oldVersion (no change)"
        }
    }

    /** True when the app at [appVersion] satisfies the plugin's [minAppVersion]; unknown values pass. */
    fun appVersionOk(minAppVersion: String?, appVersion: String?): Boolean {
        if (minAppVersion.isNullOrBlank() || appVersion.isNullOrBlank()) return true
        return compareVersions(appVersion, minAppVersion) >= 0
    }
}

/** A plugin that cannot be read, installed or updated; [message] is shown to the user as is. */
class PluginException(message: String) : Exception(message)
