package com.openminis.app.backup

import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ModelOverrides
import com.openminis.app.data.model.ProviderConfig
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Backup-restore entry merge, driven through the real [BackupProviderMerge]
 * (this file used to re-implement the merge inline, so it could pass while
 * production did something else).
 *
 * Exact-name law: a backup's pretty base name is never adopted over the
 * local exact id, and a remote-only non-custom entry lands with its base
 * name forced to the id. The user's name — the override — still wins.
 * Voice-template seeds are exempt: their human name is the only handle for
 * an opaque voice id.
 */
class ModelEntryDeduplicationTest {

    private fun instance(id: String = "prov-1", baseURL: String? = null) = ProviderInstance(
        id = id,
        label = id,
        providerType = ProviderType.openAI,
        credentialType = ProviderCredential.apiKey,
        customBaseURL = baseURL,
    )

    private fun entry(
        modelId: String,
        displayName: String,
        instanceId: String = "prov-1",
        custom: Boolean = false,
        overrides: ModelOverrides = ModelOverrides(),
    ) = ModelEntry(
        providerInstanceId = instanceId,
        baseModel = LLMModel(id = modelId, displayName = displayName, provider = "p"),
        overrides = overrides,
        isCustom = custom,
        uuid = "$instanceId/$modelId",
    )

    private fun config(
        entries: List<ModelEntry>,
        instances: List<ProviderInstance> = listOf(instance()),
    ) = ProviderConfig(
        instances = instances.toMutableList(),
        modelEntries = entries.toMutableList(),
    )

    private fun merge(local: ProviderConfig, remote: ProviderConfig) =
        BackupProviderMerge.merge(local, remote).config.modelEntries

    @Test fun `same provider and model id in remote does not produce duplicate`() {
        val local = config(listOf(entry("deepseek-v4-pro", "deepseek-v4-pro")))
        val remote = config(listOf(entry("deepseek-v4-pro", "DeepSeek V4 Pro")))
        assertEquals(1, merge(local, remote).size)
    }

    @Test fun `a backup pretty name is not adopted over the local exact id`() {
        // Inverted from the old adoption rule.
        val local = config(listOf(entry("deepseek-v4-pro", "deepseek-v4-pro")))
        val remote = config(listOf(entry("deepseek-v4-pro", "DeepSeek V4 Pro")))
        assertEquals("deepseek-v4-pro", merge(local, remote).single().baseModel.displayName)
    }

    @Test fun `the backup override name still wins over the local entry`() {
        val local = config(listOf(entry("deepseek-v4-pro", "deepseek-v4-pro")))
        val remote = config(
            listOf(
                entry(
                    "deepseek-v4-pro", "DeepSeek V4 Pro",
                    overrides = ModelOverrides(displayName = "Mine"),
                ),
            ),
        )
        val merged = merge(local, remote).single()
        assertEquals("deepseek-v4-pro", merged.baseModel.displayName)
        assertEquals("Mine", merged.overrides.displayName)
        assertEquals("Mine", merged.model.displayName)
    }

    @Test fun `a remote-only non-custom entry is normalized to the exact id`() {
        val local = config(emptyList())
        val remote = config(
            listOf(
                entry("oc2api/hy4-flash-free", "Hy4 Flash"),
                entry(
                    "model-b", "Model B",
                    overrides = ModelOverrides(displayName = "Bee"),
                ),
            ),
        )
        val merged = merge(local, remote)
        assertEquals(
            "oc2api/hy4-flash-free",
            merged.single { it.baseModel.id == "oc2api/hy4-flash-free" }.baseModel.displayName,
        )
        val b = merged.single { it.baseModel.id == "model-b" }
        assertEquals("model-b", b.baseModel.displayName)
        assertEquals("Bee", b.model.displayName)
    }

    @Test fun `a remote-only custom entry keeps its typed base name for promotion on refresh`() {
        val local = config(emptyList())
        val remote = config(listOf(entry("mine", "My Model", custom = true)))
        assertEquals("My Model", merge(local, remote).single().baseModel.displayName)
    }

    @Test fun `a remote-only voice seed keeps its human name`() {
        val voiceInstance = instance(baseURL = "https://api.elevenlabs.io")
        val local = config(emptyList(), listOf(voiceInstance))
        val remote = config(
            listOf(entry("21m00Tcm4TlvDq8ikWAM", "Rachel (EN, F)")),
            listOf(instance(baseURL = "https://api.elevenlabs.io")),
        )
        assertEquals("Rachel (EN, F)", merge(local, remote).single().baseModel.displayName)
    }

    @Test fun `different model id in remote is added without dedup`() {
        val local = config(listOf(entry("model-a", "model-a")))
        val remote = config(listOf(entry("model-b", "Model B")))
        val merged = merge(local, remote)
        assertEquals(2, merged.size)
        assertEquals("model-b", merged.single { it.baseModel.id == "model-b" }.baseModel.displayName)
    }
}
