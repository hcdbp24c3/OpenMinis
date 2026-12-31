package com.openminis.app.agent.ssh

import java.util.Base64

/**
 * [T-coding-m15-ssh] Everything about turning "run this on that host" into
 * text: the script that runs on the host, the one line ssh sends, and the small
 * launcher script the local sandbox runs. Pure, so the quoting is unit-tested.
 *
 * The layers, outermost first:
 *
 *  1. the app writes a LAUNCHER file into the sandbox and runs `sh <file>`.
 *     The launcher is built here from validated profile fields and
 *     single-quoted values only;
 *  2. the launcher `exec`s `ssh … -- <host> '<remote line>'`;
 *  3. the remote line is `sh -c '<fixed bootstrap>' minis <base64>`. The host's
 *     login shell (bash, zsh, fish, …) therefore only ever sees a fixed string
 *     and base64 characters;
 *  4. the bootstrap decodes the base64 into the real script and runs it with
 *     bash when the host has it, else sh.
 *
 * So the text the model wrote (the command, a path, a pattern) is never parsed
 * by the local shell or by the login shell. It reaches exactly one shell, as a
 * whole script, the same way the local sandbox receives it.
 */
object SshCommand {

    /**
     * The app's directory inside the sandbox (guest path). Mode 0700. Holds
     * only what may be visible to any guest process: upload/download scratch
     * files and the ControlMaster sockets.
     */
    const val SANDBOX_DIR = "/root/.minis-ssh"

    /**
     * Guest path of the per-run private directory (audit S-T10). In the
     * rootfs this is an EMPTY placeholder; the real directory lives outside
     * the rootfs on the host and is bind-mounted over this path for the ssh
     * invocation alone, so a local shell (same guest, same fake root) sees
     * an empty directory and cannot read the key, the one-shot secret, the
     * launcher or the known_hosts copy, during or after the connection.
     */
    const val PRIVATE_DIR = "/root/.minis-ssh-private"
    const val KNOWN_HOSTS_FILE = "$PRIVATE_DIR/known_hosts"
    const val ASKPASS_FILE = "$PRIVATE_DIR/askpass"
    const val CONTROL_DIR = "$SANDBOX_DIR/cm"

    /** The launcher could not find `ssh` in the sandbox. */
    const val EXIT_NO_CLIENT = 96
    const val MARK_NO_CLIENT = "MINIS_SSH_NO_CLIENT"

    /** The host has no usable `base64`, so the script could not be delivered. */
    const val EXIT_NO_BASE64 = 95
    const val MARK_NO_BASE64 = "MINIS_SSH_NO_BASE64"

    /** Same meaning as the local project `cd`: the directory is not there. */
    const val EXIT_CD_FAILED = 97

    /** ssh's own failure status (connection, authentication, host key). */
    const val EXIT_SSH_FAILED = 255

    const val CONNECT_TIMEOUT_SEC = 15

    /** Longest script accepted, in UTF-8 bytes (see [scriptError]). Larger content travels on stdin. */
    const val MAX_SCRIPT_BYTES = 90_000

    /** POSIX single-quote [s]: `it's` → `'it'\''s'`. */
    fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    fun b64(s: String): String = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

    /**
     * Why [script] cannot be sent, or null. The limit is in BYTES: the script
     * travels base64-encoded as ONE argument (to the local ssh, and again to the
     * remote `sh -c`), and Linux caps a single argument at 131072 bytes.
     * 90 000 bytes encode to 120 000, which leaves room for the fixed wrapper.
     */
    fun scriptError(script: String): String? {
        if (script.indexOf('\u0000') >= 0) return "Error: the command contains a NUL character and cannot be sent."
        val bytes = script.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_SCRIPT_BYTES) {
            return "Error: the command is too long to send over SSH ($bytes bytes, maximum $MAX_SCRIPT_BYTES). " +
                "Write it to a file on the host with file_write and run that."
        }
        return null
    }

    // ---------------------------------------------------------- remote side

    /**
     * Fixed text, deliberately free of single quotes and backslashes so it can
     * sit inside one pair of single quotes for any login shell.
     * `$1` is the base64 script.
     */
    internal fun bootstrap(keepStdin: Boolean): String {
        val stdin = if (keepStdin) "" else " </dev/null"
        return "S=\$(printf %s \"\$1\" | base64 -d 2>/dev/null) || { echo $MARK_NO_BASE64; exit $EXIT_NO_BASE64; }; " +
            "[ -n \"\$S\" ] || { echo $MARK_NO_BASE64; exit $EXIT_NO_BASE64; }; " +
            "if command -v bash >/dev/null 2>&1; then exec bash -c \"\$S\" minis$stdin; " +
            "else exec sh -c \"\$S\" minis$stdin; fi"
    }

    /**
     * The single command line handed to ssh for [script].
     * [keepStdin] = the script reads its standard input (an upload); otherwise
     * stdin is /dev/null so nothing on the host waits for input.
     */
    fun remoteLine(script: String, keepStdin: Boolean = false): String =
        "sh -c '" + bootstrap(keepStdin) + "' minis " + b64(script)

    /** What a terminal-attached command needs so it behaves like a pipe. */
    internal const val TTY_PREAMBLE =
        "export TERM=dumb PAGER=cat GIT_PAGER=cat SYSTEMD_PAGER=cat GIT_TERMINAL_PROMPT=0\n" +
            "stty -onlcr <&2 2>/dev/null\n"

    /**
     * The script for one `shell_execute`: environment for a pseudo-terminal,
     * then `cd` into [dir] (null = stay in the remote home), then [command]
     * exactly as the model wrote it — on its own lines, not wrapped in a
     * subshell, for the same reasons as the local project `cd`.
     */
    fun shellScript(dir: String?, command: String): String = buildString {
        append(TTY_PREAMBLE)
        if (!dir.isNullOrEmpty()) {
            // `~` / `~/…` must expand against the REMOTE home: a quoted
            // '~/work' never expands (audit S-N1).
            when {
                dir == "~" -> append("cd -- \"\$HOME\"")
                dir.startsWith("~/") -> append("cd -- \"\$HOME\"/").append(q(dir.substring(2)))
                else -> append("cd -- ").append(q(dir))
            }
            append(" || exit ").append(EXIT_CD_FAILED).append('\n')
        }
        append(command)
    }

    // ----------------------------------------------------------- local side

    enum class Mode {
        /** `-tt`: a pseudo-terminal, so killing the local ssh hangs up the remote command. */
        TTY,

        /** `-T`: a clean 8-bit pipe, for file transfer and short helper scripts. */
        PIPE,

        /** Host-key probe: accept-new into a throwaway file, no credential offered. */
        PROBE,
    }

    data class Launch(
        val profile: SshHostProfile,
        val mode: Mode,
        val remoteLine: String,
        /** Guest path of the private key, or null for password login. */
        val keyFile: String? = null,
        /** Guest path of the one-shot secret file (password or key passphrase), or null. */
        val secretFile: String? = null,
        /** Guest path of the known_hosts file to check (PROBE: the throwaway file to fill). */
        val knownHostsFile: String = KNOWN_HOSTS_FILE,
        val stdinFile: String? = null,
        val stdoutFile: String? = null,
        /** Try to reuse one connection through a control socket (optional, see NOTES). */
        val reuse: Boolean = false,
    )

    /** `-o` options and flags shared by every ssh call of [l], without the destination. */
    internal fun sshOptions(l: Launch): List<String> {
        val p = l.profile
        val o = ArrayList<String>()
        fun opt(v: String) {
            o.add("-o")
            o.add(v)
        }
        o.add("-F"); o.add("/dev/null")
        opt("GlobalKnownHostsFile=/dev/null")
        opt("UserKnownHostsFile=${l.knownHostsFile}")
        opt("UpdateHostKeys=no")
        opt("ConnectTimeout=$CONNECT_TIMEOUT_SEC")
        opt("LogLevel=ERROR")
        opt("IdentityAgent=none")
        opt("ForwardAgent=no")
        opt("ForwardX11=no")
        opt("ClearAllForwardings=yes")
        opt("PermitLocalCommand=no")
        opt("GSSAPIAuthentication=no")
        opt("HostbasedAuthentication=no")
        if (l.mode == Mode.PROBE) {
            // The ONLY place accept-new is used, and only against a throwaway
            // file: the key is recorded for the user to review, nothing is trusted.
            opt("StrictHostKeyChecking=accept-new")
            opt("BatchMode=yes")
            opt("PubkeyAuthentication=no")
            opt("PasswordAuthentication=no")
            opt("KbdInteractiveAuthentication=no")
            opt("IdentitiesOnly=yes")
            opt("IdentityFile=/dev/null")
        } else {
            opt("StrictHostKeyChecking=yes")
            opt("ServerAliveInterval=15")
            opt("ServerAliveCountMax=4")
            opt("IdentitiesOnly=yes")
            if (l.keyFile != null) {
                opt("IdentityFile=${l.keyFile}")
                opt("PreferredAuthentications=publickey")
                opt("PasswordAuthentication=no")
                opt("KbdInteractiveAuthentication=no")
            } else {
                opt("IdentityFile=/dev/null")
                opt("PubkeyAuthentication=no")
                opt("PreferredAuthentications=password,keyboard-interactive")
                opt("NumberOfPasswordPrompts=1")
            }
            // Without a secret nothing may prompt; with one, the askpass helper answers.
            if (l.secretFile == null) opt("BatchMode=yes")
        }
        o.add("-p"); o.add(p.port.toString())
        o.add("-l"); o.add(p.user)
        return o
    }

    private fun joinQuoted(args: List<String>): String = args.joinToString(" ") { q(it) }

    /**
     * The launcher script. Its exit status is ssh's, which is the remote
     * command's (or 255 when ssh itself failed).
     */
    fun launcher(l: Launch): String {
        val base = joinQuoted(sshOptions(l))
        val host = q(l.profile.host)
        val sb = StringBuilder()
        sb.append("#!/bin/sh\n")
        sb.append("command -v ssh >/dev/null 2>&1 || { echo ").append(MARK_NO_CLIENT).append("; exit ").append(EXIT_NO_CLIENT).append("; }\n")
        if (l.secretFile != null && l.mode != Mode.PROBE) {
            sb.append("export SSH_ASKPASS=").append(q(ASKPASS_FILE)).append(" SSH_ASKPASS_REQUIRE=force DISPLAY=minis ")
            sb.append("MINIS_SSH_SECRET_FILE=").append(q(l.secretFile)).append('\n')
        }
        var mux = " -o ControlPath=none"
        if (l.reuse && l.mode != Mode.PROBE) {
            // Optional connection reuse. Every step is allowed to fail: when the
            // control socket cannot be created or used, M stays "none" and the
            // command below opens its own connection as if reuse were off.
            val cp = q("$CONTROL_DIR/%C")
            sb.append("M=none\n")
            sb.append("if ! ssh ").append(base).append(" -o ControlPath=").append(cp).append(" -O check -- ").append(host)
            sb.append(" </dev/null >/dev/null 2>&1; then\n")
            sb.append("  MINIS_SSH_KEEP=1 ssh ").append(base).append(" -o ControlMaster=yes -o ControlPath=").append(cp)
            sb.append(" -o ControlPersist=600 -fN -- ").append(host).append(" </dev/null >/dev/null 2>&1\n")
            sb.append("fi\n")
            sb.append("if ssh ").append(base).append(" -o ControlPath=").append(cp).append(" -O check -- ").append(host)
            sb.append(" </dev/null >/dev/null 2>&1; then M=").append(cp).append("; fi\n")
            mux = " -o ControlMaster=no -o ControlPath=\"\$M\""
        }
        sb.append("exec ssh ").append(base).append(mux)
        sb.append(if (l.mode == Mode.TTY) " -tt" else " -T")
        sb.append(" -- ").append(host).append(' ').append(q(l.remoteLine))
        if (l.stdinFile != null) sb.append(" < ").append(q(l.stdinFile)) else sb.append(" </dev/null")
        if (l.stdoutFile != null) sb.append(" > ").append(q(l.stdoutFile))
        sb.append('\n')
        return sb.toString()
    }

    /**
     * The askpass helper: prints the one-shot secret and removes it. It holds no
     * secret itself; the file it reads is named by the launcher's environment.
     */
    const val ASKPASS_SCRIPT: String =
        "#!/bin/sh\n" +
            "f=\"\$MINIS_SSH_SECRET_FILE\"\n" +
            "[ -n \"\$f\" ] && [ -f \"\$f\" ] || exit 1\n" +
            "cat \"\$f\"\n" +
            "[ -n \"\$MINIS_SSH_KEEP\" ] || rm -f \"\$f\"\n"

    // --------------------------------------------------------------- errors

    enum class Failure {
        NO_CLIENT, NO_BASE64, DNS, REFUSED, TIMEOUT, UNREACHABLE, AUTH, HOST_KEY_CHANGED, HOST_KEY_UNKNOWN,
        KEY_FILE, CLOSED, OTHER,
    }

    /**
     * What went wrong with the connection itself, or null when the status and
     * text are the remote command's own business. Only ssh's own status (255)
     * and the launcher's sentinels are classified: a remote command that prints
     * "Connection refused" and exits 1 is not an SSH failure.
     */
    fun classify(exitCode: Int, output: String): Failure? {
        if (exitCode == EXIT_NO_CLIENT && output.contains(MARK_NO_CLIENT)) return Failure.NO_CLIENT
        if (exitCode == EXIT_NO_BASE64 && output.contains(MARK_NO_BASE64)) return Failure.NO_BASE64
        if (exitCode != EXIT_SSH_FAILED) return null
        val t = output.lowercase()
        return when {
            t.contains("remote host identification has changed") || t.contains("host key for") && t.contains("has changed") ->
                Failure.HOST_KEY_CHANGED
            t.contains("host key verification failed") || t.contains("host key is known for") -> Failure.HOST_KEY_UNKNOWN
            t.contains("could not resolve hostname") || t.contains("name or service not known") ||
                t.contains("name does not resolve") || t.contains("temporary failure in name resolution") -> Failure.DNS
            t.contains("connection refused") -> Failure.REFUSED
            t.contains("connection timed out") || t.contains("operation timed out") || t.contains("timed out waiting") ||
                t.contains("timeout, server") -> Failure.TIMEOUT
            t.contains("no route to host") || t.contains("network is unreachable") || t.contains("host is down") ||
                t.contains("host is unreachable") -> Failure.UNREACHABLE
            t.contains("permission denied") || t.contains("too many authentication failures") ||
                t.contains("no more authentication methods") || t.contains("incorrect passphrase") ||
                t.contains("read_passphrase") -> Failure.AUTH
            t.contains("invalid format") || t.contains("error in libcrypto") || t.contains("bad permissions") ||
                t.contains("unprotected private key") || t.contains("no such identity") -> Failure.KEY_FILE
            t.contains("connection closed by") || t.contains("connection reset by") || t.contains("kex_exchange_identification") ||
                t.contains("broken pipe") || t.contains("closed by remote host") -> Failure.CLOSED
            else -> Failure.OTHER
        }
    }

    /**
     * A sentence for [failure], naming the host only by its [label]. Written for
     * the model and for the settings screen alike; never contains the address.
     */
    fun describe(failure: Failure, label: String): String = when (failure) {
        Failure.NO_CLIENT ->
            "the SSH client is not installed in the local sandbox. It ships with fresh installs of this version " +
                "and after a sandbox reset; to add it to this sandbox run `apk add openssh-client` in the local " +
                "sandbox (needs network)."
        Failure.NO_BASE64 ->
            "the host \"$label\" has no working `base64` command (or no POSIX `sh`), which this app needs to deliver commands."
        Failure.DNS -> "the address of \"$label\" could not be resolved (DNS). Check the host name and the network."
        Failure.REFUSED -> "\"$label\" refused the connection. Check the port and that sshd is running."
        Failure.TIMEOUT -> "the connection to \"$label\" timed out. Check the network, the port and any firewall."
        Failure.UNREACHABLE -> "\"$label\" is unreachable from this device (no route / network down)."
        Failure.AUTH ->
            "\"$label\" rejected the login (wrong user, key not authorised, wrong password or passphrase)."
        Failure.HOST_KEY_CHANGED ->
            "the host key of \"$label\" is DIFFERENT from the one that was trusted. The connection was refused. " +
                "This can mean the server was reinstalled, or that someone is intercepting the connection. " +
                "Only the user can decide: Settings > Agent Tools > SSH hosts > the host > Forget host key, then connect again " +
                "and compare the new fingerprint."
        Failure.HOST_KEY_UNKNOWN ->
            "the host key of \"$label\" is not trusted yet. The user has to approve its fingerprint first " +
                "(Settings > Agent Tools > SSH hosts > Test, or answer the prompt)."
        Failure.KEY_FILE ->
            "the SSH key for \"$label\" could not be used (unsupported or damaged key file). Check the key in the Git vault."
        Failure.CLOSED -> "the connection to \"$label\" was closed by the other side or dropped."
        Failure.OTHER -> "the SSH connection to \"$label\" failed."
    }

    /** True when retrying the same call cannot help until the user does something. */
    fun needsUser(failure: Failure): Boolean = when (failure) {
        Failure.HOST_KEY_CHANGED, Failure.HOST_KEY_UNKNOWN, Failure.AUTH, Failure.KEY_FILE -> true
        else -> false
    }

    /**
     * [text] with the profile's address replaced by its label, so ssh's own
     * messages (which quote the host name) do not hand the address to the model.
     */
    fun scrub(text: String, profile: SshHostProfile): String {
        if (profile.host.length < 4 || text.isEmpty()) return text
        return text.replace(profile.host, "[" + SshHostResolver.displayName(profile) + "]", ignoreCase = true)
    }

    /**
     * Local sandbox command that terminates the pooled ControlMaster for
     * [profile] (`ssh -O exit`), or null-shaped no-op text when ssh is
     * missing. The control path hash covers host/port/user, so those are
     * the only profile fields that matter; no credential is offered and no
     * new connection is opened (`-O exit` only talks to the socket).
     * Audit S-C5: a pooled connection must not survive an endpoint edit,
     * a delete, a forgotten key or a fresh trust decision.
     */
    fun controlExitCommand(profile: SshHostProfile): String =
        "command -v ssh >/dev/null 2>&1 || exit 0; " +
            "ssh -F /dev/null -o ControlPath=" + q("$CONTROL_DIR/%C") +
            " -o BatchMode=yes -p " + profile.port +
            " -l " + q(profile.user) +
            " -O exit -- " + q(profile.host) + " </dev/null >/dev/null 2>&1; exit 0"

    /** Lines of a `-tt` session can still end in CR when `stty` was not available. */
    fun stripCarriageReturns(text: String): String =
        if (text.indexOf('\r') < 0) text else text.replace("\r\n", "\n")
}
