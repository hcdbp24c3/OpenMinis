package com.openminis.app.plugins

/**
 * [T-coding-m14-plugins] Tolerant reader for the metadata block at the top of
 * a SKILL.md, a command file or a sub-agent file:
 *
 *     ---
 *     name: release-notes
 *     description: >-
 *       Write release notes from the git log.
 *     version: 1.2.0
 *     when_to_use: The user asks for a changelog or release notes.
 *     triggers: [changelog, "release notes"]
 *     allowed-tools:
 *       - file_read
 *       - shell_execute
 *     ---
 *     body…
 *
 * It understands what such files use in practice: `key: value`, quoted
 * values, block scalars (`|`, `>`, with chomping marks), inline lists
 * (`[a, b]`) and dash lists. Nested maps are skipped. It never throws; a file
 * without a closed block has no metadata and its whole text is the body.
 * Pure: no Android types.
 */
object SkillFrontmatter {

    class Parsed(
        /** Keys lower-cased with `_` turned into `-`; scalar values. A list is joined with ", ". */
        val fields: Map<String, String>,
        /** List-valued keys, items in order. */
        val lists: Map<String, List<String>>,
        val body: String,
        val hasFrontmatter: Boolean,
    ) {
        fun value(key: String): String = fields[key] ?: ""

        fun list(key: String): List<String> {
            val l = lists[key]
            if (l != null) return l
            val v = fields[key] ?: return emptyList()
            if (v.isEmpty()) return emptyList()
            return v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }

        val name: String get() = value("name")
        val description: String get() = value("description")
        val version: String get() = value("version")

        /** `when-to-use`, else the `triggers` list as one line; empty when the file has neither. */
        val whenToUse: String
            get() {
                val w = value("when-to-use")
                if (w.isNotEmpty()) return w
                val t = list("triggers")
                return if (t.isEmpty()) "" else t.joinToString(", ")
            }
    }

    private fun unquote(raw: String): String {
        val v = raw.trim()
        if (v.length >= 2) {
            val f = v[0]
            val l = v[v.length - 1]
            if ((f == '"' && l == '"') || (f == '\'' && l == '\'')) return v.substring(1, v.length - 1).trim()
        }
        return v
    }

    /** `[a, "b c", d]` -> items; null when [raw] is not an inline list. */
    private fun inlineList(raw: String): List<String>? {
        val v = raw.trim()
        if (v.length < 2 || v[0] != '[' || v[v.length - 1] != ']') return null
        val inner = v.substring(1, v.length - 1)
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote = 0.toChar()
        for (ch in inner) {
            if (quote != 0.toChar()) {
                if (ch == quote) quote = 0.toChar() else cur.append(ch)
            } else if (ch == '"' || ch == '\'') {
                quote = ch
            } else if (ch == ',') {
                val item = cur.toString().trim()
                if (item.isNotEmpty()) out.add(item)
                cur.setLength(0)
            } else {
                cur.append(ch)
            }
        }
        val last = cur.toString().trim()
        if (last.isNotEmpty()) out.add(last)
        return out
    }

    private fun normalKey(raw: String): String = raw.trim().lowercase().replace('_', '-')

    fun parse(text: String?): Parsed {
        val source = (text ?: "").removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val lines = source.split('\n')
        var first = 0
        while (first < lines.size && lines[first].trim().isEmpty()) first++
        if (first >= lines.size || lines[first].trim() != "---") {
            return Parsed(emptyMap(), emptyMap(), source.trim('\n'), false)
        }
        var end = -1
        for (i in first + 1 until lines.size) {
            if (lines[i].trim() == "---") {
                end = i
                break
            }
        }
        if (end < 0) return Parsed(emptyMap(), emptyMap(), source.trim('\n'), false)

        val fields = LinkedHashMap<String, String>()
        val lists = LinkedHashMap<String, List<String>>()
        var i = first + 1
        while (i < end) {
            val line = lines[i]
            // Only top-level keys: an indented or dash line here belongs to something we skipped.
            if (line.isEmpty() || line[0].isWhitespace() || line[0] == '#' || line[0] == '-') {
                i++
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                i++
                continue
            }
            val key = normalKey(line.substring(0, colon))
            val raw = line.substring(colon + 1).trim()
            i++
            if (raw.startsWith("|") || raw.startsWith(">")) {
                val fold = raw.startsWith(">")
                val block = ArrayList<String>()
                while (i < end && (lines[i].isEmpty() || lines[i][0].isWhitespace())) {
                    block.add(lines[i].trim())
                    i++
                }
                fields[key] = if (fold) {
                    block.filter { it.isNotEmpty() }.joinToString(" ")
                } else {
                    block.joinToString("\n").trim('\n')
                }
                continue
            }
            if (raw.isEmpty()) {
                // A dash list, a nested map (skipped) or an empty value.
                val items = ArrayList<String>()
                var nested = false
                while (i < end && (lines[i].isEmpty() || lines[i][0].isWhitespace() || lines[i].startsWith("-"))) {
                    val t = lines[i].trim()
                    if (t.startsWith("- ") || t == "-") {
                        val item = unquote(t.removePrefix("-"))
                        if (item.isNotEmpty()) items.add(item)
                    } else if (t.isNotEmpty()) {
                        nested = true
                    }
                    i++
                }
                if (items.isNotEmpty() && !nested) {
                    lists[key] = items
                    fields[key] = items.joinToString(", ")
                } else {
                    fields[key] = ""
                }
                continue
            }
            val inline = inlineList(raw)
            if (inline != null) {
                lists[key] = inline
                fields[key] = inline.joinToString(", ")
            } else {
                // A plain value may continue on more-indented lines.
                val sb = StringBuilder(unquote(raw))
                while (i < end && lines[i].isNotEmpty() && lines[i][0].isWhitespace() && !lines[i].trim().startsWith("#")) {
                    sb.append(' ').append(lines[i].trim())
                    i++
                }
                fields[key] = sb.toString()
            }
        }
        val body = if (end + 1 < lines.size) lines.subList(end + 1, lines.size).joinToString("\n").trim('\n') else ""
        return Parsed(fields, lists, body, true)
    }

    /** The first non-empty line of [body] without Markdown markers, cut to [max]. */
    fun firstLine(body: String, max: Int): String {
        for (raw in body.split('\n')) {
            val line = raw.trim().trimStart('#', ' ', '-', '*', '>').trim()
            if (line.isNotEmpty()) return PluginRules.cleanLine(line, max)
        }
        return ""
    }

    private fun yamlLine(value: String): String {
        val v = PluginRules.cleanLine(value, 2000)
        val plain = v.isNotEmpty() && v[0].isLetterOrDigit() && !v.contains(": ") && !v.contains(" #") && !v.endsWith(":")
        return if (plain) v else "\"" + v.replace("\\", "\\\\").replace("\"", "'") + "\""
    }

    /**
     * A SKILL.md with a fresh metadata block; [extra] keys come after name,
     * description and version. Written the way the app's own SKILL.md reader
     * takes it: a plain `name:` line (that reader does not strip quotes) and
     * the description as a folded block.
     */
    fun compose(name: String, description: String, version: String, extra: List<Pair<String, String>>, body: String): String {
        val sb = StringBuilder()
        sb.append("---\n")
        sb.append("name: ").append(PluginRules.cleanLine(name, 200)).append('\n')
        sb.append("description: >-\n  ").append(PluginRules.cleanLine(description, 2000)).append('\n')
        val v = PluginRules.cleanLine(version, PluginRules.VERSION_MAX)
        if (v.isNotEmpty()) sb.append("version: ").append(v).append('\n')
        for (pair in extra) {
            if (pair.second.isEmpty()) continue
            sb.append(pair.first).append(": ").append(yamlLine(pair.second)).append('\n')
        }
        sb.append("---\n")
        sb.append(body.trim('\n')).append('\n')
        return sb.toString()
    }
}
