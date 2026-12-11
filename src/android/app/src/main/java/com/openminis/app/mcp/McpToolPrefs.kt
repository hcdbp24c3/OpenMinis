package com.openminis.app.mcp

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * [T-coding-m15-mcp-tokens] Which tools of an MCP server are switched off.
 *
 * A switched-off tool costs nothing: `minis-mcp-cli` (the only way the model
 * reaches MCP) leaves it out of `tools` and `schema` and refuses to `call`
 * it. Everything is on unless listed here.
 *
 * Stored in its own file next to servers.json,
 * `minis-global/mcp-servers/tool-prefs.json` (the guest sees it as
 * `/var/minis/mcp-servers/tool-prefs.json`):
 *
 *     {"disabled": {"<server>": ["tool_a", "tool_b"]}}
 *
 * The app is the only writer; the CLI only reads (utils/toolcache.py,
 * `disabled_tools`). It is deliberately not a field of a servers.json entry:
 * that entry is rebuilt from the edit form on every save, which would drop
 * the list.
 */
class McpToolPrefs(private val file: File) {

    private val lock = Any()
    private var cache: Map<String, Set<String>>? = null

    private fun load(): Map<String, Set<String>> {
        cache?.let { return it }
        val text = try {
            if (file.exists()) file.readText() else ""
        } catch (e: Exception) {
            ""
        }
        val parsed = parse(text)
        cache = parsed
        return parsed
    }

    private fun store(map: Map<String, Set<String>>) {
        cache = map
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(render(map))
            if (!tmp.renameTo(file)) {
                file.writeText(render(map))
                tmp.delete()
            }
        } catch (e: Exception) {
            // Keep the in-memory value; the next change tries again.
        }
    }

    /** Names of the tools switched off for [server]. */
    fun disabled(server: String): Set<String> = synchronized(lock) { load()[server] ?: emptySet() }

    fun isEnabled(server: String, tool: String): Boolean = !disabled(server).contains(tool)

    fun setEnabled(server: String, tool: String, enabled: Boolean) {
        synchronized(lock) {
            val map = HashMap(load())
            val names = HashSet(map[server] ?: emptySet())
            val changed = if (enabled) names.remove(tool) else names.add(tool)
            if (!changed) return
            if (names.isEmpty()) map.remove(server) else map[server] = names
            store(map)
        }
    }

    /** Drop every switch of [server] (the server was deleted). */
    fun forget(server: String) {
        synchronized(lock) {
            val map = HashMap(load())
            if (map.remove(server) != null) store(map)
        }
    }

    companion object {
        const val FILE_NAME = "tool-prefs.json"

        private val instances = HashMap<String, McpToolPrefs>()

        /** One instance per file, so every screen sees the same switches. */
        fun forContext(context: Context): McpToolPrefs {
            val file = File(context.applicationContext.filesDir, "minis-global/mcp-servers/$FILE_NAME")
            return synchronized(instances) {
                instances.getOrPut(file.absolutePath) { McpToolPrefs(file) }
            }
        }

        /** Tolerant: anything that is not the expected shape reads as "nothing off". */
        fun parse(text: String): Map<String, Set<String>> {
            if (text.isBlank()) return emptyMap()
            val root = try {
                JSONObject(text)
            } catch (e: Exception) {
                return emptyMap()
            }
            val disabled = root.optJSONObject("disabled") ?: return emptyMap()
            val out = HashMap<String, Set<String>>()
            val keys = disabled.keys()
            while (keys.hasNext()) {
                val server = keys.next()
                val arr = disabled.optJSONArray(server) ?: continue
                val names = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val value = arr.opt(i)
                    if (value is String && value.isNotEmpty()) names.add(value)
                }
                if (names.isNotEmpty()) out[server] = names
            }
            return out
        }

        /**
         * Sorted and written by hand, so the same switches always produce the
         * same bytes (JSONObject does not promise a key order everywhere).
         */
        fun render(map: Map<String, Set<String>>): String {
            val sb = StringBuilder("{\"disabled\":{")
            var firstServer = true
            for (server in map.keys.sorted()) {
                val names = map[server] ?: continue
                if (names.isEmpty()) continue
                if (!firstServer) sb.append(',')
                firstServer = false
                sb.append(JSONObject.quote(server)).append(":[")
                sb.append(names.sorted().joinToString(",") { JSONObject.quote(it) })
                sb.append(']')
            }
            return sb.append("}}").toString()
        }
    }
}
