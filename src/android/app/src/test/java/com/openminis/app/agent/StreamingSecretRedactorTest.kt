package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m14-live-redact] Line-by-line masking of streamed command output. */
class StreamingSecretRedactorTest {

    // Built at run time so no credential-shaped literal sits in the repository.
    private fun fakeToken(): String = "sk-" + "a1B2c3D4".repeat(4)

    private fun dashes(): String = "-".repeat(5)

    private fun pemBegin(): String = dashes() + "BEGIN RSA PRIVATE KEY" + dashes()

    private fun pemEnd(): String = dashes() + "END RSA PRIVATE KEY" + dashes()

    @Test
    fun plainLinesPassThroughUnchanged() {
        val r = StreamingSecretRedactor(true)
        assertEquals("compiling module app", r.line("compiling module app"))
        assertEquals("", r.line(""))
        assertEquals(0, r.maskedCount)
    }

    @Test
    fun aTokenOnALineIsMasked() {
        val r = StreamingSecretRedactor(true)
        val token = fakeToken()
        val shown = r.line("OPENAI_KEY is $token here")
        assertTrue(shown != null)
        assertFalse(shown!!.contains(token))
        assertTrue(shown.contains(SecretRedactor.MASK))
        assertTrue(r.maskedCount >= 1)
    }

    @Test
    fun disabledMeansUntouched() {
        val r = StreamingSecretRedactor(false)
        val line = "token " + fakeToken()
        assertEquals(line, r.line(line))
        assertEquals(pemBegin(), r.line(pemBegin()))
        assertEquals("MIIEbody", r.line("MIIEbody"))
        assertEquals(0, r.maskedCount)
    }

    @Test
    fun aPrivateKeyBlockShowsOnlyItsMarkers() {
        val r = StreamingSecretRedactor(true)
        assertEquals("before", r.line("before"))
        val begin = r.line(pemBegin())
        assertTrue(begin != null)
        assertTrue(begin!!.startsWith(pemBegin()))
        assertTrue(begin.contains(SecretRedactor.MASK))
        assertNull(r.line("MIIEowIBAAKCAQEAabcdefghijklmnop"))
        assertNull(r.line("qrstuvwxyz0123456789ABCDEFGHIJKL"))
        assertEquals(pemEnd(), r.line(pemEnd()))
        assertEquals("after", r.line("after"))
        assertEquals(1, r.maskedCount)
    }

    @Test
    fun aKeyOnOneLineIsHandledByTheLineRedactor() {
        val r = StreamingSecretRedactor(true)
        val oneLine = pemBegin() + " MIIEowIBAAKCAQEA " + pemEnd()
        val shown = r.line(oneLine)
        assertTrue(shown != null)
        assertFalse(shown!!.contains("MIIEowIBAAKCAQEA"))
        // The block closed on the same line: the next line is shown again.
        assertEquals("next", r.line("next"))
    }

    @Test
    fun textBeforeTheKeyHeaderIsKeptAndTextAfterTheEndIsShown() {
        val r = StreamingSecretRedactor(true)
        val begin = r.line("key: " + pemBegin())
        assertTrue(begin!!.startsWith("key: " + pemBegin()))
        assertNull(r.line("bodybodybodybody"))
        val end = r.line(pemEnd() + " done")
        assertEquals(pemEnd() + " done", end)
    }

    @Test
    fun theViewModelFeedsStreamedLinesThroughIt() {
        val vm = com.openminis.app.ProductionSources.read("ui/chat/ChatViewModel.kt")
        val cb = vm.substringAfter("lineCallback = lc@{ rawLine ->").substringBefore("\n            )\n")
        assertTrue(cb.contains("m14LiveRedactor.line(cleanedLine)"))
        assertTrue(vm.contains("com.openminis.app.agent.StreamingSecretRedactor("))
    }
}
