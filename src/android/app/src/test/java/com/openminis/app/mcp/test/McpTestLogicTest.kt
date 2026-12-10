package com.openminis.app.mcp.test

import com.openminis.app.ProductionSources
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m13-mcp-test] The pure half of the MCP server test. */
class McpTestLogicTest {

    private val mark = McpTestLogic.MARK

    private fun err(
        code: String,
        message: String = "",
        kind: String? = null,
        http: Int? = null,
        exit: Int? = null,
    ) = McpTestLogic.StepError(code, message, kind, http, exit)

    private fun finished(json: String): McpTestLogic.Report {
        val outcome = McpTestLogic.parseOutput("$mark R $json\n", 0, 100)
        assertTrue(outcome is McpTestLogic.Outcome.Finished)
        return (outcome as McpTestLogic.Outcome.Finished).report
    }

    private val okJson = """
        {"v":1,"server":"fake","mode":"test","transport":"stdio","enabled":false,"status":"ok","partial":true,
         "total_ms":1500,"startup_timeout":60,
         "steps":[{"id":"start","ok":true,"ms":300},{"id":"initialize","ok":true,"ms":700},
                  {"id":"tools","ok":true,"ms":200},
                  {"id":"prompts","ok":false,"ms":50,"error":{"code":"MCP_ERROR","message":"Method not found"}}],
         "init":{"protocol_version":"2025-06-18","server_name":"fake","server_version":"1.2.3",
                 "capabilities":["prompts","tools"]},
         "tools":[{"name":"echo","description":"Echo text\nSecond line",
                   "input_schema":{"type":"object","properties":{"text":{"type":"string"},"n":{"type":"integer"}},
                                   "required":["text","n"]}},
                  {"name":"big","schema_too_large":true}],
         "tools_total":2,"tools_more":true,
         "warnings":["Environment variable X is not set"]}
    """.trimIndent().replace("\n", " ")

    // ------------------------------------------------------------ parsing

    @Test
    fun parsesAResult() {
        val r = finished(okJson)
        assertEquals("fake", r.server)
        assertTrue(r.isStdio)
        assertTrue(r.succeeded)
        assertTrue(r.partial)
        assertFalse(r.enabled)
        assertEquals(4, r.steps.size)
        assertEquals(700L, r.steps[1].ms)
        assertEquals("MCP_ERROR", r.steps[3].error?.code)
        assertNull("an optional step is not the failed step", r.failedStep)
        assertEquals("2025-06-18", r.protocolVersion)
        assertEquals("1.2.3", r.serverVersion)
        assertEquals(listOf("prompts", "tools"), r.capabilities)
        assertEquals(2, r.tools?.size)
        assertEquals("echo", r.tools?.get(0)?.name)
        assertTrue(r.tools?.get(0)?.inputSchema?.contains("\"properties\"") == true)
        assertNull(r.tools?.get(1)?.inputSchema)
        assertTrue(r.tools?.get(1)?.schemaTooLarge == true)
        assertTrue(r.toolsMore)
        assertNull("resources were not asked for", r.resources)
        assertEquals(60, r.startupTimeoutSeconds)
        assertEquals(1, r.warnings.size)
        assertNull(r.call)
    }

    @Test
    fun resultIsFoundAmongOtherOutput() {
        val out = "pip noise\n$mark P {\"step\":\"initialize\"}\nmore noise\n$mark R $okJson\ntrailing\n"
        assertTrue(McpTestLogic.parseOutput(out, 0, 100) is McpTestLogic.Outcome.Finished)
        // A result wins over the exit code: the probe reports, then is reaped.
        assertTrue(McpTestLogic.parseOutput(out, 137, 100) is McpTestLogic.Outcome.Finished)
    }

    @Test
    fun progressAndResultLines() {
        assertEquals("tools", McpTestLogic.progressStep("$mark P {\"step\":\"tools\"}"))
        assertNull(McpTestLogic.progressStep("$mark R {\"step\":\"tools\"}"))
        assertNull(McpTestLogic.progressStep("$mark P not json"))
        assertNull(McpTestLogic.progressStep("plain output"))
        assertTrue(McpTestLogic.isResultLine("$mark R {}"))
        assertFalse(McpTestLogic.isResultLine("$mark P {}"))
        assertFalse(McpTestLogic.isResultLine("R {}"))
    }

    @Test
    fun outputWithoutAResult() {
        val missing = McpTestLogic.parseOutput(McpTestLogic.MISSING_MARK + "\n", 3, 100)
        assertTrue(missing is McpTestLogic.Outcome.NoResult)
        assertTrue((missing as McpTestLogic.Outcome.NoResult).title.contains("not installed"))

        val noPython = McpTestLogic.parseOutput(McpTestLogic.NO_PYTHON_MARK + "\n", 4, 100)
        assertTrue((noPython as McpTestLogic.Outcome.NoResult).title.contains("Python"))

        assertTrue(McpTestLogic.parseOutput("", 130, 100) is McpTestLogic.Outcome.Cancelled)

        val timedOut = McpTestLogic.parseOutput("", 124, 100)
        assertTrue((timedOut as McpTestLogic.Outcome.NoResult).title.contains("did not finish"))

        val broken = McpTestLogic.parseOutput("$mark R {not json\n", 0, 100)
        assertTrue((broken as McpTestLogic.Outcome.NoResult).title.contains("could not be read"))

        val other = McpTestLogic.parseOutput("Traceback\nAuthorization: Bearer abcdefgh12345678\n", 1, 100)
        other as McpTestLogic.Outcome.NoResult
        assertTrue(other.detail.contains("exit 1"))
        assertFalse(other.detail.contains("abcdefgh12345678"))
    }

    @Test
    fun parsesACallResult() {
        val r = finished(
            """{"server":"s","mode":"call","transport":"http","status":"ok","steps":[{"id":"initialize","ok":true,"ms":5},
               {"id":"call","ok":true,"ms":9}],
               "call":{"tool":"echo","is_error":true,"text":"nope","text_truncated":false,"other_parts":1,
                       "raw":"{}","raw_truncated":true}}""".replace("\n", " "),
        )
        assertEquals(McpTestLogic.MODE_CALL, r.mode)
        assertFalse(r.isStdio)
        val call = r.call
        assertNotNull(call)
        assertEquals("echo", call?.tool)
        assertTrue(call?.isError == true)
        assertEquals("nope", call?.text)
        assertEquals(1, call?.otherParts)
        assertTrue(call?.rawTruncated == true)
        assertEquals("The tool reported an error", McpTestLogic.headline(r))
    }

    @Test
    fun errorTextIsRedactedOnTheWayIn() {
        val r = finished(
            """{"server":"s","transport":"http","status":"failed",
               "steps":[{"id":"initialize","ok":false,"ms":5,
                         "error":{"code":"CONNECTION_ERROR","http_status":401,
                                  "message":"HTTP 401: bad Authorization: Bearer abcdefgh12345678"}}],
               "stderr_tail":"OPENAI_API_KEY=sk-abcdefgh12345678 missing"}""".replace("\n", " "),
        )
        assertFalse(r.steps[0].error!!.message.contains("abcdefgh12345678"))
        assertFalse(r.stderrTail.contains("sk-abcdefgh12345678"))
        assertEquals(401, r.steps[0].error?.httpStatus)
        assertEquals("initialize", r.failedStep?.id)
        assertEquals("Failed at: Initialize", McpTestLogic.headline(r))
    }

    // ----------------------------------------------------- classification

    @Test
    fun classifiesByStructure() {
        assertEquals(McpTestLogic.Category.OAUTH_SIGN_IN, McpTestLogic.classify(err("AUTH_REQUIRED", "OAuth token expired")))
        assertEquals(McpTestLogic.Category.AUTH_REJECTED, McpTestLogic.classify(err("CONNECTION_ERROR", "HTTP 401: x", http = 401)))
        assertEquals(McpTestLogic.Category.AUTH_REJECTED, McpTestLogic.classify(err("CONNECTION_ERROR", "HTTP 403: x", http = 403)))
        assertEquals(McpTestLogic.Category.TIMEOUT, McpTestLogic.classify(err("TIMEOUT", "request timed out after 30s")))
        assertEquals(McpTestLogic.Category.TIMEOUT, McpTestLogic.classify(err("CONNECTION_ERROR", "x", kind = "timeout")))
        assertEquals(McpTestLogic.Category.DNS, McpTestLogic.classify(err("CONNECTION_ERROR", "x", kind = "dns")))
        assertEquals(McpTestLogic.Category.REFUSED, McpTestLogic.classify(err("CONNECTION_ERROR", "x", kind = "refused")))
        assertEquals(McpTestLogic.Category.UNREACHABLE, McpTestLogic.classify(err("CONNECTION_ERROR", "x", kind = "unreachable")))
        assertEquals(McpTestLogic.Category.RESET, McpTestLogic.classify(err("CONNECTION_ERROR", "x", kind = "reset")))
        assertEquals(McpTestLogic.Category.TLS, McpTestLogic.classify(err("CONNECTION_ERROR", "x", kind = "tls")))
        assertEquals(McpTestLogic.Category.PROXY, McpTestLogic.classify(err("CONNECTION_ERROR", "x", kind = "proxy")))
        assertEquals(McpTestLogic.Category.PROCESS_EXIT, McpTestLogic.classify(err("STDIO_CRASH", "server exited", exit = 1)))
        assertEquals(McpTestLogic.Category.PROCESS_EXIT, McpTestLogic.classify(err("CONNECTION_ERROR", "x", kind = "exit")))
        assertEquals(McpTestLogic.Category.COMMAND_NOT_FOUND, McpTestLogic.classify(err("CONNECTION_ERROR", "command not found: uvx")))
        assertEquals(McpTestLogic.Category.BAD_RESPONSE, McpTestLogic.classify(err("PARSE_ERROR", "Invalid JSON response")))
        assertEquals(McpTestLogic.Category.HTTP_STATUS, McpTestLogic.classify(err("CONNECTION_ERROR", "HTTP 404: nope", http = 404)))
        assertEquals(McpTestLogic.Category.SERVER_ERROR, McpTestLogic.classify(err("MCP_ERROR", "Method not found")))
        assertEquals(McpTestLogic.Category.NOT_CONFIGURED, McpTestLogic.classify(err("NOT_FOUND", "no such server")))
        assertEquals(McpTestLogic.Category.CANCELLED, McpTestLogic.classify(err("CANCELLED", "cancelled")))
        assertEquals(McpTestLogic.Category.UNKNOWN, McpTestLogic.classify(err("PROBE_ERROR", "ValueError: odd")))
    }

    @Test
    fun structureBeatsWording() {
        // A 401 whose body happens to mention a timeout is still an auth failure.
        assertEquals(McpTestLogic.Category.AUTH_REJECTED, McpTestLogic.classify(err("CONNECTION_ERROR", "HTTP 401: session timed out", http = 401)))
        // A server's own error mentioning certificates is the server's error.
        assertEquals(McpTestLogic.Category.SERVER_ERROR, McpTestLogic.classify(err("MCP_ERROR", "certificate id is required")))
        // A tool named "tls-scan" in a not-found message does not make it TLS.
        assertEquals(McpTestLogic.Category.UNKNOWN, McpTestLogic.classify(err("PROBE_ERROR", "odd failure in details")))
    }

    @Test
    fun wordingIsTheFallback() {
        assertEquals(McpTestLogic.Category.TLS, McpTestLogic.classify(err("CONNECTION_ERROR", "[SSL: CERTIFICATE_VERIFY_FAILED] certificate verify failed")))
        assertEquals(McpTestLogic.Category.DNS, McpTestLogic.classify(err("CONNECTION_ERROR", "[Errno -2] Name or service not known")))
        assertEquals(McpTestLogic.Category.DNS, McpTestLogic.classify(err("CONNECTION_ERROR", "[Errno -5] Name does not resolve")))
        assertEquals(McpTestLogic.Category.REFUSED, McpTestLogic.classify(err("CONNECTION_ERROR", "[Errno 111] Connection refused")))
        assertEquals(McpTestLogic.Category.UNREACHABLE, McpTestLogic.classify(err("CONNECTION_ERROR", "[Errno 101] Network unreachable")))
        assertEquals(McpTestLogic.Category.RESET, McpTestLogic.classify(err("CONNECTION_ERROR", "[Errno 104] Connection reset by peer")))
        assertEquals(McpTestLogic.Category.TIMEOUT, McpTestLogic.classify(err("CONNECTION_ERROR", "The read operation timed out")))
        assertEquals(McpTestLogic.Category.RUNTIME_MISSING, McpTestLogic.classify(err("CONNECTION_ERROR", "the HTTP runtime (httpx) is not installed")))
    }

    @Test
    fun explanationsAreSpecific() {
        val oauth401 = McpTestLogic.explain(err("CONNECTION_ERROR", "HTTP 401", http = 401), "initialize", false, true, false)
        assertEquals("Not authorized (HTTP 401)", oauth401.title)
        assertTrue(oauth401.advice.contains("sign in again"))
        val key403 = McpTestLogic.explain(err("CONNECTION_ERROR", "HTTP 403", http = 403), "initialize", false, false, false)
        assertEquals("Access denied (HTTP 403)", key403.title)
        assertTrue(key403.advice.contains("Authorization header"))
        val exit = McpTestLogic.explain(err("STDIO_CRASH", "x", kind = "exit", exit = 127), "initialize", true, false, false)
        assertEquals("Server process exited (code 127)", exit.title)
        val slowStart = McpTestLogic.explain(err("TIMEOUT", "x"), "initialize", true, false, false)
        assertTrue(slowStart.advice.contains("startup timeout"))
        val notFound = McpTestLogic.explain(err("CONNECTION_ERROR", "HTTP 404", http = 404), "initialize", false, false, false)
        assertEquals("HTTP 404", notFound.title)
        assertTrue(notFound.advice.contains("Streamable HTTP"))
        val html = McpTestLogic.explain(err("PARSE_ERROR", "Invalid JSON response"), "initialize", false, false, false)
        assertEquals("Not an MCP response", html.title)
        // Every category has a title and advice.
        for (code in listOf("AUTH_REQUIRED", "TIMEOUT", "STDIO_CRASH", "PARSE_ERROR", "MCP_ERROR", "NOT_FOUND", "CANCELLED", "X")) {
            for (stdio in listOf(true, false)) {
                val ex = McpTestLogic.explain(err(code), "tools", stdio, false, true)
                assertTrue(ex.title.isNotBlank())
                assertTrue(ex.advice.isNotBlank())
            }
        }
        for (kind in listOf("tls", "dns", "refused", "unreachable", "reset", "proxy", "timeout")) {
            val ex = McpTestLogic.explain(err("CONNECTION_ERROR", kind = kind), "initialize", false, false, false)
            assertTrue(ex.title.isNotBlank() && ex.title != "Failed")
        }
    }

    // ---------------------------------------------------------- redaction

    @Test
    fun redactsCredentialShapes() {
        fun gone(text: String, secret: String) {
            val out = McpTestLogic.redact(text)
            assertFalse("still there in: $out", out.contains(secret))
            assertTrue(out.contains(McpTestLogic.REDACTED))
        }
        gone("Authorization: Bearer abc.def-ghi_12345", "abc.def-ghi_12345")
        gone("{\"authorization\": \"Token zzzzzzzzzzzz\"}", "zzzzzzzzzzzz")
        gone("sent bearer ABCDEFGH12345678 to server", "ABCDEFGH12345678")
        gone("Cookie: sid=secretcookievalue", "secretcookievalue")
        gone("https://host/mcp?api_key=k-1234567890&x=1", "k-1234567890")
        gone("GITHUB_TOKEN=ghp_abcdefghijklmnop not valid", "ghp_abcdefghijklmnop")
        gone("\"client_secret\": \"s3cr3t-value-1\"", "s3cr3t-value-1")
        gone("https://user:hunter2pass@host/mcp", "hunter2pass")
    }

    @Test
    fun redactionLeavesOrdinaryTextAlone() {
        for (text in listOf(
            "",
            "HTTP 404: Not Found",
            "[Errno 111] Connection refused",
            "server exited before answering",
            "Method not found: tools/list",
            "https://example.com:8443/mcp",
            "the token is missing",
        )) {
            assertEquals(text, McpTestLogic.redact(text))
        }
    }

    // ------------------------------------------------------------- timing

    @Test
    fun formatsDurations() {
        assertEquals("0 ms", McpTestLogic.formatMs(0))
        assertEquals("0 ms", McpTestLogic.formatMs(-5))
        assertEquals("850 ms", McpTestLogic.formatMs(850))
        assertEquals("1.0 s", McpTestLogic.formatMs(1000))
        assertEquals("1.2 s", McpTestLogic.formatMs(1234))
        assertEquals("12 s", McpTestLogic.formatMs(12_900))
        assertEquals("1m 05s", McpTestLogic.formatMs(65_000))
    }

    @Test
    fun overheadIsWhatTheStepsDoNotCover() {
        val steps = listOf(
            McpTestLogic.Step("initialize", true, 700),
            McpTestLogic.Step("tools", true, 200),
        )
        assertEquals(600L, McpTestLogic.overheadMs(1500, steps))
        assertEquals(0L, McpTestLogic.overheadMs(500, steps))
        assertEquals(1500L, McpTestLogic.overheadMs(1500, emptyList()))
    }

    @Test
    fun deadlines() {
        assertEquals(60, McpTestLogic.effectiveStartupTimeoutSeconds(null))
        assertEquals(60, McpTestLogic.effectiveStartupTimeoutSeconds(0))
        assertEquals(60, McpTestLogic.effectiveStartupTimeoutSeconds(901))
        assertEquals(300, McpTestLogic.effectiveStartupTimeoutSeconds(300))

        val http = McpTestLogic.deadlineSeconds(false, null, McpTestLogic.MODE_TEST)
        val stdio = McpTestLogic.deadlineSeconds(true, null, McpTestLogic.MODE_TEST)
        val slowStdio = McpTestLogic.deadlineSeconds(true, 600, McpTestLogic.MODE_TEST)
        assertTrue(http >= 4 * McpTestLogic.STEP_TIMEOUT_SECONDS)
        assertTrue(stdio > http)
        assertEquals(540, slowStdio - stdio)
        assertTrue(McpTestLogic.deadlineSeconds(false, null, McpTestLogic.MODE_CALL) >= McpTestLogic.CALL_TIMEOUT_SECONDS)
        // The host always waits longer than the probe's own deadline.
        assertTrue(McpTestLogic.hostTimeoutMs(http) > http * 1000L)
    }

    @Test
    fun requestCarriesOnlyWhatTheProbeNeeds() {
        val test = JSONObject(McpTestLogic.buildRequest("my server", McpTestLogic.MODE_TEST, 180, "/.minis-exit/x.cancel"))
        assertEquals("my server", test.getString("server"))
        assertEquals("test", test.getString("mode"))
        assertEquals(180, test.getInt("deadline"))
        assertEquals("/.minis-exit/x.cancel", test.getString("cancel_path"))
        assertFalse(test.has("tool"))
        assertFalse(test.has("args"))

        val args = JSONObject().put("q", "it's \"quoted\" \$HOME `x`")
        val call = JSONObject(McpTestLogic.buildRequest("s", McpTestLogic.MODE_CALL, 200, null, "echo", args))
        assertEquals("call", call.getString("mode"))
        assertEquals("echo", call.getString("tool"))
        assertEquals("it's \"quoted\" \$HOME `x`", call.getJSONObject("args").getString("q"))
        assertFalse(call.has("cancel_path"))

        // An unknown mode never becomes a call.
        assertEquals("test", JSONObject(McpTestLogic.buildRequest("s", "weird", 1, null)).getString("mode"))
    }

    // ----------------------------------------------------------- try tool

    @Test
    fun argumentsMustBeOneJsonObject() {
        fun ok(text: String) = McpTestLogic.validateArgs(text) as McpTestLogic.ArgsCheck.Ok
        fun bad(text: String) {
            assertTrue("accepted: $text", McpTestLogic.validateArgs(text) is McpTestLogic.ArgsCheck.Invalid)
        }
        assertEquals(0, ok("").args.length())
        assertEquals(0, ok("   \n ").args.length())
        assertEquals(0, ok("{}").args.length())
        assertEquals("b", ok(" {\"a\": \"b\"} ").args.getString("a"))
        assertEquals(2, ok("{\"a\": {\"n\": [1, 2]}, \"b\": null}").args.getJSONObject("a").getJSONArray("n").length())
        bad("[1, 2]")
        bad("\"text\"")
        bad("42")
        bad("null")
        bad("{\"a\": ")
        bad("{\"a\": 1} trailing")
        bad("{\"a\": 1}{\"b\": 2}")
        bad("a=1")
    }

    @Test
    fun templateListsRequiredArguments() {
        val r = finished(okJson)
        val template = JSONObject(McpTestLogic.argsTemplate(r.tools!![0].inputSchema))
        assertEquals("", template.getString("text"))
        assertEquals(0, template.getInt("n"))
        assertEquals(2, template.length())
        assertEquals("{}", McpTestLogic.argsTemplate(null))
        assertEquals("{}", McpTestLogic.argsTemplate("not json"))
        assertEquals("{}", McpTestLogic.argsTemplate("{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}}}"))
        // Whatever the template is, it validates.
        assertTrue(McpTestLogic.validateArgs(McpTestLogic.argsTemplate(r.tools!![0].inputSchema)) is McpTestLogic.ArgsCheck.Ok)
    }

    // --------------------------------------------------------- formatting

    @Test
    fun countsAndSummary() {
        val r = finished(okJson)
        assertEquals("2+ tools", McpTestLogic.countsLine(r))
        assertEquals("fake 1.2.3", McpTestLogic.serverLine(r))
        assertEquals("Connected, with a problem", McpTestLogic.headline(r))
        val text = McpTestLogic.summaryText(r, 2000)
        assertTrue(text.contains("MCP test: fake"))
        assertTrue(text.contains("Protocol: 2025-06-18"))
        assertTrue(text.contains("Total: 2.0 s"))
        assertTrue(text.contains("Initialize  700 ms"))
        assertTrue(text.contains("- echo: Echo text"))
        assertFalse("only the first line of a description", text.contains("Second line"))
        assertTrue(text.contains("Sandbox startup  750 ms"))

        val one = finished("""{"server":"s","transport":"http","status":"ok","tools":[{"name":"a"}],"tools_total":1,"resources":[],"prompts":[{"name":"p"}],"prompts_total":1}""")
        assertEquals("1 tool · 0 resources · 1 prompt", McpTestLogic.countsLine(one))
        assertEquals("Connected", McpTestLogic.headline(one))
        assertEquals("", McpTestLogic.serverLine(one))
    }

    @Test
    fun firstLineOfText() {
        assertEquals("", McpTestLogic.firstLine("  \n \n", 10))
        assertEquals("abc", McpTestLogic.firstLine("\n  abc  \ndef", 10))
        assertEquals("abcde…", McpTestLogic.firstLine("abcdefgh", 5))
    }

    // ------------------------------------------------------- source guards

    @Test
    fun commandTakesNoUserText() {
        // The command line is a constant: the server, tool and arguments go by
        // environment, so there is nothing to quote and nothing to inject.
        assertTrue(McpTestLogic.COMMAND.contains(McpTestLogic.PROBE_GUEST_PATH))
        assertTrue(McpTestLogic.COMMAND.endsWith("exec python3 \"\$P\""))
        val runner = ProductionSources.read("mcp/test/McpTestRunner.kt")
        assertTrue(runner.contains("command = McpTestLogic.COMMAND,"))
        assertTrue(runner.contains("envVars[McpTestLogic.REQUEST_ENV] = request"))
    }

    @Test
    fun runnerKeepsOutOfLiveSessions() {
        val runner = ProductionSources.read("mcp/test/McpTestRunner.kt")
        // Its own process and the global mounts only; never a chat's shell.
        assertTrue(runner.contains("FreshProcessShell("))
        assertTrue(runner.contains("SessionMounts.forContext(appContext, null).mounts"))
        assertFalse(runner.contains("ExecutionCoordinator.execute("))
        assertFalse(runner.contains("ShellSessionManager"))
        // What the command printed is never logged.
        val logLines = runner.lines().filter { it.contains("AppLogger.") || it.contains("Log.") }
        assertEquals(1, logLines.size)
        assertFalse(logLines[0].contains("output"))
        assertFalse(logLines[0].contains("request"))
    }

    @Test
    fun screenHook() {
        val screen = ProductionSources.read("ui/settings/MCPIntegrationsScreen.kt")
        assertTrue(screen.contains("McpTestButton(onClick = { testServerId = server.id })"))
        assertTrue(screen.contains("McpTestSheet("))
    }
}
