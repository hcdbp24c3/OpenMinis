package com.openminis.app.mcp.test

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

/**
 * [T-coding-m13-mcp-test] Everything about the MCP server test that needs no
 * Android: the request handed to the in-sandbox probe, parsing what it prints,
 * the timing model, turning an error into something a person can act on,
 * formatting, and validating the JSON arguments of "Try tool".
 *
 * The test itself is run by `probe.py` next to `minis-mcp-cli` in the sandbox
 * (see [COMMAND]); that script drives the same client code the agent's calls
 * use. This file never sees a header value, an env value or a token: the probe
 * does not put them in its result, and [redact] is a second net for anything a
 * server or a child process echoed back.
 */
object McpTestLogic {

    // ------------------------------------------------------------ protocol

    /** Prefix of every line the probe prints for the app. */
    const val MARK = "@@MINIS-MCP-PROBE@@"

    /** Environment variable carrying the request JSON (nothing is shell-quoted). */
    const val REQUEST_ENV = "MINIS_MCP_PROBE_REQUEST"

    const val PROBE_GUEST_PATH = "/usr/local/lib/minis-mcp-cli/probe.py"
    const val MISSING_MARK = "@@MINIS-MCP-PROBE-MISSING@@"
    const val NO_PYTHON_MARK = "@@MINIS-MCP-PROBE-NOPYTHON@@"

    /**
     * The one fixed command line. The server name, the tool and its arguments
     * travel in [REQUEST_ENV], so nothing user-typed is ever parsed by a shell.
     * `minis-mcp-cli --help` is the shipped wrapper's own way of installing
     * python3 on a sandbox that has never used MCP.
     */
    const val COMMAND: String =
        "P=$PROBE_GUEST_PATH; " +
            "[ -f \"\$P\" ] || { echo '$MISSING_MARK'; exit 3; }; " +
            "command -v python3 >/dev/null 2>&1 || minis-mcp-cli --help >/dev/null 2>&1; " +
            "command -v python3 >/dev/null 2>&1 || { echo '$NO_PYTHON_MARK'; exit 4; }; " +
            "exec python3 \"\$P\""

    const val MODE_TEST = "test"
    const val MODE_CALL = "call"

    /** Per-request limit for initialize (HTTP) and the list calls. */
    const val STEP_TIMEOUT_SECONDS = 30

    /** Limit for one "Try tool" call. The agent's own calls allow 300s. */
    const val CALL_TIMEOUT_SECONDS = 120

    /** Room for starting a STDIO server (a first `npx` run installs packages). */
    const val START_ALLOWANCE_SECONDS = 120

    /** Room for the sandbox, Python and a first-time runtime install. */
    const val OVERHEAD_ALLOWANCE_SECONDS = 60

    /** How much longer than the probe's own deadline the host waits. */
    const val HOST_GRACE_SECONDS = 20

    const val DEFAULT_STARTUP_TIMEOUT_SECONDS = 60
    const val MAX_STARTUP_TIMEOUT_SECONDS = 900

    /**
     * The STDIO startup timeout the in-sandbox client will apply: the
     * configured value when it is within 1..900, else the default. Mirrors
     * `config.resolve_startup_timeout`; only used to size the deadline.
     */
    fun effectiveStartupTimeoutSeconds(configured: Int?): Int {
        if (configured == null) return DEFAULT_STARTUP_TIMEOUT_SECONDS
        if (configured < 1 || configured > MAX_STARTUP_TIMEOUT_SECONDS) return DEFAULT_STARTUP_TIMEOUT_SECONDS
        return configured
    }

    /** The probe's own deadline: the sum of what each step may take. */
    fun deadlineSeconds(isStdio: Boolean, configuredStartupTimeout: Int?, mode: String): Int {
        val connect = if (isStdio) {
            START_ALLOWANCE_SECONDS + effectiveStartupTimeoutSeconds(configuredStartupTimeout)
        } else {
            OVERHEAD_ALLOWANCE_SECONDS + STEP_TIMEOUT_SECONDS
        }
        val work = if (mode == MODE_CALL) CALL_TIMEOUT_SECONDS else 3 * STEP_TIMEOUT_SECONDS
        return connect + work
    }

    /** How long the host waits before killing the probe itself. */
    fun hostTimeoutMs(deadlineSeconds: Int): Long = (deadlineSeconds + HOST_GRACE_SECONDS) * 1000L

    /** The request JSON for [REQUEST_ENV]. [args] is only sent in call mode. */
    fun buildRequest(
        serverId: String,
        mode: String,
        deadlineSeconds: Int,
        cancelGuestPath: String?,
        tool: String? = null,
        args: JSONObject? = null,
    ): String {
        val o = JSONObject()
        o.put("server", serverId)
        o.put("mode", if (mode == MODE_CALL) MODE_CALL else MODE_TEST)
        o.put("step_timeout", STEP_TIMEOUT_SECONDS)
        o.put("call_timeout", CALL_TIMEOUT_SECONDS)
        o.put("deadline", deadlineSeconds)
        if (cancelGuestPath != null) o.put("cancel_path", cancelGuestPath)
        if (mode == MODE_CALL) {
            o.put("tool", tool ?: "")
            o.put("args", args ?: JSONObject())
        }
        return o.toString()
    }

    // --------------------------------------------------------------- model

    data class StepError(
        val code: String,
        val message: String,
        /** Structural hint from the probe: tls, dns, refused, reset, unreachable, timeout, proxy, connect, exit. */
        val kind: String? = null,
        val httpStatus: Int? = null,
        val exitCode: Int? = null,
    )

    data class Step(val id: String, val ok: Boolean, val ms: Long, val error: StepError? = null)

    data class ToolInfo(
        val name: String,
        val title: String,
        val description: String,
        /** Pretty-printed input schema, or null when the server sent none. */
        val inputSchema: String?,
        val schemaTooLarge: Boolean,
    )

    data class ResourceInfo(val uri: String, val name: String, val description: String, val mimeType: String)

    data class PromptInfo(val name: String, val description: String, val arguments: List<String>)

    data class CallOutcome(
        val tool: String,
        val isError: Boolean,
        val text: String,
        val textTruncated: Boolean,
        val otherParts: Int,
        val raw: String,
        val rawTruncated: Boolean,
    )

    data class Report(
        val server: String,
        val mode: String,
        /** "stdio", "http", or "" when the test never got that far. */
        val transport: String,
        /** ok, failed, timeout, cancelled. */
        val status: String,
        /** True when only optional steps (resources, prompts) failed. */
        val partial: Boolean,
        val enabled: Boolean,
        val viaProxy: Boolean,
        val oauth: Boolean,
        val probeMs: Long,
        val steps: List<Step>,
        val protocolVersion: String,
        val serverName: String,
        val serverVersion: String,
        val serverTitle: String,
        val capabilities: List<String>,
        val instructions: String,
        val tools: List<ToolInfo>?,
        val toolsTotal: Int,
        val toolsMore: Boolean,
        val resources: List<ResourceInfo>?,
        val resourcesTotal: Int,
        val resourcesMore: Boolean,
        val prompts: List<PromptInfo>?,
        val promptsTotal: Int,
        val promptsMore: Boolean,
        val startupTimeoutSeconds: Int?,
        val stderrTail: String,
        val warnings: List<String>,
        val call: CallOutcome?,
    ) {
        val isStdio: Boolean get() = transport == "stdio"
        val succeeded: Boolean get() = status == "ok"
        val failedStep: Step? get() = steps.firstOrNull { !it.ok && it.id !in OPTIONAL_STEPS }
    }

    val OPTIONAL_STEPS: Set<String> = setOf("resources", "prompts")

    /** What a run ended as, from the host's point of view. */
    sealed class Outcome {
        data class Finished(val report: Report) : Outcome()

        /** The probe never produced a result (not installed, killed, sandbox trouble). */
        data class NoResult(val title: String, val detail: String) : Outcome()

        object Cancelled : Outcome()
    }

    // -------------------------------------------------------------- parsing

    /** The step named by a progress line, or null for any other line. */
    fun progressStep(line: String): String? {
        val body = markedBody(line, "P") ?: return null
        return try {
            JSONObject(body).optString("step", "").ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    /** True for the probe's result line. */
    fun isResultLine(line: String): Boolean = markedBody(line, "R") != null

    private fun markedBody(line: String, kind: String): String? {
        val start = line.indexOf(MARK)
        if (start < 0) return null
        val rest = line.substring(start + MARK.length)
        val prefix = " $kind "
        if (!rest.startsWith(prefix)) return null
        return rest.substring(prefix.length).trim()
    }

    /**
     * Turn everything the command printed into an [Outcome]. [exitCode] is
     * the shell's (124 = the host's timeout, 130 = stopped by the user).
     */
    fun parseOutput(output: String, exitCode: Int, hostTimeoutSeconds: Int): Outcome {
        var resultBody: String? = null
        var missing = false
        var noPython = false
        for (line in output.split('\n')) {
            val body = markedBody(line, "R")
            if (body != null) resultBody = body
            if (line.contains(MISSING_MARK)) missing = true
            if (line.contains(NO_PYTHON_MARK)) noPython = true
        }
        if (resultBody != null) {
            val report = try {
                parseReport(JSONObject(resultBody))
            } catch (_: Exception) {
                null
            }
            if (report != null) return Outcome.Finished(report)
            return Outcome.NoResult(
                "The test result could not be read",
                "The test ran, but its result was not valid. Try again; if it keeps happening, restart the app.",
            )
        }
        if (missing) {
            return Outcome.NoResult(
                "The test tool is not installed in the sandbox yet",
                "It is copied in when the sandbox starts. Close the app completely, open it again and retry.",
            )
        }
        if (noPython) {
            return Outcome.NoResult(
                "Python could not be installed in the sandbox",
                "MCP servers are reached through a small Python client. Check the network (and Settings > " +
                    "Network / mirrors), then retry.",
            )
        }
        if (exitCode == 130) return Outcome.Cancelled
        if (exitCode == 124) {
            return Outcome.NoResult(
                "The test did not finish",
                "No result after ${formatMs(hostTimeoutSeconds * 1000L)}; the test was stopped.",
            )
        }
        val tail = redact(lastLines(output, 6, 600))
        return Outcome.NoResult(
            "The test could not be run",
            if (tail.isEmpty()) "The sandbox command ended (exit $exitCode) without a result."
            else "The sandbox command ended (exit $exitCode) without a result:\n$tail",
        )
    }

    /** The probe's result object as a [Report]. Text that can carry an echo is redacted. */
    fun parseReport(o: JSONObject): Report {
        val steps = ArrayList<Step>()
        val stepArr = o.optJSONArray("steps")
        if (stepArr != null) {
            for (i in 0 until stepArr.length()) {
                val s = stepArr.optJSONObject(i) ?: continue
                val e = s.optJSONObject("error")
                val error = if (e == null) null else StepError(
                    code = e.optString("code", "").ifEmpty { "UNKNOWN" },
                    message = redact(e.optString("message", "")),
                    kind = e.optString("kind", "").ifEmpty { null },
                    httpStatus = if (e.has("http_status")) e.optInt("http_status", 0).takeIf { it > 0 } else null,
                    exitCode = if (e.has("exit_code")) e.optInt("exit_code", 0) else null,
                )
                steps.add(Step(s.optString("id", ""), s.optBoolean("ok", false), s.optLong("ms", 0L), error))
            }
        }
        val init = o.optJSONObject("init")
        val call = o.optJSONObject("call")
        return Report(
            server = o.optString("server", ""),
            mode = if (o.optString("mode", "") == MODE_CALL) MODE_CALL else MODE_TEST,
            transport = o.optString("transport", ""),
            status = o.optString("status", "").ifEmpty { "failed" },
            partial = o.optBoolean("partial", false),
            enabled = o.optBoolean("enabled", true),
            viaProxy = o.optBoolean("via_proxy", false),
            oauth = o.optBoolean("oauth", false),
            probeMs = o.optLong("total_ms", 0L),
            steps = steps,
            protocolVersion = init?.optString("protocol_version", "") ?: "",
            serverName = init?.optString("server_name", "") ?: "",
            serverVersion = init?.optString("server_version", "") ?: "",
            serverTitle = init?.optString("server_title", "") ?: "",
            capabilities = stringList(init?.optJSONArray("capabilities")),
            instructions = init?.optString("instructions", "") ?: "",
            tools = o.optJSONArray("tools")?.let { parseTools(it) },
            toolsTotal = o.optInt("tools_total", 0),
            toolsMore = o.optBoolean("tools_more", false),
            resources = o.optJSONArray("resources")?.let { parseResources(it) },
            resourcesTotal = o.optInt("resources_total", 0),
            resourcesMore = o.optBoolean("resources_more", false),
            prompts = o.optJSONArray("prompts")?.let { parsePrompts(it) },
            promptsTotal = o.optInt("prompts_total", 0),
            promptsMore = o.optBoolean("prompts_more", false),
            startupTimeoutSeconds = if (o.has("startup_timeout")) o.optInt("startup_timeout", 0).takeIf { it > 0 } else null,
            stderrTail = redact(o.optString("stderr_tail", "")),
            warnings = stringList(o.optJSONArray("warnings")).map { redact(it) },
            call = if (call == null) null else CallOutcome(
                tool = call.optString("tool", ""),
                isError = call.optBoolean("is_error", false),
                text = call.optString("text", ""),
                textTruncated = call.optBoolean("text_truncated", false),
                otherParts = call.optInt("other_parts", 0),
                raw = call.optString("raw", ""),
                rawTruncated = call.optBoolean("raw_truncated", false),
            ),
        )
    }

    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun parseTools(arr: JSONArray): List<ToolInfo> {
        val out = ArrayList<ToolInfo>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val schema = t.optJSONObject("input_schema")
            val pretty = if (schema == null) null else try {
                schema.toString(2)
            } catch (_: Exception) {
                schema.toString()
            }
            out.add(
                ToolInfo(
                    name = t.optString("name", ""),
                    title = t.optString("title", ""),
                    description = t.optString("description", ""),
                    inputSchema = pretty,
                    schemaTooLarge = t.optBoolean("schema_too_large", false),
                ),
            )
        }
        return out
    }

    private fun parseResources(arr: JSONArray): List<ResourceInfo> {
        val out = ArrayList<ResourceInfo>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            out.add(
                ResourceInfo(
                    uri = r.optString("uri", ""),
                    name = r.optString("name", ""),
                    description = r.optString("description", ""),
                    mimeType = r.optString("mime_type", ""),
                ),
            )
        }
        return out
    }

    private fun parsePrompts(arr: JSONArray): List<PromptInfo> {
        val out = ArrayList<PromptInfo>()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val args = ArrayList<String>()
            val argArr = p.optJSONArray("arguments")
            if (argArr != null) {
                for (j in 0 until argArr.length()) {
                    val a = argArr.optJSONObject(j) ?: continue
                    val name = a.optString("name", "")
                    if (name.isEmpty()) continue
                    args.add(if (a.optBoolean("required", false)) "$name*" else name)
                }
            }
            out.add(PromptInfo(p.optString("name", ""), p.optString("description", ""), args))
        }
        return out
    }

    // ------------------------------------------------------- classification

    enum class Category {
        CANCELLED,
        OAUTH_SIGN_IN,
        AUTH_REJECTED,
        TIMEOUT,
        DNS,
        REFUSED,
        UNREACHABLE,
        RESET,
        TLS,
        PROXY,
        PROCESS_EXIT,
        COMMAND_NOT_FOUND,
        BAD_RESPONSE,
        HTTP_STATUS,
        SERVER_ERROR,
        NOT_CONFIGURED,
        RUNTIME_MISSING,
        UNKNOWN,
    }

    /**
     * What kind of failure [error] is. Structure first (the probe's code, the
     * HTTP status, its hint from the exception chain); the wording of the
     * message is only consulted when none of those decide.
     */
    fun classify(error: StepError): Category {
        val code = error.code
        val kind = error.kind
        val status = error.httpStatus
        if (code == "CANCELLED") return Category.CANCELLED
        if (code == "AUTH_REQUIRED") return Category.OAUTH_SIGN_IN
        if (status == 401 || status == 403) return Category.AUTH_REJECTED
        if (code == "TIMEOUT" || kind == "timeout") return Category.TIMEOUT
        when (kind) {
            "tls" -> return Category.TLS
            "dns" -> return Category.DNS
            "refused" -> return Category.REFUSED
            "unreachable" -> return Category.UNREACHABLE
            "reset" -> return Category.RESET
            "proxy" -> return Category.PROXY
            "exit" -> return Category.PROCESS_EXIT
        }
        if (code == "STDIO_CRASH") return Category.PROCESS_EXIT
        val lower = error.message.lowercase(Locale.US)
        if (lower.startsWith("command not found")) return Category.COMMAND_NOT_FOUND
        if (code == "PARSE_ERROR" || code == "BAD_RESPONSE") return Category.BAD_RESPONSE
        if (status != null) return Category.HTTP_STATUS
        if (code == "MCP_ERROR") return Category.SERVER_ERROR
        if (code == "NOT_FOUND" || code == "BAD_CONFIG") return Category.NOT_CONFIGURED
        if (lower.contains("httpx")) return Category.RUNTIME_MISSING
        // Fallback on wording, for a client that gave no structural hint.
        if (lower.contains("certificate") || lower.contains("[ssl") || lower.contains("ssl:") ||
            lower.contains("sslerror") || lower.contains("tlsv") || lower.contains("handshake fail")
        ) {
            return Category.TLS
        }
        if (lower.contains("name or service not known") || lower.contains("name does not resolve") ||
            lower.contains("name resolution") || lower.contains("nodename nor servname") ||
            lower.contains("getaddrinfo")
        ) {
            return Category.DNS
        }
        if (lower.contains("connection refused")) return Category.REFUSED
        if (lower.contains("network is unreachable") || lower.contains("network unreachable") ||
            lower.contains("no route to host")
        ) {
            return Category.UNREACHABLE
        }
        if (lower.contains("connection reset")) return Category.RESET
        if (lower.contains("timed out") || lower.contains("timeout")) return Category.TIMEOUT
        return Category.UNKNOWN
    }

    data class Explanation(val category: Category, val title: String, val advice: String)

    /** A title and one piece of advice for a failed step. Never contains a secret. */
    fun explain(error: StepError, stepId: String, isStdio: Boolean, oauth: Boolean, viaProxy: Boolean): Explanation {
        val category = classify(error)
        val status = error.httpStatus
        val title: String
        val advice: String
        when (category) {
            Category.CANCELLED -> {
                title = "Cancelled"
                advice = "The test was stopped before it finished."
            }
            Category.OAUTH_SIGN_IN -> {
                title = "Sign-in needed"
                advice = "This server uses OAuth and has no usable token (never signed in, or the sign-in " +
                    "expired and could not be renewed). Open the server and sign in again."
            }
            Category.AUTH_REJECTED -> {
                title = if (status == 403) "Access denied (HTTP 403)" else "Not authorized (HTTP 401)"
                advice = if (oauth) {
                    "The server rejected the OAuth token. Open the server and sign in again; if it still " +
                        "fails, the account may lack access to this server."
                } else {
                    "The server rejected the credentials. Check the Authorization header or API key, and " +
                        "that every \$\$VARIABLE it refers to exists and is enabled in Settings > Environment Variables."
                }
            }
            Category.TIMEOUT -> {
                title = "Timed out"
                advice = when {
                    isStdio && (stepId == "initialize" || stepId == "start") ->
                        "The server did not answer in time. A first run may still be downloading packages: " +
                            "try again, or raise this server's startup timeout."
                    isStdio -> "The server stopped answering. Check that it is not waiting for input or a login."
                    else -> "No answer from the server in time. Check the URL and the network" +
                        (if (viaProxy) " route (Settings > Network, MCP)." else ".")
                }
            }
            Category.DNS -> {
                title = "Host not found"
                advice = "The server's host name could not be resolved. Check the URL for typos and that " +
                    "this device has a working connection" + (if (viaProxy) " and network route." else ".")
            }
            Category.REFUSED -> {
                title = "Connection refused"
                advice = "Nothing is listening at that address and port. Check the port, and that the " +
                    "server is running and reachable from this device (localhost here means the phone's sandbox)."
            }
            Category.UNREACHABLE -> {
                title = "Network unreachable"
                advice = "There is no route to the server. Check the connection, VPN or tailnet."
            }
            Category.RESET -> {
                title = "Connection reset"
                advice = "The connection was closed by the other side before an answer came. A firewall, " +
                    "proxy or a wrong scheme (http vs https) is the usual cause."
            }
            Category.TLS -> {
                title = "TLS / certificate problem"
                advice = "A secure connection could not be set up. Common causes: a self-signed or expired " +
                    "certificate, a host name that does not match it, https on a plain-http port, or a wrong device clock."
            }
            Category.PROXY -> {
                title = "Proxy error"
                advice = "The request could not get through the configured proxy. Check Settings > Network (MCP route)."
            }
            Category.PROCESS_EXIT -> {
                title = if (error.exitCode != null) "Server process exited (code ${error.exitCode})"
                else "Server process exited"
                advice = "The command ended before answering. The last lines it printed are shown below; " +
                    "a missing package, a wrong argument or a missing environment variable is the usual cause."
            }
            Category.COMMAND_NOT_FOUND -> {
                title = "Command not found"
                advice = "The command is not installed in the sandbox and could not be installed " +
                    "automatically. Install it from the terminal, or use a full path."
            }
            Category.BAD_RESPONSE -> {
                title = "Not an MCP response"
                advice = if (isStdio) {
                    "The server answered with something that is not valid JSON-RPC."
                } else {
                    "The server answered, but not with JSON-RPC (a web page or login page is typical). " +
                        "Check that the URL is the MCP endpoint itself, often ending in /mcp."
                }
            }
            Category.HTTP_STATUS -> {
                title = "HTTP $status"
                advice = when {
                    status == 404 || status == 405 ->
                        "The URL does not accept MCP requests. Check the path; this client speaks Streamable " +
                            "HTTP (POST), so an endpoint that only offers the older SSE transport may not work."
                    status == 429 -> "The server is rate limiting requests. Wait and try again."
                    status != null && status >= 500 -> "The server reported an internal error. Try again later."
                    else -> "The server refused the request. The detail below is what it returned."
                }
            }
            Category.SERVER_ERROR -> {
                title = "The server returned an error"
                advice = "The connection works; the server itself rejected this request. Its message is below."
            }
            Category.NOT_CONFIGURED -> {
                title = "Server not found in the saved config"
                advice = "The test uses the saved entry. Save the server first, then test it."
            }
            Category.RUNTIME_MISSING -> {
                title = "HTTP runtime missing"
                advice = "The Python HTTP library (httpx) is not installed in the sandbox and could not be " +
                    "installed. Check the network, then retry."
            }
            Category.UNKNOWN -> {
                title = "Failed"
                advice = "The detail below is what the client reported."
            }
        }
        return Explanation(category, title, advice)
    }

    // ------------------------------------------------------------ redaction

    private val REDACT_HEADER_LINE = Regex(
        "(?i)\\b(authorization|proxy-authorization|cookie|set-cookie)\\b(\"?\\s*[:=]\\s*)[^\\r\\n]*",
    )
    private val REDACT_SCHEME = Regex("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}")
    private val REDACT_KEY_VALUE = Regex(
        "(?i)\\b([A-Za-z0-9_-]*(?:api[_-]?key|token|secret|password|passwd)[A-Za-z0-9_-]*)" +
            "([\"']?\\s*[:=]\\s*[\"']?)([^\\s\"'&,;]{6,})",
    )
    private val REDACT_USERINFO = Regex("://[^/\\s:@]+:[^/\\s@]+@")

    const val REDACTED = "[redacted]"

    /**
     * Mask anything shaped like a credential in text that came back from a
     * server or a child process. The probe already removes the values it
     * knows; this catches the ones it cannot know.
     */
    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = REDACT_HEADER_LINE.replace(text) { m -> m.groupValues[1] + m.groupValues[2] + REDACTED }
        out = REDACT_SCHEME.replace(out) { m -> m.groupValues[1] + " " + REDACTED }
        out = REDACT_KEY_VALUE.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + REDACTED }
        out = REDACT_USERINFO.replace(out, "://$REDACTED@")
        return out
    }

    // ----------------------------------------------------------- formatting

    /** 850 ms, 1.2 s, 12 s, 1m 05s. */
    fun formatMs(ms: Long): String {
        val v = if (ms < 0) 0L else ms
        if (v < 1000L) return "$v ms"
        if (v < 10_000L) return String.format(Locale.US, "%.1f s", v / 1000.0)
        val seconds = v / 1000L
        if (seconds < 60L) return "$seconds s"
        return String.format(Locale.US, "%dm %02ds", seconds / 60L, seconds % 60L)
    }

    fun stepLabel(id: String): String = when (id) {
        "config" -> "Read config"
        "prepare" -> "Install runtime"
        "start" -> "Start process"
        "initialize" -> "Initialize"
        "tools" -> "List tools"
        "resources" -> "List resources"
        "prompts" -> "List prompts"
        "call" -> "Call tool"
        "probe" -> "Run test"
        else -> id
    }

    /** Time not spent in any step: starting the sandbox and the client. */
    fun overheadMs(wallMs: Long, steps: List<Step>): Long {
        var sum = 0L
        for (s in steps) sum += if (s.ms > 0) s.ms else 0L
        val rest = wallMs - sum
        return if (rest > 0) rest else 0L
    }

    fun headline(report: Report): String = when {
        report.status == "cancelled" -> "Cancelled"
        report.status == "ok" && report.mode == MODE_CALL ->
            if (report.call?.isError == true) "The tool reported an error" else "Tool call succeeded"
        report.status == "ok" && report.partial -> "Connected, with a problem"
        report.status == "ok" -> "Connected"
        else -> {
            val step = report.failedStep ?: report.steps.lastOrNull { !it.ok }
            if (step == null) "Failed" else "Failed at: ${stepLabel(step.id)}"
        }
    }

    private fun countPart(listed: Int?, total: Int, more: Boolean, singular: String, plural: String): String? {
        if (listed == null) return null
        val n = if (total > listed) total else listed
        val noun = if (n == 1) singular else plural
        return "$n${if (more) "+" else ""} $noun"
    }

    /** "3 tools · 2 resources · 1 prompt"; only what the server was asked for. */
    fun countsLine(report: Report): String {
        val parts = ArrayList<String>()
        countPart(report.tools?.size, report.toolsTotal, report.toolsMore, "tool", "tools")?.let { parts.add(it) }
        countPart(report.resources?.size, report.resourcesTotal, report.resourcesMore, "resource", "resources")
            ?.let { parts.add(it) }
        countPart(report.prompts?.size, report.promptsTotal, report.promptsMore, "prompt", "prompts")
            ?.let { parts.add(it) }
        return parts.joinToString(" · ")
    }

    fun serverLine(report: Report): String {
        val name = report.serverTitle.ifBlank { report.serverName }
        if (name.isBlank() && report.serverVersion.isBlank()) return ""
        if (report.serverVersion.isBlank()) return name
        if (name.isBlank()) return report.serverVersion
        return "$name ${report.serverVersion}"
    }

    /** A plain-text copy of the result, for "Copy report". Holds no secrets. */
    fun summaryText(report: Report, wallMs: Long): String {
        val sb = StringBuilder()
        sb.append("MCP test: ").append(report.server).append('\n')
        sb.append("Result: ").append(headline(report)).append('\n')
        if (report.transport.isNotEmpty()) {
            sb.append("Transport: ").append(if (report.isStdio) "STDIO" else "HTTP")
            if (report.viaProxy) sb.append(" (via Settings > Network MCP route)")
            sb.append('\n')
        }
        val server = serverLine(report)
        if (server.isNotEmpty()) sb.append("Server: ").append(server).append('\n')
        if (report.protocolVersion.isNotEmpty()) sb.append("Protocol: ").append(report.protocolVersion).append('\n')
        if (report.capabilities.isNotEmpty()) {
            sb.append("Capabilities: ").append(report.capabilities.joinToString(", ")).append('\n')
        }
        val counts = countsLine(report)
        if (counts.isNotEmpty()) sb.append("Found: ").append(counts).append('\n')
        sb.append("Total: ").append(formatMs(wallMs)).append('\n')
        for (step in report.steps) {
            sb.append("  ").append(if (step.ok) "ok    " else "FAIL  ")
                .append(stepLabel(step.id)).append("  ").append(formatMs(step.ms)).append('\n')
            val e = step.error
            if (e != null) {
                val ex = explain(e, step.id, report.isStdio, report.oauth, report.viaProxy)
                sb.append("        ").append(ex.title).append(": ").append(e.message).append('\n')
            }
        }
        val overhead = overheadMs(wallMs, report.steps)
        if (overhead > 0) sb.append("  -     Sandbox startup  ").append(formatMs(overhead)).append('\n')
        for (w in report.warnings) sb.append("Warning: ").append(w).append('\n')
        if (report.stderrTail.isNotEmpty()) sb.append("Server output:\n").append(report.stderrTail).append('\n')
        val tools = report.tools
        if (!tools.isNullOrEmpty()) {
            sb.append("Tools:\n")
            for (t in tools) {
                sb.append("  - ").append(t.name)
                val d = firstLine(t.description, 160)
                if (d.isNotEmpty()) sb.append(": ").append(d)
                sb.append('\n')
            }
        }
        return sb.toString().trimEnd()
    }

    /** First non-blank line of [text], cut to [max] characters. */
    fun firstLine(text: String, max: Int): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
        return if (line.length <= max) line else line.substring(0, max) + "…"
    }

    private fun lastLines(text: String, lines: Int, maxChars: Int): String {
        val kept = text.split('\n').map { it.trimEnd() }
            .filter { it.isNotBlank() && !it.contains(MARK) }
            .takeLast(lines).joinToString("\n")
        return if (kept.length <= maxChars) kept else kept.substring(kept.length - maxChars)
    }

    // ------------------------------------------------------------ try tool

    sealed class ArgsCheck {
        data class Ok(val args: JSONObject) : ArgsCheck()
        data class Invalid(val message: String) : ArgsCheck()
    }

    /**
     * The arguments typed for "Try tool". Blank means no arguments. Anything
     * else must be exactly one JSON object.
     */
    fun validateArgs(text: String): ArgsCheck {
        val t = text.trim()
        if (t.isEmpty()) return ArgsCheck.Ok(JSONObject())
        if (!t.startsWith("{")) {
            return ArgsCheck.Invalid("Arguments must be a JSON object, for example {\"query\": \"test\"}.")
        }
        return try {
            val tokener = JSONTokener(t)
            val value = tokener.nextValue()
            if (value !is JSONObject) {
                ArgsCheck.Invalid("Arguments must be a JSON object, for example {\"query\": \"test\"}.")
            } else if (tokener.nextClean().code != 0) {
                ArgsCheck.Invalid("There is extra text after the JSON object.")
            } else {
                ArgsCheck.Ok(value)
            }
        } catch (e: Exception) {
            ArgsCheck.Invalid("Not valid JSON: " + firstLine(e.message ?: "syntax error", 160))
        }
    }

    /**
     * A starting point for a tool's arguments: its required properties with
     * an empty value of the declared type. "{}" when the schema names none.
     */
    fun argsTemplate(inputSchema: String?): String {
        if (inputSchema.isNullOrBlank()) return "{}"
        return try {
            val schema = JSONObject(inputSchema)
            val props = schema.optJSONObject("properties")
            val required = schema.optJSONArray("required")
            if (props == null || required == null || required.length() == 0) return "{}"
            val out = JSONObject()
            for (i in 0 until required.length()) {
                val key = required.optString(i, "")
                if (key.isEmpty()) continue
                val type = props.optJSONObject(key)?.optString("type", "") ?: ""
                when (type) {
                    "number", "integer" -> out.put(key, 0)
                    "boolean" -> out.put(key, false)
                    "array" -> out.put(key, JSONArray())
                    "object" -> out.put(key, JSONObject())
                    else -> out.put(key, "")
                }
            }
            if (out.length() == 0) "{}" else out.toString(2)
        } catch (_: Exception) {
            "{}"
        }
    }
}
