package com.openminis.app.agent

/**
 * [T-coding-m13-learn] The rules a skill written by the agent must obey, as pure
 * functions: what a name may look like, how large the parts may be, how a
 * SKILL.md is put together and taken apart, and how a targeted edit is applied.
 *
 * Nothing here touches a file or an Android type, so every rule is unit-tested
 * on the JVM. [LearnedSkillStore] does the file work on top of these.
 */
object LearnedSkillRules {

    const val NAME_MIN = 3
    const val NAME_MAX = 48

    const val DESCRIPTION_MIN = 20
    const val DESCRIPTION_MAX = 300

    const val BODY_MIN = 80

    /** Characters. A skill is read into the context whenever it is used, so it stays small. */
    const val BODY_MAX = 20_000

    /** How many skills the agent may have written at once; beyond it, it must patch or retire one. */
    const val MAX_LEARNED_SKILLS = 60

    /** Earlier versions kept per skill. */
    const val HISTORY_KEEP = 5

    /** Longest id accepted for a skill that already exists (installed ones are not always slugs). */
    const val EXISTING_ID_MAX = 96

    const val ORIGIN_AGENT = "agent"
    const val ORIGIN_USER = "user"

    private val SLUG = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")

    /** Why [raw] cannot be the name of a NEW skill, or null when it can. */
    fun nameError(raw: String?): String? {
        val name = raw ?: ""
        if (name.isEmpty()) return "Error: 'name' is required."
        if (name.length < NAME_MIN || name.length > NAME_MAX) {
            return "Error: 'name' must be $NAME_MIN to $NAME_MAX characters, got ${name.length}."
        }
        if (!SLUG.matches(name)) {
            return "Error: 'name' must be a lowercase slug: letters a-z, digits and single hyphens " +
                "(for example: flutter-release-build). No spaces, dots, slashes or leading/trailing hyphens."
        }
        return null
    }

    /**
     * Why [raw] cannot name an EXISTING skill directory, or null when it can.
     * Looser than [nameError] (installed skills use capitals, dots and
     * underscores), but still a single path segment that cannot leave the
     * skills directory.
     */
    fun existingIdError(raw: String?): String? {
        val id = raw ?: ""
        if (id.isEmpty()) return "Error: 'name' is required."
        if (id.length > EXISTING_ID_MAX) return "Error: 'name' is too long."
        if (id.startsWith(".")) return "Error: 'name' must not start with a dot."
        for (ch in id) {
            val ok = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '-' || ch == '_' || ch == '.'
            if (!ok) return "Error: 'name' must be a single directory name without slashes or spaces."
        }
        if (id.contains("..")) return "Error: 'name' must not contain '..'."
        return null
    }

    fun descriptionError(raw: String?): String? {
        val d = raw?.trim() ?: ""
        if (d.isEmpty()) return "Error: 'description' is required: one line saying what the skill does and when to use it."
        if (d.indexOf('\n') >= 0 || d.indexOf('\r') >= 0) return "Error: 'description' must be a single line."
        if (d.length < DESCRIPTION_MIN || d.length > DESCRIPTION_MAX) {
            return "Error: 'description' must be $DESCRIPTION_MIN to $DESCRIPTION_MAX characters, got ${d.length}."
        }
        if (d.startsWith("|") || d.startsWith(">")) return "Error: 'description' must be plain text."
        return null
    }

    fun bodyError(raw: String?): String? {
        val b = raw?.trim() ?: ""
        if (b.isEmpty()) return "Error: 'content' is required: the Markdown body of the skill."
        if (b.startsWith("---")) {
            return "Error: 'content' must be the Markdown body only, without the '---' frontmatter block " +
                "(name and description are separate parameters)."
        }
        if (b.indexOf('\u0000') >= 0) return "Error: 'content' must be text."
        if (b.length < BODY_MIN) {
            return "Error: 'content' is too short (${b.length} characters, minimum $BODY_MIN). " +
                "A skill needs when to use it, the procedure, pitfalls and how to verify."
        }
        if (b.length > BODY_MAX) {
            return "Error: 'content' is too long (${b.length} characters, maximum $BODY_MAX). " +
                "Keep the procedure and cut background the model already knows."
        }
        return null
    }

    private val SECRET_PATTERNS: List<Pair<String, Regex>> = listOf(
        "a private key block" to Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        "an API key" to Regex("\\bsk-[A-Za-z0-9_-]{24,}"),
        "a GitHub token" to Regex("\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{30,}"),
        "a GitHub token" to Regex("\\bgithub_pat_[A-Za-z0-9_]{30,}"),
        "an AWS access key" to Regex("\\bAKIA[0-9A-Z]{16}\\b"),
        "a Google API key" to Regex("\\bAIza[0-9A-Za-z_-]{35}\\b"),
        "a Slack token" to Regex("\\bxox[baprs]-[A-Za-z0-9-]{20,}"),
    )

    /**
     * What kind of secret [text] appears to contain, or null. The answer names
     * the KIND only and never the value, so it is safe to return to the model.
     */
    fun secretFinding(text: String): String? {
        for ((label, pattern) in SECRET_PATTERNS) {
            if (pattern.containsMatchIn(text)) return label
        }
        return null
    }

    // ------------------------------------------------------------ SKILL.md

    /** A SKILL.md split at its frontmatter fences. [front] holds the lines between them. */
    data class Split(val front: List<String>, val body: String)

    /** Splits [content] at the `---` fences, or null when it has no frontmatter block. */
    fun split(content: String): Split? {
        val trimmed = content.removePrefix("\uFEFF").trimStart()
        if (!trimmed.startsWith("---")) return null
        val lines = trimmed.lines()
        if (lines.isEmpty() || lines[0].trim() != "---") return null
        var end = -1
        for (i in 1 until lines.size) {
            if (lines[i].trim() == "---") {
                end = i
                break
            }
        }
        if (end < 0) return null
        val front = lines.subList(1, end).toList()
        val body = if (end + 1 < lines.size) lines.subList(end + 1, lines.size).joinToString("\n").trim('\n') else ""
        return Split(front, body)
    }

    /** The value of a one-line `key: value` entry in [front], or null. Block scalars give null. */
    fun frontValue(front: List<String>, key: String): String? {
        for (line in front) {
            if (line.isEmpty() || line[0].isWhitespace()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            if (!line.substring(0, colon).trim().equals(key, ignoreCase = true)) continue
            val value = line.substring(colon + 1).trim()
            if (value.startsWith("|") || value.startsWith(">")) return null
            return value
        }
        return null
    }

    /**
     * [front] with `key: value` set. An existing entry is replaced in place,
     * together with the indented continuation lines of a block scalar; a new
     * key is appended. Entries for other keys are kept exactly as they were.
     */
    fun setFrontValue(front: List<String>, key: String, value: String): List<String> {
        val out = ArrayList<String>(front.size + 1)
        var i = 0
        var done = false
        while (i < front.size) {
            val line = front[i]
            val colon = line.indexOf(':')
            val isKey = !done && line.isNotEmpty() && !line[0].isWhitespace() && colon > 0 &&
                line.substring(0, colon).trim().equals(key, ignoreCase = true)
            if (!isKey) {
                out.add(line)
                i++
                continue
            }
            out.add("$key: $value")
            done = true
            i++
            // Drop the continuation of a block scalar or a wrapped value.
            while (i < front.size && (front[i].isEmpty() || front[i][0].isWhitespace())) i++
        }
        if (!done) out.add("$key: $value")
        return out
    }

    fun join(front: List<String>, body: String): String =
        "---\n" + front.joinToString("\n") + "\n---\n\n" + body.trim('\n') + "\n"

    /** A complete SKILL.md for a skill the agent wrote. [createdDay]/[updatedDay] are ISO dates. */
    fun compose(
        name: String,
        description: String,
        body: String,
        version: String,
        createdDay: String,
        updatedDay: String,
        origin: String = ORIGIN_AGENT,
    ): String = join(
        listOf(
            "name: $name",
            "description: ${description.trim()}",
            "version: $version",
            "origin: $origin",
            "created: $createdDay",
            "updated: $updatedDay",
        ),
        body,
    )

    /** `1.0.3` → `1.0.4`. Anything that is not three dot-separated numbers is returned unchanged. */
    fun bumpVersion(version: String?): String {
        val v = version?.trim() ?: ""
        val parts = v.split('.')
        if (parts.size != 3) return if (v.isEmpty()) "1.0.0" else v
        val last = parts[2].toIntOrNull() ?: return v
        if (parts[0].toIntOrNull() == null || parts[1].toIntOrNull() == null) return v
        return parts[0] + "." + parts[1] + "." + (last + 1)
    }

    // -------------------------------------------------------- targeted edit

    data class Replaced(val text: String?, val error: String?, val count: Int)

    /**
     * [body] with [oldString] replaced by [newString]. The match must be exact
     * and, unless [replaceAll], unique: an ambiguous edit is refused rather than
     * applied to the first hit.
     */
    fun replaceIn(body: String, oldString: String, newString: String, replaceAll: Boolean): Replaced {
        if (oldString.isEmpty()) return Replaced(null, "Error: 'old_string' must not be empty.", 0)
        if (oldString == newString) return Replaced(null, "Error: 'old_string' and 'new_string' are identical.", 0)
        var count = 0
        var from = 0
        while (true) {
            val at = body.indexOf(oldString, from)
            if (at < 0) break
            count++
            from = at + oldString.length
        }
        if (count == 0) {
            return Replaced(
                null,
                "Error: 'old_string' was not found in the skill. View the skill first and copy the text exactly.",
                0,
            )
        }
        if (count > 1 && !replaceAll) {
            return Replaced(
                null,
                "Error: 'old_string' occurs $count times. Include more surrounding text so it is unique, or pass replace_all=true.",
                count,
            )
        }
        return Replaced(body.replace(oldString, newString), null, count)
    }
}
