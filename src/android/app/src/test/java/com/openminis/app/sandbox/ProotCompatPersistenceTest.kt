package com.openminis.app.sandbox

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * [FIX-261031-12] proot_compat.xml records a decision about THIS device's
 * kernel: it is written synchronously and never leaves the device in a system
 * backup or a device transfer.
 */
class ProotCompatPersistenceTest {

    private val xmlDir get() = File(ProductionSources.mainRoot(), "../../../../res/xml")

    /** `path` of every sharedpref `<exclude>` under [section] (the root element, or a child of it). */
    private fun excludedPrefs(file: String, section: String?): List<String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(xmlDir, file))
        val scope = if (section == null) doc.documentElement
        else doc.documentElement.getElementsByTagName(section).item(0) as org.w3c.dom.Element
        val nodes = scope.getElementsByTagName("exclude")
        return (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
            .filter { it.getAttribute("domain") == "sharedpref" }
            .map { it.getAttribute("path") }
    }

    @Test
    fun `proot_compat_xml is excluded from full backup, cloud backup and device transfer`() {
        assertTrue(excludedPrefs("backup_rules.xml", null).contains("proot_compat.xml"))
        assertTrue(excludedPrefs("data_extraction_rules.xml", "cloud-backup").contains("proot_compat.xml"))
        assertTrue(excludedPrefs("data_extraction_rules.xml", "device-transfer").contains("proot_compat.xml"))
    }

    @Test
    fun `a11y_recovery_xml stays on the device it describes`() {
        assertTrue(excludedPrefs("backup_rules.xml", null).contains("a11y_recovery.xml"))
        assertTrue(excludedPrefs("data_extraction_rules.xml", "cloud-backup").contains("a11y_recovery.xml"))
        assertTrue(excludedPrefs("data_extraction_rules.xml", "device-transfer").contains("a11y_recovery.xml"))
    }

    @Test
    fun `the exclusions are only additions - no include rule turns the files into allow-lists`() {
        for (f in listOf("backup_rules.xml", "data_extraction_rules.xml")) {
            assertFalse("$f has no <include>", File(xmlDir, f).readText().contains("<include"))
        }
        // The secrets excluded before are all still there (14 per section),
        // plus this file, a11y_recovery.xml and recent_models.xml
        // ([FEAT-261125-40], the picker's local recent models) — 17 upstream —
        // plus the fork's git_vault_secrets.xml and ssh_hosts_secrets.xml with
        // their plain fallbacks (4 more per section, unioned in the v1.16 sync),
        // plus the secure vault stores ([T-secure-vault], 3 more per section),
        // plus the SSH metadata stores (audit 49171 S-T11: ssh_hosts,
        // ssh_known_hosts, ssh_jobs, ssh_env — 4 more per section).
        assertEquals(28, excludedPrefs("backup_rules.xml", null).size)
        assertEquals(28, excludedPrefs("data_extraction_rules.xml", "cloud-backup").size)
        assertEquals(28, excludedPrefs("data_extraction_rules.xml", "device-transfer").size)
        for (name in listOf("ssh_hosts.xml", "ssh_known_hosts.xml", "ssh_jobs.xml", "ssh_env.xml")) {
            assertTrue(excludedPrefs("backup_rules.xml", null).contains(name))
            assertTrue(excludedPrefs("data_extraction_rules.xml", "cloud-backup").contains(name))
            assertTrue(excludedPrefs("data_extraction_rules.xml", "device-transfer").contains(name))
        }
    }

    @Test
    fun `the prefs file name matches and the state is committed, not applied`() {
        val src = ProductionSources.read("sandbox/ProotCompatMode.kt")
        assertTrue(src.contains("private const val PREFS = \"proot_compat\""))
        val update = src.substring(src.indexOf("private fun update(next: State): State"))
        val body = update.substring(0, update.indexOf("\n    }\n"))
        assertTrue(body.contains(".commit()"))
        assertFalse(body.contains(".apply()"))
        assertTrue(body.contains(".putInt(KEY_INEFFECTIVE_COUNT, next.ineffectiveCount)"))
    }
}
