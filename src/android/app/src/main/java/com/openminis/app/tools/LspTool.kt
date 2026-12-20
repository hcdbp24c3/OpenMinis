package com.openminis.app.tools

import android.content.Context
import com.openminis.app.agent.LspServers
import com.openminis.app.agent.SessionProject
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.plugins.Plugins
import com.openminis.app.sandbox.ExecutionCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * [batch3-lsp] `lsp`: read-only language-server queries in the sandbox —
 * definition, references, hover, diagnostics — plus `status`, which says
 * which servers are available without starting one.
 *
 * Servers come from allowed plugins first, then the built-in catalogue when
 * the binary is installed in the sandbox. Nothing is installed, nothing is
 * written: the client (see [LspServers]) only opens the one file asked
 * about and refuses server-side edits. When no server can answer, the
 * result says so plainly (with the install command) and still succeeds, so
 * the agent falls back to grep instead of treating it as a failure.
 *
 * Local sandbox only: in an SSH conversation the project lives on the host
 * and this tool says so rather than answering about the wrong files.
 */
object LspTool {
    const val NAME = "lsp"

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Read-only language server (LSP) queries for the project in the sandbox. " +
            "action=\"definition\" jumps to where the symbol at path:line:character is defined; " +
            "action=\"references\" lists every use; action=\"hover\" returns type/doc info; " +
            "action=\"diagnostics\" lists errors/warnings for the file; action=\"status\" lists the " +
            "language servers available (plugin servers the user allowed, plus well-known servers " +
            "installed in the sandbox) without starting one. Lines and characters are 1-based. " +
            "Prefer this over grep for \"where is X defined / who calls X\" when a server is available; " +
            "if it reports no server installed, fall back to grep — do not install anything unless asked. " +
            "It never edits files.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 3-8 word summary shown to the user (e.g. 'Find definition of parseConfig').",
            ),
            "action" to AgentToolParam(
                "string",
                "\"definition\", \"references\", \"hover\", \"diagnostics\" or \"status\".",
                enumValues = listOf("definition", "references", "hover", "diagnostics", "status"),
            ),
            "path" to AgentToolParam(
                "string",
                "File to query. Absolute sandbox path, or relative to the project directory. Required except for status.",
            ),
            "line" to AgentToolParam(
                "integer",
                "1-based line of the symbol. Required for definition/references/hover.",
            ),
            "character" to AgentToolParam(
                "integer",
                "1-based character column of the symbol on that line. Required for definition/references/hover.",
            ),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf("tool_title", "action", "path", "line", "character"),
    )

    /** Absolute sandbox path for [raw] under [dir], or null when unusable. Pure. */
    fun resolvePath(raw: String?, dir: String): String? {
        val p = raw?.trim().orEmpty()
        if (p.isEmpty() || p.any { it == '\n' || it == '\r' || it == '\u0000' }) return null
        if (p.startsWith("/")) return p
        val base = dir.trimEnd('/')
        val joined = if (base.isEmpty()) "/$p" else "$base/$p"
        // Collapse "." and ".." textually; the sandbox resolves the rest.
        val parts = ArrayList<String>()
        for (seg in joined.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return "/" + parts.joinToString("/")
    }

    /** The status answer: plugin servers, and catalogue servers found installed. Pure. */
    fun statusText(pluginServers: List<LspServers.Server>, installed: Set<String>): String {
        val sb = StringBuilder()
        if (pluginServers.isNotEmpty()) {
            sb.append("Plugin language servers (allowed by the user):\n")
            for (s in pluginServers) sb.append("- ").append(s.name).append(": ").append(s.summary()).append('\n')
        }
        val present = LspServers.BUILTIN.filter { it.command in installed }
        if (present.isNotEmpty()) {
            sb.append("Installed in the sandbox:\n")
            for (s in present) sb.append("- ").append(s.name).append(": ").append(s.summary()).append('\n')
        }
        if (pluginServers.isEmpty() && present.isEmpty()) {
            sb.append("No language server is available: no plugin server is allowed, and none of the ")
            sb.append("well-known servers (").append(LspServers.BUILTIN.joinToString(", ") { it.command })
            sb.append(") is installed in the sandbox. Use grep/file_read, or ask the user before installing one.")
        } else {
            val missing = LspServers.BUILTIN.filter { it.command !in installed }
                .distinctBy { it.extensions.firstOrNull() }
            if (missing.isNotEmpty()) {
                sb.append("Not installed (only if needed): ")
                sb.append(missing.joinToString("; ") { "${it.name} — ${it.installHint}" })
            }
        }
        return sb.toString().trim()
    }

    suspend fun execute(
        argsJson: String,
        context: Context,
        sessionId: String,
        fsSessionId: String,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            JSONObject()
        }
        val title = args.optString("tool_title", NAME).ifBlank { NAME }
        val actionRaw = args.optString("action", "").trim().lowercase()
        // [audit-p1] Local sandbox only (the doc above always claimed this,
        // the code never checked): in an SSH conversation the project is on
        // the host and a local server would answer about the wrong files.
        if (com.openminis.app.agent.ssh.SshEnvironment.isRemote(context, fsSessionId)) {
            return ToolExecutionResult(
                "LSP runs in the local sandbox, but this conversation runs on an SSH host, " +
                    "so it would answer about the wrong project. Use grep/file_read on the host instead.",
                false, toolTitle = title,
            )
        }
        // [batch4-worktree] Explicit cwd (injected for a worktree child)
        // is the server root; otherwise the conversation's project.
        val dir = args.optString("cwd", "").ifBlank { null }
            ?: SessionProject.get(context, fsSessionId) ?: SessionProject.DEFAULT_DIR
        val pluginServers = withContext(Dispatchers.IO) { Plugins.lspServers(context) }

        if (actionRaw == "status") {
            val probe = try {
                ExecutionCoordinator.execute(
                    sessionId = sessionId,
                    command = LspServers.probeCommand(),
                    timeout = 15_000L,
                    fsSessionId = fsSessionId,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val installed = LspServers.installedFromProbe(probe?.output.orEmpty())
            return ToolExecutionResult(statusText(pluginServers, installed), true, toolTitle = title)
        }

        val action = LspServers.actionOf(actionRaw)
            ?: return ToolExecutionResult(
                "Error: action must be \"definition\", \"references\", \"hover\", \"diagnostics\" or \"status\".",
                false, toolTitle = title,
            )
        val path = resolvePath(args.optString("path", ""), dir)
            ?: return ToolExecutionResult(
                "Error: 'path' is required (a file in the project, absolute or relative).",
                false, toolTitle = title,
            )
        val line = args.optInt("line", 0)
        val character = args.optInt("character", 0)
        if (action != LspServers.Action.DIAGNOSTICS && (line < 1 || character < 1)) {
            return ToolExecutionResult(
                "Error: 'line' and 'character' (1-based) are required for ${actionRaw}.",
                false, toolTitle = title,
            )
        }
        // [audit-p1] Probe first and pick a server that is actually
        // installed (plugin servers included), not merely first in the
        // catalogue.
        val candidates = LspServers.candidates(path, pluginServers)
        if (candidates.isEmpty()) {
            return ToolExecutionResult(
                LspServers.noServerText(path, pluginServers), true, toolTitle = title,
            )
        }
        val probe = try {
            ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = LspServers.probeCommandFor(candidates.map { it.command }),
                timeout = 15_000L,
                fsSessionId = fsSessionId,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val installed = LspServers.installedFromProbe(probe?.output.orEmpty())
        val server = LspServers.pickInstalled(path, pluginServers, installed)
            ?: return ToolExecutionResult(
                LspServers.noServerText(path, pluginServers), true, toolTitle = title,
            )
        val request = LspServers.requestJson(server, action, dir, path, line, character)
        val result = try {
            ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = LspServers.shellCommand(request),
                timeout = LspServers.TIMEOUT_MS,
                fsSessionId = fsSessionId,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return ToolExecutionResult(
                "Error running the ${server.name} language server: ${e.message}. Use grep/file_read instead.",
                false, toolTitle = title,
            )
        }
        if (result.output.isBlank()) {
            // python3 missing shows up as a shell error on stderr, which the
            // sandbox folds into output; an empty answer means neither ran.
            return ToolExecutionResult(
                "The ${server.name} language server gave no answer (exit ${result.exitCode}). " +
                    "It may not be installed, or python3 may be missing in the sandbox. Use grep/file_read instead.",
                true, toolTitle = title,
            )
        }
        val (text, ok) = LspServers.render(action, server, dir, result.output)
        return ToolExecutionResult(text, ok, toolTitle = title)
    }
}
