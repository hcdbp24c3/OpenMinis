package com.openminis.app.data.model

import com.openminis.app.ProductionSources
import com.openminis.app.provider.openai.OpenAIModelsApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exact-name law (fork): a model's default display name is its exact model
 * id, prefix and suffix included — "oc2api/hy4-flash-free" stays whole, it
 * does not become "Hy4 Flash". A name the user typed lives in
 * [ModelOverrides.displayName]; voice template / system voice entries are
 * the one exemption, because their ids are opaque voice handles.
 *
 * This replaces the old prettifier contract (the deleted
 * LLMModel.modelDisplayName helper): parsers ignore `name` / `display_name`
 * labels, built-in catalogs carry the id as the name, and
 * ModelListReconcile forces stored base names onto the id while preserving
 * user names in the override.
 */
class LLMModelDisplayNameTest {

    @Test fun `every built-in catalog model displays its exact id`() {
        val builtIns = LLMModel.allModels + OpenAIModelsApi.fetchModelsOAuth()
        assertTrue("catalogues are not empty", builtIns.isNotEmpty())
        for (model in builtIns) {
            assertEquals(model.id, model.displayName)
        }
    }

    @Test fun `voice templates and system voices keep their human names`() {
        // The exemption: an opaque voice id's human name is its only handle.
        val seed = VoiceProviderTemplate.all.flatMap { it.mockModels }
            .first { it.id == "21m00Tcm4TlvDq8ikWAM" }
        assertEquals("Rachel (EN, F)", seed.displayName)
        assertEquals("System Voice (Auto)", SystemVoiceEntries.tts.baseModel.displayName)
    }

    @Test fun `no prettifier call remains in main sources`() {
        val offenders = ProductionSources.allKotlinFiles()
            .filter { it.readText().contains("modelDisplayName(") }
            .map { it.name }
        assertTrue("prettifier still called from $offenders", offenders.isEmpty())
    }
}
