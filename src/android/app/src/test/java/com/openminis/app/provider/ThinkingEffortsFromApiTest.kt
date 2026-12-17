package com.openminis.app.provider

import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.openai.OpenAIModelsApi
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [T-thinking-efforts-from-api] (fork) A gateway that declares a model's
 * effort tiers in /v1/models (new-api shape: `reasoning_efforts` +
 * `reasoning_options`, e.g. ["none","high"]) was ignored: the parser read
 * only the `reasoning` bool, tiers came solely from models.dev, and the
 * picker expanded every level up to the ceiling — Off/Low/Medium/High/Auto
 * for a model whose Low/Medium the wire clamp snapped to "none".
 */
class ThinkingEffortsFromApiTest {

    @Before fun clean() = ModelsDevApi.setRegistryForTest(null, 0L)
    @After fun reset() = ModelsDevApi.setRegistryForTest(null, 0L)

    private fun efforts(json: String) =
        OpenAIModelsApi.reportedReasoningEfforts(JSONObject(json))

    // ── Parser shapes ───────────────────────────────────────────────────

    @Test fun `reasoning_efforts array is read`() {
        assertEquals(
            listOf("none", "high"),
            efforts("""{"id":"oc2api/hy4-flash-free","reasoning":true,"reasoning_efforts":["none","high"]}"""),
        )
    }

    @Test fun `reasoning_options effort entry is read, other types skipped`() {
        assertEquals(
            listOf("none", "high"),
            efforts(
                """{"reasoning_options":[{"type":"toggle"},
                   {"type":"effort","values":["none","high"]},
                   {"type":"budget_tokens"}]}""",
            ),
        )
    }

    @Test fun `reasoning object efforts and compat list are read`() {
        assertEquals(
            listOf("low", "high"),
            efforts("""{"reasoning":{"efforts":["low","high"]}}"""),
        )
        assertEquals(
            listOf("minimal", "low", "medium", "high", "xhigh", "max"),
            efforts(
                """{"compat":{"supportedReasoningEfforts":
                   ["minimal","low","medium","high","xhigh","max"]}}""",
            ),
        )
    }

    @Test fun `first usable shape wins`() {
        assertEquals(
            listOf("none", "high"),
            efforts(
                """{"reasoning_efforts":["none","high"],
                   "reasoning_options":[{"type":"effort","values":["low","medium","high"]}]}""",
            ),
        )
        // An unusable first shape falls through to the next.
        assertEquals(
            listOf("low", "high"),
            efforts(
                """{"reasoning_efforts":["bogus"],
                   "reasoning_options":[{"type":"effort","values":["low","high"]}]}""",
            ),
        )
    }

    @Test fun `values are normalized, deduped and filtered to the ladder`() {
        assertEquals(
            listOf("none", "high", "ultra"),
            efforts("""{"reasoning_efforts":[" None ","HIGH","high","turbo",42,null,"ultra",""]}"""),
        )
    }

    @Test fun `absent or unusable declarations are silence, not no-tiers`() {
        assertNull(efforts("""{"id":"m"}"""))
        assertNull(efforts("""{"reasoning_efforts":[]}"""))
        assertNull(efforts("""{"reasoning_efforts":"high"}"""))
        assertNull(efforts("""{"reasoning_options":[{"type":"toggle"}]}"""))
        assertNull(efforts("""{"reasoning":true}"""))
        assertNull(efforts("""{"reasoning":{"efforts":null}}"""))
    }

    // ── Endpoint wins over catalog ──────────────────────────────────────

    private fun dev(values: List<String>?, noTiers: Boolean = false) =
        ModelsDevApi.ModelDevEntry(
            id = "hy4-flash-free", name = "Hy4 Flash", family = null,
            contextWindow = 1_000_000, maxOutputTokens = 65_536,
            reasoning = true, interleavedField = null,
            inputModalities = null, outputModalities = null,
            reasoningEffortValues = values, declaresNoEffortTiers = noTiers,
            releaseDate = null, outputCost = null,
        )

    private val endpointModel = LLMModel(
        "oc2api/hy4-flash-free", "Hy4 Flash Free", "Custom",
        contextWindow = 1_048_576, maxOutputTokens = 65_536,
        limitsReportedByEndpoint = true, supportsReasoning = true,
        reasoningEffortValues = listOf("none", "high"),
        reasoningEffortsReportedByEndpoint = true,
    )

    @Test fun `endpoint tiers win over a wider catalog ladder`() {
        val merged = ModelsDevApi.applyDevData(
            endpointModel, dev(listOf("none", "low", "medium", "high", "xhigh", "max")),
            authoritative = true,
        )
        assertEquals(listOf("none", "high"), merged.reasoningEffortValues)
    }

    @Test fun `catalog no-tiers does not suppress endpoint tiers`() {
        val merged = ModelsDevApi.applyDevData(
            endpointModel, dev(null, noTiers = true), authoritative = true,
        )
        assertEquals(listOf("none", "high"), merged.reasoningEffortValues)
        assertTrue(merged.declaresNoEffortTiers != true)
    }

    @Test fun `catalog still fills tiers when the endpoint was silent`() {
        val silent = endpointModel.copy(
            reasoningEffortValues = null, reasoningEffortsReportedByEndpoint = null,
        )
        val merged = ModelsDevApi.applyDevData(silent, dev(listOf("low", "high")))
        assertEquals(listOf("low", "high"), merged.reasoningEffortValues)
        // And a catalog no-tiers still lands for a silent endpoint.
        val noTiers = ModelsDevApi.applyDevData(silent, dev(null, noTiers = true))
        assertEquals(true, noTiers.declaresNoEffortTiers)
    }

    @Test fun `read-time catalog overlay does not replace endpoint tiers`() {
        val registry = mapOf(
            "custom" to ModelsDevApi.ProviderEntry(
                id = "custom", name = "Custom", api = null,
                models = mapOf(
                    "oc2api/hy4-flash-free" to dev(listOf("low", "medium", "high")),
                ),
            ),
        )
        ModelsDevApi.setRegistryForTest(registry, 1_000L)
        val entry = ModelEntry(providerInstanceId = "p", baseModel = endpointModel)
        assertEquals(listOf("none", "high"), entry.model.reasoningEffortValues)
        assertSame(endpointModel, ModelEntry.withCurrentEffortTiers(endpointModel))
    }

    // ── Sparse picker ───────────────────────────────────────────────────

    private fun model(id: String, values: List<String>?) = LLMModel(
        id, id, "Custom", supportsReasoning = true, reasoningEffortValues = values,
    )

    @Test fun `none-high model offers High and Auto only`() {
        val m = model("oc2api/hy4-flash-free", listOf("none", "high"))
        assertEquals(
            listOf(ThinkingLevel.HIGH, ThinkingLevel.AUTO),
            m.availableThinkingLevels(m.catalogMaxThinkingLevel),
        )
    }

    @Test fun `high-max model offers High, Max and Auto`() {
        val m = model("deepseek-v4-flash", listOf("high", "max"))
        assertEquals(
            listOf(ThinkingLevel.HIGH, ThinkingLevel.MAX, ThinkingLevel.AUTO),
            m.availableThinkingLevels(m.catalogMaxThinkingLevel),
        )
    }

    @Test fun `user override ceiling filters the declared set`() {
        val m = model("m", listOf("low", "medium", "high", "max"))
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.AUTO),
            m.availableThinkingLevels(ThinkingLevel.MEDIUM),
        )
        // Override below every declared tier leaves only Auto (Off is the
        // sheet's separate row); override OFF offers nothing at all.
        val sparse = model("oc2api/hy4-flash-free", listOf("none", "high"))
        assertEquals(
            listOf(ThinkingLevel.AUTO),
            sparse.availableThinkingLevels(ThinkingLevel.LOW),
        )
        assertEquals(emptyList<ThinkingLevel>(), sparse.availableThinkingLevels(ThinkingLevel.OFF))
    }

    @Test fun `no declared set keeps the legacy ceiling expansion`() {
        val m = model("some-relay-model", null)
        assertEquals(
            listOf(
                ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH,
                ThinkingLevel.XHIGH, ThinkingLevel.AUTO,
            ),
            m.availableThinkingLevels(m.catalogMaxThinkingLevel),
        )
    }

    @Test fun `none-only declaration offers nothing`() {
        val m = model("m", listOf("none"))
        assertEquals(emptyList<ThinkingLevel>(), m.availableThinkingLevels(ThinkingLevel.XHIGH))
    }

    @Test fun `family rule top above the declared set stays reachable`() {
        // gpt-5.6-sol: catalog commonly declares low/medium/high, the rule
        // ceiling is MAX ([T-thinking-max-unreachable] must not regress).
        val m = model("gpt-5.6-sol", listOf("low", "medium", "high"))
        assertEquals(
            listOf(
                ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH,
                ThinkingLevel.MAX, ThinkingLevel.AUTO,
            ),
            m.availableThinkingLevels(m.catalogMaxThinkingLevel),
        )
        // But a user override below the rule top still caps it out.
        assertEquals(
            listOf(
                ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH,
                ThinkingLevel.AUTO,
            ),
            m.availableThinkingLevels(ThinkingLevel.HIGH),
        )
    }

    // ── Snap + toggle default ───────────────────────────────────────────

    @Test fun `stale Low or Medium snaps to Off on a none-high model`() {
        val available = listOf(ThinkingLevel.HIGH, ThinkingLevel.AUTO)
        assertEquals(ThinkingLevel.OFF, snapThinkingLevel(ThinkingLevel.LOW, available))
        assertEquals(ThinkingLevel.OFF, snapThinkingLevel(ThinkingLevel.MEDIUM, available))
        assertEquals(ThinkingLevel.HIGH, snapThinkingLevel(ThinkingLevel.HIGH, available))
        assertEquals(ThinkingLevel.HIGH, snapThinkingLevel(ThinkingLevel.MAX, available))
        assertEquals(ThinkingLevel.AUTO, snapThinkingLevel(ThinkingLevel.AUTO, available))
        assertEquals(ThinkingLevel.OFF, snapThinkingLevel(ThinkingLevel.OFF, available))
    }

    @Test fun `toggle-on lands on a declared tier`() {
        assertEquals(
            ThinkingLevel.HIGH,
            defaultThinkingLevel(listOf(ThinkingLevel.HIGH, ThinkingLevel.AUTO)),
        )
        assertEquals(
            ThinkingLevel.MEDIUM,
            defaultThinkingLevel(
                listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.AUTO),
            ),
        )
        assertEquals(ThinkingLevel.MEDIUM, defaultThinkingLevel(emptyList()))
    }
}
