package com.openminis.app.data

import com.openminis.app.ProductionSources
import com.openminis.app.data.model.LLMError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** [batch1-fallback] Error classification, chain list edits, exact model ids. */
class ModelFallbackPolicyTest {

    private fun decide(error: Throwable, chain: Boolean = false, always: Boolean = false) =
        ModelFallbackPolicy.classify(error, explicitChain = chain, strategyAlways = always)

    @Test
    fun `quota rate limit and 5xx always fall back`() {
        assertTrue(decide(LLMError.RateLimited()).shouldFallback)
        assertTrue(decide(LLMError.TransientError("[503] down", httpStatus = 503)).shouldFallback)
        assertTrue(decide(LLMError.ProviderError("[500] boom", httpStatus = 500)).shouldFallback)
        assertTrue(decide(LLMError.ProviderError("insufficient_quota")).shouldFallback)
        assertEquals(
            ModelFallbackPolicy.Kind.QUOTA_RATE_LIMIT,
            decide(LLMError.ProviderError("[429] slow down", httpStatus = 429)).kind,
        )
    }

    @Test
    fun `timeout and network fall back only with an explicit chain or always strategy`() {
        val timeout = LLMError.TransientError("no response from server (30s TTFB)")
        val network = LLMError.NetworkError(IOException("Unable to resolve host"))
        assertFalse("group default keeps old behaviour", decide(timeout).shouldFallback)
        assertFalse(decide(network).shouldFallback)
        assertTrue(decide(timeout, chain = true).shouldFallback)
        assertTrue(decide(network, chain = true).shouldFallback)
        assertTrue(decide(network, always = true).shouldFallback)
        assertEquals(ModelFallbackPolicy.Kind.TIMEOUT, decide(timeout, chain = true).kind)
        assertEquals(ModelFallbackPolicy.Kind.NETWORK, decide(network, chain = true).kind)
    }

    @Test
    fun `prompt user and cancelled errors never fall back`() {
        val prompt = LLMError.ProviderError("[400] invalid request: bad tool schema", httpStatus = 400)
        val overflow = LLMError.ProviderError(
            "[400] This model's maximum context length is 5000 tokens", httpStatus = 400,
        )
        for (err in listOf(prompt, overflow)) {
            assertFalse(decide(err).shouldFallback)
            assertFalse(decide(err, chain = true).shouldFallback)
            assertFalse("not even under always", decide(err, chain = true, always = true).shouldFallback)
            assertEquals(ModelFallbackPolicy.Kind.PROMPT_OR_USER, decide(err, chain = true).kind)
        }
        assertFalse(decide(LLMError.Cancelled(), chain = true, always = true).shouldFallback)
    }

    @Test
    fun `auth and model-unavailable fall back to another entry`() {
        assertTrue(decide(LLMError.InvalidApiKey("bad key")).shouldFallback)
        assertTrue(decide(LLMError.ProviderError("[404] model_not_found", httpStatus = 404)).shouldFallback)
        assertTrue(decide(LLMError.ProviderError("[401] unauthorized", httpStatus = 401)).shouldFallback)
    }

    @Test
    fun `exact model id is preserved in the notice label, suffix and all`() {
        assertEquals(
            "oc2api/hy4-flash-free",
            ModelFallbackPolicy.modelLabel("oc2api/hy4-flash-free", "oc2api/hy4-flash-free"),
        )
        assertEquals(
            "My Flash (oc2api/hy4-flash-free)",
            ModelFallbackPolicy.modelLabel("My Flash", "oc2api/hy4-flash-free"),
        )
    }

    @Test
    fun `chain edits keep order, dedupe and cap`() {
        var chain = emptyList<String>()
        chain = ModelFallbackChain.added(chain, "a")
        chain = ModelFallbackChain.added(chain, "b")
        chain = ModelFallbackChain.added(chain, "a")
        assertEquals(listOf("a", "b"), chain)
        chain = ModelFallbackChain.moved(chain, "b", -1)
        assertEquals(listOf("b", "a"), chain)
        assertEquals(chain, ModelFallbackChain.moved(chain, "b", -1))
        chain = ModelFallbackChain.removed(chain, "b")
        assertEquals(listOf("a"), chain)
        assertEquals(listOf("a"), ModelFallbackChain.decode(ModelFallbackChain.encode(chain)))
        assertEquals(emptyList<String>(), ModelFallbackChain.decode(null))
        val full = (1..ModelFallbackChain.MAX_ENTRIES).map { "e$it" }
        assertEquals(full, ModelFallbackChain.added(full, "extra"))
    }

    @Test
    fun `the loop consults the chain and the classifier, and notices name both models`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("ModelFallbackChain.load(context)"))
        assertTrue(vm.contains("explicitChainCandidates(chain)"))
        assertTrue(vm.contains("ModelFallbackPolicy.classify("))
        assertTrue(vm.contains("val shouldFallback = !isDirectEntryOverflow && fallbackDecision.shouldFallback"))
        assertTrue(vm.contains("Switched to "))
        assertTrue(vm.contains("ModelFallbackPolicy.modelLabel("))
    }
}
