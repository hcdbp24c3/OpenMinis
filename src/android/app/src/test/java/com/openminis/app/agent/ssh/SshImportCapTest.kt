package com.openminis.app.agent.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [S-N5/S-N6] Import caps, duplicate counting and the kept-jump warning. */
class SshImportCapTest {

    private fun host(id: String, name: String, jump: String = "") = SshHostProfile(
        id = id, name = name, host = "$name.example.com", port = 22, user = "deploy",
        auth = SshHostProfile.AUTH_PASSWORD, vaultKeyId = "", jumpHostId = jump,
    )

    @Test
    fun `paste over the size cap is refused with a clear error`() {
        assertNull(SshConfigImport.importSizeError("Host a\n  User deploy\n"))
        assertNull(SshConfigImport.importSizeError("x".repeat(SshConfigImport.MAX_IMPORT_CHARS)))
        val error = SshConfigImport.importSizeError("x".repeat(SshConfigImport.MAX_IMPORT_CHARS + 1))
        assertNotNull(error)
        assertTrue(error!!.contains("256 KB"))
    }

    @Test
    fun `ssh config entries are capped with a warning`() {
        val text = buildString {
            for (i in 1..(SshConfigImport.MAX_IMPORT_ENTRIES + 5)) {
                append("Host h$i\n  HostName h$i.example.com\n  User deploy\n")
            }
        }
        val parsed = SshConfigImport.parseSshConfigDetailed(text)
        assertEquals(SshConfigImport.MAX_IMPORT_ENTRIES, parsed.entries.size)
        assertTrue(parsed.warnings.any { it.contains("only the first") })
    }

    @Test
    fun `export json entries are capped with a warning`() {
        val hosts = (1..(SshConfigImport.MAX_IMPORT_ENTRIES + 3)).map {
            """{"name":"h$it","host":"h$it.example.com","port":22,"user":"deploy"}"""
        }
        val parsed = SshConfigImport.parseExportJsonDetailed(
            """{"format":"openminis-ssh-hosts","version":1,"hosts":[${hosts.joinToString(",")}]}""",
        )!!
        assertEquals(SshConfigImport.MAX_IMPORT_ENTRIES, parsed.entries.size)
        assertTrue(parsed.warnings.any { it.contains("only the first") })
    }

    @Test
    fun `preview lines cap with an exact remainder`() {
        val lines = (1..25).map { "line $it" }
        val (shown, more) = SshConfigImport.previewLines(lines)
        assertEquals(SshConfigImport.MAX_PREVIEW_LINES, shown.size)
        assertEquals(5, more)
        assertEquals(lines.take(3) to 0, SshConfigImport.previewLines(lines.take(3)))
    }

    @Test
    fun `a duplicated new host is created once and warned about`() {
        var n = 0
        val entry = SshConfigImport.Entry(
            name = "box", host = "box.example.com", user = "deploy",
        )
        val plan = SshConfigImport.planImport(
            existing = emptyList(),
            entries = listOf(entry, entry.copy(host = "other.example.com")),
            vaultKeyIds = emptySet(),
            newId = { "id-" + (++n) },
        )
        assertEquals(1, plan.created)
        assertEquals(0, plan.updated)
        assertEquals(1, plan.saves.size)
        assertEquals("box.example.com", plan.saves[0].host)
        assertTrue(plan.warnings.any { it.contains("appears more than once") })
    }

    @Test
    fun `import without proxyjump warns that the saved jump is kept`() {
        val bastion = host("id-bastion", "bastion")
        val target = host("id-target", "target", jump = "id-bastion")
        val parsed = SshConfigImport.parseSshConfigDetailed(
            "Host target\n  HostName target.example.com\n  User deploy\n",
        )
        val plan = SshConfigImport.planImport(
            existing = listOf(bastion, target),
            entries = parsed.entries,
            vaultKeyIds = emptySet(),
            newId = { "id-new" },
            parseWarnings = parsed.warnings,
        )
        assertEquals(1, plan.updated)
        assertEquals("id-bastion", plan.saves.single().jumpHostId)
        assertTrue(
            plan.warnings.any {
                it.contains("does not mention ProxyJump") && it.contains("bastion")
            },
        )
        // Saying ProxyJump none removes it and needs no such warning.
        val cleared = SshConfigImport.parseSshConfigDetailed(
            "Host target\n  HostName target.example.com\n  User deploy\n  ProxyJump none\n",
        )
        val clearedPlan = SshConfigImport.planImport(
            existing = listOf(bastion, target),
            entries = cleared.entries,
            vaultKeyIds = emptySet(),
            newId = { "id-new" },
        )
        assertEquals("", clearedPlan.saves.single().jumpHostId)
        assertTrue(clearedPlan.warnings.none { it.contains("does not mention ProxyJump") })
    }
}
