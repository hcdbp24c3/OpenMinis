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
import java.nio.file.Files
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
 * Secrets (audit S-T10):
 *  - everything one connection needs — every hop's private key and one-shot
 *    password/passphrase file, the generated ProxyJump config, the askpass
 *    manifest and helper, the launcher, the known_hosts copy — is written to
 *    a fresh per-run directory OUTSIDE the rootfs
 *    (`filesDir/minis-ssh-private/<uuid>`, 0700, files 0600, random names)
 *    and bind-mounted over the empty placeholder [SshCommand.PRIVATE_DIR]
 *    for the ssh invocation alone. A local `shell_execute` is a different
 *    PRoot invocation without that bind, so it sees an empty directory:
 *    it cannot read a key or the chain config during the connection, and
 *    [cleanup] deletes the whole run directory when the connection ends -
 *    on every exit path, including refusals and cancellation after
 *    prepare (audit 49182 TB-1) - so nothing is left to read afterwards
 *    either. A run directory a dead process left behind is swept by the
 *    next prepare: this process registers every live run, so anything
 *    unregistered is a leftover, however young. Turning the SSH tools off,
 *    deleting or forgetting a host also purges leftovers and pooled
 *    connections.
 *  - what stays guest-visible is deliberate: upload/download scratch files
 *    and, when connection reuse is on (off by default), the ControlMaster
 *    socket — a local shell could then ask the pooled connection to run a
 *    command, though it still cannot extract a key. The Git vault's own
 *    key files in `/root/.ssh` are a separate, pre-existing exposure.
 *  - /proc metadata (audit 49182 TB-2): the guest binds the real /proc,
 *    so a parallel local shell (same UID) can read the cmdline of the
 *    proot and ssh processes while a connection lives. That is reduced
 *    to fixed guest paths, a short random run token and per-run aliases:
 *    the endpoint, user and base64 command ride in the generated config
 *    inside the private directory, never in argv. Two parts cannot be
 *    removed in this model and are accepted, documented exposure: the
 *    proot argv carries the bind source host path (PRoot takes binds
 *    only as arguments; the path names a short random run directory
 *    outside the rootfs, which the guest cannot open), and OpenSSH's
 *    ProxyJump child carries `-W <inner-host>:<port>` in its cmdline.
 *    Whether /proc/<pid>/root|environ|fd can be read across processes
 *    is a device question (Yama ptrace_scope should refuse it); if a
 *    device ever allows it, this whole model needs rethinking, not a
 *    tweak. Secrets are never in argv or the environment: the askpass
 *    manifest path in the environment is a fixed guest path.
 *  - a password or key passphrase is never part of a command line, a
 *    launcher, the generated config or a log line. Nothing in this file logs.
 *
 * Jump chains: a profile may connect through a chain of jump hosts (at most
 * 5 hops, outermost first). [prepare] resolves the chain for every
 * transport, generates one OpenSSH config linking the hops by ProxyJump,
 * and refuses rather than ever connecting directly when the chain is
 * broken or a hop is untrusted.
 */
object SshRunner {

    /** Which conversation a run belongs to: Stop on [activeId] kills it; [fsId] picks the mounts. */
    data class Session(val activeId: String, val fsId: String)

    data class Result(val exitCode: Int, val output: String, val durationMs: Long)

    /**
     * Files of one prepared run. [command] is what the sandbox executes;
     * [bindMounts] must ride along with that execution or the launcher path
     * does not exist in the guest. [runDir] is deleted by [cleanup].
     */
    class Prepared internal constructor(
        val command: String,
        internal val runDir: File,
        val bindMounts: Map<String, String>,
    )

    /**
     * Live run directories and scratch files of THIS process, by
     * canonical path. The sweep deletes only what is not registered:
     * a command running longer than the stale threshold keeps its
     * directory, and a leftover from a killed process (registered
     * nowhere) goes at the next prepare instead of lingering for
     * hours (audit 49182 TB-1/T-3). Registration and the sweep's
     * check share [registryLock] with directory creation, so a run
     * being prepared is never swept from under itself.
     */
    private val registryLock = Any()
    private val activeRuns = HashSet<String>()
    private val activeScratch = HashSet<String>()

    private fun unregisterRun(dir: File) {
        synchronized(registryLock) { activeRuns.remove(dir.canonicalPath) }
    }

    /**
     * Flood cap for one SSH run (S-T12): the model only ever reads
     * 65 536 chars, so a command printing past this is stopped instead
     * of streaming over the network until its timeout. File transfer
     * redirects to a scratch file and is not affected.
     */
    const val OUTPUT_LIMIT_CHARS = 1_000_000L

    const val NOT_READY = "Error: the local sandbox is not installed yet, and SSH runs through it. Open a chat once so it is set up, then try again."

    // ---------------------------------------------------------------- files

    /** Host-side directory behind `/root/.minis-ssh`, or null before the rootfs exists. */
    internal fun sandboxDir(context: Context): File? {
        val rootfs = RootfsManager.getInstance(context)
        if (!rootfs.isInstalled) return null
        return File(rootfs.rootfsDir, SshCommand.SANDBOX_DIR.trimStart('/'))
    }

    /** Empty placeholder the private bind mounts over; null before the rootfs exists. */
    private fun privatePlaceholder(context: Context): File? {
        val rootfs = RootfsManager.getInstance(context)
        if (!rootfs.isInstalled) return null
        return File(rootfs.rootfsDir, SshCommand.PRIVATE_DIR.trimStart('/'))
    }

    /** Host-side base of the per-run private directories, outside the rootfs. */
    private fun privateBase(context: Context): File =
        File(context.filesDir, "minis-ssh-private")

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

    private fun ensureDir(dir: File) {
        dir.mkdirs()
        ownerOnly(dir, executable = true)
    }

    /**
     * [dir] as a real directory, never a planted symlink: every
     * component from [root] down that is a symlink or a plain file is
     * replaced by a directory, so a local shell cannot redirect the
     * sweep, the scratch files or the control sockets into another
     * part of the rootfs (audit 49182 T-4). Components above [root]
     * are the app's own storage and are not second-guessed - their
     * canonical path legitimately differs on Android.
     */
    private fun ensureRealDir(root: File, dir: File) {
        val rel = dir.absolutePath.removePrefix(root.absolutePath).trim('/')
        var cur = root
        if (rel.isNotEmpty()) {
            for (part in rel.split('/')) {
                cur = File(cur, part)
                if (Files.isSymbolicLink(cur.toPath()) || (cur.exists() && !cur.isDirectory)) {
                    cur.delete()
                }
                if (!cur.exists()) cur.mkdir()
                ownerOnly(cur, executable = true)
            }
        }
    }

    /** The rootfs directory the guest paths hang from, or null before install. */
    private fun rootfsDir(context: Context): File? {
        val rootfs = RootfsManager.getInstance(context)
        return if (rootfs.isInstalled) rootfs.rootfsDir else null
    }

    private fun sweep(dir: File) {
        synchronized(registryLock) {
            // Scratch files whose caller already deleted them leave the
            // registry here, so it cannot grow without bound.
            activeScratch.removeAll { !File(it).exists() }
            dir.listFiles()?.forEach { f ->
                val n = f.name
                when {
                    // Leftovers of builds that kept connection files in the
                    // rootfs (pre-S-T10, and the ProxyJump build's c_ configs,
                    // which carry every hop's address): nothing current reads
                    // them — a run's files live in its private run directory —
                    // so delete on sight.
                    n.startsWith("key_") || n.startsWith("s_") || n.startsWith("r_") ||
                        n.startsWith("p_") || n.startsWith("c_") || n == "known_hosts" ||
                        n == "askpass" -> f.delete()
                    // Upload/download scratch: only while its transfer is
                    // registered live. An unregistered x_ file is a
                    // leftover of a dead process, however young; a
                    // registered one is never swept, however old.
                    n.startsWith("x_") && f.canonicalPath !in activeScratch -> f.delete()
                }
            }
        }
    }

    /**
     * Run directories no live run of this process owns: crash/kill
     * leftovers. Deleted at prepare time whatever their age - the
     * registry is what distinguishes them from a long-running
     * command's directory (audit 49182 TB-1/T-3).
     */
    private fun sweepPrivate(context: Context) {
        try {
            synchronized(registryLock) {
                activeRuns.removeAll { !File(it).exists() }
                privateBase(context).listFiles()?.forEach { f ->
                    if (f.canonicalPath !in activeRuns) f.deleteRecursively()
                }
            }
        } catch (_: Exception) {
        }
    }

    internal fun guest(name: String): String = SshCommand.SANDBOX_DIR + "/" + name

    private fun privateGuest(name: String): String = SshCommand.PRIVATE_DIR + "/" + name

    /** A fresh scratch file visible to the sandbox: (host file, guest path). */
    internal fun scratch(context: Context, suffix: String): Pair<File, String>? {
        val dir = sandboxDir(context) ?: return null
        val root = rootfsDir(context) ?: return null
        ensureRealDir(root, dir)
        val name = "x_" + UUID.randomUUID().toString().replace("-", "") + suffix
        val file = File(dir, name)
        // Registered before the caller can use it, so a parallel
        // prepare's sweep never deletes a live transfer's scratch.
        synchronized(registryLock) { activeScratch.add(file.canonicalPath) }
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
     * Write everything one ssh call needs, for the whole jump chain, into a
     * fresh private run directory (see the class doc). Returns the prepared
     * run, or a message (for the model or the settings screen) when it
     * cannot be set up.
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
        if (!SshProfileRules.isValid(profile)) return null to "Error: the SSH host \"${SshHostResolver.displayName(profile)}\" is not configured correctly. Fix it in Settings > SSH."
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
        val placeholder = privatePlaceholder(context) ?: return null to NOT_READY
        val root = rootfsDir(context) ?: return null to NOT_READY
        var runDir: File? = null
        return try {
            // Real directories, never planted symlinks (T-4): the
            // sandbox dir holds scratch and control sockets, and the
            // bind target must exist in the rootfs or PRoot silently
            // drops the bind. The placeholder stays empty, which is
            // all a local shell ever sees at PRIVATE_DIR.
            ensureRealDir(root, dir)
            sweep(dir)
            ensureRealDir(root, placeholder)
            val base = privateBase(context)
            ensureDir(base)
            sweepPrivate(context)
            // Short random token, not a UUID: it names the run
            // directory (visible in the proot bind argument) and the
            // config aliases (visible in the ssh cmdline), and it
            // should identify nothing beyond this one connection
            // (audit 49182 TB-2). Creation and registration are one
            // locked step so a parallel sweep cannot take the
            // directory before it is known live.
            var id = UUID.randomUUID().toString().replace("-", "").take(12)
            var run = File(base, id)
            synchronized(registryLock) {
                while (run.canonicalPath in activeRuns) {
                    id = UUID.randomUUID().toString().replace("-", "").take(12)
                    run = File(base, id)
                }
                ensureDir(run)
                activeRuns.add(run.canonicalPath)
            }
            runDir = run
            // A fresh copy per run, from the pins as they are now: a guest
            // process cannot tamper with it between connections.
            writePrivate(
                File(run, "known_hosts"),
                SshKnownHosts.render(SshKnownHosts.all(context)),
            )
            writePrivate(File(run, "askpass"), SshCommand.ASKPASS_SCRIPT, executable = true)
            val reuse = mode != SshCommand.Mode.PROBE && SshHostStore.reuseConnections(context)
            if (reuse) ensureRealDir(root, File(dir, "cm"))
            // Masters an earlier invalidate renamed but could not
            // confirm dead (app killed mid-invalidate) get another
            // exit attempt instead of lingering addressable.
            sweepDeadControlSockets(context, dir)

            fun fail(message: String): Pair<Prepared?, String?> {
                unregisterRun(run)
                run.deleteRecursively()
                return null to message
            }

            // Hops that authenticate: all of them, except a probe target.
            val hopLaunches = ArrayList<SshCommand.HopLaunch>()
            val secretEntries = ArrayList<SshCommand.SecretEntry>()
            val controlParts = ArrayList<String>()
            for ((index, hop) in hops.withIndex()) {
                controlParts.add(
                    listOf(hop.id, hop.host, hop.port.toString(), hop.user, hop.auth, hop.vaultKeyId)
                        .joinToString("|"),
                )
                // The pins are part of the chain identity: a re-trusted key
                // must not reuse a master authenticated under the old one.
                for (key in SshKnownHosts.pinned(context, hop.host, hop.port)) {
                    controlParts.add(key.type + " " + key.blob)
                }
                if (mode == SshCommand.Mode.PROBE && index == hops.size - 1) {
                    hopLaunches.add(SshCommand.HopLaunch(hop))
                    continue
                }
                var keyGuest: String? = null
                var secretText = ""
                var secretKind = "pw"
                var match1 = ""
                var match2 = ""
                if (hop.auth == SshHostProfile.AUTH_KEY || hop.auth == SshHostProfile.AUTH_PASTED_KEY) {
                    val pasted = hop.auth == SshHostProfile.AUTH_PASTED_KEY
                    val key = if (pasted) SshHostStore.pastedKeyFor(context, hop.id)
                        else GitVault.secretFor(context, hop.vaultKeyId)
                    if (key.isEmpty()) {
                        return fail(
                            if (pasted) {
                                "Error: no private key is saved for the SSH host \"${SshHostResolver.displayName(hop)}\". Paste one in Settings > SSH."
                            } else {
                                "Error: the SSH key chosen for \"${SshHostResolver.displayName(hop)}\" is no longer in the Git vault. Choose a key in Settings > SSH."
                            },
                        )
                    }
                    val unix = key.replace("\r\n", "\n").replace('\r', '\n')
                    val body = if (unix.endsWith("\n")) unix else unix + "\n"
                    // Fixed name inside the private directory, deleted
                    // with it: the key exists on disk only for this
                    // connection, never in the rootfs.
                    val name = "k_" + index
                    writePrivate(File(run, name), body)
                    keyGuest = privateGuest(name)
                    secretText = if (pasted) SshHostStore.pastedPassphraseFor(context, hop.id)
                        else GitVault.passphraseFor(context, hop.vaultKeyId)
                    secretKind = "pass"
                    match1 = keyGuest
                    controlParts.add(body)
                } else {
                    secretText = SshHostStore.passwordFor(context, hop.id)
                    if (secretText.isEmpty()) {
                        return fail("Error: no password is saved for the SSH host \"${SshHostResolver.displayName(hop)}\"${if (hop.id == profile.id) "" else " (a jump hop on the way to \"${SshHostResolver.displayName(profile)}\" )"}. Enter it in Settings > SSH.")
                    }
                    val matchers = SshCommand.passwordMatchers(hop)
                    match1 = matchers.first
                    match2 = matchers.second
                }
                controlParts.add(secretText)
                if (secretText.isNotEmpty()) {
                    val secretName = "s_" + secretEntries.size
                    writePrivate(File(run, secretName), secretText)
                    secretEntries.add(
                        SshCommand.SecretEntry(
                            alias = SshCommand.aliasFor(id, index),
                            kind = secretKind,
                            match1 = match1,
                            match2 = match2,
                            file = privateGuest(secretName),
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
                // Fixed names inside the private directory: the guest
                // paths in argv/environ then carry no run token at all.
                writePrivate(File(run, "manifest"), SshCommand.secretManifest(secretEntries))
                manifestGuest = privateGuest("manifest")
                secretPrefix = privateGuest("s_")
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
                // Always generated, direct hosts included (TB-2).
                configFile = privateGuest("c.conf"),
                runToken = id,
                controlPath = if (reuse) {
                    SshCommand.CONTROL_DIR + "/" + SshCommand.controlSocketName(controlParts)
                } else {
                    null
                },
            )
            // The generated config names every hop's endpoint, key
            // path and the remote command, so it lives in the private
            // run directory with the keys, never in the guest-visible
            // rootfs.
            writePrivate(File(run, "c.conf"), SshCommand.configText(launch))
            writePrivate(File(run, "r.sh"), SshCommand.launcher(launch))
            Prepared(
                "sh " + privateGuest("r.sh"),
                run,
                mapOf(SshCommand.PRIVATE_DIR to run.absolutePath),
            ) to null
        } catch (_: Exception) {
            try {
                runDir?.let { unregisterRun(it) }
                runDir?.deleteRecursively()
            } catch (_: Exception) {
            }
            // No exception text: it could quote a path or a value.
            null to "Error: could not prepare the SSH connection files in the local sandbox."
        }
    }

    /** Cascade of a host delete: remove any pre-S-T10 key copy from the rootfs. */
    fun deleteKeyFile(context: Context, profileId: String) {
        try {
            val dir = sandboxDir(context) ?: return
            File(dir, "key_" + profileId).delete()
        } catch (_: Exception) {
        }
    }

    private val invalidateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Terminate every pooled ControlMaster and drop its socket, so no
     * later command can reuse a connection authenticated under an old
     * endpoint/user/credential (audit S-C5, 49182 TB-3). Called on
     * endpoint edit, delete, forget-key, password/key/passphrase
     * change, fresh trust and reuse-off. [profiles] names the hosts
     * whose change triggered this; the sockets themselves are
     * chain-keyed hashes that cannot be attributed to one host, so -
     * as before - every pooled master goes, not just theirs.
     *
     * Order matters. Each socket file is first RENAMED aside
     * synchronously (`cm_dead_…`): the chain-keyed path a later
     * command would reuse stops existing at once, while the master
     * stays addressable through the renamed path (renaming a bound
     * unix socket keeps it connectable - verified against OpenSSH
     * 9.6). The background then sends `ssh -O exit` to that exact
     * socket, verifies with `-O check` that the master is really
     * dead, and only then unlinks the file. Deleting the file first
     * (the old behaviour) left the authenticated master unreachable
     * but alive until its ControlPersist expired. A socket whose
     * master cannot be confirmed dead keeps its `cm_dead_` name and
     * is retried by the next prepare ([sweepDeadControlSockets]);
     * it is never renamed back into a reusable path.
     *
     * Returns true when a socket existed to clear.
     */
    fun invalidateControlMasters(context: Context, profiles: List<SshHostProfile>): Boolean {
        val renamed = renameControlSocketsAside(context)
        if (renamed.isNotEmpty()) exitControlSockets(context, renamed)
        return renamed.isNotEmpty()
    }

    /**
     * A Git vault key or its passphrase changed (or the entry was
     * deleted): pooled masters authenticated with the old material
     * must die, for the hosts using that key and every host jumping
     * through them (audit 49182 TB-3). No-op when no profile uses it.
     */
    fun invalidateForGitVaultKey(context: Context, vaultKeyId: String) {
        val hosts = SshHostStore.profiles(context)
        val users = hosts.filter { it.vaultKeyId == vaultKeyId }
        if (users.isEmpty()) return
        val affected = users + users.flatMap { SshHostStore.transitiveDependents(hosts, it.id) }
        invalidateControlMasters(context, affected.distinctBy { it.id })
    }

    /** The renamed-aside name of a control socket being invalidated. */
    internal fun deadSocketName(socketName: String, token: String): String =
        "cm_dead_" + token + "_" + socketName

    /** Rename every live control socket aside; returns the renamed guest paths. */
    private fun renameControlSocketsAside(context: Context): List<String> {
        val out = ArrayList<String>()
        try {
            val dir = sandboxDir(context) ?: return out
            val root = rootfsDir(context) ?: return out
            val cm = File(dir, "cm")
            if (!cm.isDirectory || Files.isSymbolicLink(cm.toPath())) return out
            ensureRealDir(root, cm)
            cm.listFiles()?.forEach { f ->
                if (f.isDirectory) return@forEach
                if (Files.isSymbolicLink(f.toPath())) {
                    // A planted link is not a master we made; drop the
                    // link itself, never follow it to its target.
                    f.delete()
                    return@forEach
                }
                if (f.name.startsWith("cm_dead_")) {
                    out.add(SshCommand.CONTROL_DIR + "/" + f.name)
                    return@forEach
                }
                repeat(4) {
                    val dead = File(
                        cm,
                        deadSocketName(f.name, UUID.randomUUID().toString().replace("-", "").take(8)),
                    )
                    if (!dead.exists() && f.renameTo(dead)) {
                        out.add(SshCommand.CONTROL_DIR + "/" + dead.name)
                        return@forEach
                    }
                }
                // Rename failed repeatedly: unlinking still ends reuse;
                // the master then only lingers until ControlPersist.
                f.delete()
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Background: `-O exit` each renamed socket, verify dead, unlink. */
    private fun exitControlSockets(context: Context, guestPaths: List<String>) {
        val appContext = context.applicationContext
        invalidateScope.launch {
            try {
                PRootKernel.boot(appContext)
                for (guest in guestPaths) {
                    try {
                        ShellExecutor.execute(appContext, SshCommand.controlExitCommand(guest), 15_000L)
                        // Verify the master really died before the file
                        // goes: -O check must fail (connection refused
                        // once the listener is gone). Bounded; a master
                        // that will not die keeps its cm_dead_ file for
                        // the next sweep instead of being forgotten.
                        var dead = false
                        repeat(15) {
                            if (!dead) {
                                val check = ShellExecutor.execute(
                                    appContext, SshCommand.controlCheckCommand(guest), 15_000L,
                                )
                                if (check.exitCode != 0) dead = true else Thread.sleep(200)
                            }
                        }
                        if (dead) {
                            val dir = sandboxDir(appContext)
                            if (dir != null) File(File(dir, "cm"), guest.substringAfterLast('/')).delete()
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Retry the exit of `cm_dead_` sockets an earlier invalidate
     * renamed but never confirmed (app killed in between). Called
     * from prepare; a no-op listing when there are none.
     */
    private fun sweepDeadControlSockets(context: Context, dir: File) {
        try {
            val cm = File(dir, "cm")
            if (!cm.isDirectory || Files.isSymbolicLink(cm.toPath())) return
            val dead = cm.listFiles()
                ?.filter { it.name.startsWith("cm_dead_") && !it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
                ?.map { SshCommand.CONTROL_DIR + "/" + it.name }
                .orEmpty()
            if (dead.isNotEmpty()) exitControlSockets(context, dead)
        } catch (_: Exception) {
        }
    }

    /**
     * Delete pre-S-T10 leftovers from the rootfs (key copies, the shared
     * known_hosts projection, launchers, secrets, generated chain
     * configs). Current runs keep all of that in a per-run private
     * directory, so this is migration cleanup called wherever trust or a
     * profile changes; there is no persistent projection to refresh.
     */
    fun purgeLegacySandboxFiles(context: Context) {
        try {
            val dir = sandboxDir(context) ?: return
            val root = rootfsDir(context) ?: return
            ensureRealDir(root, dir)
            sweep(dir)
        } catch (_: Exception) {
        }
    }

    /**
     * The SSH tools were switched off: no key material, secret, launcher
     * or pooled connection may stay reachable from the local shell.
     */
    fun purgeAllPrivate(context: Context) {
        purgeLegacySandboxFiles(context)
        try {
            privateBase(context).listFiles()?.forEach { it.deleteRecursively() }
        } catch (_: Exception) {
        }
        invalidateControlMasters(context, SshHostStore.profiles(context))
    }

    /** Remove the whole per-run private directory. Safe to call twice. */
    fun cleanup(prepared: Prepared?) {
        if (prepared == null) return
        try {
            unregisterRun(prepared.runDir)
            prepared.runDir.deleteRecursively()
        } catch (_: Exception) {
        }
    }

    /** [baseMs] scaled for [profile]'s jump chain (audit 49182 T-2). */
    fun scaledTimeout(context: Context, profile: SshHostProfile, baseMs: Long): Long =
        SshCommand.scaledTimeoutMs(baseMs, chainOrSelf(context, profile).size)

    // ------------------------------------------------------------------ run

    private suspend fun exec(
        context: Context,
        session: Session?,
        prepared: Prepared,
        timeoutMs: Long,
        lineCallback: ((String) -> Unit)? = null,
    ): Result {
        if (session != null) {
            val r = ExecutionCoordinator.execute(
                sessionId = session.activeId,
                command = prepared.command,
                timeout = timeoutMs,
                lineCallback = lineCallback,
                fsSessionId = session.fsId,
                extraBindMounts = prepared.bindMounts,
                outputLimitChars = OUTPUT_LIMIT_CHARS,
            )
            return Result(r.exitCode, r.output, r.durationMs)
        }
        // Settings has no conversation: the session-less executor.
        PRootKernel.boot(context)
        val r = ShellExecutor.execute(
            context, prepared.command, timeoutMs,
            extraBindMounts = prepared.bindMounts,
            outputLimitChars = OUTPUT_LIMIT_CHARS,
        )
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
            exec(context, session, prepared, timeoutMs)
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
            exec(context, session, prepared, timeoutMs)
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
        if (sandboxDir(context) == null) return Probe.Failed(SshCommand.Failure.OTHER, NOT_READY)
        val name = "p"
        val (prepared, error) = prepare(
            context, profile, SshCommand.Mode.PROBE, "true",
            knownHostsGuest = privateGuest(name),
        )
        if (prepared == null) return Probe.Failed(SshCommand.Failure.OTHER, error)
        try {
            val hops = chainOrSelf(context, profile).size
            val r = exec(
                context, session, prepared,
                (SshCommand.CONNECT_TIMEOUT_SEC * hops + 15) * 1000L,
            )
            // The throwaway known_hosts the probe filled is in the private
            // run directory; read it before cleanup deletes the directory.
            val candidate = File(prepared.runDir, name)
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
            kind = com.openminis.app.config.confirm.ApprovalKind.SSH_TRUST,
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
                    purgeLegacySandboxFiles(context)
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
