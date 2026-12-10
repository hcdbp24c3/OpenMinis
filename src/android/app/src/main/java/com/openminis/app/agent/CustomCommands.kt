package com.openminis.app.agent

import android.content.Context
import com.openminis.app.sandbox.PRootKernel
import java.io.File

/**
 * [T-coding-m13-commands] Slash commands the user writes as Markdown files.
 *
 * A file `<name>.md` in one of two folders becomes `/<name>` in the "/" menu:
 *  - `<project>/.minis/commands/` — for the conversation's project;
 *  - `/var/minis/commands/` — for every conversation.
 * A project file wins over a shared one with the same name.
 *
 * The file is the prompt. An optional front matter block at the top may carry
 * `description:` (the menu subtitle) and `argument-hint:`:
 *
 *     ---
 *     description: Cut a release
 *     argument-hint: <version>
 *     ---
 *     Bump the version to $ARGUMENTS, update CHANGELOG.md and …
 *
 * Like the built-in prompt commands ([CodingCommands]) a tap only FILLS the
 * message box: whatever was already typed replaces `$ARGUMENTS` (or is kept
 * below the prompt when the file has no placeholder), and the user reads the
 * text and sends it. That is the guardrail — a command file in a cloned
 * repository is someone else's text, and nothing from it reaches the model
 * until the user has seen it and pressed send. Nothing in a file is executed:
 * there is no shell interpolation and no tool allowlist to trust.
 *
 * Names that collide with a built-in command are ignored, as are files that
 * are too big, empty or binary.
 *
 * [T-coding-m14-plugins] An installed, enabled plugin can bring command files
 * too (Settings > Plugins). They behave exactly the same - a tap only fills
 * the message box - are labelled with the plugin's name in the menu, and
 * lose to a project or shared file of the same name.
 */
object CustomCommands {
    const val PROJECT_SUBDIR = ".minis/commands"
    const val SHARED_DIR = "/var/minis/commands"
    const val ID_PREFIX = "cmd:"
    const val ARGUMENTS = "\$ARGUMENTS"

    const val MAX_FILES_PER_DIR = 40
    const val MAX_FILE_BYTES = 16_384L
    const val MAX_NAME_CHARS = 32
    const val MAX_DESCRIPTION_CHARS = 120
    private const val CACHE_MS = 3_000L

    // [T-coding-m14-plugins] PLUGIN: a command file that came with an installed, enabled plugin.
    enum class Source { PROJECT, SHARED, PLUGIN }

    data class Command(
        val name: String,
        val description: String,
        val argumentHint: String,
        val prompt: String,
        val source: Source,
        /** [T-coding-m14-plugins] The plugin's name when [source] is PLUGIN, else empty. */
        val origin: String = "",
    ) {
        val id: String get() = ID_PREFIX + name
    }

    private val NAME = Regex("^[a-z0-9][a-z0-9_-]*$")

    // ------------------------------------------------------------------ pure

    /** `Release-Notes.md` → `release-notes`; null when the file name cannot be a command. */
    fun nameFromFile(fileName: String): String? {
        if (!fileName.endsWith(".md", ignoreCase = true)) return null
        val stem = fileName.substring(0, fileName.length - 3).lowercase()
        if (stem.isEmpty() || stem.length > MAX_NAME_CHARS) return null
        return if (NAME.matches(stem)) stem else null
    }

    private fun unquote(value: String): String {
        val v = value.trim()
        if (v.length >= 2 && ((v.first() == '"' && v.last() == '"') || (v.first() == '\'' && v.last() == '\''))) {
            return v.substring(1, v.length - 1).trim()
        }
        return v
    }

    private fun firstLine(text: String, max: Int): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: ""
        val plain = line.trimStart('#', ' ', '-', '*', '>').trim()
        return if (plain.length <= max) plain else plain.take(max - 1).trimEnd() + "…"
    }

    /**
     * Turn the text of `<fileName>` into a command. Null when the name is not
     * usable, the body is empty, or the text looks binary.
     */
    fun parse(fileName: String, text: String, source: Source): Command? {
        val name = nameFromFile(fileName) ?: return null
        if (text.indexOf('\u0000') >= 0) return null
        val normal = text.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")
        var description = ""
        var hint = ""
        var body = normal
        val lines = normal.split('\n')
        if (lines.isNotEmpty() && lines[0].trim() == "---") {
            var end = -1
            for (i in 1 until lines.size) {
                if (lines[i].trim() == "---") {
                    end = i
                    break
                }
            }
            // An unterminated block is not front matter: the whole file is the prompt.
            if (end > 0) {
                for (i in 1 until end) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = unquote(line.substring(colon + 1))
                    when (key) {
                        "description" -> description = value
                        "argument-hint", "argument_hint" -> hint = value
                    }
                }
                body = lines.subList(end + 1, lines.size).joinToString("\n")
            }
        }
        val prompt = body.trim()
        if (prompt.isEmpty()) return null
        if (description.isEmpty()) description = firstLine(prompt, MAX_DESCRIPTION_CHARS)
        if (description.length > MAX_DESCRIPTION_CHARS) {
            description = description.take(MAX_DESCRIPTION_CHARS - 1).trimEnd() + "…"
        }
        return Command(name, description, hint.take(MAX_DESCRIPTION_CHARS), prompt, source)
    }

    /**
     * The message-box text for [command]. [existing] is what the user had typed:
     * it replaces every `$ARGUMENTS` (the argument hint stands in when nothing
     * was typed), or is kept below the prompt when the file has no placeholder.
     */
    fun composerText(command: Command, existing: String?): String {
        val kept = existing?.trim().orEmpty()
        if (command.prompt.contains(ARGUMENTS)) {
            // Nothing typed: show the hint in its place, so the user sees what to fill in.
            return command.prompt.replace(ARGUMENTS, kept.ifEmpty { command.argumentHint })
        }
        return if (kept.isEmpty()) command.prompt else command.prompt + "\n\n" + kept
    }

    /** The menu subtitle: the description, where it comes from and the argument hint. */
    fun subtitle(command: Command): String {
        // [T-coding-m14-plugins] A plugin's command says whose text it is.
        val origin = when (command.source) {
            Source.PROJECT -> "project command"
            Source.PLUGIN -> if (command.origin.isEmpty()) "plugin command" else "plugin: " + command.origin
            else -> "my command"
        }
        val hint = if (command.argumentHint.isEmpty()) "" else " " + command.argumentHint
        val text = command.description.ifEmpty { "/" + command.name }
        return "$text · $origin$hint"
    }

    /**
     * Project commands first, then shared ones not shadowed by a project
     * command; names in [reserved] (built-in titles, lower-case) are dropped.
     */
    fun merge(
        project: List<Command>,
        shared: List<Command>,
        reserved: Set<String>,
        // [T-coding-m14-plugins] Plugin commands come last: the user's own files with the same name win.
        plugin: List<Command> = emptyList(),
    ): List<Command> {
        val out = ArrayList<Command>()
        val seen = HashSet<String>()
        for (c in project.sortedBy { it.name } + shared.sortedBy { it.name } + plugin.sortedBy { it.name }) {
            if (c.name in reserved || !seen.add(c.name)) continue
            out.add(c)
        }
        return out
    }

    // ---------------------------------------------------------------- files

    private fun readDir(dir: File?, source: Source): List<Command> {
        if (dir == null) return emptyList()
        return try {
            if (!dir.isDirectory) return emptyList()
            val files = dir.listFiles() ?: return emptyList()
            val out = ArrayList<Command>()
            for (file in files.sortedBy { it.name }) {
                if (out.size >= MAX_FILES_PER_DIR) break
                if (!file.isFile || nameFromFile(file.name) == null) continue
                if (file.length() <= 0L || file.length() > MAX_FILE_BYTES) continue
                val text = try {
                    file.readText()
                } catch (_: Exception) {
                    continue
                }
                parse(file.name, text, source)?.let { out.add(it) }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun host(context: Context, sessionId: String, linuxPath: String): File? =
        try {
            PRootKernel.resolveSessionHostPath(sessionId, linuxPath, context)
        } catch (_: Exception) {
            null
        }

    private class Cached(val key: String, val at: Long, val commands: List<Command>)

    @Volatile
    private var cache: Cached? = null

    /**
     * The custom commands for [sessionId], read from disk at most once every
     * few seconds (the "/" menu asks on every keystroke).
     */
    fun load(context: Context, sessionId: String, reserved: Set<String>): List<Command> {
        return try {
            val projectDir = if (sessionId.isEmpty()) null else SessionProject.get(context, sessionId)
            val key = sessionId + "|" + (projectDir ?: "")
            val now = System.currentTimeMillis()
            val hit = cache
            if (hit != null && hit.key == key && now - hit.at in 0L until CACHE_MS) return hit.commands
            val project = if (projectDir == null) {
                emptyList()
            } else {
                readDir(host(context, sessionId, projectDir.trimEnd('/') + "/" + PROJECT_SUBDIR), Source.PROJECT)
            }
            val shared = readDir(host(context, sessionId, SHARED_DIR), Source.SHARED)
            // [T-coding-m14-plugins] Commands of enabled plugins (answered from memory after the first read).
            val plugin = try {
                com.openminis.app.plugins.Plugins.commands(context)
            } catch (_: Throwable) {
                emptyList()
            }
            val merged = merge(project, shared, reserved, plugin)
            cache = Cached(key, now, merged)
            merged
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** The message-box text when [commandId] is a custom command, else null. */
    fun composerTextFor(
        context: Context,
        sessionId: String,
        commandId: String,
        existing: String?,
        reserved: Set<String>,
    ): String? {
        if (!commandId.startsWith(ID_PREFIX)) return null
        val name = commandId.substring(ID_PREFIX.length)
        val command = load(context, sessionId, reserved).firstOrNull { it.name == name } ?: return null
        return composerText(command, existing)
    }
}
