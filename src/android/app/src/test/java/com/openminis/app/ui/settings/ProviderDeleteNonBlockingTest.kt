package com.openminis.app.ui.settings

import com.openminis.app.ProductionSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-coding-m10-provider-delete-async] Deleting a provider with thousands of
 * models froze the app: the confirm handler ran the whole-store rewrite on the
 * main thread. Source guards for the pieces that keep it off the main thread
 * and keep the result correct.
 */
class ProviderDeleteNonBlockingTest {
    private val detail: String = ProductionSources.read("ui/settings/ProviderDetailScreen.kt")
    private val list: String = ProductionSources.read("ui/settings/ProviderListScreen.kt")
    private val repo: String = ProductionSources.read("data/repository/ProviderRepository.kt")

    private fun asyncBody(): String =
        repo.substringAfter("fun removeInstanceAsync(instanceId: String): Boolean {")
            .substringBefore("\n    }\n")

    @Test
    fun detailConfirmQueuesTheDeleteInsteadOfBlocking() {
        assertFalse(
            "the blocking remove must not be called from the detail screen",
            detail.contains("providerRepository.removeInstance("),
        )
        val confirm = detail.substringAfter("if (showDeleteDialog) {").substringBefore("onBack()")
        assertTrue(confirm.contains("providerRepository.removeInstanceAsync(instanceId)"))
        assertTrue("the dialog closes first", confirm.contains("showDeleteDialog = false"))
    }

    @Test
    fun swipeDeleteQueuesTheDeleteAndTheRowIsHiddenAtOnce() {
        assertFalse(
            "the blocking remove must not be called from the provider list",
            list.contains("providerRepository.removeInstance("),
        )
        assertTrue(list.contains("providerRepository.removeInstanceAsync(target.id)"))
        assertTrue(list.contains("providerRepository.deletingInstanceIds.collectAsState()"))
        assertTrue(list.contains("PendingInstanceDeletes.withoutPending("))
        assertTrue("a failed delete is reported", list.contains("providerRepository.instanceDeleteFailures.collect"))
    }

    @Test
    fun listCountsModelsWithoutSortingThemPerRow() {
        assertFalse(list.contains("providerRepository.visibleEntries(instance.id).size"))
        assertTrue(list.contains("val modelCount = visibleModelCounts[instance.id] ?: 0"))
    }

    @Test
    fun asyncDeleteRunsTheSynchronousMutatorOnTheRepositoryScope() {
        val body = asyncBody()
        val begin = body.indexOf("if (!pendingInstanceDeletes.begin(instanceId)) return false")
        val launch = body.indexOf("loadScope.launch {")
        val remove = body.indexOf("removeInstance(instanceId)")
        val end = body.indexOf("pendingInstanceDeletes.end(instanceId)")
        assertTrue("duplicate requests are refused first", begin >= 0)
        assertTrue("work is launched off the caller's thread", launch > begin)
        assertTrue("the unchanged mutator does the work", remove > launch)
        assertTrue("the pending mark is always cleared", end > remove)
        assertTrue(body.contains("} finally {"))
        assertTrue("failure is surfaced", body.contains("_instanceDeleteFailures.tryEmit(label)"))
        assertFalse("no blocking bridge in the async entry point", body.contains("runBlocking"))
    }

    @Test
    fun synchronousDeleteStillHoldsTheConfigLockForItsWholeBody() {
        assertTrue(
            repo.contains("fun removeInstance(instanceId: String): Unit = synchronized(configLock) {"),
        )
    }

    @Test
    fun aRefreshInFlightCannotResurrectADeletedProvider() {
        // (merge) Upstream v1.16 added the authority parameter, so the
        // signature is multi-line now; the guard below it is unchanged.
        val replace = repo.substringAfter(
            "fun replaceEntries(\n" +
                "        instanceId: String,\n" +
                "        models: List<LLMModel>,\n" +
                "        authority: ModelListAuthority = ModelListAuthority.PARTIAL,\n" +
                "    )",
        )
        val guard = replace.indexOf("if (pendingInstanceDeletes.isPending(instanceId) ||")
        val copy = replace.indexOf("val config = workingCopy()")
        assertTrue("guard present", guard >= 0)
        assertTrue("guard runs before anything is built or written", guard < copy)
        val guardBlock = replace.substring(guard, copy)
        assertTrue(guardBlock.contains("_config.value.instances.none { it.id == instanceId }"))
        assertTrue(guardBlock.contains("return@synchronized"))

        val builtIn = repo.substringAfter("private fun addMissingBuiltInModels(instance: ProviderInstance)")
            .substringBefore("saveConfig(config)")
        assertTrue(builtIn.contains("config.instances.none { it.id == instance.id }"))
    }
}
