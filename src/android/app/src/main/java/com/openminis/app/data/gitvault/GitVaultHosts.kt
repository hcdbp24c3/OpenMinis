package com.openminis.app.data.gitvault

/**
 * [T-coding-m13-vault] Pure host logic for the Git vault screen: validating what
 * the user typed as a host pattern, guessing which forge a host is, and answering
 * "which entry would be used for host X".
 *
 * Nothing here reads a secret or touches Android, so every rule is unit-tested.
 */
enum class GitVaultForge(val label: String) {
    GITHUB("GitHub"),
    GITLAB("GitLab"),
    GITEA("Gitea / Forgejo"),
    BITBUCKET("Bitbucket"),
    UNKNOWN("unknown host type"),
}

/** What the editor shows under the host field. [error] blocks saving, [warning] does not. */
data class GitVaultHostCheck(
    val normalized: String,
    val error: String?,
    val warning: String?,
)

/** One line of the "which entry would be used" preview. */
data class GitVaultPreviewHit(
    val entry: GitVaultEntry,
    /** "exact host", "wildcard", "domain and its subdomains" or "catch-all". */
    val rule: String,
    /** False when the entry matches but would not reach `git` in the terminal. */
    val reachesShellGit: Boolean,
)

data class GitVaultPreview(
    val host: String,
    val token: GitVaultPreviewHit?,
    val sshKey: GitVaultPreviewHit?,
)

object GitVaultHosts {

    val SUGGESTED_HOSTS: List<String> = listOf("github.com", "gitlab.com", "codeberg.org", "bitbucket.org")

    // ─── validation ────────────────────────────────────────────────────────────

    /**
     * Validate a host pattern as typed. The input may be a pasted URL or an
     * scp-style remote; [GitVault.normalizePattern] reduces it first, and the
     * result is what would be stored.
     */
    fun check(raw: String): GitVaultHostCheck {
        val p = GitVault.normalizePattern(raw)
        if (p.isEmpty()) return GitVaultHostCheck(p, "Enter a host, for example github.com.", null)
        // "*." (a wildcard still being typed) normalises to "*"; saving that would
        // silently turn an unfinished pattern into a catch-all.
        if (p == "*" && raw.trim() != "*") {
            return GitVaultHostCheck(p, "Add a domain after \"*.\", for example *.corp.example, or use * alone.", null)
        }
        if (p == "*") {
            return GitVaultHostCheck(
                p,
                null,
                "Catch-all: this secret is offered to every host a tool or remote names. Prefer an exact host.",
            )
        }
        if (p.any { it.isWhitespace() }) return GitVaultHostCheck(p, "A host cannot contain spaces.", null)
        val body = if (p.startsWith("*.")) p.substring(2) else p
        if (body.contains('*')) {
            return GitVaultHostCheck(
                p,
                "A wildcard can only be the whole pattern (*) or the first label (*.corp.example).",
                null,
            )
        }
        if (body.isEmpty()) return GitVaultHostCheck(p, "Add a domain after \"*.\", for example *.corp.example.", null)
        val bad = body.firstOrNull { !(it.isLetterOrDigit() || it == '.' || it == '-' || it == '_') }
        if (bad != null) {
            return GitVaultHostCheck(p, "\"$bad\" is not allowed in a host name. Use a name like git.corp.example.", null)
        }
        val labels = body.split('.')
        if (labels.any { it.isEmpty() }) {
            return GitVaultHostCheck(p, "The host has an empty part (two dots in a row, or a dot at the start).", null)
        }
        if (labels.any { it.startsWith("-") || it.endsWith("-") }) {
            return GitVaultHostCheck(p, "A part of a host name cannot start or end with \"-\".", null)
        }
        if (body.length > 253 || labels.any { it.length > 63 }) {
            return GitVaultHostCheck(p, "That host name is too long.", null)
        }
        val warning = when {
            p.startsWith("*.") && labels.size == 1 ->
                "This covers every host under .$body. Narrow it to your own domain."
            !p.startsWith("*.") && labels.size == 1 && body != "localhost" ->
                "Single-label name: fine for a host on your own network, not a public git host."
            else -> null
        }
        return GitVaultHostCheck(p, null, warning)
    }

    /**
     * The other entry of the same kind that already uses [host], if any. Two
     * entries with the same host and kind are legal, but only the first enabled
     * one is ever used, which is worth saying before the user saves a second.
     */
    fun duplicateOf(entries: List<GitVaultEntry>, id: String, host: String, kind: GitVaultKind): GitVaultEntry? {
        val h = GitVault.normalizePattern(host)
        if (h.isEmpty()) return null
        return entries.firstOrNull { it.id != id && it.kind == kind && it.host == h }
    }

    // ─── forge guess ───────────────────────────────────────────────────────────

    /** Same host rules as [com.openminis.app.agent.GitPullRequest.providerFor], plus Bitbucket. */
    fun forgeFor(host: String): GitVaultForge {
        val h = GitVault.normalizeHost(host)
        return when {
            h == "github.com" || h == "api.github.com" -> GitVaultForge.GITHUB
            h == "gitlab.com" || h.endsWith(".gitlab.com") || h.contains("gitlab") -> GitVaultForge.GITLAB
            h == "codeberg.org" || h.contains("gitea") || h.contains("forgejo") || h.contains("gogs") ->
                GitVaultForge.GITEA
            h == "bitbucket.org" || h.endsWith(".bitbucket.org") -> GitVaultForge.BITBUCKET
            else -> GitVaultForge.UNKNOWN
        }
    }

    /**
     * The single real host a pattern names, or null for a wildcard / catch-all
     * (a live test needs one concrete host to call).
     */
    fun concreteHost(pattern: String): String? {
        val p = GitVault.normalizePattern(pattern)
        if (p.isEmpty() || p.contains('*')) return null
        return p
    }

    // ─── preview ───────────────────────────────────────────────────────────────

    fun ruleLabel(pattern: String, host: String): String {
        val p = GitVault.normalizePattern(pattern)
        val h = GitVault.normalizeHost(host)
        return when {
            p == "*" -> "catch-all"
            p == h -> "exact host"
            p.startsWith("*.") -> "wildcard"
            else -> "domain and its subdomains"
        }
    }

    /**
     * How `ssh` matches a `Host` pattern from the generated config: a literal
     * name, or `*` standing for any run of characters. Unlike the token rules, a
     * bare domain does NOT cover its subdomains here, because ssh does not either.
     */
    fun sshPatternMatches(pattern: String, host: String): Boolean {
        val p = GitVault.normalizePattern(pattern)
        val h = GitVault.normalizeHost(host)
        if (p.isEmpty() || h.isEmpty()) return false
        if (p == "*") return true
        if (p.startsWith("*.")) return h.length > p.length - 1 && h.endsWith(p.substring(1))
        return p == h
    }

    /**
     * Rank used to order the generated `~/.ssh/config`: ssh takes the FIRST
     * matching `Host` block, so exact hosts go first, then wildcards from the
     * longest to the shortest, and the catch-all last. Lower sorts earlier.
     */
    fun sshSpecificityRank(pattern: String): Int {
        val p = GitVault.normalizePattern(pattern)
        return when {
            p == "*" -> 2_000_000
            p.contains('*') -> 1_000_000 - p.length.coerceAtMost(999)
            else -> 0
        }
    }

    /** Stable sort of entries into the order their ssh `Host` blocks are written. */
    fun sshOrder(entries: List<GitVaultEntry>): List<GitVaultEntry> =
        entries.sortedBy { sshSpecificityRank(it.host) }

    /**
     * Which token and which SSH key would be used for [probe] (a host, URL or
     * scp-style remote). Returns null when no host can be read from the input.
     *
     * Tokens follow [GitVault.match] among enabled TOKEN entries. SSH keys follow
     * the generated ssh config: the first enabled key, in [sshOrder], whose
     * pattern ssh itself would match. [hasSecret] lets the caller leave out
     * entries that hold nothing yet (they are never written to the sandbox).
     */
    fun preview(
        entries: List<GitVaultEntry>,
        probe: String,
        hasSecret: (String) -> Boolean,
    ): GitVaultPreview? {
        val host = GitVault.normalizeHost(probe)
        if (host.isEmpty() || host.contains('*') || host.any { it.isWhitespace() }) return null
        val tokens = entries.filter { it.kind == GitVaultKind.TOKEN && it.enabled && hasSecret(it.id) }
        val tokenEntry = GitVault.match(tokens, host, GitVaultKind.TOKEN)?.first
        val tokenHit = tokenEntry?.let {
            // git's `store` helper matches a literal host only.
            GitVaultPreviewHit(it, ruleLabel(it.host, host), GitVault.normalizePattern(it.host) == host)
        }
        val keys = sshOrder(entries.filter { it.kind == GitVaultKind.SSH_KEY && it.enabled && hasSecret(it.id) })
        val keyEntry = keys.firstOrNull { sshPatternMatches(it.host, host) }
        val keyHit = keyEntry?.let { GitVaultPreviewHit(it, ruleLabel(it.host, host), true) }
        return GitVaultPreview(host, tokenHit, keyHit)
    }

    /** The preview as lines of text for the settings screen. Never includes a secret. */
    fun previewText(preview: GitVaultPreview?): String {
        if (preview == null) return "Type a host (or paste a repository URL) to see which entry would be used."
        val lines = mutableListOf<String>()
        val t = preview.token
        lines += if (t == null) {
            "HTTPS token for ${preview.host}: none"
        } else {
            val scope = if (t.reachesShellGit) "API tools and git in the terminal" else "API tools only (git needs an exact host)"
            "HTTPS token for ${preview.host}: ${describe(t.entry)} · ${t.rule} · $scope"
        }
        val k = preview.sshKey
        lines += if (k == null) {
            "SSH key for ${preview.host}: none"
        } else {
            "SSH key for ${preview.host}: ${describe(k.entry)} · ${k.rule}"
        }
        return lines.joinToString("\n")
    }

    private fun describe(entry: GitVaultEntry): String =
        if (entry.note.isBlank()) entry.host else "${entry.host} (${entry.note})"
}
