package com.openminis.app.notification

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Channel wording follows the app language. A channel's name and
 * description are frozen by the system at creation, and every notifier
 * used to guard-return when its channel existed, so vi → en left the
 * channel list in Vietnamese on every API level; two channels had
 * hard-coded English names on top. [NotificationChannels] is the one
 * registry that re-words existing channels, and these scans keep it
 * complete: a new channel without a spec, a hard-coded channel name,
 * or a guard-return creeping back fails here.
 */
class NotificationChannelsTest {

    @Test
    fun `refresh only when the held wording differs from the resolved wording`() {
        assertFalse(NotificationChannels.needsRefresh("Task Completion", "Desc", "Task Completion", "Desc"))
        assertFalse(NotificationChannels.needsRefresh("Backups", null, "Backups", null))
        // The reported bug: created in Vietnamese, app now in English.
        assertTrue(NotificationChannels.needsRefresh("Hoàn tất tác vụ", "Mô tả", "Task Completion", "Desc"))
        assertTrue(NotificationChannels.needsRefresh("Task Completion", "Mô tả", "Task Completion", "Desc"))
        // A description added after the channel was created is picked up.
        assertTrue(NotificationChannels.needsRefresh("Agent Notifications", null, "Agent Notifications", "Desc"))
        assertTrue(NotificationChannels.needsRefresh(null, null, "Backups", null))
    }

    private fun registrySource(): String =
        ProductionSources.read("notification/NotificationChannels.kt")

    @Test
    fun `every channel id in main sources has exactly one registry spec`() {
        val specIds = Regex("""id = "([^"]+)"""").findAll(registrySource())
            .map { it.groupValues[1] }.toList()
        assertEquals("duplicate spec ids", specIds.size, specIds.toSet().size)

        val declared = mutableSetOf<String>()
        for (file in ProductionSources.allKotlinFiles()) {
            for (m in Regex("""(\w*CHANNEL_ID) = "([^"]+)"""").findAll(file.readText())) {
                // The one deliberate exception: a channel that is only
                // ever deleted (ScheduledTaskManager), never posted on.
                if (m.groupValues[1] == "OBSOLETE_CHANNEL_ID") continue
                declared += m.groupValues[2]
            }
        }
        assertEquals(declared, specIds.toSet())
        assertEquals(11, specIds.size)
    }

    @Test
    fun `no hard-coded channel names and no guard-return channel creation`() {
        for (file in ProductionSources.allKotlinFiles()) {
            val text = file.readText()
            assertFalse(
                "${file.name}: hard-coded CHANNEL_NAME literal",
                Regex("""CHANNEL_NAME = """").containsMatchIn(text),
            )
            assertFalse(
                "${file.name}: guard-return freezes channel wording in the first language",
                Regex("""getNotificationChannel\([^)]*\) != null\) return""").containsMatchIn(text),
            )
            if (file.name != "NotificationChannels.kt") {
                assertFalse(
                    "${file.name}: channels are created only through the registry",
                    Regex("""(?<!\w)NotificationChannel\(""").containsMatchIn(text),
                )
            }
        }
    }

    private fun resDir(): File {
        for (candidate in listOf("src/main/res", "app/src/main/res", "src/android/app/src/main/res")) {
            val dir = File(candidate)
            if (dir.isDirectory) return dir
        }
        error("res dir not found from ${File("").absolutePath}")
    }

    private fun stringKeys(dir: String): Set<String> =
        File(resDir(), dir).listFiles { f -> f.name.startsWith("strings") && f.name.endsWith(".xml") }!!
            .flatMap { f ->
                Regex("""<string\s+name="([^"]+)"""").findAll(f.readText()).map { it.groupValues[1] }
            }
            .toSet()

    @Test
    fun `every registry name and description key exists in English and Vietnamese`() {
        val keys = Regex("""(?:nameRes|descRes) = R\.string\.(\w+)""")
            .findAll(registrySource()).map { it.groupValues[1] }.toSet()
        // Plus the alarm notification's own title/default label, which
        // used to be hard-coded English in AlarmReceiver.
        val all = keys + setOf("notif_alarm_title", "notif_alarm_default_label")
        val en = stringKeys("values")
        val vi = stringKeys("values-vi")
        for (key in all) {
            assertTrue("$key missing from values", key in en)
            assertTrue("$key missing from values-vi", key in vi)
        }
    }

    @Test
    fun `notification strings resolve through forStrings at post time`() {
        // Services, receivers and notifiers hold unwrapped contexts;
        // each post site wraps at use time instead of caching one.
        val sites = listOf(
            "notification/BackgroundTaskNotifier.kt",
            "notification/ConfigConfirmNotifier.kt",
            "notification/FileGuardNotifier.kt",
            "notification/UserAskNotifier.kt",
            "accessibility/KeepOnlineNotifier.kt",
            "service/AgentForegroundService.kt",
            "service/BackupForegroundService.kt",
            "service/OAuthWaitService.kt",
            "service/ToolOverlayController.kt",
            "offload/AlarmReceiver.kt",
            "offload/ScheduledNotificationReceiver.kt",
            "sandbox/offload/NotificationOffloadHandler.kt",
            "widget/WidgetUpdater.kt",
        )
        for (site in sites) {
            assertTrue(site, ProductionSources.read(site).contains("LocaleWrap.forStrings"))
        }
    }

    @Test
    fun `language writes go through the one controller`() {
        assertTrue(
            ProductionSources.read("ui/settings/AppearanceScreen.kt")
                .contains("LanguageController.set(context, lang.code)"),
        )
        assertTrue(
            ProductionSources.read("config/ConfigBuiltins.kt")
                .contains("LanguageController.set(context, code)"),
        )
        val main = ProductionSources.read("MainActivity.kt")
        assertTrue(main.contains("LanguageController.reconcile(this)"))
        // The old force-the-preference-back write must not return: a
        // pick made in Android Settings wins (see LanguageController).
        assertFalse(main.contains("applicationLocales ="))
        assertFalse(
            ProductionSources.read("ui/settings/AppearanceScreen.kt")
                .contains("applicationLocales ="),
        )
    }
}
