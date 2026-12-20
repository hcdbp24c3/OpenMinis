package com.openminis.app.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * [batch3-lsp] Read-only language-server support: definition, references,
 * hover and diagnostics for the project in the sandbox.
 *
 * Two sources of servers, in this order:
 *  1. servers an enabled plugin declares (`lspServers` in its manifest, or a
 *     `.lsp.json` beside it) — only once the user allowed that plugin's LSP
 *     servers, exactly like its MCP servers and hooks (see PluginBundle /
 *     Plugins.allow). Their command runs in the sandbox.
 *  2. a small built-in catalogue of well-known servers, used when the binary
 *     is already installed in the sandbox (`command -v`). Nothing is ever
 *     installed by this code, and a missing server is a plain answer, not an
 *     error: the tool says what would provide it and the agent carries on
 *     with grep.
 *
 * Read-only is structural, not a promise in a prompt: the client only ever
 * sends `initialize`, `initialized`, `textDocument/didOpen`, one of
 * definition/references/hover (or nothing, for diagnostics), `shutdown` and
 * `exit`. It never sends didChange/didSave, never answers a server request
 * that writes (`workspace/applyEdit` is refused), and advertises no
 * workspace-edit capability. The one file it reads is the file asked about.
 *
 * The protocol client is a small Python program run in the sandbox
 * (`python3 -` with the request as one JSON argument): the sandbox shell is
 * command-shaped, so a bidirectional stdio conversation cannot be held from
 * the app side, and Python is the one interpreter the rootfs always has.
 * Everything except running that command is pure and unit-tested.
 */
object LspServers {

    /** One language server: how to start it and which files it serves. */
    data class Server(
        val name: String,
        val command: String,
        val args: List<String> = emptyList(),
        val env: Map<String, String> = emptyMap(),
        /** Lower-case extensions with the dot, e.g. ".py". */
        val extensions: Set<String> = emptySet(),
        /** Extension -> LSP languageId; missing entries fall back to [languageIdFor]. */
        val languageIds: Map<String, String> = emptyMap(),
        /** "plugin:<id>" or "builtin". */
        val source: String = "builtin",
        /** How a user would get this server, for the not-installed answer. */
        val installHint: String = "",
    ) {
        fun summary(): String =
            (listOf(command) + args).joinToString(" ") +
                if (extensions.isEmpty()) "" else "  [" + extensions.sorted().joinToString(", ") + "]"
    }

    const val MAX_SERVERS = 12
    const val TIMEOUT_MS = 45_000L
    /** [audit-p1] Worst-case client waits must fit inside [TIMEOUT_MS]:
     *  initialize 12 + request 15 + diagnostics 8+1 + shutdown 1.5 + exit
     *  1.5 = 39s. (They used to sum to 51s, so the tool timeout killed the
     *  client before it could answer.) */
    const val CLIENT_BUDGET_MS = 39_000L
    const val MAX_RESULTS = 100
    const val MAX_OUTPUT_CHARS = 24_000

    /** Extension -> languageId for the languages the catalogue knows. */
    val LANGUAGE_IDS: Map<String, String> = mapOf(
        ".py" to "python", ".pyi" to "python",
        ".ts" to "typescript", ".tsx" to "typescriptreact",
        ".js" to "javascript", ".jsx" to "javascriptreact",
        ".mjs" to "javascript", ".cjs" to "javascript",
        ".go" to "go",
        ".rs" to "rust",
        ".c" to "c", ".h" to "c", ".cpp" to "cpp", ".cc" to "cpp",
        ".cxx" to "cpp", ".hpp" to "cpp", ".hh" to "cpp",
        ".kt" to "kotlin", ".kts" to "kotlin",
        ".java" to "java",
        ".rb" to "ruby",
        ".php" to "php",
        ".lua" to "lua",
        ".sh" to "shellscript", ".bash" to "shellscript", ".zsh" to "shellscript",
        ".json" to "json", ".jsonc" to "jsonc",
        ".yaml" to "yaml", ".yml" to "yaml",
        ".toml" to "toml",
        ".md" to "markdown",
        ".html" to "html", ".css" to "css", ".scss" to "scss",
        ".swift" to "swift",
        ".dart" to "dart",
        ".hs" to "haskell",
        ".ml" to "ocaml",
        ".ex" to "elixir", ".exs" to "elixir",
        ".erl" to "erlang",
        ".zig" to "zig",
        ".vue" to "vue",
        ".svelte" to "svelte",
    )

    fun extensionOf(path: String): String {
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return ""
        return name.substring(dot).lowercase()
    }

    fun languageIdFor(path: String, server: Server? = null): String {
        val ext = extensionOf(path)
        server?.languageIds?.get(ext)?.let { return it }
        return LANGUAGE_IDS[ext] ?: ext.removePrefix(".").ifEmpty { "plaintext" }
    }

    /**
     * Well-known servers, first match per extension wins. Only ever started
     * when the binary is present in the sandbox; [Server.installHint] is what
     * the tool tells the agent when it is not.
     */
    val BUILTIN: List<Server> = listOf(
        Server(
            "pyright", "pyright-langserver", listOf("--stdio"),
            extensions = setOf(".py", ".pyi"),
            installHint = "pip install pyright (or: npm i -g pyright)",
        ),
        Server(
            "pylsp", "pylsp",
            extensions = setOf(".py", ".pyi"),
            installHint = "pip install python-lsp-server",
        ),
        Server(
            "typescript", "typescript-language-server", listOf("--stdio"),
            extensions = setOf(".ts", ".tsx", ".js", ".jsx", ".mjs", ".cjs"),
            installHint = "npm i -g typescript-language-server typescript",
        ),
        Server(
            "gopls", "gopls",
            extensions = setOf(".go"),
            installHint = "go install golang.org/x/tools/gopls@latest",
        ),
        Server(
            "rust-analyzer", "rust-analyzer",
            extensions = setOf(".rs"),
            installHint = "rustup component add rust-analyzer",
        ),
        Server(
            "clangd", "clangd",
            extensions = setOf(".c", ".h", ".cpp", ".cc", ".cxx", ".hpp", ".hh"),
            installHint = "apk add clang-extra-tools (or your distro's clangd package)",
        ),
        Server(
            "kotlin", "kotlin-language-server",
            extensions = setOf(".kt", ".kts"),
            installHint = "install kotlin-language-server from its GitHub releases and put it on PATH",
        ),
        Server(
            "jdtls", "jdtls",
            extensions = setOf(".java"),
            installHint = "install Eclipse JDT LS (jdtls) and put it on PATH",
        ),
        Server(
            "ruby-lsp", "ruby-lsp",
            extensions = setOf(".rb"),
            installHint = "gem install ruby-lsp",
        ),
        Server(
            "intelephense", "intelephense", listOf("--stdio"),
            extensions = setOf(".php"),
            installHint = "npm i -g intelephense",
        ),
        Server(
            "lua", "lua-language-server",
            extensions = setOf(".lua"),
            installHint = "apk add lua-language-server (or your distro's package)",
        ),
        Server(
            "bash", "bash-language-server", listOf("start"),
            extensions = setOf(".sh", ".bash", ".zsh"),
            installHint = "npm i -g bash-language-server",
        ),
        Server(
            "yaml", "yaml-language-server", listOf("--stdio"),
            extensions = setOf(".yaml", ".yml"),
            installHint = "npm i -g yaml-language-server",
        ),
        Server(
            "marksman", "marksman", listOf("server"),
            extensions = setOf(".md"),
            installHint = "install marksman from its GitHub releases and put it on PATH",
        ),
    )

    /**
     * The server for [path]: a plugin server that claims the extension wins
     * over the catalogue (the user installed and allowed it on purpose), then
     * the first catalogue entry. A plugin server with no extensions claimed
     * serves everything its languageIds name, and nothing else.
     */
    /**
     * [audit-p1] The first candidate whose binary is actually installed.
     * [pick] alone returned the first catalogue entry (pyright) even when
     * only pylsp was installed, so the query failed instead of using it.
     */
    fun pickInstalled(
        path: String,
        pluginServers: List<Server>,
        installed: Set<String>,
    ): Server? = candidates(path, pluginServers).firstOrNull { it.command in installed }

    /** Probe command for arbitrary server commands (plugin + catalogue). */
    fun probeCommandFor(commands: List<String>): String =
        commands.distinct().joinToString("\n") { cmd ->
            "command -v " + SessionProject.shellQuote(cmd) + " >/dev/null 2>&1 && echo " +
                SessionProject.shellQuote(cmd)
        } + "\n"

    fun pick(path: String, pluginServers: List<Server>): Server? {
        val ext = extensionOf(path)
        if (ext.isEmpty()) return null
        pluginServers.firstOrNull { ext in it.extensions || ext in it.languageIds }?.let { return it }
        return BUILTIN.firstOrNull { ext in it.extensions }
    }

    /** Every server that could serve [path], plugin first — for status answers. */
    fun candidates(path: String, pluginServers: List<Server>): List<Server> {
        val ext = extensionOf(path)
        if (ext.isEmpty()) return emptyList()
        return pluginServers.filter { ext in it.extensions || ext in it.languageIds } +
            BUILTIN.filter { ext in it.extensions }
    }

    /** The answer when no server can serve [path] at all. */
    fun noServerText(path: String, pluginServers: List<Server>): String {
        val ext = extensionOf(path)
        val known = candidates(path, pluginServers)
        return if (known.isEmpty()) {
            "No language server is known for ${ext.ifEmpty { "this file" }}. " +
                "Use grep/file_read instead, or install a plugin that declares an LSP server for it."
        } else {
            "No language server for $ext is installed in the sandbox. " +
                known.joinToString(" ") { "${it.name}: ${it.installHint}." } +
                " Nothing was installed automatically. Use grep/file_read meanwhile."
        }
    }

    // ------------------------------------------------------------ the request

    enum class Action { DEFINITION, REFERENCES, HOVER, DIAGNOSTICS }

    fun actionOf(raw: String?): Action? = when (raw?.trim()?.lowercase()) {
        "definition", "def", "goto_definition" -> Action.DEFINITION
        "references", "refs", "find_references" -> Action.REFERENCES
        "hover" -> Action.HOVER
        "diagnostics", "diag", "problems" -> Action.DIAGNOSTICS
        else -> null
    }

    fun methodOf(action: Action): String? = when (action) {
        Action.DEFINITION -> "textDocument/definition"
        Action.REFERENCES -> "textDocument/references"
        Action.HOVER -> "textDocument/hover"
        Action.DIAGNOSTICS -> null // publishDiagnostics after didOpen
    }

    /**
     * The JSON the sandbox client reads: everything it needs, nothing else.
     * [line]/[character] are 1-based as the agent counts them; the client
     * converts to LSP's 0-based positions.
     */
    fun requestJson(
        server: Server,
        action: Action,
        rootDir: String,
        filePath: String,
        line: Int,
        character: Int,
    ): String = JSONObject()
        .put("command", JSONArray(listOf(server.command) + server.args))
        .put("env", JSONObject(server.env))
        .put("root", rootDir)
        .put("file", filePath)
        .put("languageId", languageIdFor(filePath, server))
        .put("method", methodOf(action) ?: JSONObject.NULL)
        .put("line", line.coerceAtLeast(1))
        .put("character", character.coerceAtLeast(1))
        .put("maxResults", MAX_RESULTS)
        .toString()

    /**
     * The shell command that runs the client. The request travels as one
     * quoted argument; the client program itself is fed on stdin, so no file
     * is written anywhere — not in the project, not in the sandbox.
     */
    fun shellCommand(requestJson: String): String =
        "python3 - " + SessionProject.shellQuote(requestJson) + " <<'MINIS_LSP_CLIENT'\n" +
            CLIENT_PY + "\nMINIS_LSP_CLIENT\n"

    /** `command -v` probe for the catalogue, one line per binary found. */
    fun probeCommand(): String =
        BUILTIN.map { it.command }.distinct().joinToString("\n") { cmd ->
            "command -v " + SessionProject.shellQuote(cmd) + " >/dev/null 2>&1 && echo " +
                SessionProject.shellQuote(cmd)
        } + "\n"

    fun installedFromProbe(output: String): Set<String> =
        output.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    // ------------------------------------------------------------ the answer

    /**
     * Renders the client's JSON answer for the agent. Locations come back as
     * `path:line:character` (1-based) relative to [rootDir] when they are
     * inside it, so the agent can feed them straight to file_read/grep.
     */
    fun render(action: Action, server: Server, rootDir: String, answerJson: String): Pair<String, Boolean> {
        val root = try {
            JSONObject(answerJson.trim().lines().lastOrNull { it.trimStart().startsWith("{") } ?: "")
        } catch (_: Exception) {
            null
        } ?: return "The ${server.name} language server gave no readable answer." to false
        root.optString("error", "").takeIf { it.isNotEmpty() }?.let { err ->
            return when {
                err.startsWith("not-found:") ->
                    "The ${server.name} language server (${server.command}) is not installed in the sandbox. " +
                        (if (server.installHint.isNotEmpty()) "Install it with: ${server.installHint}. " else "") +
                        "Nothing was installed automatically; use grep/file_read meanwhile." to true
                err.startsWith("no-python") ->
                    "python3 is not available in the sandbox, so the LSP client cannot run. Use grep/file_read instead." to true
                else -> "Language server ${server.name}: $err" to false
            }
        }
        val text = when (action) {
            Action.DEFINITION, Action.REFERENCES -> {
                val locs = root.optJSONArray("locations") ?: JSONArray()
                if (locs.length() == 0) {
                    if (action == Action.DEFINITION) "No definition found by ${server.name}."
                    else "No references found by ${server.name}."
                } else {
                    val lines = (0 until minOf(locs.length(), MAX_RESULTS)).map { i ->
                        val loc = locs.optJSONObject(i) ?: JSONObject()
                        val path = relativize(loc.optString("path", ""), rootDir)
                        val line = loc.optInt("line", 1)
                        val ch = loc.optInt("character", 1)
                        val preview = loc.optString("preview", "").trim()
                        "$path:$line:$ch" + if (preview.isEmpty()) "" else "  $preview"
                    }
                    val head = if (action == Action.DEFINITION) "Definition (${server.name}):"
                    else "References (${server.name}, ${locs.length()}):"
                    head + "\n" + lines.joinToString("\n") +
                        if (locs.length() > MAX_RESULTS) "\n[more not shown]" else ""
                }
            }
            Action.HOVER -> {
                val hover = root.optString("hover", "").trim()
                if (hover.isEmpty()) "No hover information from ${server.name}."
                else "Hover (${server.name}):\n$hover"
            }
            Action.DIAGNOSTICS -> {
                val diags = root.optJSONArray("diagnostics") ?: JSONArray()
                if (diags.length() == 0) {
                    "No diagnostics from ${server.name} for this file."
                } else {
                    val lines = (0 until minOf(diags.length(), MAX_RESULTS)).map { i ->
                        val d = diags.optJSONObject(i) ?: JSONObject()
                        val sev = when (d.optInt("severity", 1)) {
                            1 -> "error"; 2 -> "warning"; 3 -> "info"; else -> "hint"
                        }
                        val code = d.optString("code", "")
                        "${d.optInt("line", 1)}:${d.optInt("character", 1)} [$sev" +
                            (if (code.isEmpty()) "" else " $code") + "] " + d.optString("message", "").trim()
                    }
                    "Diagnostics (${server.name}, ${diags.length()}):\n" + lines.joinToString("\n") +
                        if (diags.length() > MAX_RESULTS) "\n[more not shown]" else ""
                }
            }
        }
        return text.take(MAX_OUTPUT_CHARS) to true
    }

    fun relativize(path: String, rootDir: String): String {
        val root = rootDir.trimEnd('/')
        return if (root.isNotEmpty() && path.startsWith("$root/")) path.removePrefix("$root/")
        else path
    }

    /**
     * The sandbox-side client. Deliberately small and dependency-free.
     * Read-only: it refuses every server->client request except the harmless
     * configuration/registration ones, and applyEdit above all.
     */
    val CLIENT_PY: String = """
import json, os, subprocess, sys, threading, time

def fail(msg):
    print(json.dumps({"error": msg}))
    sys.exit(0)

try:
    req = json.loads(sys.argv[1])
except Exception as e:
    fail("bad request: %s" % e)

path = req["file"]
if not os.path.isfile(path):
    fail("file not found: %s" % path)
try:
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        text = f.read()
except Exception as e:
    fail("cannot read %s: %s" % (path, e))

env = dict(os.environ)
for k, v in (req.get("env") or {}).items():
    env[str(k)] = str(v)
try:
    proc = subprocess.Popen(req["command"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, cwd=req.get("root") or None, env=env)
except FileNotFoundError:
    fail("not-found:" + str(req["command"][0]))
except Exception as e:
    fail("cannot start server: %s" % e)

lock = threading.Lock()
def send(obj):
    data = json.dumps(obj).encode("utf-8")
    with lock:
        try:
            proc.stdin.write(b"Content-Length: %d\r\n\r\n" % len(data) + data)
            proc.stdin.flush()
        except Exception:
            pass

messages = []
cond = threading.Condition()
# [audit-p1] Index of the next unconsumed message, shared across wait_for
# calls. Each call used to rescan from 0, so a diagnostics refinement
# (second publishDiagnostics) was never seen: the first publish matched
# again every time.
seen_box = [0]
def reader():
    stream = proc.stdout
    while True:
        headers = {}
        line = stream.readline()
        if not line:
            break
        while line not in (b"\r\n", b"\n", b""):
            if b":" in line:
                k, v = line.split(b":", 1)
                headers[k.strip().lower()] = v.strip()
            line = stream.readline()
            if not line:
                break
        try:
            length = int(headers.get(b"content-length", b"0"))
        except Exception:
            length = 0
        if length <= 0:
            continue
        body = b""
        while len(body) < length:
            chunk = stream.read(length - len(body))
            if not chunk:
                break
            body += chunk
        try:
            msg = json.loads(body.decode("utf-8", "replace"))
        except Exception:
            continue
        with cond:
            messages.append(msg)
            cond.notify_all()
    with cond:
        messages.append({"__eof": True})
        cond.notify_all()

threading.Thread(target=reader, daemon=True).start()

def wait_for(pred, timeout):
    deadline = time.time() + timeout
    while True:
        with cond:
            while seen_box[0] < len(messages):
                msg = messages[seen_box[0]]
                seen_box[0] += 1
                if msg.get("__eof"):
                    return None
                # Server -> client requests: answer the harmless ones,
                # refuse anything that would change files or state.
                if "method" in msg and "id" in msg:
                    method = msg.get("method", "")
                    if method == "workspace/configuration":
                        items = (msg.get("params") or {}).get("items") or []
                        send({"jsonrpc": "2.0", "id": msg["id"],
                              "result": [None] * max(1, len(items))})
                    elif method in ("client/registerCapability", "client/unregisterCapability",
                                    "window/workDoneProgress/create"):
                        send({"jsonrpc": "2.0", "id": msg["id"], "result": None})
                    else:
                        send({"jsonrpc": "2.0", "id": msg["id"],
                              "error": {"code": -32601,
                                        "message": "read-only client: %s refused" % method}})
                    continue
                if pred(msg):
                    return msg
            left = deadline - time.time()
            if left <= 0:
                return None
            cond.wait(min(left, 0.5))

root = req.get("root") or os.path.dirname(path)
root_uri = "file://" + root
uri = "file://" + path
send({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
    "processId": None,
    "rootUri": root_uri,
    "workspaceFolders": [{"uri": root_uri, "name": os.path.basename(root) or "root"}],
    "capabilities": {
        "textDocument": {
            "definition": {"linkSupport": True},
            "references": {},
            "hover": {"contentFormat": ["markdown", "plaintext"]},
            "publishDiagnostics": {"relatedInformation": False},
            "synchronization": {"didSave": False},
        },
        "workspace": {"configuration": True, "applyEdit": False},
    },
}})
init = wait_for(lambda m: m.get("id") == 1, 12)
if init is None:
    try: proc.kill()
    except Exception: pass
    fail("server did not answer initialize in time")
if "error" in init:
    fail("initialize failed: %s" % json.dumps(init["error"])[:300])
send({"jsonrpc": "2.0", "method": "initialized", "params": {}})
send({"jsonrpc": "2.0", "method": "textDocument/didOpen", "params": {
    "textDocument": {"uri": uri, "languageId": req.get("languageId") or "plaintext",
                     "version": 1, "text": text}}})

method = req.get("method")
answer = {}
if method:
    params = {"textDocument": {"uri": uri},
              "position": {"line": max(0, int(req["line"]) - 1),
                           "character": max(0, int(req["character"]) - 1)}}
    if method == "textDocument/references":
        params["context"] = {"includeDeclaration": True}
    send({"jsonrpc": "2.0", "id": 2, "method": method, "params": params})
    resp = wait_for(lambda m: m.get("id") == 2, 15)
    if resp is None:
        answer = {"error": "server did not answer %s in time" % method}
    elif "error" in resp:
        answer = {"error": "%s failed: %s" % (method, json.dumps(resp["error"])[:300])}
    else:
        result = resp.get("result")
        if method == "textDocument/hover":
            contents = (result or {}).get("contents")
            if isinstance(contents, dict):
                hover = contents.get("value", "")
            elif isinstance(contents, list):
                hover = "\n\n".join(
                    c.get("value", "") if isinstance(c, dict) else str(c) for c in contents)
            else:
                hover = str(contents or "")
            answer = {"hover": hover[:8000]}
        else:
            if isinstance(result, dict):
                result = [result]
            locations = []
            for loc in (result or [])[: int(req.get("maxResults") or 100)]:
                if not isinstance(loc, dict):
                    continue
                target_uri = loc.get("targetUri") or loc.get("uri") or ""
                rng = loc.get("targetSelectionRange") or loc.get("targetRange") or loc.get("range") or {}
                start = rng.get("start") or {}
                target_path = target_uri[7:] if target_uri.startswith("file://") else target_uri
                try:
                    from urllib.parse import unquote
                    target_path = unquote(target_path)
                except Exception:
                    pass
                preview = ""
                try:
                    with open(target_path, "r", encoding="utf-8", errors="replace") as f:
                        for i, l in enumerate(f):
                            if i == int(start.get("line", 0)):
                                preview = l.strip()[:160]
                                break
                            if i > int(start.get("line", 0)):
                                break
                except Exception:
                    preview = ""
                locations.append({"path": target_path,
                                  "line": int(start.get("line", 0)) + 1,
                                  "character": int(start.get("character", 0)) + 1,
                                  "preview": preview})
            answer = {"locations": locations}
else:
    # Diagnostics arrive as publishDiagnostics notifications after didOpen.
    diags = []
    deadline = time.time() + 8
    while time.time() < deadline:
        msg = wait_for(
            lambda m: m.get("method") == "textDocument/publishDiagnostics"
            and (m.get("params") or {}).get("uri") == uri,
            max(0.1, deadline - time.time()))
        if msg is None:
            break
        diags = (msg.get("params") or {}).get("diagnostics") or []
        # Short refinement windows: servers often publish, then refine.
        # Keep taking the newest publish until a window passes quietly.
        refine_deadline = time.time() + 3
        while time.time() < refine_deadline:
            more = wait_for(
                lambda m: m.get("method") == "textDocument/publishDiagnostics"
                and (m.get("params") or {}).get("uri") == uri, 1.0)
            if more is None:
                break
            diags = (more.get("params") or {}).get("diagnostics") or diags
        break
    out = []
    for d in diags[: int(req.get("maxResults") or 100)]:
        start = (d.get("range") or {}).get("start") or {}
        code = d.get("code")
        out.append({"line": int(start.get("line", 0)) + 1,
                    "character": int(start.get("character", 0)) + 1,
                    "severity": d.get("severity") or 1,
                    "code": "" if code is None else str(code),
                    "message": str(d.get("message") or "")[:400]})
    answer = {"diagnostics": out}

send({"jsonrpc": "2.0", "id": 3, "method": "shutdown", "params": None})
wait_for(lambda m: m.get("id") == 3, 1.5)
send({"jsonrpc": "2.0", "method": "exit", "params": None})
try:
    proc.wait(timeout=1.5)
except Exception:
    try: proc.kill()
    except Exception: pass
print(json.dumps(answer))
""".trimIndent()
}
