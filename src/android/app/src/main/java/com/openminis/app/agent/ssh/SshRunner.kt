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
        /** One-shot secret files, their manifest and the generated config. */
        internal val scratch: List<File>,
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
                // s_ secrets/manifests/markers and c_ generated configs
                // (they carry addresses) go stale fast; a running ssh has
                // already read its config by then.
                (n.startsWith("s_") || n.startsWith("c_")) && age > STALE_SECRET_MS -> f.delete()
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
     * The chain [profile] connects through, outermost hop first, resolved
     * against the store; or the refusal text when the chain is broken.
     * A direct host is a one-hop chain.
     */
    internal fun chainOf(context: Context, profile: SshHostProfile): Pair<List<SshHostProfile>?, String?> {
        val hosts = SshHostStore.profiles(context)
        return when (val chain = SshHostResolver.jumpChain(hosts, profile)) {
            is SshHostResolver.Chain.Ok -> chain.hops to null
            is SshHostResolver.Chain.Bad -> null to "Error: " + chain.message
        }
    }

    /** [chainOf] for display/scrubbing: the chain, or just [profile] when broken. */
    internal fun chainOrSelf(context: Context, profile: SshHostProfile): List<SshHostProfile> =
        chainOf(context, profile).first ?: listOf(profile)

    /** Why [profile]'s jump chain cannot be used at all, or null when it can. */
    fun chainRefusal(context: Context, profile: SshHostProfile): String? =
        chainOf(context, profile).second

    /** The first hop of [hops] whose host key is not pinned, or null. */
    internal fun firstUnpinned(context: Context, hops: List<SshHostProfile>): SshHostProfile? =
        hops.firstOrNull { !SshKnownHosts.isPinned(context, it.host, it.port) }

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
        val (hops, chainError) = chainOf(context, profile)
        if (hops == null) return null to chainError
        // Re-check against the store at connect time (audit S-T6): a host
        // deleted or re-pointed while an approval/Test dialog was open
        // must not be connected to from the stale snapshot. The chain hops
        // come from the store, so the target snapshot is the one to check;
        // a hop edited since the snapshot changes the chain itself and is
        // caught by the jumpHostId comparison.
        val stored = SshHostStore.profile(context, profile.id)
        if (stored == null || stored.host != profile.host || stored.port != profile.port ||
            stored.user != profile.user || stored.auth != profile.auth ||
            stored.vaultKeyId != profile.vaultKeyId || stored.jumpHostId != profile.jumpHostId
        ) {
            return null to "Error: this call was NOT run. The SSH host \"${SshHostResolver.displayName(profile)}\" was " +
                "deleted or changed while approval was pending. Check ssh_hosts and issue the call again."
        }
        // Every hop's key must be pinned before a real connection; the probe
        // is exempt for its TARGET only (it is how that pin is earned), and
        // its jump hops must already be trusted to carry it.
        val mustBePinned = if (mode == SshCommand.Mode.PROBE) hops.dropLast(1) else hops
        firstUnpinned(context, mustBePinned)?.let { hop ->
            val via = if (hop.id == profile.id) "" else
                " It is a jump hop on the way to \"${SshHostResolver.displayName(profile)}\"; " +
                    "Test \"${SshHostResolver.displayName(profile)}\" walks the chain hop by hop."
            return null to "Error: this call was NOT run. The host key of \"${SshHostResolver.displayName(hop)}\" is " +
                "not trusted (any more). Tell the user to Test it in Settings > Agent Tools > " +
                "SSH hosts and confirm the fingerprint." + via
        }
        val dir = sandboxDir(context) ?: return null to NOT_READY
        val scratch = ArrayList<File>()
        return try {
            ensureDir(dir)
            sweep(dir)
            // Rewritten only when it differs, so a connection that is starting in
            // another conversation never reads a half-written file.
            writeIfChanged(File(dir, "known_hosts"), SshKnownHosts.render(SshKnownHosts.all(context)), executable = false)
            writeIfChanged(File(dir, "askpass"), SshCommand.ASKPASS_SCRIPT, executable = true)
            val reuse = mode != SshCommand.Mode.PROBE && SshHostStore.reuseConnections(context)
            if (reuse) ensureDir(File(dir, "cm"))

            val id = UUID.randomUUID().toString().replace("-", "")
            // Hops that authenticate: all of them, except a probe target.
            val authHops = if (mode == SshCommand.Mode.PROBE) hops.dropLast(1) else hops
            val hopLaunches = ArrayList<SshCommand.HopLaunch>()
            val secretEntries = ArrayList<SshCommand.SecretEntry>()
            val controlParts = ArrayList<String>()
            for (hop in hops) {
                controlParts.add(
                    listOf(hop.id, hop.host, hop.port.toString(), hop.user, hop.auth, hop.vaultKeyId)
                        .joinToString("|"),
                )
                // The pins are part of the chain identity: a re-trusted key
                // must not reuse a master authenticated under the old one.
                for (key in SshKnownHosts.pinned(context, hop.host, hop.port)) {
                    controlParts.add(key.type + " " + key.blob)
                }
                if (hop !in authHops) {
                    hopLaunches.add(SshCommand.HopLaunch(hop))
                    continue
                }
                var keyGuest: String? = null
                var secretText = ""
                var secretKind = "pw"
                var match1 = ""
                var match2 = ""
                if (hop.auth == SshHostProfile.AUTH_KEY) {
                    val key = GitVault.secretFor(context, hop.vaultKeyId)
                    if (key.isEmpty()) {
                        scratch.forEach { try { it.delete() } catch (_: Exception) { } }
                        return null to "Error: the SSH key chosen for \"${SshHostResolver.displayName(hop)}\" is no longer in the Git vault. Choose a key in Settings > Agent Tools > SSH hosts."
                    }
                    val unix = key.replace("\r\n", "\n").replace('\r', '\n')
                    val body = if (unix.endsWith("\n")) unix else unix + "\n"
                    val name = "key_" + hop.id
                    val file = File(dir, name)
                    val same = try {
                        file.isFile && file.readText() == body
                    } catch (_: Exception) {
                        false
                    }
                    if (!same) writePrivate(file, body) else ownerOnly(file, executable = false)
                    keyGuest = guest(name)
                    secretText = GitVault.passphraseFor(context, hop.vaultKeyId)
                    secretKind = "pass"
                    match1 = keyGuest
                    controlParts.add(body)
                } else {
                    secretText = SshHostStore.passwordFor(context, hop.id)
                    if (secretText.isEmpty()) {
                        scratch.forEach { try { it.delete() } catch (_: Exception) { } }
                        return null to "Error: no password is saved for the SSH host \"${SshHostResolver.displayName(hop)}\"${if (hop.id == profile.id) "" else " (a jump hop on the way to \"${SshHostResolver.displayName(profile)}\" )"}. Enter it in Settings > Agent Tools > SSH hosts."
                    }
                    val matchers = SshCommand.passwordMatchers(hop)
                    match1 = matchers.first
                    match2 = matchers.second
                }
                controlParts.add(secretText)
                if (secretText.isNotEmpty()) {
                    val secretFile = File(dir, "s_" + id + "_" + secretEntries.size)
                    writePrivate(secretFile, secretText)
                    scratch.add(secretFile)
                    scratch.add(File(dir, secretFile.name + ".used"))
                    secretEntries.add(
                        SshCommand.SecretEntry(
                            alias = SshCommand.alias(hop),
                            kind = secretKind,
                            match1 = match1,
                            match2 = match2,
                            file = guest(secretFile.name),
                        ),
                    )
                }
                hopLaunches.add(
                    SshCommand.HopLaunch(hop, keyGuest, hasSecret = secretText.isNotEmpty()),
                )
            }
            var manifestGuest: String? = null
            var secretPrefix: String? = null
            if (secretEntries.isNotEmpty()) {
                val manifest = File(dir, "s_" + id + ".manifest")
                writePrivate(manifest, SshCommand.secretManifest(secretEntries))
                scratch.add(manifest)
                manifestGuest = guest(manifest.name)
                secretPrefix = guest("s_" + id + "_")
            }
            val launch = SshCommand.Launch(
                profile = profile,
                mode = mode,
                remoteLine = remoteLine,
                keyFile = hopLaunches.lastOrNull()?.keyFile,
                secretManifest = manifestGuest,
                secretPrefix = secretPrefix,
                knownHostsFile = knownHostsGuest,
                stdinFile = stdinGuest,
                stdoutFile = stdoutGuest,
                reuse = reuse,
                hops = hopLaunches,
                configFile = if (hops.size > 1) guest("c_" + id + ".conf") else null,
                controlPath = if (reuse) {
                    SshCommand.CONTROL_DIR + "/" + SshCommand.controlSocketName(controlParts)
                } else {
                    null
                },
            )
            if (hops.size > 1) {
                val config = File(dir, "c_" + id + ".conf")
                writePrivate(config, SshCommand.configText(launch))
                scratch.add(config)
            }
            val launcher = File(dir, "r_$id.sh")
            writePrivate(launcher, SshCommand.launcher(launch))
            Prepared("sh " + guest(launcher.name), launcher, scratch) to null
        } catch (_: Exception) {
            scratch.forEach { try { it.delete() } catch (_: Exception) { } }
            // No exception text: it could quote a path or a value.
            null to "Error: could not prepare the SSH connection files in the local sandbox."
        }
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

    /** Remove the launcher, one-shot secrets, manifest and config. Safe to call twice. */
    fun cleanup(prepared: Prepared?) {
        if (prepared == null) return
        try {
            prepared.scratch.forEach { it.delete() }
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

        /** [message] is a ready-to-show refusal (broken chain, untrusted or
         *  unauthenticated jump hop); otherwise [failure] describes it. */
        data class Failed(val failure: SshCommand.Failure, val message: String? = null) : Probe()
    }

    /**
     * Ask the server for its host key without offering it any credential.
     * Behind a jump chain the earlier hops authenticate normally (they must
     * already be pinned) and only the target is probed. The key lands in a
     * throwaway file; nothing is trusted by this call.
     */
    suspend fun probe(context: Context, session: Session?, profile: SshHostProfile): Probe {
        val dir = sandboxDir(context) ?: return Probe.Failed(SshCommand.Failure.OTHER, NOT_READY)
        ensureDir(dir)
        val name = "p_" + UUID.randomUUID().toString().replace("-", "")
        val candidate = File(dir, name)
        val (prepared, error) = prepare(
            context, profile, SshCommand.Mode.PROBE, "true",
            knownHostsGuest = guest(name),
        )
        if (prepared == null) return Probe.Failed(SshCommand.Failure.OTHER, error)
        try {
            val hops = chainOrSelf(context, profile).size
            val r = exec(
                context, session, prepared.command,
                (SshCommand.CONNECT_TIMEOUT_SEC * hops + 15) * 1000L,
            )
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

    fun trustChange(
        profile: SshHostProfile,
        key: SshKnownHosts.HostKey,
        target: SshHostProfile = profile,
    ): PendingConfigChange {
        val via = if (target.id == profile.id) "" else
            " It is a jump hop on the way to \"${target.name}\"; every hop's key is approved separately."
        return PendingConfigChange(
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
            caption = "First connection to this host." + via + " Compare the fingerprint with the server's own " +
                "(on the server: ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub). Approve only if it matches; " +
                "the key is then pinned and a different key will be refused.",
        )
    }

    /**
     * Null when every hop of [profile]'s chain is pinned (or was approved
     * just now, outermost first); otherwise the tool-result text explaining
     * why nothing ran. Suspends on the user's answer for a first connection
     * to each hop: an inner hop is only probed once the hops carrying it
     * are trusted, and its fingerprint dialog names it as a jump hop.
     */
    suspend fun ensureTrusted(context: Context, session: Session?, profile: SshHostProfile, isSubAgent: Boolean): String? {
        val (hops, chainError) = chainOf(context, profile)
        if (hops == null) return chainError
        for (hop in hops) {
            if (SshKnownHosts.isPinned(context, hop.host, hop.port)) continue
            if (isSubAgent) {
                return "Error: this call was NOT run. " + SshCommand.describe(SshCommand.Failure.HOST_KEY_UNKNOWN, SshHostResolver.displayName(hop))
                    .replaceFirstChar { it.uppercase() } + " A sub agent cannot ask the user; report this to the parent agent."
            }
            val key = when (val p = probe(context, session, hop)) {
                is Probe.Failed -> return p.message ?: failureText(p.failure, hop, hops)
                is Probe.Key -> p.key
            }
            // The hop may have been edited while the probe ran; trust lands
            // only on the endpoint that was probed.
            val fresh = SshHostStore.profile(context, hop.id)
            if (fresh == null || fresh.host != hop.host || fresh.port != hop.port || fresh.user != hop.user) {
                return "Error: this call was NOT run. The SSH host \"${SshHostResolver.displayName(hop)}\" was " +
                    "deleted or changed while its fingerprint was being fetched. Issue the call again."
            }
            when (val outcome = ConfigConfirmationGate.requestConfirmation(trustChange(hop, key, profile))) {
                is ConfirmOutcome.Approved -> if (outcome.items.isNotEmpty() && outcome.items.all { it.isApproved }) {
                    SshKnownHosts.pin(context, hop.host, hop.port, key)
                    // A pooled connection from before this trust decision must
                    // not be reused for the newly trusted key (S-C5).
                    invalidateControlMasters(context, listOf(hop, profile))
                    refreshKnownHostsProjection(context)
                } else {
                    return DECLINED_TRUST
                }
                ConfirmOutcome.Rejected -> return DECLINED_TRUST
                ConfirmOutcome.TimedOut -> return "Error: this call was NOT run. The host key of \"${SshHostResolver.displayName(hop)}\" needs the user's approval and they did not answer in time. " +
                    "Do not retry in a loop; tell the user what is waiting on them."
            }
        }
        return null
    }

    const val DECLINED_TRUST =
        "Error: this call was NOT run. The user did not trust the SSH host key, so nothing was sent to the host. " +
            "Do not retry; ask the user how to proceed."

    /**
     * The tool-result text for a connection [failure] on [profile], where
     * [blamed] is the hop that actually failed (a jump hop's refusal must
     * not read as the target's).
     */
    fun failureText(
        failure: SshCommand.Failure,
        profile: SshHostProfile,
        hops: List<SshHostProfile> = listOf(profile),
        blamed: SshHostProfile = profile,
    ): String {
        val via = if (blamed.id == profile.id) "" else
            " \"${SshHostResolver.displayName(blamed)}\" is a jump hop on the way to " +
                "\"${SshHostResolver.displayName(profile)}\" (chain: " +
                hops.joinToString(" then ") { "\"${SshHostResolver.displayName(it)}\"" } + ")."
        return "Error: the command did NOT run on the host: " +
            SshCommand.describe(failure, SshHostResolver.displayName(blamed)) + via +
            if (SshCommand.needsUser(failure)) " Do not retry; tell the user." else ""
    }

    /** [failureText] with the blamed hop read from ssh's own [output]. */
    fun failureText(
        context: Context,
        failure: SshCommand.Failure,
        profile: SshHostProfile,
        output: String,
    ): String {
        val hops = chainOrSelf(context, profile)
        return failureText(failure, profile, hops, SshCommand.attributeHop(output, hops))
    }

    // ----------------------------------------------------------------- test

    sealed class TestOutcome {
        data class Ok(val millis: Long, val system: String) : TestOutcome()
        /** [hop] is the first untrusted hop of the chain; pin it and test again to walk on. */
        data class NeedsTrust(val key: SshKnownHosts.HostKey, val hop: SshHostProfile) : TestOutcome()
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
        val (hops, chainError) = chainOf(context, profile)
        if (hops == null) {
            return TestOutcome.Failed(chainError!!.removePrefix("Error: ").replaceFirstChar { it.uppercase() })
        }
        // Walk the chain outermost first: the first untrusted hop is probed
        // (through the hops before it, which are already pinned) and its
        // fingerprint shown; pinning it and testing again walks to the next.
        firstUnpinned(context, hops)?.let { hop ->
            return when (val p = probe(context, null, hop)) {
                is Probe.Key -> TestOutcome.NeedsTrust(p.key, hop)
                is Probe.Failed -> TestOutcome.Failed(
                    (p.message ?: sentence(p.failure, hop))
                        .removePrefix("Error: ").replaceFirstChar { it.uppercase() },
                )
            }
        }
        val r = runScript(
            context, null, profile, "uname -sm 2>/dev/null || echo unknown",
            30_000L + (hops.size - 1) * SshCommand.CONNECT_TIMEOUT_SEC * 1000L,
        )
        SshCommand.classify(r.exitCode, r.output)?.let {
            val blamed = SshCommand.attributeHop(r.output, hops)
            val via = if (blamed.id == profile.id) "" else
                " \"${SshHostResolver.displayName(blamed)}\" is a jump hop on the way to \"${SshHostResolver.displayName(profile)}\"."
            return TestOutcome.Failed(sentence(it, blamed) + via)
        }
        if (r.exitCode == -1 && r.output.startsWith("Error: ")) return TestOutcome.Failed(r.output.removePrefix("Error: "))
        if (r.exitCode == 124) return TestOutcome.Failed("The test timed out.")
        if (r.exitCode != 0) return TestOutcome.Failed("Connected, but the test command returned status ${r.exitCode}.")
        val system = r.output.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(60)
        return TestOutcome.Ok(r.durationMs, system)
    }

    private fun sentence(failure: SshCommand.Failure, profile: SshHostProfile): String =
        SshCommand.describe(failure, SshHostResolver.displayName(profile)).replaceFirstChar { it.uppercase() }
}
