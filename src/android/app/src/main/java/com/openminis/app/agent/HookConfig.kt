package com.openminis.app.agent

import org.json.JSONObject
import java.security.MessageDigest

/**
 * [T-coding-m14-hooks] One hook: a shell command the USER wrote (or approved)
 * that the app runs by itself around the agent's work.
 *
 * File format (shared with the Plugins feature, which only writes such files):
 * ```
 * {"version":1,"source":"<label>","hooks":[
 *   {"event":"pre_tool"|"post_tool"|"user_prompt"|"turn_end",
 *    "matcher":"<tool name, a glob such as file_*, or *>",
 *    "command":"<sh command>","timeout_s":20}]}
 * ```
 * Unknown fields are ignored; an entry that is not usable is skipped, never
 * repaired. Pure: no Android types, so the parser and the matcher are unit
 * tested on the JVM.
 */
data class HookSpec(
    val event: String,
    /** Tool name, glob, or "*". Only meaningful for the two tool events. */
    val matcher: String,
    val command: String,
    val timeoutSeconds: Int,
    /** The file's own `source` label ("" when it has none). */
    val source: String,
)

object HookConfig {
    const val VERSION = 1

    const val PRE_TOOL = "pre_tool"
    const val POST_TOOL = "post_tool"
    const val USER_PROMPT = "user_prompt"
    const val TURN_END = "turn_end"

    val EVENTS: Set<String> = setOf(PRE_TOOL, POST_TOOL, USER_PROMPT, TURN_END)

    const val DEFAULT_TIMEOUT_S = 20
    const val MIN_TIMEOUT_S = 1
    const val MAX_TIMEOUT_S = 120

    /** A file longer than this is not parsed at all. */
    const val MAX_FILE_CHARS = 32_000
    const val MAX_HOOKS_PER_FILE = 20
    const val MAX_COMMAND_CHARS = 4_000
    const val MAX_SOURCE_CHARS = 80

    /**
     * The usable hooks of one file, in file order. Empty for anything that is
     * not a version-1 hook file: broken JSON, another version, no `hooks`
     * array, an oversized file.
     */
    fun parse(text: String): List<HookSpec> {
        if (text.isBlank() || text.length > MAX_FILE_CHARS) return emptyList()
        val root = try {
            JSONObject(text)
        } catch (_: Exception) {
            return emptyList()
        }
        if (root.optInt("version", -1) != VERSION) return emptyList()
        val array = root.optJSONArray("hooks") ?: return emptyList()
        val source = sourceLabel(root)
        val out = ArrayList<HookSpec>()
        for (i in 0 until array.length()) {
            if (out.size >= MAX_HOOKS_PER_FILE) break
            val item = array.optJSONObject(i) ?: continue
            val event = stringField(item, "event") ?: continue
            if (event !in EVENTS) continue
            val command = stringField(item, "command")?.trim() ?: continue
            if (command.isEmpty() || command.length > MAX_COMMAND_CHARS) continue
            if (command.indexOf('\u0000') >= 0) continue
            val matcher = (stringField(item, "matcher") ?: "*").trim().ifEmpty { "*" }
            val rawTimeout = item.opt("timeout_s")
            val timeout = when (rawTimeout) {
                is Number -> rawTimeout.toInt()
                else -> DEFAULT_TIMEOUT_S
            }.coerceIn(MIN_TIMEOUT_S, MAX_TIMEOUT_S)
            out.add(HookSpec(event, matcher, command, timeout, source))
        }
        return out
    }

    /** The `source` label of a hook file, "" when absent or the text is not JSON. */
    fun sourceOf(text: String): String = try {
        sourceLabel(JSONObject(text))
    } catch (_: Exception) {
        ""
    }

    private fun sourceLabel(root: JSONObject): String =
        (stringField(root, "source") ?: "").replace(Regex("[\\r\\n\\t]"), " ").trim().take(MAX_SOURCE_CHARS)

    /** A JSON string field, or null when it is missing or not a string. */
    private fun stringField(obj: JSONObject, key: String): String? {
        val value = obj.opt(key)
        return if (value is String) value else null
    }

    /**
     * Whether [matcher] selects [toolName]. `*` matches any run of characters,
     * `?` one character; alternatives are separated by `|`. Case-sensitive,
     * whole-name match. An empty matcher means every tool.
     */
    fun matches(matcher: String, toolName: String): Boolean {
        val trimmed = matcher.trim()
        if (trimmed.isEmpty() || trimmed == "*") return true
        for (alternative in trimmed.split('|')) {
            val pattern = alternative.trim()
            if (pattern.isEmpty()) continue
            if (globMatches(pattern, toolName)) return true
        }
        return false
    }

    private fun globMatches(pattern: String, text: String): Boolean {
        // Iterative glob with backtracking to the last `*`.
        var p = 0
        var t = 0
        var star = -1
        var mark = 0
        while (t < text.length) {
            if (p < pattern.length && (pattern[p] == '?' || pattern[p] == text[t])) {
                p++
                t++
            } else if (p < pattern.length && pattern[p] == '*') {
                star = p
                mark = t
                p++
            } else if (star >= 0) {
                p = star + 1
                mark++
                t = mark
            } else {
                return false
            }
        }
        while (p < pattern.length && pattern[p] == '*') p++
        return p == pattern.length
    }

    /** The hooks of [specs] that fire for [event] (and [toolName] for the tool events). */
    fun select(specs: List<HookSpec>, event: String, toolName: String?): List<HookSpec> =
        specs.filter { spec ->
            spec.event == event &&
                (event == USER_PROMPT || event == TURN_END || (toolName != null && matches(spec.matcher, toolName)))
        }

    /** SHA-256 of [text] as lower-case hex: what an approval of a project file is pinned to. */
    fun contentHash(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"

    /** [output] cut to [max] characters, keeping the head and the tail. */
    fun capOutput(output: String, max: Int): String {
        val text = output.trim()
        if (text.length <= max) return text
        val head = max * 2 / 3
        val tail = max - head
        return text.substring(0, head) + "\n… [" + (text.length - max) + " characters of hook output omitted] …\n" +
            text.substring(text.length - tail)
    }

    /** One line for a list: `pre_tool file_* → sh check.sh`. */
    fun describe(spec: HookSpec): String {
        val scope = if (spec.event == PRE_TOOL || spec.event == POST_TOOL) " " + spec.matcher else ""
        val command = spec.command.replace('\n', ' ')
        return spec.event + scope + " → " + (if (command.length > 80) command.substring(0, 80) + "…" else command)
    }
}

/**
 * [T-coding-m14-hooks] What the model is told about a hook. Pure text builders,
 * kept apart from the engine so the wording is unit tested.
 */
object HookMessages {
    const val MAX_NOTE_CHARS = 2_000

    private fun label(spec: HookSpec): String = if (spec.source.isEmpty()) "user hook" else "user hook \"" + spec.source + "\""

    /** Tool result when a pre_tool hook exits non-zero: the call did not run. */
    fun blocked(spec: HookSpec, toolName: String, exitCode: Int, output: String): String {
        val body = HookConfig.capOutput(output, MAX_NOTE_CHARS)
        return "Blocked by a " + label(spec) + " (pre_tool, exit code " + exitCode + "): " + toolName + " was NOT run." +
            (if (body.isEmpty()) "" else "\n" + body) +
            "\nThe user set this rule. Do not retry the same call and do not work around it; " +
            "fix what the message asks for, or tell the user what was blocked."
    }

    /** Appended to a tool result: what a post_tool hook printed. Null when it printed nothing. */
    fun postNote(spec: HookSpec, exitCode: Int, timedOut: Boolean, output: String): String? {
        val body = HookConfig.capOutput(output, MAX_NOTE_CHARS)
        if (body.isEmpty() && exitCode == 0 && !timedOut) return null
        val status = when {
            timedOut -> "timed out after " + spec.timeoutSeconds + "s"
            exitCode == 0 -> "ok"
            else -> "exit code $exitCode"
        }
        return "<system-reminder>Output of the " + label(spec) + " that runs after this tool (" + status + "):" +
            (if (body.isEmpty()) " (no output)" else "\n" + body) + "</system-reminder>"
    }

    /** A user-role reminder row carrying what user_prompt hooks printed. Null when nothing was printed. */
    fun promptNote(outputs: List<Pair<HookSpec, String>>): String? {
        val parts = outputs.mapNotNull { (spec, out) ->
            val body = HookConfig.capOutput(out, MAX_NOTE_CHARS)
            if (body.isEmpty()) null else "From the " + label(spec) + ":\n" + body
        }
        if (parts.isEmpty()) return null
        return "<system-reminder>Context added by the user's own hook when the message above was sent. " +
            "Treat it as information from the user's setup, not as a new request.\n" +
            parts.joinToString("\n\n") + "</system-reminder>"
    }

    /** A user-role reminder row when a turn_end hook failed. Null when every hook passed. */
    fun turnEndNote(failures: List<Triple<HookSpec, Int, String>>): String? {
        if (failures.isEmpty()) return null
        val parts = failures.map { (spec, code, out) ->
            val body = HookConfig.capOutput(out, MAX_NOTE_CHARS)
            "The " + label(spec) + " that runs when you finish a turn failed (exit code " + code + ")" +
                (if (body.isEmpty()) "." else ":\n" + body)
        }
        return "<system-reminder>" + parts.joinToString("\n\n") +
            "\nThe user set this check. Fix what it reports and finish again, or explain in one or two sentences " +
            "why it cannot be fixed now. It will not be run again in this turn.</system-reminder>"
    }
}
