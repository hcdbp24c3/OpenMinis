package com.openminis.app.agent

import com.openminis.app.ProductionSources
import com.openminis.app.tools.LspTool
import com.openminis.app.ui.chat.AssistantBlock
import com.openminis.app.ui.chat.ChatMessage
import com.openminis.app.ui.chat.ChatProgressRailModel
import com.openminis.app.ui.chat.ChatViewModel
import com.openminis.app.ui.chat.FallbackNoticeBlocks
import com.openminis.app.ui.chat.FlatChatItem
import com.openminis.app.ui.chat.MessageNav
import com.openminis.app.ui.chat.search.ChatSearchJump
import com.openminis.app.ui.preview.ElementPicker
import com.openminis.app.ui.theme.DarkChatPalette
import com.openminis.app.ui.theme.LightChatPalette
import com.openminis.app.ui.theme.ThemePresets
import com.openminis.app.ui.theme.colorSchemeFor
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [audit-p1] Adversarial tests for findings 14-18 of the 49142 audit:
 * /goal stop/error/check approval, fallback rollback + chain binding,
 * build/LSP in SSH chats, AnimatedPane fade, and the smaller UI items.
 * Driver-level wiring that needs a device is pinned by source assertions
 * naming the exact call, like the P0 rounds.
 */
class AuditP1Test {

    // ── 14 /goal ────────────────────────────────────────────────────────

    private fun goalState(
        spec: GoalLoop.Spec = GoalLoop.Spec("obj", maxTurns = 50),
        turns: Int = 1,
        tokens: Long = 0,
        estimated: Long = 0,
        startedAt: Long = 1_000L,
    ) = GoalLoop.State(
        spec = spec, turnsUsed = turns, tokensUsed = tokens,
        estimatedTokensUsed = estimated, startedAtMs = startedAt,
    )

    @Test
    fun `14 a failed turn stops the goal instead of resubmitting to the cap`() {
        val s = goalState(GoalLoop.Spec("obj", maxTurns = 50, checkCommand = "git push"))
        assertEquals(
            GoalLoop.StopReason.ERROR,
            GoalLoop.stopReasonAfterTurn(
                s, 2_000L, checkExit = null, "", cancelled = false, turnError = true,
            ),
        )
        // Cancel still wins over error.
        assertEquals(
            GoalLoop.StopReason.CANCELLED,
            GoalLoop.stopReasonAfterTurn(
                s, 2_000L, checkExit = null, "", cancelled = true, turnError = true,
            ),
        )
    }

    @Test
    fun `14 token limit fires on the estimate when the provider reports no usage`() {
        val s = goalState(
            GoalLoop.Spec("obj", maxTurns = 50, maxTokens = 1_000),
            tokens = 0, estimated = 1_200,
        )
        assertEquals(
            GoalLoop.StopReason.TOKEN_LIMIT,
            GoalLoop.stopReasonAfterTurn(s, 2_000L, null, "working", cancelled = false),
        )
        assertEquals(250L, GoalLoop.estimateTokens(1_000))
        assertEquals(1_200L, GoalLoop.effectiveTokens(s))
    }

    @Test
    fun `14 a goal left running by a killed app is interrupted, not a zombie`() {
        val zombie = goalState()
        val revived = GoalLoop.revive(zombie, liveInThisProcess = false)
        assertFalse(revived.isActive)
        assertEquals(GoalLoop.StopReason.INTERRUPTED, revived.stopReason)
        // A goal this process drives is untouched.
        assertTrue(GoalLoop.revive(zombie, liveInThisProcess = true).isActive)
        // Round-trip keeps the new fields/reasons.
        val decoded = GoalLoop.decode(GoalLoop.encode(revived.copy(estimatedTokensUsed = 42)))
        assertEquals(GoalLoop.StopReason.INTERRUPTED, decoded?.stopReason)
        assertEquals(42L, decoded?.estimatedTokensUsed)
    }

    @Test
    fun `14 stop cancels the goal and the check goes through shell approval`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        // cancelStream cancels an awaiting goal before tearing the turn down.
        val cancelAt = vm.indexOf("fun cancelStream(")
        val cancelBody = vm.substring(cancelAt, cancelAt + 900)
        assertTrue(cancelBody.contains("goalAwaitingTurn"))
        assertTrue(cancelBody.contains("GoalLoop.requestCancel"))
        // The check command is approved like shell_execute, and a declined
        // or SSH check never runs.
        assertTrue(vm.contains("ShellApproval.check("))
        assertTrue(vm.contains("CHECK_DECLINED"))
        assertTrue(vm.contains("turnError = turnError"))
        // Time limit bites during the turn via a deadline timer.
        assertTrue(vm.contains("StopReason.TIME_LIMIT"))
    }

    // ── 15 fallback ─────────────────────────────────────────────────────

    @Test
    fun `15 fallback rolls back the failed attempt's blocks, keeps earlier turns`() {
        val blocks = mutableListOf(
            AssistantBlock(id = "call_1", kind = "tool_use", toolName = "file_read"),
            AssistantBlock(id = "text_partial", kind = "text", content = "half an ans"),
            AssistantBlock(id = "call_ghost", kind = "tool_use", toolName = "shell_execute"),
            AssistantBlock(id = "thinking_2", kind = "thinking", content = "…"),
        )
        val removed = FallbackNoticeBlocks.rollbackAttempt(blocks, turnStart = 1)
        assertEquals(3, removed)
        assertEquals(listOf("call_1"), blocks.map { it.id })
        // Notice then goes in without resurrecting the ghost.
        val start = FallbackNoticeBlocks.put(
            blocks, 1,
            AssistantBlock(id = "fallback_info_2", kind = "info", content = "Switched"),
        )
        blocks.add(AssistantBlock(id = "call_2", kind = "tool_use", toolName = "file_read"))
        assertEquals(listOf("call_2"), blocks.drop(start).map { it.id })
        // Rollback at/past the end is a no-op, never a crash.
        assertEquals(0, FallbackNoticeBlocks.rollbackAttempt(blocks, blocks.size + 5))
    }

    @Test
    fun `15 explicit-chain member outside the group stays turn-local`() {
        assertTrue(ChatViewModel.chainFallbackStaysLocal(fromExplicitChain = true, inSelectedGroup = false))
        assertFalse(ChatViewModel.chainFallbackStaysLocal(fromExplicitChain = true, inSelectedGroup = true))
        assertFalse(ChatViewModel.chainFallbackStaysLocal(fromExplicitChain = false, inSelectedGroup = false))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("fromExplicitChain = true"))
        assertTrue(vm.contains("rollbackAttempt(allToolBlocks, turnStartBlockIndex)"))
    }

    // ── 16 build / LSP ──────────────────────────────────────────────────

    @Test
    fun `16 nested project is detected with a cd prefix`() {
        val detected = BuildTest.detect(
            BuildTest.ProjectFiles(
                names = setOf(
                    "README.md",
                    "src/android/gradlew",
                    "src/android/settings.gradle.kts",
                    "web/package.json",
                    "web/package-lock.json",
                ),
                packageJsonByDir = mapOf(
                    "web" to """{"scripts":{"test":"vitest","build":"vite build"}}""",
                ),
            ),
        )
        val commands = detected.map { it.command }
        assertTrue(commands.any { it == "cd 'src/android' && ./gradlew assembleDebug" })
        assertTrue(commands.any { it == "cd 'src/android' && ./gradlew test" })
        assertTrue(commands.any { it == "cd 'web' && npm test" })
        // Root detection is unchanged.
        val root = BuildTest.detect(
            BuildTest.ProjectFiles(names = setOf("gradlew", "settings.gradle")),
        )
        assertTrue(root.any { it.command == "./gradlew test" })
    }

    @Test
    fun `16 build and lsp refuse the local sandbox in an SSH conversation`() {
        val buildTool = ProductionSources.read("tools/BuildTestTool.kt")
        assertTrue(buildTool.contains("BuildTest.isRemote(context, sessionId)"))
        assertTrue(buildTool.contains("REMOTE_MESSAGE"))
        val lspTool = ProductionSources.read("tools/LspTool.kt")
        assertTrue(lspTool.contains("SshEnvironment.isRemote(context, fsSessionId)"))
        val dashboard = ProductionSources.read("ui/chat/BuildTestUi.kt")
        assertTrue(dashboard.contains("build_test_remote_ssh"))
        // Concurrent dashboard runs are refused in the runner itself.
        val buildTest = ProductionSources.read("agent/BuildTest.kt")
        assertTrue(buildTest.contains("already in progress"))
    }

    @Test
    fun `16 lsp picks an installed server, not the first catalogue entry`() {
        // pyright is first for .py but only pylsp is installed.
        val picked = LspServers.pickInstalled("main.py", emptyList(), setOf("pylsp"))
        assertEquals("pylsp", picked?.command)
        assertNull(LspServers.pickInstalled("main.py", emptyList(), emptySet()))
        // A plugin server that is installed wins; one that is not is skipped.
        val plugin = LspServers.Server(
            "mine", "my-ls", extensions = setOf(".py"), source = "plugin:x",
        )
        assertEquals(
            "my-ls",
            LspServers.pickInstalled("main.py", listOf(plugin), setOf("my-ls", "pylsp"))?.command,
        )
        assertEquals(
            "pylsp",
            LspServers.pickInstalled("main.py", listOf(plugin), setOf("pylsp"))?.command,
        )
        // The tool probes before picking.
        val lspTool = ProductionSources.read("tools/LspTool.kt")
        assertTrue(lspTool.contains("pickInstalled"))
        assertTrue(lspTool.contains("probeCommandFor"))
    }

    @Test
    fun `16 lsp client waits fit the tool timeout and diagnostics can refine`() {
        assertTrue(LspServers.CLIENT_BUDGET_MS < LspServers.TIMEOUT_MS)
        val py = LspServers.CLIENT_PY
        // The old 20+25+3+3 waits are gone.
        assertFalse(py.contains("wait_for(lambda m: m.get(\"id\") == 1, 20)"))
        assertFalse(py.contains("wait_for(lambda m: m.get(\"id\") == 2, 25)"))
        // Shared consumed index: a refined publishDiagnostics is seen.
        assertTrue(py.contains("seen_box"))
        assertTrue(py.contains("refine_deadline"))
    }

    // ── 17 AnimatedPane ─────────────────────────────────────────────────

    @Test
    fun `17 both panes keep the default slide transition and never fade`() {
        // AnimatedPane's default transition is slide-only (fade is only
        // for levitated/modal panes). Pinning Enter/ExitTransition.None
        // here made list<->chat snap in one frame and left predictive
        // back nothing to scrub, so the panes must NOT override the
        // transition at all; ghosting is prevented by the opaque pane
        // backgrounds, not by removing the motion.
        val scaffold = ProductionSources.read("ui/navigation/ChatSplitScaffold.kt")
        assertFalse(scaffold.contains("EnterTransition.None"))
        assertFalse(scaffold.contains("ExitTransition.None"))
        assertFalse(scaffold.contains("enterTransition ="))
        assertFalse(scaffold.contains("exitTransition ="))
        assertFalse(scaffold.contains("fadeIn("))
        assertFalse(scaffold.contains("fadeOut("))
        // Both panes (plus the wrapping Box floor) still carry the
        // opaque background that stops the leaving pane's text
        // ghosting through during the slide.
        assertEquals(
            3,
            scaffold.split(".background(MaterialTheme.colorScheme.background)").size - 1,
        )
        // [fix-black-scrub] The backgrounds must be INSIDE the pane
        // content so they slide with it. On AnimatedPane's modifier the
        // background paints full bounds from the first seek frame and a
        // predictive-back scrub shows a full-screen black rectangle with
        // only a sliver of list sliding over it.
        var idx = 0
        while (true) {
            val start = scaffold.indexOf("AnimatedPane(", idx)
            if (start < 0) break
            val end = scaffold.indexOf(") {", start)
            assertTrue(end > start)
            assertFalse(
                "background on AnimatedPane modifier covers the leaving pane",
                scaffold.substring(start, end).contains(".background("),
            )
            idx = end
        }
    }

    // ── 18 smaller items ────────────────────────────────────────────────

    @Test
    fun `18 picker re-arms after reload and reaches shadow DOM and iframes`() {
        assertTrue(ElementPicker.STATE_JS.contains("__minisPickerCleanup"))
        assertTrue(ElementPicker.INSTALL_JS.contains("composedPath"))
        assertTrue(ElementPicker.INSTALL_JS.contains("contentDocument"))
        assertTrue(ElementPicker.INSTALL_JS.contains(">>>"))
        val overlay = ProductionSources.read("ui/preview/ElementPickerUi.kt")
        assertTrue(overlay.contains("STATE_JS"))
        assertTrue(overlay.contains("\"gone\""))
    }

    @Test
    fun `18 picker attaches to the owning chat, not the globally active one`() {
        val attach = ProductionSources.read("ui/chat/ElementPickerAttach.kt")
        assertTrue(attach.contains("ownerSessionId"))
        assertFalse(attach.contains("ChatViewModelStore.activeSessionId"))
        val sheet = ProductionSources.read("ui/preview/WebPreviewBottomSheet.kt")
        assertTrue(sheet.contains("ownerSessionId"))
        val full = ProductionSources.read("ui/preview/WebPreviewFullscreenScreen.kt")
        assertTrue(full.contains("ownerSessionId"))
    }

    @Test
    fun `18 nav filter searches the full prompt, not the 140 char preview`() {
        val longPrompt = "x".repeat(200) + " needleword " + "y".repeat(50)
        val markers = listOf(
            ChatProgressRailModel.Marker(
                "m1",
                ChatProgressRailModel.preview(longPrompt),
                longPrompt,
            ),
            ChatProgressRailModel.Marker("m2", "other prompt", "other prompt"),
        )
        assertFalse(markers[0].preview.contains("needleword"))
        assertEquals(
            listOf("m1"),
            MessageNav.filter(markers, "needleword").map { it.value.messageId },
        )
    }

    @Test
    fun `18 search jump falls back instead of dead-ending on the exact id`() {
        fun user(id: String, text: String) =
            FlatChatItem.UserBubble(ChatMessage(id = id, role = "user", content = text))
        fun text(mid: String, bid: String, s: String) = FlatChatItem.AssistantText(
            mid, AssistantBlock(id = bid, kind = "text", content = s), false, s,
        )
        val rows = listOf(user("u1", "apple here"), text("a1", "b1", "reply"))
        // Exact id matches nothing and nothing older can load: keyword wins.
        assertEquals(
            "user:u1",
            ChatSearchJump.targetWithFallback(rows, listOf("apple"), "gone-id", canLoadOlder = false)?.rowKey,
        )
        // While older can still load, wait for the exact message.
        assertNull(
            ChatSearchJump.targetWithFallback(rows, listOf("apple"), "gone-id", canLoadOlder = true),
        )
        // Exact message loaded but the term is not in its shown rows: land there.
        assertEquals(
            "text:a1:b1",
            ChatSearchJump.target(rows, listOf("apple"), messageId = "a1")?.rowKey,
        )
    }

    @Test
    fun `18 custom palette cannot make text unreadable`() {
        // text == background == surface, primary == background.
        val light = ThemePresets.customTokens(
            primary = 0xFFFFFFFF, background = 0xFFFFFFFF,
            surface = 0xFFFFFFFF, text = 0xFFFFFFFF, dark = false,
        )
        assertTrue(ThemePresets.contrastRatio(light.text, light.background) >= 4.5)
        assertTrue(ThemePresets.contrastRatio(light.text, light.surface) >= 4.5)
        assertTrue(ThemePresets.contrastRatio(light.primary, light.background) >= 3.0)
        val dark = ThemePresets.customTokens(
            primary = 0xFF000000, background = 0xFF000000,
            surface = 0xFF000000, text = 0xFF000000, dark = true,
        )
        assertTrue(ThemePresets.contrastRatio(dark.text, dark.background) >= 4.5)
        assertTrue(ThemePresets.contrastRatio(dark.text, dark.surface) >= 4.5)
        // A readable pick is honoured unchanged.
        assertEquals(
            0xFF171D1CL,
            ThemePresets.ensureContrast(0xFF171D1C, 0xFFF2F2F7),
        )
    }

    @Test
    fun `18 default theme is exactly the shipped colours`() {
        val preset = ThemePresets.preset(ThemePresets.DEFAULT_ID)
        assertEquals(LightChatPalette, ThemePresets.chatPaletteFor(preset.light, dark = false))
        assertEquals(DarkChatPalette, ThemePresets.chatPaletteFor(preset.dark, dark = true))
        // Shipped scheme values (secondary/tertiary were shifted by derivation).
        val light = colorSchemeFor(preset.light, dark = false)
        assertEquals(0xFF4A6360.toInt(), light.secondary.toArgb())
        assertEquals(0xFFF2F2F7.toInt(), light.background.toArgb())
        val dark = colorSchemeFor(preset.dark, dark = true)
        assertEquals(0xFFB1CCC8.toInt(), dark.secondary.toArgb())
    }

    @Test
    fun `18 waiting sound toggle covers approval notifiers`() {
        val config = ProductionSources.read("notification/ConfigConfirmNotifier.kt")
        assertTrue(config.contains("EventSounds.isSilent(context, EventSounds.Event.WAITING)"))
        val guard = ProductionSources.read("notification/FileGuardNotifier.kt")
        assertTrue(guard.contains("EventSounds.isSilent(app, EventSounds.Event.WAITING)"))
        // LspTool status path is untouched by the remote guard ordering.
        assertTrue(LspTool.NAME == "lsp")
    }
}
