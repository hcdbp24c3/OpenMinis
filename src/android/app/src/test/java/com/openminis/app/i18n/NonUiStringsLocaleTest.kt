package com.openminis.app.i18n

import com.openminis.app.ProductionSources
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-i18n-nonui] User-facing strings produced outside an Activity
 * (agent loop errors frozen into the transcript, notifications, toasts,
 * backup progress) must resolve in the APP language via
 * [LocaleWrap.forStrings], never through the raw application/service
 * context, which follows the DEVICE language. Field report 2027-01-02:
 * app set to English on a Vietnamese phone, the empty-response-after-tool
 * error still arrived in Vietnamese because ChatViewModel held the
 * unwrapped application context.
 *
 * This pin covers every file that leaked; a new raw call in one of them
 * fails here instead of on a user's phone.
 */
class NonUiStringsLocaleTest {

    private val fixedFiles = listOf(
        "ui/chat/ChatViewModel.kt",
        "ui/chat/ChatViewModelSlashExt.kt",
        "agent/jobs/AgentCallback.kt",
        "agent/jobs/HelperRunner.kt",
        "auth/OAuthCallbackServer.kt",
        "backup/BackupImporter.kt",
        "backup/BackupRunController.kt",
        "data/UpdateChecker.kt",
        "service/SessionActivityTracker.kt",
        "share/ShareCoordinator.kt",
        "speech/ReadAloudPlayer.kt",
        "ui/chat/voice/VoiceSendGate.kt",
        "ui/sessions/SessionListViewModel.kt",
        "ui/settings/backup/BackupViewModel.kt",
    )

    // Raw receivers that follow the device language. `strings()` /
    // `strings.getString` / `LocaleWrap.forStrings(...).getString` are the
    // wrapped forms and deliberately do not match.
    private val rawCall = Regex(
        """\b(context|appContext|app|ctx)\??\.getString\(\s*(com\.openminis\.app\.)?R\.string""",
    )

    @Test
    fun `non-UI user strings resolve through LocaleWrap, not the raw context`() {
        for (rel in fixedFiles) {
            val src = ProductionSources.read(rel)
            assertTrue("$rel must use LocaleWrap.forStrings", src.contains("LocaleWrap.forStrings") || src.contains("strings()"))
            val leaks = rawCall.findAll(src).map { it.value }.toList()
            assertTrue("$rel still resolves strings via a raw context: $leaks", leaks.isEmpty())
        }
    }

    @Test
    fun `empty-response error resolves through the wrapped strings context`() {
        val src = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(src.contains("strings().getString(R.string.error_empty_response_after_tool)"))
    }
}
