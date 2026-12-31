package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.config.ConfigRisk
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.config.confirm.ConfirmOutcome
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.config.confirm.PendingConfigChangeItem
import com.openminis.app.data.gitvault.GitVault
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.sandbox.RootfsManager
import com.openminis.app.sandbox.ShellExecutor
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * [T-coding-m15-ssh] The part that touches the device: writes what ssh needs
 * into the sandbox and runs the launcher there.
 *
 * Transport is the OpenSSH client INSIDE the PRoot sandbox (see NOTES for why
 * not a JVM library). The remote command is therefore an ordinary sandbox
 * command: it streams, times out, is counted against the process budget and is
 * killed by Stop exactly like a local `shell_execute`.
 *
 * Secrets:
 *  - a private key is written to `/root/.minis-ssh/key_<profile>` (0600, in a
 *    0700 directory) — the same exposure as the Git vault's own key files in
 *    `/root/.ssh`;
 *  - a password or key passphrase is written to a one-shot file that the
 *    askpass helper prints and deletes; [cleanup] deletes it again in case ssh
 *    never asked. It is never part of a command line, a launcher or a log line.
 *  Nothing in this file logs.
 */
object SshRunner {

    /** Which conversation a run belongs to: Stop on [activeId] kills it; [fsId] picks the mounts. */
    data class Session(val activeId: String, val fsId: String)

    data class Result(val exitCode: Int, val output: String, val durationMs: Long)

    /** Files of one prepared run. [command] is what the sandbox executes. */
    class Prepared internal constructor(
        val command: String,
        internal val launcher: File,
        internal val secret: File?,
    )

    private const val STALE_MS = 2L * 60 * 60 * 1000
    private const val STALE_SECRET_MS = 10L * 60 * 1000

    const val NOT_READY = "Error: the local sandbox is not installed yet, and SSH runs through it. Open a chat once so it is set up, then try again."

    // ---------------------------------------------------------------- files

    /** Host-side directory behind `/root/.minis-ssh`, or null before the rootfs exists. */
    internal fun sandboxDir(context: Context): File? {
        val rootfs = RootfsManager.getInstance(context)
        if (!rootfs.isInstalled) return null
        return File(rootfs.rootfsDir, SshCommand.SANDBOX_DIR.trimStart('/'))
    }

    private fun ownerOnly(file: File, executable: Boolean) {
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
        if (executable) file.setExecutable(true, true)
    }

    private fun writePrivate(file: File, content: String, executable: Boolean = false) {
        file.parentFile?.mkdirs()
        if (!file.exists()) file.createNewFile()
        ownerOnly(file, executable)
        file.writeText(content)
    }

    private fun writeIfChanged(file: File, content: String, executable: Boolean) {
        val same = try {
            file.isFile && file.readText() == content
        } catch (_: Exception) {
            false
        }
        if (same) ownerOnly(file, executable) else writePrivate(file, content, executable)
    }

    private fun ensureDir(dir: File) {
        dir.mkdirs()
        ownerOnly(dir, executable = true)
    }

    private fun sweep(dir: File) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { f ->
            val n = f.name
            val age = now - f.lastModified()
            when {
                n.startsWith("s_") && age > STALE_SECRET_MS -> f.delete()
                (n.startsWith("r_") || n.startsWith("p_") || n.startsWith("x_")) && age > STALE_MS -> f.delete()
            }
        }
    }

    internal fun guest(name: String): String = SshCommand.SANDBOX_DIR + "/" + name

    /** A fresh scratch file visible to the sandbox: (host file, guest path). */
    internal fun scratch(context: Context, suffix: String): Pair<File, String>? {
        val dir = sandboxDir(context) ?: return null
        ensureDir(dir)
        val name = "x_" + UUID.randomUUID().toString().replace("-", "") + suffix
        val file = File(dir, name)
        writePrivate(file, "")
        return file to guest(name)
    }

    /**
     * Write everything one ssh call needs. Returns the prepared run, or a
     * message (for the model or the settings screen) when it cannot be set up.
     */
    internal fun prepare(
        context: Context,
        profile: SshHostProfile,
        mode: SshCommand.Mode,
        remoteLine: String,
        stdinGuest: String? = null,
        stdoutGuest: String? = null,
        knownHostsGuest: String = SshCommand.KNOWN_HOSTS_FILE,
    ): Pair<Prepared?, String?> {
        if (!SshProfileRules.isValid(profile)) return null to "Error: the SSH host \"${SshHostResolver.displayName(profile)}\" is not configured correctly. Fix it in Settings > Agent Tools > SSH hosts."
        jumpRefusal(context, profile)?.let { return null to it }
        // Re-check against the store at connect time (audit S-T6): a host
        // deleted or re-pointed while an approval/Test dialog was open
        // must not be connected to from the stale snapshot. The probe is
        // exempt from the pin check (it is how a pin is earned); a real
        // connection requires the pin to still be there.
        val stored = SshHostStore.profile(context, profile.id)
        if (stored == null || stored.host != profile.host || stored.port != profile.port ||
            stored.user != profile.user || stored.auth != profile.auth ||
            stored.vaultKeyId != profile.vaultKeyId || stored.jumpHostId != profile.jumpHostId
        ) {
            return null to "Error: this call was NOT run. The SSH host \"${SshHostResolver.displayName(profile)}\" was " +
                "deleted or changed while approval was pending. Check ssh_hosts and issue the call again."
        }
        if (mode != SshCommand.Mode.PROBE &&
            !SshKnownHosts.isPinned(context, profile.host, profile.port)
        ) {
            return null to "Error: this call was NOT run. The host key of \"${SshHostResolver.displayName(profile)}\" is " +
                "not trusted (any more). Tell the user to Test it in Settings > Agent Tools > " +
                "SSH hosts and confirm the fingerprint."
        }
        val dir = sandboxDir(context) ?: return null to NOT_READY
        return try {
            ensureDir(dir)
            sweep(dir)
            // Rewritten only when it differs, so a connection that is starting in
            // another conversation never reads a half-written file.
            writeIfChanged(File(dir, "known_hosts"), SshKnownHosts.render(SshKnownHosts.all(context)), executable = false)
            writeIfChanged(File(dir, "askpass"), SshCommand.ASKPASS_SCRIPT, executable = true)
            val reuse = mode != SshCommand.Mode.PROBE && SshHostStore.reuseConnections(context)
            if (reuse) ensureDir(File(dir, "cm"))

            var keyGuest: String? = null
            var secretText = ""
            if (mode != SshCommand.Mode.PROBE) {
                if (profile.auth == SshHostProfile.AUTH_KEY) {
                    val key = GitVault.secretFor(context, profile.vaultKeyId)
                    if (key.isEmpty()) {
                        return null to "Error: the SSH key chosen for \"${SshHostResolver.displayName(profile)}\" is no longer in the Git vault. Choose a key in Settings > Agent Tools > SSH hosts."
                    }
                    val unix = key.replace("\r\n", "\n").replace('\r', '\n')
                    val body = if (unix.endsWith("\n")) unix else unix + "\n"
                    val name = "key_" + profile.id
                    val file = File(dir, name)
                    val same = try {
                        file.isFile && file.readText() == body
                    } catch (_: Exception) {
                        false
                    }
                    if (!same) writePrivate(file, body) else ownerOnly(file, executable = false)
                    keyGuest = guest(name)
                    secretText = GitVault.passphraseFor(context, profile.vaultKeyId)
                } else {
                    secretText = SshHostStore.passwordFor(context, profile.id)
                    if (secretText.isEmpty()) {
                        return null to "Error: no password is saved for the SSH host \"${SshHostResolver.displayName(profile)}\". Enter it in Settings > Agent Tools > SSH hosts."
                    }
                }
            }
            val id = UUID.randomUUID().toString().replace("-", "")
            var secretFile: File? = null
            if (secretText.isNotEmpty()) {
                secretFile = File(dir, "s_$id")
                writePrivate(secretFile, secretText)
            }
            val launcher = File(dir, "r_$id.sh")
            writePrivate(
                launcher,
                SshCommand.launcher(
                    SshCommand.Launch(
                        profile = profile,
                        mode = mode,
                        remoteLine = remoteLine,
                        keyFile = keyGuest,
                        secretFile = secretFile?.let { guest(it.name) },
                        knownHostsFile = knownHostsGuest,
                        stdinFile = stdinGuest,
                        stdoutFile = stdoutGuest,
                        reuse = reuse,
                    ),
                ),
            )
            Prepared("sh " + guest(launcher.name), launcher, secretFile) to null
        } catch (_: Exception) {
            // No exception text: it could quote a path or a value.
            null to "Error: could not prepare the SSH connection files in the local sandbox."
        }
    }

    /**
     * Why [profile] cannot connect because of its jump host, or null for a
     * direct host. Connecting THROUGH a jump host is not wired yet (it needs
     * a generated OpenSSH config with per-hop auth and trust, as dsh-ssh
     * does); until then a profile with a jump host refuses here, in the one
     * place every transport passes through, instead of silently connecting
     * directly to a host that was only ever meant to be reached via the hop.
     */
    fun jumpRefusal(context: Context, profile: SshHostProfile): String? {
        if (profile.jumpHostId.isEmpty()) return null
        val hosts = SshHostStore.profiles(context)
        val chain = SshHostResolver.jumpChain(hosts, profile)
        if (chain is SshHostResolver.Chain.Bad) return "Error: " + chain.message
        val via = (chain as SshHostResolver.Chain.Ok).hops.dropLast(1)
            .joinToString(" then ") { "\"${SshHostResolver.displayName(it)}\"" }
        return "Error: \"${SshHostResolver.displayName(profile)}\" is configured to connect through the jump host $via, " +
            "which this app cannot do yet, so nothing was sent — it will not connect directly instead. " +
            "Clear the jump host in Settings > Agent Tools > SSH hosts if the host is reachable directly."
    }

    /** Cascade of a host delete: remove its key copy from the sandbox. */
    fun deleteKeyFile(context: Context, profileId: String) {
        try {
            val dir = sandboxDir(context) ?: return
            File(dir, "key_" + profileId).delete()
        } catch (_: Exception) {
        }
    }

    private val invalidateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Terminate pooled ControlMaster connections for [profiles] and drop
     * every control socket, so no later command can reuse a connection
     * authenticated under an old endpoint/user/key (audit S-C5). Called on
     * endpoint edit, delete, forget-key, fresh trust and reuse-off. The
     * socket files go synchronously (reuse is impossible without them);
     * `ssh -O exit` runs in the background to end the master processes.
     * Returns true when a socket directory existed to clear.
     */
    fun invalidateControlMasters(context: Context, profiles: List<SshHostProfile>): Boolean {
        var cleared = false
        try {
            val dir = sandboxDir(context)
            if (dir != null) {
                val cm = File(dir, "cm")
                if (cm.isDirectory) {
                    cm.listFiles()?.forEach { f ->
                        if (f.delete()) cleared = true
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (profiles.isNotEmpty()) {
            val appContext = context.applicationContext
            val commands = profiles.distinctBy { it.host + "|" + it.port + "|" + it.user }
                .map { SshCommand.controlExitCommand(it) }
            invalidateScope.launch {
                try {
                    PRootKernel.boot(appContext)
                    for (command in commands) {
                        try {
                            ShellExecutor.execute(appContext, command, 15_000L)
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        return cleared
    }

    /** Rewrite the sandbox known_hosts projection from the current pins. */
    fun refreshKnownHostsProjection(context: Context) {
        try {
            val dir = sandboxDir(context) ?: return
            ensureDir(dir)
            writeIfChanged(
                File(dir, "known_hosts"),
                SshKnownHosts.render(SshKnownHosts.all(context)),
                executable = false,
            )
        } catch (_: Exception) {
        }
    }

    /** Remove the launcher and the one-shot secret. Safe to call twice. */
    fun cleanup(prepared: Prepared?) {
        if (prepared == null) return
        try {
            prepared.secret?.delete()
            prepared.launcher.delete()
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ run

    private suspend fun exec(
        context: Context,
        session: Session?,
        command: String,
        timeoutMs: Long,
        lineCallback: ((String) -> Unit)? = null,
    ): Result {
        if (session != null) {
            val r = ExecutionCoordinator.execute(
                sessionId = session.activeId,
                command = command,
                timeout = timeoutMs,
                lineCallback = lineCallback,
                fsSessionId = session.fsId,
            )
            return Result(r.exitCode, r.output, r.durationMs)
        }
        // Settings has no conversation: the session-less executor.
        PRootKernel.boot(context)
        val r = ShellExecutor.execute(context, command, timeoutMs)
        return Result(r.exitCode, r.output, r.durationMs)
    }

    /**
     * Run [script] on the host without a terminal ([SshCommand.Mode.PIPE]) and
     * return ssh's status and the (stderr-merged) output. [stdoutGuest], when
     * given, receives the remote stdout byte for byte instead.
     */
    internal suspend fun runScript(
        context: Context,
        session: Session?,
        profile: SshHostProfile,
        script: String,
        timeoutMs: Long,
        stdinGuest: String? = null,
        stdoutGuest: String? = null,
    ): Result {
        SshCommand.scriptError(script)?.let { return Result(-1, it, 0) }
        val (prepared, error) = prepare(
            context, profile, SshCommand.Mode.PIPE,
            SshCommand.remoteLine(script, keepStdin = stdinGuest != null),
            stdinGuest = stdinGuest, stdoutGuest = stdoutGuest,
        )
        if (prepared == null) return Result(-1, error ?: NOT_READY, 0)
        return try {
            exec(context, session, prepared.command, timeoutMs)
        } finally {
            cleanup(prepared)
        }
    }

    /**
     * Run [script] with a pseudo-terminal ([SshCommand.Mode.TTY]), like a
     * remote `shell_execute`: killing the local ssh (Stop, timeout) hangs up
     * the remote command instead of leaving it running unwatched.
     */
    internal suspend fun runTty(
        context: Context,
        session: Session?,
        profile: SshHostProfile,
        script: String,
        timeoutMs: Long,
    ): Result {
        SshCommand.scriptError(script)?.let { return Result(-1, it, 0) }
        val (prepared, error) = prepare(
            context, profile, SshCommand.Mode.TTY, SshCommand.remoteLine(script),
        )
        if (prepared == null) return Result(-1, error ?: NOT_READY, 0)
        return try {
            exec(context, session, prepared.command, timeoutMs)
        } finally {
            cleanup(prepared)
        }
    }

    // ------------------------------------------------------------ host keys

    sealed class Probe {
        data class Key(val key: SshKnownHosts.HostKey) : Probe()
        data class Failed(val failure: SshCommand.Failure) : Probe()
    }

    /**
     * Ask the server for its host key without offering any credential. The key
     * lands in a throwaway file; nothing is trusted by this call.
     */
    suspend fun probe(context: Context, session: Session?, profile: SshHostProfile): Probe {
        val dir = sandboxDir(context) ?: return Probe.Failed(SshCommand.Failure.OTHER)
        ensureDir(dir)
        val name = "p_" + UUID.randomUUID().toString().replace("-", "")
        val candidate = File(dir, name)
        val (prepared, _) = prepare(
            context, profile, SshCommand.Mode.PROBE, "true",
            knownHostsGuest = guest(name),
        )
        if (prepared == null) return Probe.Failed(SshCommand.Failure.OTHER)
        try {
            val r = exec(context, session, prepared.command, (SshCommand.CONNECT_TIMEOUT_SEC + 15) * 1000L)
            val text = try {
                if (candidate.isFile && candidate.length() < 64_000) candidate.readText() else ""
            } catch (_: Exception) {
                ""
            }
            val key = SshKnownHosts.parse(text).firstOrNull()
            if (key != null) return Probe.Key(key)
            return Probe.Failed(SshCommand.classify(r.exitCode, r.output) ?: SshCommand.Failure.OTHER)
        } finally {
            cleanup(prepared)
            try {
                candidate.delete()
            } catch (_: Exception) {
            }
        }
    }

    fun trustChange(profile: SshHostProfile, key: SshKnownHosts.HostKey): PendingConfigChange =
        PendingConfigChange(
            items = listOf(
                PendingConfigChangeItem(
                    displayName = "Trust SSH host key",
                    path = "${profile.name} · ${SshProfileRules.address(profile)}",
                    oldDisplay = "",
                    newDisplay = SshKnownHosts.typeLabel(key.type) + " " + SshKnownHosts.fingerprint(key),
                    verb = "trust",
                    risk = ConfigRisk.SENSITIVE,
                ),
            ),
            caption = "First connection to this host. Compare the fingerprint with the server's own " +
                "(on the server: ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub). Approve only if it matches; " +
                "the key is then pinned and a different key will be refused.",
        )

    /**
     * Null when the host's key is pinned (or was approved just now); otherwise
     * the tool-result text explaining why nothing ran. Suspends on the user's
     * answer for a first connection.
     */
    suspend fun ensureTrusted(context: Context, session: Session?, profile: SshHostProfile, isSubAgent: Boolean): String? {
        jumpRefusal(context, profile)?.let { return it }
        if (SshKnownHosts.isPinned(context, profile.host, profile.port)) return null
        if (isSubAgent) {
            return "Error: this call was NOT run. " + SshCommand.describe(SshCommand.Failure.HOST_KEY_UNKNOWN, SshHostResolver.displayName(profile))
                .replaceFirstChar { it.uppercase() } + " A sub agent cannot ask the user; report this to the parent agent."
        }
        val key = when (val p = probe(context, session, profile)) {
            is Probe.Failed -> return failureText(p.failure, profile)
            is Probe.Key -> p.key
        }
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(trustChange(profile, key))) {
            is ConfirmOutcome.Approved -> if (outcome.items.isNotEmpty() && outcome.items.all { it.isApproved }) {
                SshKnownHosts.pin(context, profile.host, profile.port, key)
                // A pooled connection from before this trust decision must
                // not be reused for the newly trusted key (S-C5).
                invalidateControlMasters(context, listOf(profile))
                refreshKnownHostsProjection(context)
                null
            } else {
                DECLINED_TRUST
            }
            ConfirmOutcome.Rejected -> DECLINED_TRUST
            ConfirmOutcome.TimedOut ->
                "Error: this call was NOT run. The host key of \"${SshHostResolver.displayName(profile)}\" needs the user's approval and they did not answer in time. " +
                    "Do not retry in a loop; tell the user what is waiting on them."
        }
    }

    const val DECLINED_TRUST =
        "Error: this call was NOT run. The user did not trust the SSH host key, so nothing was sent to the host. " +
            "Do not retry; ask the user how to proceed."

    /** The tool-result text for a connection [failure]. */
    fun failureText(failure: SshCommand.Failure, profile: SshHostProfile): String =
        "Error: the command did NOT run on the host: " + SshCommand.describe(failure, SshHostResolver.displayName(profile)) +
            if (SshCommand.needsUser(failure)) " Do not retry; tell the user." else ""

    // ----------------------------------------------------------------- test

    sealed class TestOutcome {
        data class Ok(val millis: Long, val system: String) : TestOutcome()
        data class NeedsTrust(val key: SshKnownHosts.HostKey) : TestOutcome()
        data class Failed(val message: String) : TestOutcome()
    }

    /**
     * The settings "Test": host key first (unknown → the caller shows the
     * fingerprint and pins it on approval, then calls again), then a trivial
     * command. The latency is the whole round trip including the handshake.
     */
    suspend fun test(context: Context, profile: SshHostProfile): TestOutcome {
        val outcome = testOnce(context, profile)
        // Persist the health snapshot for the host list (never for a
        // needs-trust outcome: nothing was tested yet).
        when (outcome) {
            is TestOutcome.Ok -> SshHostStore.recordTest(context, profile.id, ok = true, outcome.millis, outcome.system)
            is TestOutcome.Failed -> SshHostStore.recordTest(context, profile.id, ok = false, 0L, "")
            is TestOutcome.NeedsTrust -> Unit
        }
        return outcome
    }

    private suspend fun testOnce(context: Context, profile: SshHostProfile): TestOutcome {
        if (sandboxDir(context) == null) return TestOutcome.Failed(NOT_READY.removePrefix("Error: ").replaceFirstChar { it.uppercase() })
        jumpRefusal(context, profile)?.let {
            return TestOutcome.Failed(it.removePrefix("Error: ").replaceFirstChar { c -> c.uppercase() })
        }
        if (!SshKnownHosts.isPinned(context, profile.host, profile.port)) {
            return when (val p = probe(context, null, profile)) {
                is Probe.Key -> TestOutcome.NeedsTrust(p.key)
                is Probe.Failed -> TestOutcome.Failed(sentence(p.failure, profile))
            }
        }
        val r = runScript(context, null, profile, "uname -sm 2>/dev/null || echo unknown", 30_000L)
        SshCommand.classify(r.exitCode, r.output)?.let { return TestOutcome.Failed(sentence(it, profile)) }
        if (r.exitCode == -1 && r.output.startsWith("Error: ")) return TestOutcome.Failed(r.output.removePrefix("Error: "))
        if (r.exitCode == 124) return TestOutcome.Failed("The test timed out.")
        if (r.exitCode != 0) return TestOutcome.Failed("Connected, but the test command returned status ${r.exitCode}.")
        val system = r.output.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(60)
        return TestOutcome.Ok(r.durationMs, system)
    }

    private fun sentence(failure: SshCommand.Failure, profile: SshHostProfile): String =
        SshCommand.describe(failure, SshHostResolver.displayName(profile)).replaceFirstChar { it.uppercase() }
}
