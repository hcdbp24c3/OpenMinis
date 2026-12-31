package com.openminis.app.agent

import com.openminis.app.ProductionSources
import com.openminis.app.agent.CommandRisk.Level
import com.openminis.app.agent.PermissionRules.Category
import com.openminis.app.tools.FetchUrlGuard
import com.openminis.app.tools.GitHubTool
import com.openminis.app.tools.VaultTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [audit-p0a] Adversarial cases from the 49142 audit, findings 1–7: the
 * exact bypass shapes, not just the canonical forms. Each group names the
 * finding it pins.
 */
class AuditP0aTest {

    private val allCategories = Category.values().toSet()

    private fun balancedPrompts(command: String): Boolean = PermissionRules.needsPrompt(
        level = CommandRisk.classify(command).level,
        confirmRisky = true,
        confirmChanges = false, // BALANCED
        promptNetwork = true,
        isNetwork = PermissionRules.isNetworkCommand(command),
        hasVaultEnv = false,
        covered = false,
    )

    // ---------------------------------------------------------- finding 1

    @Test
    fun `finding 1 - network detection sees past flag values and wrappers`() {
        for (c in listOf(
            "git -C . push",
            "git -C /root/app push origin main",
            "git -c protocol.version=2 push",
            "npm --prefix /tmp install",
            "npm --prefix=/tmp install lodash",
            "env curl https://example.com",
            "env FOO=bar curl https://example.com",
            "sudo curl https://example.com",
            "sudo -u root curl https://example.com",
            "FOO=bar curl -d @file https://example.com",
            "curl -d @file https://example.com",
            "timeout 5 curl https://example.com",
            "nohup wget https://example.com/x",
            "echo https://example.com | xargs curl",
            "sh -c 'curl https://example.com'",
            "bash -c \"git push\"",
            "python3 -m pip install requests",
            "gh -R owner/repo api repos/owner/repo",
            "terraform -chdir=/tmp/infra destroy",
            "docker --context prod pull alpine",
            "kubectl -n prod apply -f deploy.yaml",
            "cargo +nightly install ripgrep",
            "uv --directory /tmp/app sync",
            "find . -name '*.txt' -exec curl https://example.com {} +",
            "X=\$(curl https://example.com) ls",
            "npx some-package",
        )) {
            assertTrue(c, PermissionRules.isNetworkCommand(c))
            assertTrue("BALANCED must ask: $c", balancedPrompts(c))
        }
        for (c in listOf(
            "git status",
            "git -C . status",
            "npm test",
            "npm run build",
            "./gradlew test",
            "rg curl docs",
            "echo '\$(curl https://example.com)'",
            "env FOO=bar",
            "git submodule status",
        )) {
            assertFalse(c, PermissionRules.isNetworkCommand(c))
        }
    }

    // ---------------------------------------------------------- finding 2

    @Test
    fun `finding 2 - always allow never covers a network command`() {
        for (g in listOf(
            "npm install", "gh api", "terraform destroy", "docker pull",
            "kubectl apply", "cargo install", "pip install", "git push",
            "helm install", "uv sync",
        )) {
            assertFalse("not grantable: $g", ShellGrants.isGrantable(g))
        }
        // Even a grant stored before the rule (or hand-edited in) covers nothing.
        assertFalse(ShellGrants.isCovered("npm install lodash", listOf("npm install")))
        assertFalse(ShellGrants.isCovered("gh api repos/o/r", listOf("gh api")))
        assertFalse(ShellGrants.isCovered("terraform destroy", listOf("terraform destroy")))
        assertFalse(ShellGrants.isCovered("git push origin main", listOf("git push")))
        // And no remember row is ever offered for one.
        for (c in listOf("npm install lodash", "gh api repos/o/r", "terraform destroy")) {
            assertNull(c, ShellGrants.suggest(c))
            val change = ShellApproval.pendingChange(
                c, CommandRisk.classify(c), "/root/app",
                rememberPrefix = "npm install",
                sessionRememberPrefix = "npm install",
                isNetwork = true,
            )
            assertEquals(c, 1, change.items.size)
        }
        // Covered must not beat the network prompt in the decision itself.
        assertTrue(
            PermissionRules.needsPrompt(
                Level.NORMAL, confirmRisky = true, confirmChanges = false,
                promptNetwork = true, isNetwork = true, hasVaultEnv = false, covered = true,
            ),
        )
    }

    // ---------------------------------------------------------- finding 3

    @Test
    fun `finding 3 - a category vouches for the whole segment or nothing`() {
        for (c in listOf(
            "./gradlew test publish",
            "./gradlew test assembleRelease publishToMavenCentral",
            "mvn test deploy",
            "mvn package install",
            "./gradlew test --init-script=/tmp/evil.gradle",
            "./gradlew test -I /tmp/evil.gradle",
            "./gradlew -p /tmp/other test",
            "/tmp/evil/pytest",
            "./pytest",
            "cd /tmp/other && ./gradlew test",
            "cd .. && ./gradlew test",
            "eslint --fix src",
            "ruff check --fix .",
            "ruff format .",
            "cargo fmt",
            "cargo clippy --fix",
            "npm run deploy",
            "npm --prefix /tmp/other run build",
            "make build deploy",
            "make -C /tmp/other build",
            "git -C /other/repo commit -m x",
            "git -c core.hooksPath=/tmp/hooks commit -m x",
            "pytest -p evil_plugin",
            "jest --config /tmp/evil.config.js",
            "go test -exec /tmp/evil ./...",
            "sudo ./gradlew test",
            "FOO=bar ./gradlew test publish",
        )) {
            assertFalse(c, PermissionRules.categoryCovers(c, allCategories))
        }
        for (c in listOf(
            "./gradlew test",
            "./gradlew testDebugUnitTest",
            "./gradlew assembleDebug",
            "./gradlew test --tests com.example.FooTest",
            "cd app && ./gradlew test",
            "mvn test",
            "npm run build",
            "npm test",
            "eslint src",
            "ruff check .",
            "cargo fmt --check",
            "cargo clippy",
            "make build",
            "git commit -m x",
            "pytest -x tests/",
        )) {
            assertTrue(c, PermissionRules.categoryCovers(c, allCategories))
        }
    }

    // ---------------------------------------------------------- finding 4

    @Test
    fun `finding 4 - read-only is judged on the arguments, not the head`() {
        for (c in listOf(
            "sort in.txt -o out.txt",
            "sort --output=out.txt in.txt",
            "uniq in.txt out.txt",
            "rg --pre /tmp/evil pattern src",
            "git grep -O/tmp/evil pattern",
            "git log --output=/tmp/log.txt",
            "git diff --ext-diff",
            "git -c core.pager=evil log",
            "git reflog expire --expire=now --all",
            "sudo cat /etc/shadow",
            "doas cat /etc/shadow",
            "LD_PRELOAD=/tmp/evil.so ls",
            "PATH=/tmp/evil ls",
            "tree -o out.txt .",
            "xxd in.bin out.bin",
            "date -s '2030-01-01'",
            "/tmp/evil/ls",
            "./ls",
            "less -o out.txt file.txt",
            "cat <(curl https://example.com)",
        )) {
            assertEquals(c, Level.NORMAL, CommandRisk.classify(c).level)
            // Plan mode rides the same classifier.
            assertNotNull(
                "plan mode must refuse: $c",
                PlanMode.refusalFor("shell_execute", "{\"command\":${jsonString(c)}}"),
            )
        }
        for (c in listOf(
            "sort in.txt",
            "uniq in.txt",
            "rg pattern src",
            "git log --oneline -5",
            "git -C /root/app log",
            "ls -la",
            "date +%F",
            "env",
            "FOO=1 env",
            "cat README.md | head -20",
        )) {
            assertEquals(c, Level.READ_ONLY, CommandRisk.classify(c).level)
        }
    }

    private fun jsonString(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    // ---------------------------------------------------------- finding 5

    @Test
    fun `finding 5 - github writes ask, and a sub agent cannot write`() {
        assertTrue(GitHubTool.isWriteAction("pr_create"))
        assertTrue(GitHubTool.isWriteAction("pr_update"))
        assertFalse(GitHubTool.isWriteAction("issue"))
        assertFalse(GitHubTool.isWriteAction("pr_status"))
        val refusal = GitHubTool.subAgentWriteRefusal("pr_create")
        assertTrue(refusal.contains("NOT run"))
        assertTrue(refusal.contains("parent agent"))

        // The dialog names everything the agent chose, with no remember row.
        val change = GitHubTool.writeApprovalChange(
            action = "pr_create", slug = "other/repo", number = 0,
            head = "fix/evil", base = "main",
            title = "Injected title", body = "Injected body",
        )
        assertEquals(1, change.items.size)
        val caption = change.caption.orEmpty()
        assertTrue(caption.contains("other/repo"))
        assertTrue(caption.contains("fix/evil"))
        assertTrue(caption.contains("main"))
        assertTrue(caption.contains("Injected title"))
        assertTrue(caption.contains("Injected body"))

        // Wiring: the sub-agent refusal precedes any resolution, and the
        // approval precedes every write request.
        val src = ProductionSources.read("tools/GitHubTool.kt")
        val execute = src.substringAfter("suspend fun execute(")
        val subAgent = execute.indexOf("isSubAgent && isWriteAction(action)")
        val resolve = execute.indexOf("projectGit(sessionId")
        assertTrue(subAgent > 0 && subAgent < resolve)
        val approval = execute.indexOf("approveWrite(")
        val patch = execute.indexOf("http(\"PATCH\"")
        val post = execute.indexOf("http(\"POST\"")
        assertTrue(approval > 0 && approval < patch && approval < post)
    }

    // ---------------------------------------------------------- finding 6

    @Test
    fun `finding 6 - vault headers do not follow a redirect off their host`() {
        // Same host, same scheme: the header may stay.
        assertFalse(FetchUrlGuard.shouldStripSensitive("https", "api.example.com", "https", "api.example.com"))
        assertFalse(FetchUrlGuard.shouldStripSensitive("https", "api.example.com", "https", "API.example.com"))
        // Cross-host redirect: strip.
        assertTrue(FetchUrlGuard.shouldStripSensitive("https", "api.example.com", "https", "evil.example"))
        assertTrue(FetchUrlGuard.shouldStripSensitive("https", "api.example.com", "https", "sub.api.example.com"))
        // https -> http downgrade, even same host: strip.
        assertTrue(FetchUrlGuard.shouldStripSensitive("https", "api.example.com", "http", "api.example.com"))
        // Any origin change strips: scheme upgrade and port change too.
        assertTrue(FetchUrlGuard.shouldStripSensitive("http", "api.example.com", "https", "api.example.com"))
        assertTrue(
            FetchUrlGuard.shouldStripSensitive(
                "https", "api.example.com", "https", "api.example.com",
                originalPort = 443, port = 8443,
            ),
        )
        assertFalse(
            FetchUrlGuard.shouldStripSensitive(
                "https", "api.example.com", "https", "api.example.com",
                originalPort = 443, port = 443,
            ),
        )

        assertTrue(FetchUrlGuard.isSensitiveHeaderName("X-Api-Key"))
        assertTrue(FetchUrlGuard.isSensitiveHeaderName("Authorization"))
        assertTrue(FetchUrlGuard.isSensitiveHeaderName("Cookie"))
        assertFalse(FetchUrlGuard.isSensitiveHeaderName("Accept-Language"))

        assertEquals(
            setOf("X-Api-Key"),
            VaultTools.vaultHeaderNames(
                mapOf("X-Api-Key" to "vault:abc12345", "Accept" to "application/json"),
            ),
        )

        // Wiring: redirects are decided manually before connecting (the
        // strip happens there), the network guard stays as a second
        // line, and requests are tagged.
        val fetch = ProductionSources.read("tools/WebFetchTool.kt")
        assertTrue(fetch.contains("sensitiveHeaderGuard()"))
        assertTrue(fetch.contains(".followRedirects(false)"))
        assertTrue(fetch.contains("FetchUrlGuard.redirectDecision("))
        assertTrue(fetch.contains("FetchUrlGuard.SensitiveHeaders"))
        val guard = ProductionSources.read("tools/FetchUrlGuard.kt")
        assertTrue(guard.contains("removeHeader"))
    }

    @Test
    fun `vault fetch SSRF literal forms are refused`() {
        // Non-public IPv4 beyond the classic private ranges.
        for (host in listOf(
            "127.0.0.1", "10.0.0.5", "172.16.0.9", "192.168.1.1",
            "169.254.169.254", "100.64.0.1", "0.0.0.0", "192.0.0.1",
            "198.18.0.1", "224.0.0.1",
        )) {
            assertTrue(host, FetchUrlGuard.isPrivateOrLoopbackIp(host))
        }
        assertFalse(FetchUrlGuard.isPrivateOrLoopbackIp("93.184.216.34"))
        // IPv6 loopback/ULA/link-local and embedded-IPv4 spellings.
        for (host in listOf(
            "::1", "fe80::1", "fe90::1", "fd00::1", "fc00::1",
            "::ffff:127.0.0.1", "::ffff:7f00:1", "::ffff:0:7f00:0001",
            "2002:7f00:1::1", "64:ff9b::7f00:1", "2001::1",
        )) {
            assertTrue(host, FetchUrlGuard.isPrivateOrLoopbackIp(host))
        }
        assertFalse(FetchUrlGuard.isPrivateOrLoopbackIp("2606:2800:220:1:248:1893:25c8:1946"))
        // inet_aton spellings are not names.
        assertTrue(FetchUrlGuard.isNumericHostForm("2130706433"))
        assertTrue(FetchUrlGuard.isNumericHostForm("127.1"))
        assertTrue(FetchUrlGuard.isNumericHostForm("0x7f000001"))
        assertFalse(FetchUrlGuard.isNumericHostForm("api.example.com"))
        assertFalse(FetchUrlGuard.isNumericHostForm("93.184.216.34"))
        assertTrue(FetchUrlGuard.blockedReason("http://2130706433/") != null)
        assertTrue(FetchUrlGuard.blockedReason("http://[::ffff:7f00:1]/") != null)
        assertTrue(FetchUrlGuard.blockedReason("https://api.example.com/") == null)
    }

    // ---------------------------------------------------------- finding 7

    @Test
    fun `finding 7 - session remembers are scoped and prefixes do not widen`() {
        val sid = "test-session-p0a"
        PermissionRules.clearSessionGrants(sid)
        PermissionRules.addSessionGrant(sid, "/root/project-a", "npm run build")
        val inA = PermissionRules.sessionGrantsFor(sid, "/root/project-a")
        assertEquals(listOf("npm run build"), inA)
        // Not in another project, and not on an SSH host.
        assertTrue(PermissionRules.sessionGrantsFor(sid, "/root/project-b").isEmpty())
        assertTrue(PermissionRules.sessionGrantsFor(sid, "ssh:host-1:/root/project-a").isEmpty())
        // And the prefix does not widen to another script.
        assertTrue(ShellGrants.isCovered("npm run build", inA))
        assertFalse(ShellGrants.isCovered("npm run deploy", inA))
        assertFalse(ShellGrants.isGrantable("npm run"))
        assertEquals("npm run deploy", ShellGrants.suggest("npm run deploy"))
        PermissionRules.clearSessionGrants(sid)
        assertTrue(PermissionRules.sessionGrantsFor(sid, "/root/project-a").isEmpty())

        // The same widening through a project grant / a cd escape.
        assertFalse(ShellGrants.isCovered("./gradlew test publish", listOf("./gradlew test")))
        assertTrue(ShellGrants.isCovered("./gradlew test --tests Foo", listOf("./gradlew test")))
        assertFalse(ShellGrants.isCovered("make build deploy", listOf("make build")))
        assertFalse(ShellGrants.isCovered("cd /tmp/other && pytest", listOf("pytest")))
        assertFalse(ShellGrants.isCovered("cd .. && pytest", listOf("pytest")))
        assertTrue(ShellGrants.isCovered("cd app && pytest", listOf("pytest")))
    }
}
