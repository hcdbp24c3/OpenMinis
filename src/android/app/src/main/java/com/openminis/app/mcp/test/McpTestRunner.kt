package com.openminis.app.mcp.test

import android.content.Context
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.FreshProcessShell
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.sandbox.RootfsManager
import com.openminis.app.sandbox.SeccompFallbackPolicy
import com.openminis.app.sandbox.SessionMounts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * [T-coding-m13-mcp-test] Runs one MCP server test (or one "Try tool" call) in
 * the sandbox and returns what [McpTestLogic] makes of it.
 *
 * How it stays out of the way of live chats:
 *  - It runs `probe.py` in its OWN PRoot process ([FreshProcessShell]) with
 *    the global mounts only: no chat session's shell, workspace, Stop button
 *    or stop epoch is involved, and no per-session directory is created.
 *  - The probe never talks to the `minis-mcp-cli` daemon, so servers the
 *    agent has warm keep their sessions and nothing is refreshed or evicted.
 *
 * The environment is the one the agent's shell gets: the enabled App
 * environment variables, plus (inside [FreshProcessShell]) the Settings >
 * Network variables including the MCP route. The request itself is one more
 * environment entry, so nothing typed by the user reaches a shell parser.
 *
 * Nothing the command prints is logged: only the outcome's status is.
 */
class McpTestRunner(context: Context) {

    private val appContext: Context = context.applicationContext

    /** Outlives the caller: a finished test still has a server process to reap. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var shell: FreshProcessShell? = null
    @Volatile private var cancelFile: File? = null
    @Volatile private var cancelRequested = false

    /**
     * Run to an [McpTestLogic.Outcome]. Never throws for a failed test; a
     * cancelled caller cancels the test. [onStep] is called (off the main
     * thread) with the id of each step as it starts.
     */
    suspend fun run(
        server: MCPRepository.MCPServerConfig,
        mode: String = McpTestLogic.MODE_TEST,
        tool: String? = null,
        args: JSONObject? = null,
        onStep: (String) -> Unit = {},
    ): McpTestLogic.Outcome = withContext(Dispatchers.IO) {
        cancelRequested = false
        val deadline = McpTestLogic.deadlineSeconds(server.isStdio, server.startupTimeoutSeconds, mode)
        val hostTimeoutMs = McpTestLogic.hostTimeoutMs(deadline)
        try {
            if (!PRootKernel.isBooted) PRootKernel.boot(appContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext McpTestLogic.Outcome.NoResult(
                "The sandbox could not be started",
                McpTestLogic.firstLine(e.message ?: e.javaClass.simpleName, 200),
            )
        }

        // The rootfs is the guest's "/", so this file is the same on both sides.
        val exitDir = File(RootfsManager.getInstance(appContext).rootfsDir, FreshProcessShell.EXIT_DIR_NAME)
        runCatching { exitDir.mkdirs() }
        val cancelName = "mcp-probe-" + UUID.randomUUID().toString() + ".cancel"
        val cancel = File(exitDir, cancelName)
        cancelFile = cancel
        val request = McpTestLogic.buildRequest(
            serverId = server.id,
            mode = mode,
            deadlineSeconds = deadline,
            cancelGuestPath = "/" + FreshProcessShell.EXIT_DIR_NAME + "/" + cancelName,
            tool = tool,
            args = args,
        )
        val envVars = HashMap<String, String>()
        envVars.putAll(ExecutionCoordinator.envVarRepository?.allAsDict() ?: emptyMap())
        envVars[McpTestLogic.REQUEST_ENV] = request
        val mounts = SessionMounts.forContext(appContext, null).mounts

        val resultLine = CompletableDeferred<String>()
        val onLine: (String) -> Unit = { line ->
            val step = McpTestLogic.progressStep(line)
            if (step != null) {
                runCatching { onStep(step) }
            } else if (McpTestLogic.isResultLine(line)) {
                resultLine.complete(line)
            }
        }

        suspend fun attempt(noSeccomp: Boolean): Pair<String, Int> {
            val s = FreshProcessShell(
                context = appContext,
                sessionId = SHELL_ID,
                sessionBindMounts = mounts,
                useNoSeccomp = noSeccomp,
            )
            shell = s
            if (cancelRequested) return Pair("", FreshProcessShell.CANCELLED_EXIT)
            return s.execute(
                command = McpTestLogic.COMMAND,
                timeout = hostTimeoutMs,
                envVars = envVars,
                lineCallback = onLine,
            )
        }

        // In the runner's scope, not the caller's: once the result line is in,
        // the caller gets its answer while the probe finishes reaping the
        // server it started.
        val exec = scope.async {
            try {
                val started = System.currentTimeMillis()
                var result = attempt(noSeccomp = false)
                // Same narrow self-heal every other shell path has (GH#186).
                if (SeccompFallbackPolicy.shouldRetryWithoutSeccomp(
                        exitCode = result.second,
                        durationMs = System.currentTimeMillis() - started,
                        producedOutput = result.first.isNotEmpty(),
                        alreadyRetried = false,
                    )
                ) {
                    result = attempt(noSeccomp = true)
                }
                result
            } finally {
                runCatching { cancel.delete() }
            }
        }

        val outcome = try {
            val line = select<String?> {
                resultLine.onAwait { it }
                exec.onAwait { null }
            }
            if (line != null) {
                McpTestLogic.parseOutput(line, 0, (hostTimeoutMs / 1000L).toInt())
            } else {
                val (output, exitCode) = exec.await()
                if (cancelRequested && !resultLine.isCompleted) {
                    McpTestLogic.Outcome.Cancelled
                } else {
                    McpTestLogic.parseOutput(output, exitCode, (hostTimeoutMs / 1000L).toInt())
                }
            }
        } catch (e: CancellationException) {
            cancel()
            throw e
        } catch (e: Exception) {
            McpTestLogic.Outcome.NoResult(
                "The test could not be run",
                McpTestLogic.firstLine(e.message ?: e.javaClass.simpleName, 200),
            )
        }
        AppLogger.info(TAG, "mcp test mode=$mode stdio=${server.isStdio} outcome=${describe(outcome)}")
        outcome
    }

    /**
     * Stop a running test. The probe is asked first (it then stops the server
     * it started and reports "cancelled"); if it has not ended shortly after,
     * its process group is killed.
     */
    fun cancel() {
        cancelRequested = true
        val file = cancelFile
        val running = shell
        scope.launch {
            runCatching { file?.writeText("cancel") }
            delay(CANCEL_GRACE_MS)
            runCatching { running?.stop() }
            runCatching { file?.delete() }
        }
    }

    private fun describe(outcome: McpTestLogic.Outcome): String = when (outcome) {
        is McpTestLogic.Outcome.Finished -> outcome.report.status
        is McpTestLogic.Outcome.NoResult -> "no-result"
        McpTestLogic.Outcome.Cancelled -> "cancelled"
    }

    private companion object {
        const val TAG = "McpTestRunner"

        /** Names the probe's shell in logs; it is not a chat session. */
        const val SHELL_ID = "mcp-test"

        /** How long the probe gets to stop by itself before it is killed. */
        const val CANCEL_GRACE_MS = 2_500L
    }
}
