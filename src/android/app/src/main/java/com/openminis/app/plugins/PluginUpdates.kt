package com.openminis.app.plugins

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * [T-coding-m15-plugins] The rules around plugin updates: what a check
 * found, how it reads on screen, and what an update would do to the parts
 * of a plugin that can run something.
 *
 * A check only looks. It never installs: an update is always shown first
 * and confirmed by the user, one plugin or all of them.
 *
 * Pure JVM: no Android types, no network.
 */
object PluginUpdates {
    const val CURRENT = "current"
    const val AVAILABLE = "available"
    const val NO_SOURCE = "none"
    const val FAILED = "failed"

    /** What the last check of one plugin found. */
    data class State(
        val id: String,
        /** [CURRENT], [AVAILABLE], [NO_SOURCE] or [FAILED]. */
        val status: String,
        /** "1.0.0 → 1.1.0" or "1.0.0 (same version, content changed)" for [AVAILABLE]; else "". */
        val change: String = "",
        /** The reason for [FAILED] / [NO_SOURCE], or an extra remark. */
        val detail: String = "",
        val checkedAt: Long = 0L,
    )

    /** True when a plugin from this kind of source can be fetched again. A picked zip file cannot. */
    fun hasSource(sourceKind: String): Boolean = when (sourceKind) {
        PluginSources.KIND_URL, PluginSources.KIND_NPM, PluginSources.KIND_ARCHIVE, PluginSources.KIND_FOLDER -> true
        else -> false
    }

    const val NO_SOURCE_TEXT = "No update source: this plugin was installed from a zip file. Install the newer zip to update it."

    /** One line under a plugin's name or on its page. "" when it was never checked. */
    fun line(state: State?): String {
        if (state == null) return ""
        return when (state.status) {
            AVAILABLE -> "Update available: " + state.change
            CURRENT -> "Up to date"
            NO_SOURCE -> "No update source"
            else -> "Could not check: " + state.detail
        }
    }

    /** "2 updates available · 3 up to date · 1 could not be checked · 1 without an update source". */
    fun summary(states: Collection<State>): String {
        var available = 0
        var current = 0
        var failed = 0
        var none = 0
        for (s in states) {
            when (s.status) {
                AVAILABLE -> available++
                CURRENT -> current++
                NO_SOURCE -> none++
                else -> failed++
            }
        }
        val parts = ArrayList<String>()
        if (available > 0) parts.add(if (available == 1) "1 update available" else "$available updates available")
        if (current > 0) parts.add("$current up to date")
        if (failed > 0) parts.add("$failed could not be checked")
        if (none > 0) parts.add("$none without an update source")
        return if (parts.isEmpty()) "No plugins to check" else parts.joinToString(" · ")
    }

    /**
     * What installing [next] over the plugin recorded as [record] does to
     * its MCP servers, hooks and sub-agents, in plain lines for the update
     * dialog. [old] is what is installed now (null when unreadable).
     *
     * The rule itself is not here: the activator only ever applies a kind
     * whose current fingerprint equals the one the user allowed. These
     * lines say in advance what that rule will do.
     */
    fun surfaceChanges(record: PluginStore.Record, old: PluginBundle.Contents?, next: PluginBundle.Contents): List<String> {
        val out = ArrayList<String>()
        kind(out, "MCP servers", record.mcpAllowed, old?.mcp?.size ?: 0, old?.mcpFingerprint(), next.mcp.size, next.mcpFingerprint())
        kind(out, "Hooks", record.hooksAllowed, old?.hooks?.size ?: 0, old?.hooksFingerprint(), next.hooks.size, next.hooksFingerprint())
        // [batch3-lsp]
        kind(out, "Language servers", record.lspAllowed, old?.lsp?.size ?: 0, old?.lspFingerprint(), next.lsp.size, next.lspFingerprint())
        kind(out, "Sub-agents", record.agentsAllowed, old?.agents?.size ?: 0, old?.agentsFingerprint(), next.agents.size, next.agentsFingerprint())
        return out
    }

    private fun kind(out: MutableList<String>, label: String, allowed: String, oldCount: Int, oldPrint: String?, newCount: Int, newPrint: String) {
        val wasAllowed = allowed.isNotEmpty() && oldPrint != null && allowed == oldPrint
        if (newCount == 0) {
            if (oldCount > 0) out.add("$label: removed by this update" + (if (wasAllowed) " (they stop)." else "."))
            return
        }
        if (oldCount == 0) {
            out.add("$label: new in this update ($newCount). Off until you review and allow them.")
            return
        }
        if (oldPrint == newPrint) return
        if (wasAllowed) {
            out.add("$label: CHANGED. You allowed the current ones; after this update they are switched OFF until you review and allow the new list.")
        } else {
            out.add("$label: changed. They stay off until you review and allow them.")
        }
    }

    // --------------------------------------------------- repository revision

    private val COMMIT = Regex("^[0-9a-f]{40}$")

    /** [text] when it is a full commit id, else "". */
    fun commitOrEmpty(text: String?): String {
        val t = (text ?: "").trim().lowercase()
        return if (COMMIT.matches(t)) t else ""
    }

    /**
     * The commit id a repository archive was made from. Git writes it as
     * the zip file's comment (GitHub, GitLab and Gitea archives all carry
     * it), which lets a later check ask the host "is the branch still at
     * this commit?" instead of downloading everything again. "" when the
     * zip has no such comment.
     */
    fun zipCommit(zip: File): String {
        return try {
            RandomAccessFile(zip, "r").use { raf ->
                val length = raf.length()
                val tailSize = minOf(length, 65_557L).toInt()
                if (tailSize < 22) return ""
                val tail = ByteArray(tailSize)
                raf.seek(length - tailSize)
                raf.readFully(tail)
                var i = tailSize - 22
                while (i >= 0) {
                    if (tail[i].toInt() == 0x50 && tail[i + 1].toInt() == 0x4b && tail[i + 2].toInt() == 0x05 && tail[i + 3].toInt() == 0x06) {
                        val commentLength = (tail[i + 20].toInt() and 0xff) or ((tail[i + 21].toInt() and 0xff) shl 8)
                        if (i + 22 + commentLength <= tailSize) {
                            return commitOrEmpty(String(tail, i + 22, commentLength, Charsets.ISO_8859_1))
                        }
                    }
                    i--
                }
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    // ------------------------------------------------------------ storage

    fun encode(states: Collection<State>): String {
        val o = JSONObject()
        for (s in states) {
            o.put(
                s.id,
                JSONObject().put("status", s.status).put("change", s.change).put("detail", s.detail).put("checkedAt", s.checkedAt),
            )
        }
        return JSONObject().put("version", 1).put("plugins", o).toString(2)
    }

    fun decode(text: String?): Map<String, State> {
        val out = LinkedHashMap<String, State>()
        if (text == null || text.isBlank()) return out
        val plugins = try {
            JSONObject(text).optJSONObject("plugins")
        } catch (_: Exception) {
            null
        } ?: return out
        val keys = plugins.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val o = plugins.optJSONObject(id) ?: continue
            val status = o.optString("status", "")
            if (status != CURRENT && status != AVAILABLE && status != NO_SOURCE && status != FAILED) continue
            out[id] = State(id, status, o.optString("change", ""), o.optString("detail", ""), o.optLong("checkedAt", 0L))
        }
        return out
    }
}

/**
 * [T-coding-m15-plugins] Small files beside the plugin registry: what the
 * last update check found (`.updates.json`) and the few plugin settings
 * (`.settings.json`). Files only. Pure JVM.
 */
class PluginPrefs(private val root: File) {

    data class Settings(
        /** "" = the public npm registry. */
        val npmRegistry: String = "",
        /**
         * Off by default. When on, opening Settings › Plugins checks for
         * updates at most once a day. It only checks; it never installs.
         */
        val autoCheck: Boolean = false,
        val lastAutoCheck: Long = 0L,
    )

    private val lock = Any()
    private val updatesFile: File get() = File(root, UPDATES)
    private val settingsFile: File get() = File(root, SETTINGS)

    fun updates(): Map<String, PluginUpdates.State> = synchronized(lock) {
        try {
            if (updatesFile.isFile) PluginUpdates.decode(updatesFile.readText(Charsets.UTF_8)) else emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun putUpdate(state: PluginUpdates.State) = synchronized(lock) {
        val all = LinkedHashMap(updates())
        all[state.id] = state
        write(updatesFile, PluginUpdates.encode(all.values))
    }

    fun clearUpdate(id: String) = synchronized(lock) {
        val all = LinkedHashMap(updates())
        if (all.remove(id) != null) write(updatesFile, PluginUpdates.encode(all.values))
    }

    fun settings(): Settings = synchronized(lock) {
        try {
            if (!settingsFile.isFile) return@synchronized Settings()
            val o = JSONObject(settingsFile.readText(Charsets.UTF_8))
            Settings(o.optString("npmRegistry", ""), o.optBoolean("autoCheck", false), o.optLong("lastAutoCheck", 0L))
        } catch (_: Exception) {
            Settings()
        }
    }

    fun saveSettings(settings: Settings) = synchronized(lock) {
        write(
            settingsFile,
            JSONObject()
                .put("npmRegistry", settings.npmRegistry)
                .put("autoCheck", settings.autoCheck)
                .put("lastAutoCheck", settings.lastAutoCheck)
                .toString(2),
        )
    }

    private fun write(file: File, text: String) {
        root.mkdirs()
        val tmp = File(root, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        const val UPDATES = ".updates.json"
        const val SETTINGS = ".settings.json"

        /** True when an automatic check is due: the setting is on and the last one was a day or more ago. */
        fun autoCheckDue(settings: Settings, now: Long): Boolean =
            settings.autoCheck && (now - settings.lastAutoCheck >= 24L * 60 * 60 * 1000 || settings.lastAutoCheck > now)
    }
}
