package com.openminis.app.sandbox

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * Executes shell commands inside the PRoot sandbox via ProcessBuilder.
 * Corresponds to iOS ISHShellExecutor.
 */
object ShellExecutor {

    private const val TAG = "ShellExecutor"
    private const val DEFAULT_TIMEOUT_MS = 600_000L // 10 minutes

    data class ShellResult(
        val output: String,
        val exitCode: Int,
        val durationMs: Long
    )

    /**
     * Every session-less process currently running. This used to be a
     * single `currentProcess` slot: with Test-all running four hosts
     * in parallel through here, the slot named whichever proot wrote
     * last, and Stop-all killed that one at random while the others
     * (and their ssh children) ran on untraced (audit 49182 T-3).
     * Registration is per process; [destroyCurrent] ends them all.
     */
    internal class RunningProcesses {
        private val processes: MutableSet<Process> =
            java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

        fun register(process: Process) {
            processes.add(process)
        }

        fun unregister(process: Process?) {
            if (process != null) processes.remove(process)
        }

        fun snapshot(): List<Process> = processes.toList()

        /** Kill every registered process with [kill]; returns how many there were. */
        fun destroyAll(kill: (Process) -> Unit): Int {
            val all = snapshot()
            for (process in all) {
                unregister(process)
                runCatching { kill(process) }
            }
            return all.size
        }
    }

    private val running = RunningProcesses()

    /**
     * Execute a command inside the PRoot sandbox.
     *
     * @param context Android context for resolving PROOT_TMP_DIR
     * @param command Shell command string to execute
     * @param timeout Timeout in milliseconds (default 10 minutes)
     * @param environment Additional environment variables
     * @param lineCallback Called for each line of output (on IO dispatcher)
     * @return ShellResult with combined stdout+stderr, exit code, and duration
     */
    suspend fun execute(
        context: Context,
        command: String,
        timeout: Long = DEFAULT_TIMEOUT_MS,
        environment: Map<String, String> = emptyMap(),
        lineCallback: ((String) -> Unit)? = null,
        /** Per-invocation PRoot binds (linux -> host); see PRootKernel.buildProotCommand. */
        extraBindMounts: Map<String, String> = emptyMap(),
        /** Stop the command after this many output characters (0 = no limit, S-T12). */
        outputLimitChars: Long = 0,
    ): ShellResult = withContext(Dispatchers.IO) {
        check(PRootKernel.isBooted) { "PRootKernel must be booted before executing commands" }

        val first = runOnce(context, command, timeout, environment, lineCallback, noSeccomp = false, extraBindMounts = extraBindMounts, outputLimitChars = outputLimitChars)
        // [FIX-261030-14] Pick up proot's seccomp evidence lines for the log.
        ProotSeccompDiag.collect()

        // [T-android-seccomp-selfheal / GH#186] If the child died on an early
        // fatal signal with no output at all, the host kernel's seccomp fast
        // path is the prime suspect — retry once without it. Gated hard so a
        // normal failing command is never re-run; see SeccompFallbackPolicy.
        if (!SeccompFallbackPolicy.shouldRetryWithoutSeccomp(
                exitCode = first.exitCode,
                durationMs = first.durationMs,
                producedOutput = first.output.isNotEmpty(),
                // [FIX-261030-09] The first run already had the workaround.
                // [audit-49182 TB-4] A per-invocation bind means the SSH
                // launcher: its one-shot askpass secret may already be
                // consumed and the remote command may already have run,
                // so it is never re-run here either.
                alreadyRetried = ProotCompatMode.useNoSeccomp || extraBindMounts.isNotEmpty(),
            )
        ) {
            return@withContext first
        }

        com.openminis.app.logging.AppLogger.warning(
            TAG,
            SeccompFallbackPolicy.retryLogLine(first.exitCode, first.durationMs, "shell command"),
        )
        // The retry deliberately reuses the caller's lineCallback: the first
        // attempt produced no output (that is a precondition of retrying), so
        // there is nothing to duplicate.
        val retried = runOnce(context, command, timeout, environment, lineCallback, noSeccomp = true, extraBindMounts = extraBindMounts, outputLimitChars = outputLimitChars)
        if (retried.exitCode == 0) {
            com.openminis.app.logging.AppLogger.warning(
                TAG,
                "[proot-retry] succeeded with ${SeccompFallbackPolicy.NO_SECCOMP_ENV}=1 — " +
                    "this device needs the seccomp workaround (GH#186)",
            )
        }
        // Whatever the retry returned is what the caller sees: if it failed
        // too, the error surfaces normally rather than being swallowed.
        retried
    }

    /**
     * One proot invocation. Split out of [execute] so the GH#186 seccomp
     * fallback can re-run the identical command instead of duplicating the
     * spawn/plumbing logic.
     */
    private suspend fun runOnce(
        context: Context,
        command: String,
        timeout: Long,
        environment: Map<String, String>,
        lineCallback: ((String) -> Unit)?,
        noSeccomp: Boolean,
        extraBindMounts: Map<String, String> = emptyMap(),
        outputLimitChars: Long = 0,
    ): ShellResult = withContext(Dispatchers.IO) {
        val prootCommand = PRootKernel.buildProotCommand(command, extraBindMounts)

        // A command carrying per-invocation binds is the SSH launcher;
        // its text is fixed and harmless now, but log only its shape
        // so no future launcher detail reaches logcat (TB-2).
        Log.d(TAG, if (extraBindMounts.isEmpty()) "Executing: $command" else "Executing: <bound command, ${command.length} bytes>")

        val startTime = System.currentTimeMillis()

        val processBuilder = ProcessBuilder(prootCommand)
        processBuilder.redirectErrorStream(true)

        // Set required environment for PRoot
        val env = processBuilder.environment()
        env["PROOT_TMP_DIR"] = PRootKernel.getProotTmpDir(context).absolutePath
        // [FIX-261030-14] stderr is always merged here, so file only.
        ProotSeccompDiag.applyEnv(env, stderrSeparated = false)
        if (PRootKernel.nativeLibDir.isNotEmpty()) {
            env["LD_LIBRARY_PATH"] = PRootKernel.nativeLibDir
        }
        if (PRootKernel.prootLoaderPath.isNotEmpty()) {
            env["PROOT_LOADER"] = PRootKernel.prootLoaderPath
        }
        if (PRootKernel.prootLoader32Path.isNotEmpty()) {
            env["PROOT_LOADER_32"] = PRootKernel.prootLoader32Path
        }

        // Apply custom environment from PRootKernel
        for ((key, value) in PRootKernel.customEnvironment) {
            env[key] = value
        }
        // [T-net-android-phase3] Settings > Network "Shell" route: proxy
        // variables for the local entry (empty = direct, unchanged). Before
        // the caller's / user's own variables, which may override them.
        env.putAll(com.openminis.app.network.NetworkShellEnvironment.proxyVariables())

        // Apply per-call environment overrides
        for ((key, value) in environment) {
            env[key] = value
        }
        // [DOC-261106-05] After the per-call overrides: the manual stays read-only.
        MinisManual.applyReadOnlyEnv(env)
        // [FEAT-261121-06] Likewise last: the delete guard cannot be switched off from the guest's side.
        com.openminis.app.fileguard.FileGuardWiring.applyEnv(env)

        // [T-android-seccomp-selfheal / GH#186] Applied last so nothing above
        // can clobber it on the retry attempt.
        // [FIX-261030-09] Or the whole device is in compatibility mode.
        if (noSeccomp || ProotCompatMode.useNoSeccomp) {
            SeccompFallbackPolicy.applyNoSeccomp(env)
        }

        // [FIX-261027-18] Head and tail only, and lines capped: see
        // HeadTailCapture and ShellLineFeeder.
        val output = HeadTailCapture()
        var exitCode = -1
        var ownProcess: Process? = null
        var outputLimited = false

        try {
            withTimeout(timeout) {
                // [T-shell-stall-yes-head] SIGPIPE unblocked in the child; see SpawnSignalMask.
                val process = SpawnSignalMask.start(processBuilder)
                ownProcess = process
                running.register(process)

                try {
                    // Read raw chars to preserve \r for TerminalSanitizer CR-folding.
                    // readLine() would consume \r as line terminator, losing progress overwrites.
                    InputStreamReader(process.inputStream, StandardCharsets.UTF_8).use { reader ->
                        val buf = CharArray(4096)
                        // Feed lines to callback for UI updates
                        val lines = lineCallback?.let { ShellLineFeeder(dropCarriageReturns = true, callback = it) }
                        var n: Int
                        while (reader.read(buf).also { n = it } != -1) {
                            val text = String(buf, 0, n)
                            output.append(text)
                            lines?.feed(text)
                            if (outputLimitChars > 0 && output.length > outputLimitChars) {
                                // Flood cap (S-T12): stop the command,
                                // not just the reading.
                                outputLimited = true
                                killTree(process)
                                break
                            }
                        }
                        lines?.flush()
                    }

                    exitCode = if (outputLimited) {
                        FreshProcessShell.OUTPUT_LIMIT_EXIT
                    } else {
                        process.waitFor()
                    }
                } finally {
                    running.unregister(process)
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            Log.w(TAG, "Command timed out after ${timeout}ms" + if (extraBindMounts.isEmpty()) ": $command" else "")
            ownProcess?.let { killTree(it) }
            running.unregister(ownProcess)
            output.append("\n[Command timed out after ${timeout / 1000}s]\n")
            exitCode = 124 // Standard timeout exit code
        } catch (oom: OutOfMemoryError) {
            // [FIX-261027-18] Last resort; the buffers above are bounded.
            Log.e(TAG, "Out of memory after ${output.length} chars of output")
            ownProcess?.let { killTree(it) }
            running.unregister(ownProcess)
            return@withContext ShellResult(
                output = FreshProcessShell.outputOverflowNotice(output.length),
                exitCode = FreshProcessShell.OUTPUT_OVERFLOW_EXIT,
                durationMs = System.currentTimeMillis() - startTime,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Command failed", e)
            ownProcess?.let { killTree(it) }
            running.unregister(ownProcess)
            output.append("\n[Error: ${e.message}]\n")
            exitCode = -1
        }

        if (outputLimited) {
            output.append("\n" + FreshProcessShell.outputLimitNotice(outputLimitChars))
        }
        val durationMs = System.currentTimeMillis() - startTime
        Log.d(TAG, "Command completed in ${durationMs}ms with exit code $exitCode")

        ShellResult(
            output = output.toString().trimEnd(),
            exitCode = exitCode,
            durationMs = durationMs
        )
    }

    /**
     * Kill [process] and its guest descendants (the ssh child of a
     * timed-out Test, say), not just the proot wrapper - killing
     * proot alone orphans the connection and the remote command
     * (audit 49182 T-3). Same tree kill as the fresh-process path.
     */
    private fun killTree(process: Process) {
        FreshProcessShell.killProcessTree(process)
        runCatching { process.destroyForcibly() }
    }

    /**
     * Forcibly destroy every session-less process currently running
     * (Stop-all). Parallel Test-all runs are all ended, each with
     * its whole tree, instead of one at random.
     */
    fun destroyCurrent() {
        val n = running.destroyAll { killTree(it) }
        if (n > 0) Log.i(TAG, "Destroyed $n session-less process(es)")
    }

    /** Session-less processes currently running (0 when idle). */
    val runningProcessCount: Int get() = running.snapshot().size
}
