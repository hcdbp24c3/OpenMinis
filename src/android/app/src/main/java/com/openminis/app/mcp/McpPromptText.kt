package com.openminis.app.mcp

/**
 * [T-coding-m15-mcp-tokens] The MCP part of the system prompt, as a pure
 * function so its size and wording are unit-tested.
 *
 * It is sent with every request, so it stays short: the enabled servers (name
 * and one-line note) and one paragraph naming the three commands of
 * `minis-mcp-cli` that keep discovery cheap: `tools` prints one line per
 * tool, `schema` prints the arguments of the tools named, `call` runs one.
 * No tool name or schema is ever placed here: the model reads those on
 * demand, and only for the server and tool it is about to use.
 *
 * The text depends only on the server list (in the caller's stable order), so
 * it is byte-identical from turn to turn and does not disturb the provider's
 * prompt cache.
 */
object McpPromptText {

    const val HEADER = "MCP servers (run minis-mcp-cli with shell_execute):"

    const val USAGE =
        "`minis-mcp-cli tools <server> [keyword]` lists the tools, one line each; " +
            "`minis-mcp-cli schema <server> <tool>` shows one tool's arguments; " +
            "`minis-mcp-cli call <server> <tool> key=value ...` (or one '{json}') runs it. " +
            "Add --json or --pretty only when raw JSON is needed. " +
            "In an MCP server config write a secret as \$\$VARNAME (an App environment variable), never its value."

    /**
     * [servers] is (name, note) in display order. Returns null for an empty
     * list. At most [maxServers] are named; a note is put on one line and cut
     * at [maxNote] characters.
     */
    fun fragment(servers: List<Pair<String, String?>>, maxServers: Int, maxNote: Int): String? {
        if (servers.isEmpty()) return null
        val sb = StringBuilder()
        sb.append(HEADER).append('\n')
        for ((name, rawNote) in servers.take(maxServers)) {
            var note = (rawNote ?: "").replace(Regex("\\s+"), " ").trim()
            if (note.length > maxNote) note = note.substring(0, maxNote) + "…"
            sb.append("- ").append(name)
            if (note.isNotEmpty()) sb.append(": ").append(note)
            sb.append('\n')
        }
        sb.append(USAGE)
        return sb.toString()
    }
}
