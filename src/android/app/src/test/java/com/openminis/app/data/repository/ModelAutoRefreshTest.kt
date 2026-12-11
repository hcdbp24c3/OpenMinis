package com.openminis.app.data.repository

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [fork: model-refresh-m18] The model lists are fetched every time the app is
 * opened, and the chat's model list has a Refresh button.
 *
 * The fetch itself needs a live provider. What is checked here is the part
 * that decides: the interval gate, the rule that a failed fetch never replaces
 * a list, the line the model list shows, and the wiring that consults them.
 */
class ModelAutoRefreshTest {

    private val minute = 60_000L
    private val t0 = 1_800_000_000_000L

    // ── the interval gate ────────────────────────────────────────────────

    @Test
    fun `a first run with no stamp is not skipped`() {
        assertFalse(ModelAutoRefresh.shouldSkip(0L, t0))
        assertFalse(ModelAutoRefresh.shouldSkip(-1L, t0))
    }

    @Test
    fun `reopening within the minimum interval is skipped`() {
        assertTrue(ModelAutoRefresh.shouldSkip(t0, t0))
        assertTrue(ModelAutoRefresh.shouldSkip(t0, t0 + 1))
        assertTrue(ModelAutoRefresh.shouldSkip(t0, t0 + 4 * minute))
        assertTrue(ModelAutoRefresh.shouldSkip(t0, t0 + ModelAutoRefresh.MIN_INTERVAL_MS - 1))
    }

    @Test
    fun `the gate opens exactly at the minimum interval`() {
        assertFalse(ModelAutoRefresh.shouldSkip(t0, t0 + ModelAutoRefresh.MIN_INTERVAL_MS))
        assertFalse(ModelAutoRefresh.shouldSkip(t0, t0 + 6 * minute))
        assertFalse(ModelAutoRefresh.shouldSkip(t0, t0 + 24 * 60 * minute))
    }

    @Test
    fun `a stamp in the future does not wedge the gate shut`() {
        // The device clock was moved back: the sweep runs and rewrites the stamp.
        assertFalse(ModelAutoRefresh.shouldSkip(t0 + 60 * minute, t0))
    }

    @Test
    fun `the interval is minutes, far below the six hour window`() {
        assertEquals(5 * minute, ModelAutoRefresh.MIN_INTERVAL_MS)
        assertTrue(ModelAutoRefresh.MIN_INTERVAL_MS < 6 * 60 * minute)
        assertTrue(ModelAutoRefresh.MAX_PARALLEL in 1..4)
        assertTrue("on by default", ModelAutoRefresh.DEFAULT_ON_OPEN)
    }

    // ── a failed fetch never replaces a list ─────────────────────────────

    @Test
    fun `a sweep keeps the list when the provider's own request failed`() {
        assertTrue(ModelAutoRefresh.keepExistingList(sweep = true, vendorFailed = true, existingCount = 3000))
        assertTrue(ModelAutoRefresh.keepExistingList(sweep = true, vendorFailed = true, existingCount = 1))
    }

    @Test
    fun `a sweep that got the provider's list uses it`() {
        assertFalse(ModelAutoRefresh.keepExistingList(sweep = true, vendorFailed = false, existingCount = 3000))
    }

    @Test
    fun `a provider with no models yet still takes the stand-in list`() {
        assertFalse(ModelAutoRefresh.keepExistingList(sweep = true, vendorFailed = true, existingCount = 0))
    }

    @Test
    fun `the Refresh row of one provider keeps its old behaviour`() {
        assertFalse(ModelAutoRefresh.keepExistingList(sweep = false, vendorFailed = true, existingCount = 3000))
    }

    // ── what the model list shows ────────────────────────────────────────

    private fun result(label: String, total: Int, added: Int = 0, error: String? = null) =
        ModelAutoRefresh.ProviderResult(instanceId = "id-$label", label = label, total = total, added = added, error = error)

    @Test
    fun `nothing is shown before any sweep`() {
        assertNull(ModelAutoRefresh.statusLine(ModelAutoRefresh.SweepState()))
    }

    @Test
    fun `a running sweep says so`() {
        val running = ModelAutoRefresh.SweepState(running = true)
        assertEquals("Refreshing models…", ModelAutoRefresh.statusLine(running))
        assertFalse(ModelAutoRefresh.statusIsFailure(running))
    }

    @Test
    fun `an automatic sweep that went well says nothing`() {
        val s = ModelAutoRefresh.summarize(listOf(result("new-api", 3000, 2), result("owu", 64)), manual = false, nowMs = t0)
        assertNull(ModelAutoRefresh.statusLine(s))
        assertEquals(3064, s.totalModels)
        assertEquals(2, s.addedModels)
        assertEquals(2, s.providers)
    }

    @Test
    fun `the button reports the totals and the new models`() {
        val s = ModelAutoRefresh.summarize(listOf(result("new-api", 3000, 2), result("owu", 64)), manual = true, nowMs = t0)
        assertEquals("Up to date: 3064 models, 2 new", ModelAutoRefresh.statusLine(s, shownSinceMs = t0 - 1))
        val none = ModelAutoRefresh.summarize(listOf(result("owu", 64)), manual = true, nowMs = t0)
        assertEquals("Up to date: 64 models", ModelAutoRefresh.statusLine(none))
        val one = ModelAutoRefresh.summarize(listOf(result("solo", 1)), manual = true, nowMs = t0)
        assertEquals("Up to date: 1 model", ModelAutoRefresh.statusLine(one))
    }

    @Test
    fun `an old success is not repeated the next time the list opens`() {
        val s = ModelAutoRefresh.summarize(listOf(result("owu", 64)), manual = true, nowMs = t0)
        assertNull(ModelAutoRefresh.statusLine(s, shownSinceMs = t0 + 1))
    }

    @Test
    fun `a failure names the provider and the reason, however the sweep started`() {
        val auto = ModelAutoRefresh.summarize(
            listOf(result("new-api", 3000), result("owu", 64, error = "HTTP 401: invalid key")),
            manual = false,
            nowMs = t0,
        )
        assertEquals("owu: HTTP 401: invalid key", ModelAutoRefresh.statusLine(auto, shownSinceMs = t0 + 10 * minute))
        assertTrue(ModelAutoRefresh.statusIsFailure(auto))
        assertEquals(1, auto.failures.size)
        assertEquals("id-owu", auto.failures[0].instanceId)
    }

    @Test
    fun `many failures are capped`() {
        val s = ModelAutoRefresh.summarize(
            (1..5).map { result("p$it", 10, error = "timeout") },
            manual = true,
            nowMs = t0,
        )
        val line = ModelAutoRefresh.statusLine(s)!!
        assertEquals(ModelAutoRefresh.MAX_FAILURES_SHOWN + 1, line.split("\n").size)
        assertTrue(line.endsWith("+2 more not refreshed"))
    }

    @Test
    fun `a reason is one capped line`() {
        assertEquals("failed", ModelAutoRefresh.compactReason(null))
        assertEquals("failed", ModelAutoRefresh.compactReason("  \n "))
        assertEquals("HTTP 502: <html> Bad Gateway", ModelAutoRefresh.compactReason("HTTP 502: <html>\n\t  Bad Gateway\r\n"))
        val long = ModelAutoRefresh.compactReason("x".repeat(1000))
        assertEquals(ModelAutoRefresh.MAX_REASON_CHARS, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun `model names are passed through untouched`() {
        // The sweep carries labels and counts only; nothing here may rewrite a
        // name. A suffix such as :free or -latest is part of the name.
        val s = ModelAutoRefresh.summarize(listOf(result("gateway:free", 2, error = "model-x:free -latest missing")), true, t0)
        assertEquals("gateway:free: model-x:free -latest missing", ModelAutoRefresh.statusLine(s))
    }

    // ── wiring ───────────────────────────────────────────────────────────

    private val repo by lazy { ProductionSources.read("data/repository/ProviderRepository.kt") }

    @Test
    fun `opening the app consults the switch inside the coroutine`() {
        val fn = repo.substringAfter("fun refreshAllModelsIfNeeded(")
            .substringBefore("/** Resolve the models.dev lookup base URL")
        val launchAt = fn.indexOf("scope.launch {")
        val switchAt = fn.indexOf("ModelAutoRefresh.isOnOpen(context)")
        assertTrue(launchAt >= 0 && switchAt > launchAt)
        assertTrue(fn.contains("ModelAutoRefresh.shouldSkip(lastMs, now)"))
        assertTrue("off keeps the six hour rule", fn.contains("lastMs > 0L && elapsed < MODELS_REFRESH_WINDOW_MS"))
        assertTrue(fn.contains("sweepModels(manual = false)"))
    }

    @Test
    fun `a sweep is bounded, single and never replaces a list after a failed fetch`() {
        assertTrue(repo.contains("kotlinx.coroutines.sync.Semaphore(ModelAutoRefresh.MAX_PARALLEL)"))
        assertTrue(repo.contains("if (!modelSweepRunning.compareAndSet(false, true)) return"))
        assertTrue(repo.contains("refreshModels(instance, forceRefresh = manual, sweep = true)"))
        assertTrue(
            repo.contains("ModelAutoRefresh.keepExistingList(sweep, vendorFailed || models.isEmpty(), sweepExistingCount)"),
        )
        // The guard sits before the list is written and before the catalogue fallback.
        val guardAt = repo.indexOf("ModelAutoRefresh.keepExistingList(sweep, vendorFailed || models.isEmpty()")
        val useAt = repo.indexOf("// Step 2: If API returned results, use them")
        val fallbackAt = repo.indexOf("// Step 3: Fallback to models.dev by base URL.")
        assertTrue(guardAt in 1 until useAt)
        assertTrue(useAt < fallbackAt)
    }

    @Test
    fun `an unchanged list is not saved again`() {
        val replace = repo.substringAfter("fun replaceEntries(instanceId: String, models: List<LLMModel>)")
            .substringBefore("// --- Model Entry management ---")
        val sameAt = replace.indexOf("if (finalForInstance == existing) {")
        val saveAt = replace.indexOf("saveConfig(config)")
        assertTrue(sameAt in 1 until saveAt)
    }

    @Test
    fun `the chat model list has the button and the outcome line`() {
        val picker = ProductionSources.read("ui/chat/ChatModelPickerSheet.kt")
        assertTrue(picker.contains("providerRepository.refreshAllModelsNow()"))
        assertTrue(picker.contains("providerRepository.modelSweep.collectAsState()"))
        assertTrue(picker.contains(".statusLine(modelSweep, shownSinceMs = pickerOpenedAtMs)"))
        val settings = ProductionSources.read("ui/settings/ProviderListScreen.kt")
        assertTrue(settings.contains("ModelAutoRefresh.setOnOpen(context, on)"))
    }
}
