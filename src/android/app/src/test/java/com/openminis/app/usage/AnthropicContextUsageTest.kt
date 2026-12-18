package com.openminis.app.usage

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** [fork: stats] Anthropic context includes cache; delta blocks keep it. */
class AnthropicContextUsageTest {

    @Test
    fun `context is fresh plus cache read plus cache write`() {
        val chunk = ProviderUsageParser.anthropic(
            JSONObject(
                """{"input_tokens":2400,"cache_read_input_tokens":613200,""" +
                    """"cache_creation_input_tokens":0,"output_tokens":204}""",
            ),
        )
        assertEquals(615_600L, chunk.contextTokens)
        assertEquals(2_400L, chunk.input)
    }

    @Test
    fun `output-only delta does not zero the context`() {
        val start = ProviderUsageParser.anthropic(
            JSONObject(
                """{"input_tokens":2400,"cache_read_input_tokens":613200,"output_tokens":1}""",
            ),
        )
        val delta = ProviderUsageParser.anthropic(JSONObject("""{"output_tokens":204}"""))
        val merged = UsageChunkMerger.merge(start, delta)
        assertEquals(615_600L, merged.contextTokens)
        assertEquals(204L, merged.output)
    }
}
