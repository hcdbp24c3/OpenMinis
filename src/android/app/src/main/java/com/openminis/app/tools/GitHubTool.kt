package com.openminis.app.tools

import android.content.Context
import com.openminis.app.agent.GitHubLoop
import com.openminis.app.agent.GitPullRequest
import com.openminis.app.agent.SessionProject
import com.openminis.app.config.ConfigRisk
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.config.confirm.ConfirmOutcome
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.config.confirm.PendingConfigChangeItem
import com.openminis.app.data.gitvault.GitVault
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.sandbox.ExecutionCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * [batch3-github] `github`: the API half of the closed loop.
 *
 *  - action=issue: read an issue or PR (title, body, labels, state, and for
 *    a PR its head/base and mergeable state).
 *  - action=pr_status: a PR plus its checks (combined status + check runs).
 *  - action=pr_create: open a PR for the current branch, or update the open
 *    PR that already exists for it (title/body) — one action, so a re-run
 *    of a fix never opens a duplicate.
 *  - action=pr_update: update title/body of a PR by number.
 *
 * There is deliberately NO merge action, and asking for one is refused with
 * the reason: merging waits for the user's approval in the GitHub UI (or
 * their explicit word in chat, carried out by them). Auth is the Git Vault
 * token for github.com, read at call time, sent only to api.github.com over
 * HTTPS, never returned or logged. Reads work without a token for public
 * repositories; writes require one.
 *
 * The repository defaults to the project directory's `origin` remote; the
 * agent may pass repo="owner/name" when the fix targets another checkout.
 */
object GitHubTool {
    const val NAME = "github"
    const val API = "https://api.github.com"
    const val MAX_BODY_CHARS = 12_000

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "GitHub issues and pull requests for this project's repository (auth: the Git Vault " +
            "token for github.com; you never see it). action=\"issue\" reads issue/PR number=N. " +
            "action=\"pr_status\" reads PR number=N plus its checks. action=\"pr_create\" opens a pull " +
            "request from the current branch (head/base optional; defaults: current branch into the " +
            "repository default branch) or updates the open PR for that branch if one exists. " +
            "action=\"pr_update\" updates title/body of PR number=N. repo=\"owner/name\" overrides the " +
            "project's origin remote. There is no merge action: after opening/updating a PR, report the " +
            "link and stop — merging waits for the user's approval. pr_create/pr_update ask the user " +
            "to approve the write first (repository, branches, title, body); a sub agent cannot " +
            "write and must hand the PR to its parent. Push the branch (git push) before " +
            "pr_create; this tool does not push.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 3-8 word summary shown to the user (e.g. 'Read issue #42', 'Open pull request').",
            ),
            "action" to AgentToolParam(
                "string",
                "\"issue\", \"pr_status\", \"pr_create\" or \"pr_update\".",
                enumValues = listOf("issue", "pr_status", "pr_create", "pr_update"),
            ),
            "number" to AgentToolParam(
                "integer",
                "Issue or PR number. Required for issue, pr_status and pr_update.",
            ),
            "repo" to AgentToolParam(
                "string",
                "owner/name. Default: the project directory's origin remote.",
            ),
            "title" to AgentToolParam(
                "string",
                "pr_create/pr_update: pull request title.",
            ),
            "body" to AgentToolParam(
                "string",
                "pr_create/pr_update: pull request body (Markdown). Include what changed and test results.",
            ),
            "head" to AgentToolParam(
                "string",
                "pr_create: branch to merge from. Default: the project's current branch.",
            ),
            "base" to AgentToolParam(
                "string",
                "pr_create: branch to merge into. Default: the repository's default branch.",
            ),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf("tool_title", "action", "number", "repo", "title", "body", "head", "base"),
    )

    // ------------------------------------------------------------------ pure

    /** "owner/name" as typed, or null. */
    fun slugOf(raw: String?): String? {
        val t = raw?.trim().orEmpty().trim('/')
        if (!Regex("""^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$""").matches(t)) return null
        return t.removeSuffix(".git")
    }

    private fun enc(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun slugPath(slug: String): String = slug.split('/').joinToString("/") { enc(it) }

    /** Renders an issue/PR JSON object for the agent. */
    fun renderIssue(json: JSONObject): String {
        val isPr = json.has("pull_request") || json.has("head")
        val sb = StringBuilder()
        sb.append(if (isPr) "Pull request" else "Issue")
            .append(" #").append(json.optInt("number"))
            .append(" [").append(json.optString("state", "?")).append("] ")
            .append(json.optString("title", "")).append('\n')
        json.optString("html_url", "").takeIf { it.isNotEmpty() }?.let { sb.append(it).append('\n') }
        val labels = json.optJSONArray("labels")
        if (labels != null && labels.length() > 0) {
            val names = (0 until labels.length()).mapNotNull {
                labels.optJSONObject(it)?.optString("name", "")?.takeIf { n -> n.isNotEmpty() }
            }
            if (names.isNotEmpty()) sb.append("Labels: ").append(names.joinToString(", ")).append('\n')
        }
        val head = json.optJSONObject("head")?.optString("ref", "").orEmpty()
        val base = json.optJSONObject("base")?.optString("ref", "").orEmpty()
        if (head.isNotEmpty() || base.isNotEmpty()) {
            sb.append("Branch: ").append(head).append(" -> ").append(base).append('\n')
        }
        if (json.has("mergeable") && !json.isNull("mergeable")) {
            sb.append("Mergeable: ").append(json.optBoolean("mergeable")).append('\n')
        }
        if (json.optBoolean("draft", false)) sb.append("Draft: yes\n")
        val body = json.optString("body", "").trim()
        if (body.isNotEmpty()) {
            sb.append('\n').append(body.take(MAX_BODY_CHARS))
            if (body.length > MAX_BODY_CHARS) sb.append("\n[body truncated]")
        }
        return sb.toString().trim()
    }

    /** One-line check summary from combined-status + check-runs payloads. */
    fun renderChecks(status: JSONObject?, runs: JSONObject?): String {
        val parts = ArrayList<String>()
        if (status != null) {
            val state = status.optString("state", "")
            val total = status.optInt("total_count", 0)
            if (total > 0 && state.isNotEmpty()) parts.add("commit status: $state ($total)")
        }
        val checkRuns = runs?.optJSONArray("check_runs")
        if (checkRuns != null && checkRuns.length() > 0) {
            var passed = 0
            var failed = 0
            var pending = 0
            val failedNames = ArrayList<String>()
            for (i in 0 until checkRuns.length()) {
                val run = checkRuns.optJSONObject(i) ?: continue
                when (run.optString("conclusion", "")) {
                    "success", "neutral", "skipped" -> passed++
                    "failure", "timed_out", "cancelled", "action_required" -> {
                        failed++
                        run.optString("name", "").takeIf { it.isNotEmpty() }?.let { failedNames.add(it) }
                    }
                    else -> pending++
                }
            }
            var line = "checks: $passed passed, $failed failed, $pending pending"
            if (failedNames.isNotEmpty()) line += " (failed: " + failedNames.take(10).joinToString(", ") + ")"
            parts.add(line)
        }
        return if (parts.isEmpty()) "Checks: none reported yet." else parts.joinToString("\n")
    }

    /** The open PR for [head] in a pulls list, or null. */
    fun openPrForHead(pulls: JSONArray, head: String): JSONObject? {
        for (i in 0 until pulls.length()) {
            val pr = pulls.optJSONObject(i) ?: continue
            if (pr.optString("state", "") != "open") continue
            if (pr.optJSONObject("head")?.optString("ref", "") == head) return pr
        }
        return null
    }

    fun mergeRefusal(): String =
        "Refused: this tool has no merge action. Merging waits for the user's approval — " +
            "report the PR link and test results, and stop."

    /** [audit-p0a] Actions that write to GitHub; reads are issue/pr_status. */
    fun isWriteAction(action: String): Boolean = action == "pr_create" || action == "pr_update"

    /** [audit-p0a] A sub agent may read issues/PRs; writes are the parent's, with approval. */
    fun subAgentWriteRefusal(action: String): String =
        "Error: github action \"$action\" was NOT run. Opening or updating a pull request " +
            "needs the user's approval, and a sub agent cannot ask. Report the branch, " +
            "title and body to the parent agent, which can open the PR with the user's approval. " +
            "Do not work around it."

    const val WRITE_ITEM_ID = "github-write"

    /**
     * [audit-p0a] The approval dialog for a PR write: repository, target,
     * title and body are all shown, because repo/head/base/number are
     * agent-chosen and an injected issue body must not be able to spend
     * them silently. No remember row: every write asks.
     */
    fun writeApprovalChange(
        action: String,
        slug: String,
        number: Int,
        head: String,
        base: String,
        title: String,
        body: String,
    ): PendingConfigChange {
        val target = when (action) {
            "pr_update" -> "update pull request $slug#$number"
            else -> "open/update pull request in $slug" +
                (if (head.isNotEmpty()) " from $head" else "") +
                (if (base.isNotEmpty()) " into $base" else " into the default branch")
        }
        val caption = buildString {
            append(target)
            if (title.isNotBlank()) append("\nTitle: ").append(title.take(300))
            if (body.isNotBlank()) {
                append("\n\n").append(body.take(1_500))
                if (body.length > 1_500) append("\n\u2026 (${body.length - 1_500} more characters)")
            }
        }
        return PendingConfigChange(
            items = listOf(
                PendingConfigChangeItem(
                    id = WRITE_ITEM_ID,
                    displayName = "GitHub pull request",
                    path = target,
                    oldDisplay = "",
                    newDisplay = "writes to $slug with the Git Vault token",
                    verb = if (action == "pr_update") "update" else "open",
                    risk = ConfigRisk.SENSITIVE,
                ),
            ),
            caption = caption,
            kind = com.openminis.app.config.confirm.ApprovalKind.GITHUB,
        )
    }

    /** Null when the user approved the write, else the tool-result refusal. */
    private suspend fun approveWrite(change: PendingConfigChange): String? =
        when (val outcome = ConfigConfirmationGate.requestConfirmation(change)) {
            is ConfirmOutcome.Approved ->
                if (outcome.items.any { it.id == WRITE_ITEM_ID && it.isApproved }) {
                    null
                } else {
                    DECLINED_WRITE
                }
            ConfirmOutcome.Rejected -> DECLINED_WRITE
            ConfirmOutcome.TimedOut ->
                "Error: opening/updating the pull request needs the user's approval and they " +
                    "did not answer in time. It was NOT done. Tell the user what is waiting."
        }

    private const val DECLINED_WRITE =
        "Error: the user declined this GitHub write. It was NOT done. Do not retry it or " +
            "reach the same result another way; tell the user what you wanted to open/update " +
            "and ask how to proceed."

    // ------------------------------------------------------------------- run

    private class HttpResult(val code: Int, val body: String)

    private fun http(
        method: String,
        url: String,
        token: String,
        jsonBody: String? = null,
    ): HttpResult {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "OpenMinis/github-loop")
            if (token.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
            if (jsonBody != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            HttpResult(code, stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty().take(400_000))
        } catch (e: Exception) {
            HttpResult(-1, e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private fun apiError(action: String, slug: String, r: HttpResult, token: String): String {
        val detail = try {
            JSONObject(r.body).optString("message", "")
        } catch (_: Exception) {
            ""
        }
        val hint = when {
            r.code == -1 -> "Could not reach api.github.com (${r.body})."
            r.code == 401 || r.code == 403 ->
                if (token.isBlank()) {
                    "No GitHub token in the Git Vault (or it cannot see $slug). " +
                        "Ask the user to add one in Settings › Git Vault; do not ask for the token in chat."
                } else {
                    "The Git Vault token for github.com was refused (HTTP ${r.code}). " +
                        "It may lack permission for $slug; ask the user to check it in Settings › Git Vault."
                }
            r.code == 404 -> "Not found: $slug (or the token cannot see it)."
            r.code == 422 -> "GitHub rejected the request (422): $detail " +
                "For pr_create, check the branch is pushed and differs from the base."
            else -> "GitHub answered HTTP ${r.code} for $action on $slug. $detail"
        }
        return hint.trim()
    }

    /** origin remote + current branch of the project, from the sandbox. */
    private suspend fun projectGit(
        sessionId: String,
        fsSessionId: String,
        dir: String,
    ): Pair<String, String> {
        val q = SessionProject.shellQuote(dir)
        val script = "cd $q 2>/dev/null || exit 97\n" +
            "git config --get remote.origin.url 2>/dev/null; echo ---\n" +
            "git branch --show-current 2>/dev/null\n"
        val r = try {
            ExecutionCoordinator.execute(sessionId, script, 20_000L, fsSessionId = fsSessionId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return "" to ""
        }
        val parts = r.output.split("\n---\n", limit = 2)
        val remote = parts.getOrNull(0)?.trim().orEmpty()
        val branch = parts.getOrNull(1)?.trim().orEmpty()
        return remote to branch
    }

    suspend fun execute(
        argsJson: String,
        context: Context,
        sessionId: String,
        fsSessionId: String,
        isSubAgent: Boolean,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            JSONObject()
        }
        val title = args.optString("tool_title", NAME).ifBlank { NAME }
        val action = args.optString("action", "").trim().lowercase()
        if (action == "merge" || action == "pr_merge" || action == "approve") {
            return ToolExecutionResult(mergeRefusal(), false, toolTitle = title)
        }
        if (action !in setOf("issue", "pr_status", "pr_create", "pr_update")) {
            return ToolExecutionResult(
                "Error: action must be \"issue\", \"pr_status\", \"pr_create\" or \"pr_update\".",
                false, toolTitle = title,
            )
        }
        // [audit-p0a] Writes need the user's approval (below); a sub agent
        // cannot ask, so it is refused before anything is resolved or sent.
        if (isSubAgent && isWriteAction(action)) {
            return ToolExecutionResult(subAgentWriteRefusal(action), false, toolTitle = title)
        }
        val dir = SessionProject.get(context, fsSessionId) ?: SessionProject.DEFAULT_DIR
        val (remote, currentBranch) = projectGit(sessionId, fsSessionId, dir)
        val slug = slugOf(args.optString("repo", ""))
            ?: GitPullRequest.parseRemote(remote)?.takeIf {
                GitPullRequest.providerFor(it.host) == GitPullRequest.Provider.GITHUB
            }?.slug
            ?: return ToolExecutionResult(
                "Error: could not work out the GitHub repository. The project directory ($dir) has no " +
                    "github.com origin remote; pass repo=\"owner/name\", or clone the repository there first.",
                false, toolTitle = title,
            )
        val token = GitVault.tokenFor(context, "github.com")
        val number = args.optInt("number", 0)

        return withContext(Dispatchers.IO) {
            when (action) {
                "issue", "pr_status" -> {
                    if (number < 1) {
                        return@withContext ToolExecutionResult(
                            "Error: 'number' is required for $action.", false, toolTitle = title,
                        )
                    }
                    val path = if (action == "pr_status") "pulls" else "issues"
                    val r = http("GET", "$API/repos/${slugPath(slug)}/$path/$number", token)
                    if (r.code !in 200..299) {
                        return@withContext ToolExecutionResult(
                            apiError(action, slug, r, token), false, toolTitle = title,
                        )
                    }
                    val json = try {
                        JSONObject(r.body)
                    } catch (_: Exception) {
                        return@withContext ToolExecutionResult(
                            "GitHub gave an unreadable answer for $slug#$number.", false, toolTitle = title,
                        )
                    }
                    var text = renderIssue(json)
                    if (action == "pr_status") {
                        val sha = json.optJSONObject("head")?.optString("sha", "").orEmpty()
                        if (sha.isNotEmpty()) {
                            val status = http("GET", "$API/repos/${slugPath(slug)}/commits/$sha/status", token)
                            val runs = http(
                                "GET",
                                "$API/repos/${slugPath(slug)}/commits/$sha/check-runs?per_page=100",
                                token,
                            )
                            text += "\n" + renderChecks(
                                if (status.code in 200..299) runCatching { JSONObject(status.body) }.getOrNull() else null,
                                if (runs.code in 200..299) runCatching { JSONObject(runs.body) }.getOrNull() else null,
                            )
                        }
                    }
                    ToolExecutionResult(text, true, toolTitle = title)
                }
                "pr_update" -> {
                    if (number < 1) {
                        return@withContext ToolExecutionResult(
                            "Error: 'number' is required for pr_update.", false, toolTitle = title,
                        )
                    }
                    if (token.isBlank()) {
                        return@withContext ToolExecutionResult(
                            apiError(action, slug, HttpResult(401, ""), token), false, toolTitle = title,
                        )
                    }
                    val payload = JSONObject()
                    args.optString("title", "").trim().takeIf { it.isNotEmpty() }
                        ?.let { payload.put("title", it.take(GitPullRequest.TITLE_MAX_CHARS)) }
                    if (args.has("body") && !args.isNull("body")) {
                        payload.put("body", args.optString("body", "").take(GitPullRequest.BODY_MAX_CHARS))
                    }
                    if (payload.length() == 0) {
                        return@withContext ToolExecutionResult(
                            "Error: pr_update needs a title or a body.", false, toolTitle = title,
                        )
                    }
                    // [audit-p0a] Every GitHub write asks first.
                    approveWrite(
                        writeApprovalChange(
                            action, slug, number, head = "", base = "",
                            title = payload.optString("title", ""),
                            body = payload.optString("body", ""),
                        ),
                    )?.let { return@withContext ToolExecutionResult(it, false, toolTitle = title) }
                    val r = http("PATCH", "$API/repos/${slugPath(slug)}/pulls/$number", token, payload.toString())
                    if (r.code !in 200..299) {
                        return@withContext ToolExecutionResult(
                            apiError(action, slug, r, token), false, toolTitle = title,
                        )
                    }
                    val url = runCatching { JSONObject(r.body).optString("html_url", "") }.getOrDefault("")
                    ToolExecutionResult(
                        "Pull request $slug#$number updated." + if (url.isEmpty()) "" else " $url",
                        true, toolTitle = title,
                    )
                }
                else -> { // pr_create (create or update the branch's open PR)
                    if (token.isBlank()) {
                        return@withContext ToolExecutionResult(
                            apiError(action, slug, HttpResult(401, ""), token), false, toolTitle = title,
                        )
                    }
                    val head = args.optString("head", "").trim().ifEmpty { currentBranch }
                    if (head.isEmpty()) {
                        return@withContext ToolExecutionResult(
                            "Error: no current branch in $dir and no head given. Create the fix branch first.",
                            false, toolTitle = title,
                        )
                    }
                    val prTitle = args.optString("title", "").trim()
                    if (prTitle.isEmpty()) {
                        return@withContext ToolExecutionResult(
                            "Error: pr_create needs a title.", false, toolTitle = title,
                        )
                    }
                    val prBody = args.optString("body", "")
                    // [audit-p0a] Every GitHub write asks first, naming the
                    // repository and branches the agent chose.
                    approveWrite(
                        writeApprovalChange(
                            action, slug, number = 0, head = head,
                            base = args.optString("base", "").trim(),
                            title = prTitle, body = prBody,
                        ),
                    )?.let { return@withContext ToolExecutionResult(it, false, toolTitle = title) }
                    // Existing open PR for this branch? Update it instead.
                    val list = http(
                        "GET",
                        "$API/repos/${slugPath(slug)}/pulls?state=open&head=" +
                            enc(slug.substringBefore('/') + ":" + head) + "&per_page=20",
                        token,
                    )
                    val existing = if (list.code in 200..299) {
                        runCatching { openPrForHead(JSONArray(list.body), head) }.getOrNull()
                    } else {
                        null
                    }
                    if (existing != null) {
                        val num = existing.optInt("number")
                        val payload = JSONObject()
                            .put("title", prTitle.take(GitPullRequest.TITLE_MAX_CHARS))
                            .put("body", prBody.take(GitPullRequest.BODY_MAX_CHARS))
                        val r = http("PATCH", "$API/repos/${slugPath(slug)}/pulls/$num", token, payload.toString())
                        if (r.code !in 200..299) {
                            return@withContext ToolExecutionResult(
                                apiError(action, slug, r, token), false, toolTitle = title,
                            )
                        }
                        val url = existing.optString("html_url", "")
                        return@withContext ToolExecutionResult(
                            "Updated the existing pull request $slug#$num for branch $head." +
                                (if (url.isEmpty()) "" else " $url") +
                                " Stop here: merging waits for the user's approval.",
                            true, toolTitle = title,
                        )
                    }
                    var base = args.optString("base", "").trim()
                    if (base.isEmpty()) {
                        val repoInfo = http("GET", "$API/repos/${slugPath(slug)}", token)
                        base = if (repoInfo.code in 200..299) {
                            runCatching { JSONObject(repoInfo.body).optString("default_branch", "") }
                                .getOrDefault("")
                        } else {
                            ""
                        }
                        if (base.isEmpty()) base = "main"
                    }
                    if (head == base) {
                        return@withContext ToolExecutionResult(
                            "Error: head and base are both \"$head\". Work on a fix branch, not the base branch.",
                            false, toolTitle = title,
                        )
                    }
                    val payload = JSONObject()
                        .put("title", prTitle.take(GitPullRequest.TITLE_MAX_CHARS))
                        .put("head", head)
                        .put("base", base)
                        .put("body", prBody.take(GitPullRequest.BODY_MAX_CHARS))
                    val r = http("POST", "$API/repos/${slugPath(slug)}/pulls", token, payload.toString())
                    if (r.code !in 200..299) {
                        return@withContext ToolExecutionResult(
                            apiError(action, slug, r, token), false, toolTitle = title,
                        )
                    }
                    val json = runCatching { JSONObject(r.body) }.getOrNull()
                    val url = json?.optString("html_url", "").orEmpty()
                    val num = json?.optInt("number", 0) ?: 0
                    ToolExecutionResult(
                        "Pull request $slug#$num opened ($head -> $base)." +
                            (if (url.isEmpty()) "" else " $url") +
                            " Stop here: merging waits for the user's approval.",
                        true, toolTitle = title,
                    )
                }
            }
        }
    }
}
