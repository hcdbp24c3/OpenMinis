package com.openminis.app.agent

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-coding-m13-redact] Every "secret" below is built at run time from
 * harmless pieces, so no credential-shaped literal sits in the repository.
 */
class SecretRedactorTest {

    private fun body(n: Int): String {
        val alphabet = "aB3dE5fG7hJ9kL2mN4pQ6rS8tU0vWxYz"
        val sb = StringBuilder()
        for (i in 0 until n) sb.append(alphabet[(i * 7 + 3) % alphabet.length])
        return sb.toString()
    }

    private fun upper(n: Int): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ234567"
        val sb = StringBuilder()
        for (i in 0 until n) sb.append(alphabet[(i * 5 + 1) % alphabet.length])
        return sb.toString()
    }

    private fun assertMasked(input: String, secret: String) {
        val result = SecretRedactor.redact(input)
        assertTrue("expected a mask in: " + result.text, result.count >= 1)
        assertFalse("the value must be gone", result.text.contains(secret))
        assertTrue(result.text.contains(SecretRedactor.MASK))
    }

    private fun assertUntouched(input: String) {
        val result = SecretRedactor.redact(input)
        assertEquals(input, result.text)
        assertEquals(0, result.count)
        assertTrue("apply returns the same object when nothing matched", SecretRedactor.apply(input) === input)
    }

    @Test
    fun `vendor shaped tokens are masked`() {
        val samples = listOf(
            "sk-" + body(40),
            "sk-proj-" + body(48),
            "ghp_" + body(36),
            "github_pat_" + body(40),
            "glpat-" + body(24),
            "AKIA" + upper(16),
            "AIza" + body(35),
            "xoxb-" + "1234567890-" + body(20),
            "hf_" + body(34),
            "npm_" + body(36),
        )
        for (secret in samples) {
            assertMasked("export X=1\nvalue is $secret here\n", secret)
        }
    }

    @Test
    fun `a json web token is masked`() {
        val jwt = "eyJ" + body(20) + ".eyJ" + body(40) + "." + body(43)
        assertMasked("cookie: session=$jwt; Path=/", jwt)
    }

    @Test
    fun `a private key block keeps its frame and loses its body`() {
        val inner = body(64) + "\n" + body(64) + "\n" + body(20) + "=="
        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\n$inner\n-----END OPENSSH PRIVATE KEY-----"
        val result = SecretRedactor.redact("before\n$pem\nafter")
        assertEquals(1, result.count)
        assertFalse(result.text.contains(body(64)))
        assertTrue(result.text.contains("-----BEGIN OPENSSH PRIVATE KEY-----\n[REDACTED]\n-----END OPENSSH PRIVATE KEY-----"))
        assertTrue(result.text.startsWith("before\n"))
        assertTrue(result.text.endsWith("\nafter"))
    }

    @Test
    fun `a private key cut off by truncation is masked to the end`() {
        val text = "ok\n-----BEGIN RSA PRIVATE KEY-----\n" + body(64) + "\n" + body(30)
        val result = SecretRedactor.redact(text)
        assertEquals(1, result.count)
        assertFalse(result.text.contains(body(30)))
        assertTrue(result.text.startsWith("ok\n-----BEGIN RSA PRIVATE KEY-----\n[REDACTED]"))
    }

    @Test
    fun `a public key and a certificate are left alone`() {
        assertUntouched("-----BEGIN PUBLIC KEY-----\n" + body(64) + "\n-----END PUBLIC KEY-----")
        assertUntouched("-----BEGIN CERTIFICATE-----\n" + body(64) + "\n-----END CERTIFICATE-----")
        assertUntouched("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI" + body(30) + " user@host")
    }

    @Test
    fun `only the password inside a url is masked`() {
        val pass = "p4ss" + body(8)
        val result = SecretRedactor.redact("origin https://deploy:$pass@git.example.com/a/b.git (fetch)")
        assertEquals(1, result.count)
        assertEquals("origin https://deploy:[REDACTED]@git.example.com/a/b.git (fetch)", result.text)
        assertUntouched("origin https://git.example.com/a/b.git (fetch)")
        assertUntouched("see http://localhost:8080/path and mailto:someone@example.com")
    }

    @Test
    fun `authorization headers are masked`() {
        val token = body(32)
        assertMasked("> Authorization: Bearer $token\n> Accept: */*", token)
        assertMasked("-H \"authorization: Basic $token\"", token)
        assertUntouched("> Accept: */*\n> User-Agent: curl/8.5.0")
    }

    @Test
    fun `credential named assignments are masked by name`() {
        val value = "v9" + body(18)
        assertMasked("OPENAI_API_KEY=$value", value)
        assertMasked("export DB_PASSWORD=\"$value\"", value)
        assertMasked("  \"client_secret\": \"$value\",", value)
        assertMasked("auth_token: $value", value)
        assertMasked("curl 'https://x.example/v1?api_key=$value&page=2'", value)
        val kept = SecretRedactor.redact("PATH=/usr/bin\nOPENAI_API_KEY=$value\nHOME=/root")
        assertTrue(kept.text.contains("PATH=/usr/bin\nOPENAI_API_KEY=[REDACTED]\nHOME=/root"))
    }

    @Test
    fun `source code that only mentions credentials is left alone`() {
        assertUntouched("val password = getPassword()")
        assertUntouched("token = os.environ[\"TOKEN\"]")
        assertUntouched("API_KEY=\$OTHER_KEY")
        assertUntouched("api_key: \${{ secrets.API_KEY }}")
        assertUntouched("password: String,")
        assertUntouched("private_key = /etc/ssl/private/server.key")
        assertUntouched("SECRET_KEY=changeme")
        assertUntouched("password=********")
        assertUntouched("token: your-token-here")
        assertUntouched("credentials = config.credentials")
        assertUntouched("secret: credentials.json")
        assertUntouched("max_tokens=4096 total_tokens: 12345678")
        assertUntouched("fun setPassword(password: CharSequence)")
        assertUntouched("if (token == null) return")
    }

    @Test
    fun `hashes ids and ordinary output are left alone`() {
        assertUntouched("commit 4f6efd5c70e7822d563240a0309de0d7039a1cd4")
        assertUntouched("sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08  file.tar")
        assertUntouched("id 01a2606f-5080-759b-be35-5c2505908e62")
        assertUntouched("BUILD SUCCESSFUL in 1m 23s\n48 actionable tasks: 12 executed, 36 up-to-date")
        assertUntouched("task-" + body(30))
        assertUntouched("risk-" + body(30) + " disk_" + body(30))
        assertUntouched("total 12\ndrwxr-xr-x 2 root root 4096 Dec 10 21:00 .\n-rw-r--r-- 1 root root 220 .env")
        assertUntouched("")
    }

    @Test
    fun `a long run of punctuation does not stall the scan`() {
        val line = "-".repeat(60_000) + "\n" + "_".repeat(60_000) + "\n" + ".".repeat(60_000)
        val started = System.nanoTime()
        assertUntouched(line)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $ms ms", ms < 5_000)
    }

    @Test
    fun `masking twice changes nothing more`() {
        val value = "v9" + body(18)
        val once = SecretRedactor.redact("MY_TOKEN=$value and sk-" + body(40)).text
        val twice = SecretRedactor.redact(once)
        assertEquals(once, twice.text)
        assertEquals(0, twice.count)
    }

    @Test
    fun `the note tells the model what happened`() {
        val value = "v9" + body(18)
        val out = SecretRedactor.apply("MY_TOKEN=$value")
        assertTrue(out.startsWith("MY_TOKEN=[REDACTED]\n["))
        assertTrue(out.contains("1 secret-looking value was replaced"))
        assertTrue(SecretRedactor.note(3).contains("3 secret-looking values were replaced"))
        assertFalse(out.contains(value))
    }

    @Test
    fun `oversized output is passed through rather than scanned`() {
        val big = "x".repeat(SecretRedactor.MAX_SCAN_CHARS + 1)
        assertTrue(SecretRedactor.apply(big) === big)
    }

    @Test
    fun `the shell tool result goes through the redactor`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val at = vm.indexOf("\"shell_execute\" -> executeShellCommand(argsJson, toolId, toolBlocks, assistantId, currentText)")
        assertTrue(at > 0)
        val window = vm.substring(at, minOf(vm.length, at + 1500))
        assertTrue(window.contains("com.openminis.app.agent.SecretRedactor.forToolOutput(context, it.output)"))
        assertTrue("the skill reload hook is still there", window.contains("skillRepository?.requestReload(\"shell_execute\")"))
    }
}
