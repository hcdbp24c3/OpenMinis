package com.openminis.app.agent.ssh

import java.security.MessageDigest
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

    /** One hop of a connection, outermost first; the last hop is the target. */
    data class HopLaunch(
        val profile: SshHostProfile,
        /** Guest path of this hop's private key, or null for password login. */
        val keyFile: String? = null,
        /** This hop will prompt via askpass (password, or key passphrase). */
        val hasSecret: Boolean = false,
    )

    data class Launch(
        val profile: SshHostProfile,
        val mode: Mode,
        val remoteLine: String,
        /** Guest path of the private key, or null for password login. Direct hosts only; chains carry it per hop. */
        val keyFile: String? = null,
        /**
         * Guest path of the askpass manifest (one line per prompting hop, in
         * chain order; see [secretManifest]), or null when nothing prompts.
         * In PROBE mode the manifest holds only the jump hops' secrets: the
         * probe target itself never offers a credential.
         */
        val secretManifest: String? = null,
        /** Guest path prefix of this run's secret files, for marker reset. */
        val secretPrefix: String? = null,
        /** Guest path of the known_hosts file to check (PROBE: the throwaway file to fill). */
        val knownHostsFile: String = KNOWN_HOSTS_FILE,
        val stdinFile: String? = null,
        val stdoutFile: String? = null,
        /** Try to reuse one connection through a control socket (optional, see NOTES). */
        val reuse: Boolean = false,
        /** The full jump chain, outermost first. Empty = direct [profile]. */
        val hops: List<HopLaunch> = emptyList(),
        /** Guest path of the generated OpenSSH config; required when [hops] has a jump. */
        val configFile: String? = null,
        /** Guest control-socket path keyed by the whole chain (see [controlSocketName]). */
        val controlPath: String? = null,
    ) {
        /** The chain actually connected, direct hosts as a one-hop chain. */
        fun effectiveHops(): List<HopLaunch> =
            hops.ifEmpty { listOf(HopLaunch(profile, keyFile, secretManifest != null)) }

        fun isChain(): Boolean = effectiveHops().size > 1
    }

    /** Config alias of a hop. The id is validated `[A-Za-z0-9-]`, so this is config-safe. */
    fun alias(profile: SshHostProfile): String = "minis-ssh-" + profile.id

    /**
     * The generated OpenSSH config for a jump chain (dsh-ssh's shape): one
     * Host block per hop with its own endpoint, user, auth and host-key
     * policy, linked by ProxyJump to the previous hop. No secret is in the
     * file; passwords/passphrases ride the askpass manifest. Every value is
     * from a validated profile field or a path this app generated, so no
     * quoting is needed (host/user/id charsets exclude whitespace/quotes).
     *
     * HostKeyAlias is the known_hosts lookup name (`host`, or `[host]:port`),
     * so pins rendered by [SshKnownHosts] match per hop and the password
     * prompt carries the port. In PROBE mode only the LAST hop is the probe
     * target (accept-new into the throwaway file, no credential offered);
     * earlier hops authenticate normally against their pins, which is how
     * the inner key is fetched through the chain.
     */
    fun configText(l: Launch): String {
        val hops = l.effectiveHops()
        val sb = StringBuilder()
        sb.append("# Generated by OpenMinis - ProxyJump chain. Do not edit.\n")
        for ((index, hop) in hops.withIndex()) {
            val p = hop.profile
            val probeTarget = l.mode == Mode.PROBE && index == hops.size - 1
            sb.append("Host ").append(alias(p)).append('\n')
            sb.append("  HostName ").append(p.host).append('\n')
            sb.append("  Port ").append(p.port).append('\n')
            sb.append("  User ").append(p.user).append('\n')
            sb.append("  HostKeyAlias ").append(SshKnownHosts.hostPattern(p.host, p.port)).append('\n')
            sb.append("  StrictHostKeyChecking ").append(if (probeTarget) "accept-new" else "yes").append('\n')
            sb.append("  UserKnownHostsFile ")
                .append(if (probeTarget) l.knownHostsFile else KNOWN_HOSTS_FILE).append('\n')
            sb.append("  GlobalKnownHostsFile /dev/null\n")
            sb.append("  UpdateHostKeys no\n")
            sb.append("  CanonicalizeHostname no\n")
            sb.append("  VerifyHostKeyDNS no\n")
            sb.append("  ConnectTimeout ").append(CONNECT_TIMEOUT_SEC).append('\n')
            sb.append("  ConnectionAttempts 1\n")
            sb.append("  LogLevel ERROR\n")
            sb.append("  IdentityAgent none\n")
            sb.append("  ForwardAgent no\n")
            sb.append("  ForwardX11 no\n")
            sb.append("  ClearAllForwardings yes\n")
            sb.append("  PermitLocalCommand no\n")
            sb.append("  GSSAPIAuthentication no\n")
            sb.append("  HostbasedAuthentication no\n")
            sb.append("  IdentitiesOnly yes\n")
            if (!probeTarget) {
                sb.append("  ServerAliveInterval 15\n")
                sb.append("  ServerAliveCountMax 4\n")
            }
            when {
                probeTarget -> {
                    sb.append("  IdentityFile /dev/null\n")
                    sb.append("  PubkeyAuthentication no\n")
                    sb.append("  PasswordAuthentication no\n")
                    sb.append("  KbdInteractiveAuthentication no\n")
                }
                hop.keyFile != null -> {
                    sb.append("  IdentityFile ").append(hop.keyFile).append('\n')
                    sb.append("  PreferredAuthentications publickey\n")
                    sb.append("  PasswordAuthentication no\n")
                    sb.append("  KbdInteractiveAuthentication no\n")
                }
                else -> {
                    sb.append("  IdentityFile /dev/null\n")
                    sb.append("  PubkeyAuthentication no\n")
                    sb.append("  PreferredAuthentications password,keyboard-interactive\n")
                    sb.append("  NumberOfPasswordPrompts 1\n")
                }
            }
            // A hop with no secret must never prompt; a hop with one prompts
            // only through askpass. Explicit both ways so a global config in
            // the sandbox cannot flip either.
            sb.append("  BatchMode ").append(if (probeTarget || !hop.hasSecret) "yes" else "no").append('\n')
            if (index > 0) {
                sb.append("  ProxyJump ").append(alias(hops[index - 1].profile)).append('\n')
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** One askpass-manifest line: which hop, what prompt proves it, where its secret is. */
    data class SecretEntry(
        val alias: String,
        /** "pw" (password) or "pass" (key passphrase). */
        val kind: String,
        /** Prompt prefix/substring that identifies this hop. */
        val match1: String,
        val match2: String,
        /** Guest path of the one-shot secret file. */
        val file: String,
    )

    /**
     * The prompt prefixes OpenSSH generates for [p]'s password: with the
     * HostKeyAlias (`alice@[127.0.0.1]:2201's password: `, verified against
     * OpenSSH 9.6) and, for a direct connection, the bare host form.
     */
    fun passwordMatchers(p: SshHostProfile): Pair<String, String> =
        (p.user + "@" + SshKnownHosts.hostPattern(p.host, p.port) + "'s password") to
            (p.user + "@" + p.host + "'s password")

    /**
     * Pipe-separated manifest the askpass helper reads, in chain order. No
     * secret in it. `|` (not tab): tab is IFS whitespace in sh, which would
     * collapse an empty match2 field and shift the file path out of place.
     * No field can contain `|` (validated user/host/id charsets, generated
     * paths).
     */
    fun secretManifest(entries: List<SecretEntry>): String =
        entries.joinToString("") {
            it.alias + "|" + it.kind + "|" + it.match1 + "|" + it.match2 + "|" + it.file + "\n"
        }

    /**
     * Control-socket file name for a chain definition: a hash of every
     * part the caller passes (per-hop endpoint/user/auth/credential
     * material), so changing any hop - or its credential - addresses a
     * different socket and a master authenticated under the old chain can
     * never be reused. Only the hash reaches the file system.
     */
    fun controlSocketName(parts: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            digest.update(part.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return "cm_" + digest.digest().joinToString("") { "%02x".format(it) }.take(32)
    }

    /** `-o` options and flags shared by every ssh call of [l], without the destination. */
    internal fun sshOptions(l: Launch): List<String> {
        if (l.isChain()) {
            // Per-hop options live in the generated config; a command-line
            // -o would apply to the target process only and, first-obtained
            // winning, could override its block. Control* is added by the
            // launcher, which is the one place it belongs.
            return listOf("-F", l.configFile ?: "/dev/null")
        }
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
        opt("CanonicalizeHostname=no")
        opt("VerifyHostKeyDNS=no")
        opt("ConnectTimeout=$CONNECT_TIMEOUT_SEC")
        opt("ConnectionAttempts=1")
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
            opt(if (l.secretManifest == null) "BatchMode=yes" else "BatchMode=no")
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
        // A chain is addressed by its generated-config alias; the config's
        // ProxyJump links do the rest. A direct host keeps its bare address.
        val host = q(if (l.isChain()) alias(l.profile) else l.profile.host)
        val sb = StringBuilder()
        sb.append("#!/bin/sh\n")
        sb.append("command -v ssh >/dev/null 2>&1 || { echo ").append(MARK_NO_CLIENT).append("; exit ").append(EXIT_NO_CLIENT).append("; }\n")
        if (l.secretManifest != null) {
            // Also in PROBE mode when jump hops must authenticate to fetch
            // the inner key; the probe target itself offers no credential.
            sb.append("export SSH_ASKPASS=").append(q(ASKPASS_FILE)).append(" SSH_ASKPASS_REQUIRE=force DISPLAY=minis ")
            sb.append("MINIS_SSH_SECRET_MANIFEST=").append(q(l.secretManifest))
            if (l.secretPrefix != null) {
                sb.append(" MINIS_SSH_SECRET_PREFIX=").append(q(l.secretPrefix))
            }
            sb.append('\n')
        }
        var mux = " -o ControlPath=none"
        if (l.reuse && l.mode != Mode.PROBE) {
            // Optional connection reuse. Every step is allowed to fail: when the
            // control socket cannot be created or used, M stays "none" and the
            // command below opens its own connection as if reuse were off.
            val cp = q(l.controlPath ?: "$CONTROL_DIR/%C")
            sb.append("M=none\n")
            sb.append("if ! ssh ").append(base).append(" -o ControlPath=").append(cp).append(" -O check -- ").append(host)
            sb.append(" </dev/null >/dev/null 2>&1; then\n")
            sb.append("  MINIS_SSH_KEEP=1 ssh ").append(base).append(" -o ControlMaster=yes -o ControlPath=").append(cp)
            sb.append(" -o ControlPersist=600 -fN -- ").append(host).append(" </dev/null >/dev/null 2>&1\n")
            sb.append("fi\n")
            if (l.secretPrefix != null) {
                // The master attempt above may have consumed askpass prompts
                // (KEEP kept the secret files). If no master came up, the
                // real connection below prompts again from the outermost
                // hop, so the served-markers reset; if a master IS up, the
                // command reuses it and never prompts.
                sb.append("if ! ssh ").append(base).append(" -o ControlPath=").append(cp).append(" -O check -- ").append(host)
                sb.append(" </dev/null >/dev/null 2>&1; then rm -f \"\$MINIS_SSH_SECRET_PREFIX\"*.used; fi\n")
            }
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
     * The askpass helper. It serves ONE hop's secret per prompt, chosen so a
     * credential is never offered to the wrong hop:
     *
     *  1. the parent ssh process's cmdline carries the hop alias (the target
     *     process is addressed by alias; each ProxyJump child is spawned as
     *     `ssh -F <config> -W <next> <alias>` - verified against OpenSSH
     *     9.6). When /proc is readable and names a manifest alias, only that
     *     hop's secret may be served, whatever the prompt says - this is
     *     what makes server-controlled keyboard-interactive prompts safe;
     *  2. otherwise the prompt must identify the earliest unserved hop in
     *     chain order: OpenSSH's own `user@[host]:port's password` prefix,
     *     or the key-file path in a passphrase prompt. A prompt naming a
     *     different hop is refused without consuming anything;
     *  3. a generic prompt (a PAM `Password:`) is served only when the run
     *     has a single secret, so an outer hop can never elicit an inner
     *     credential by asking twice. With several secrets and no readable
     *     /proc, such a hop fails closed instead.
     *
     * Each secret is served at most once per connection attempt (a `.used`
     * marker; the launcher resets markers when a ControlMaster attempt
     * failed and the real connection prompts again). The secret file is
     * deleted as it is served unless MINIS_SSH_KEEP is set (master creation,
     * where the fallback connection may need it again); cleanup deletes
     * whatever remains. The helper holds no secret itself.
     */
    const val ASKPASS_SCRIPT: String =
        "#!/bin/sh\n" +
            "m=\"\$MINIS_SSH_SECRET_MANIFEST\"\n" +
            "[ -n \"\$m\" ] && [ -f \"\$m\" ] || exit 1\n" +
            "prompt=\"\$1\"\n" +
            "cmd=\" \"\n" +
            "if [ -r \"/proc/\$PPID/cmdline\" ]; then cmd=\" \$(tr '\\000' ' ' < \"/proc/\$PPID/cmdline\" 2>/dev/null) \"; fi\n" +
            "total=0; head_alias=; head_kind=; head_m1=; head_m2=; head_file=\n" +
            "cmd_alias=; cmd_file=; cmd_used=\n" +
            "while IFS='|' read -r a k m1 m2 f; do\n" +
            "  [ -n \"\$a\" ] || continue\n" +
            "  total=\$((total + 1))\n" +
            "  case \"\$cmd\" in *\" \$a \"*) cmd_alias=\$a; cmd_file=\$f; [ -e \"\$f.used\" ] && cmd_used=1 ;; esac\n" +
            "  if [ -z \"\$head_alias\" ] && [ ! -e \"\$f.used\" ]; then\n" +
            "    head_alias=\$a; head_kind=\$k; head_m1=\$m1; head_m2=\$m2; head_file=\$f\n" +
            "  fi\n" +
            "done < \"\$m\"\n" +
            "file=\n" +
            "if [ -n \"\$cmd_alias\" ]; then\n" +
            "  [ -z \"\$cmd_used\" ] || exit 1\n" +
            "  file=\$cmd_file\n" +
            "elif [ -n \"\$head_alias\" ]; then\n" +
            "  if [ \"\$head_kind\" = pass ]; then\n" +
            "    case \"\$prompt\" in *\"\$head_m1\"*) file=\$head_file ;; *) exit 1 ;; esac\n" +
            "  else\n" +
            "    case \"\$prompt\" in\n" +
            "      \"\$head_m1\"*|\"\$head_m2\"*) file=\$head_file ;;\n" +
            "      *\"'s password\"*) exit 1 ;;\n" +
            "      *) [ \"\$total\" = 1 ] && file=\$head_file || exit 1 ;;\n" +
            "    esac\n" +
            "  fi\n" +
            "fi\n" +
            "[ -n \"\$file\" ] && [ -f \"\$file\" ] || exit 1\n" +
            "cat \"\$file\"\n" +
            ": > \"\$file.used\"\n" +
            "[ -n \"\$MINIS_SSH_KEEP\" ] || rm -f \"\$file\"\n"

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
        if (text.isEmpty()) return text
        var out = text
        // The generated-config alias is not an address, but it is noise the
        // model should not have to parse; the label says which hop it was.
        out = out.replace(alias(profile), "[" + SshHostResolver.displayName(profile) + "]")
        if (profile.host.length < 4) return out
        return out.replace(profile.host, "[" + SshHostResolver.displayName(profile) + "]", ignoreCase = true)
    }

    /** [scrub] for every hop of a chain, longest address first. */
    fun scrub(text: String, hops: List<SshHostProfile>): String {
        var out = text
        for (hop in hops.sortedByDescending { it.host.length }) out = scrub(out, hop)
        return out
    }

    /**
     * Which hop ssh's own [output] blames: the hop whose alias or address
     * appears last (the outermost hop connects first, so the last mention
     * is the deepest failure). Falls back to the target.
     */
    fun attributeHop(output: String, hops: List<SshHostProfile>): SshHostProfile {
        var best: SshHostProfile? = null
        var bestAt = -1
        for (hop in hops) {
            for (needle in listOf(alias(hop), hop.host)) {
                if (needle.length < 4) continue
                val at = output.lastIndexOf(needle, ignoreCase = true)
                if (at > bestAt) {
                    bestAt = at
                    best = hop
                }
            }
        }
        return best ?: hops.last()
    }

    /**
     * Local sandbox command that terminates a legacy pooled ControlMaster
     * for [profile] (`ssh -O exit` against the old `%C` socket), or
     * null-shaped no-op text when ssh is missing. Current masters live at a
     * chain-keyed socket ([controlSocketName]) whose name depends on
     * credential material, so they cannot be addressed here; the caller
     * deletes every socket file synchronously, which is what makes reuse
     * impossible - an unaddressable master then only lingers, unreachable,
     * until its ControlPersist expires. No credential is offered and no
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
