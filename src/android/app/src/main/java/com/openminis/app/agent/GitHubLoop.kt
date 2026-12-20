package com.openminis.app.agent

/**
 * [batch3-github] The GitHub closed loop: an issue (or a PR with failing
 * checks / review comments) becomes a fix turn, the turn runs the project's
 * tests, opens or updates a pull request — and stops there. Merging is the
 * user's call, always: there is no merge action in the `github` tool, and
 * the fix prompt says so in as many words.
 *
 * Entry points: `/fix <ref>` in the composer (a tap fills it, sending it
 * starts the turn), or the agent itself with the `github` tool
 * (issue / pr_status / pr_create / pr_update). Auth is the Git Vault token
 * for the host, read at call time by the tool; nothing new is stored.
 *
 * Everything here is pure: reference parsing, branch naming, the fix prompt.
 */
object GitHubLoop {
    const val ID = "fix"
    const val TITLE = "Fix"
    const val SUBTITLE = "Fix a GitHub issue/PR and open a PR (never merges)"

    const val USAGE =
        "Usage: /fix <issue or PR> — a GitHub URL, owner/repo#123, or #123 for this project's repo. " +
            "The agent reads it, fixes it on a branch, runs the tests, opens or updates a pull request, " +
            "and stops before merging for your approval."

    enum class Kind { ISSUE, PULL }

    /**
     * A parsed reference. [slug] is "owner/repo" when the reference named the
     * repository; null means "this project's origin". [kind] is null when the
     * reference did not say (a bare #123 can be either; the API decides).
     */
    data class Ref(val slug: String?, val number: Int, val kind: Kind?)

    private val URL_RE = Regex(
        """^(?:https?://)?(?:www\.)?github\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)/(issues|pull)/(\d+)(?:[/?#].*)?$""",
    )
    private val SLUG_RE = Regex("""^([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)#(\d+)$""")
    private val BARE_RE = Regex("""^#?(\d+)$""")

    /** Parses what the user typed after /fix; null when it is not a reference. */
    fun parseRef(raw: String?): Ref? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        URL_RE.matchEntire(t)?.let { m ->
            val number = m.groupValues[3].toIntOrNull() ?: return null
            if (number < 1) return null
            return Ref(
                slug = m.groupValues[1].removeSuffix(".git"),
                number = number,
                kind = if (m.groupValues[2] == "pull") Kind.PULL else Kind.ISSUE,
            )
        }
        SLUG_RE.matchEntire(t)?.let { m ->
            val number = m.groupValues[2].toIntOrNull() ?: return null
            if (number < 1) return null
            return Ref(m.groupValues[1].removeSuffix(".git"), number, null)
        }
        BARE_RE.matchEntire(t)?.let { m ->
            val number = m.groupValues[1].toIntOrNull() ?: return null
            if (number < 1) return null
            return Ref(null, number, null)
        }
        return null
    }

    /** "Fix the crash on save!" -> "fix-the-crash-on-save" (branch-safe, capped). */
    fun slugify(title: String, maxChars: Int = 40): String {
        val sb = StringBuilder()
        var dash = false
        for (ch in title.lowercase()) {
            if (ch.isLetterOrDigit() && ch < '\u0080') {
                if (dash && sb.isNotEmpty()) sb.append('-')
                dash = false
                sb.append(ch)
                if (sb.length >= maxChars) break
            } else {
                dash = true
            }
        }
        return sb.toString().take(maxChars).trim('-')
    }

    /** The branch a fix for [ref] goes on. Deterministic, so a re-run updates the same PR. */
    fun branchFor(ref: Ref, title: String = ""): String {
        val kind = if (ref.kind == Kind.PULL) "pr" else "issue"
        val slug = slugify(title)
        return "fix/$kind-${ref.number}" + if (slug.isEmpty()) "" else "-$slug"
    }

    /** How the reference is named in prompts and PR bodies. */
    fun label(ref: Ref): String =
        (ref.slug?.let { "$it" } ?: "") + "#${ref.number}"

    /**
     * The turn `/fix` submits. It is an ordinary user turn: shell approval,
     * plan mode and every other gate apply exactly as if typed. The loop is
     * spelled out because each step is a place a model otherwise stops early
     * (no tests, no PR) or goes too far (merge).
     */
    fun fixPrompt(ref: Ref): String {
        val what = when (ref.kind) {
            Kind.PULL -> "pull request ${label(ref)}"
            Kind.ISSUE -> "issue ${label(ref)}"
            null -> "GitHub issue or pull request ${label(ref)}"
        }
        val repoArg = ref.slug?.let { " with repo=\"$it\"" } ?: ""
        return "Fix $what, end to end, and stop before merging.\n\n" +
            "1. Read it first: call the github tool with action=\"issue\", number=${ref.number}$repoArg. " +
            "If it is a pull request, also check its state with action=\"pr_status\". " +
            "Work in this conversation's project; if the repository is not checked out there, clone it " +
            "into the project directory first (the Git Vault holds the credential; never ask me for a token).\n" +
            "2. Create or switch to a fix branch named ${branchFor(ref)} (add a short slug from the title if you like). " +
            "Never commit to the default branch.\n" +
            "3. Make the smallest change that fixes it. Follow the project's own conventions (AGENTS.md/README). " +
            "Add or update a test when the project has tests for this area.\n" +
            "4. Run the project's checks: build_test action=\"detect\", then action=\"run\" kind=\"test\" " +
            "(and kind=\"lint\" when detected). If a check fails because of your change, fix it and re-run. " +
            "If it fails for an unrelated pre-existing reason, say so with the evidence instead of hiding it.\n" +
            "5. Commit with a message in the repository's style, referencing ${label(ref)}. Push the branch.\n" +
            "6. Open or update the pull request with the github tool action=\"pr_create\" " +
            "(it updates the existing PR for the branch when there is one). Title: a one-line summary. " +
            "Body: what was wrong, what changed, the exact test commands and results, and " +
            (if (ref.kind == Kind.PULL) "a reference to ${label(ref)}." else "\"Closes ${label(ref)}\".") + "\n" +
            "7. STOP. Do not merge, do not enable auto-merge, do not approve your own PR. " +
            "Report the PR link, the test results, and anything left unverified, and wait for my approval to merge."
    }

    /** PR body skeleton the tool falls back to when the agent passes none. */
    fun prBody(ref: Ref?, summary: String, testSummary: String): String {
        val sb = StringBuilder()
        if (summary.isNotBlank()) sb.append(summary.trim()).append("\n\n")
        if (testSummary.isNotBlank()) {
            sb.append("## Tests\n\n").append(testSummary.trim()).append("\n\n")
        }
        if (ref != null && ref.kind != Kind.PULL) {
            sb.append("Closes ").append(label(ref)).append('\n')
        } else if (ref != null) {
            sb.append("Follow-up to ").append(label(ref)).append('\n')
        }
        return sb.toString().trim()
    }
}
