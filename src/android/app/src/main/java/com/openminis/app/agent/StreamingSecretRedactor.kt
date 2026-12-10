package com.openminis.app.agent

/**
 * [T-coding-m14-live-redact] Masks secrets in command output WHILE it streams
 * to the tool card, one line at a time.
 *
 * [SecretRedactor] runs on the finished output only. Until then every line
 * went to the card as printed, and the card kept that text when it was longer
 * than the finished result. This class closes the gap with the same patterns:
 * each complete line is passed through [SecretRedactor.redact], and a private
 * key block, the one secret that spans lines, is tracked by a small state:
 * from its BEGIN line to its END line only the two marker lines are shown.
 *
 * One instance per command. Not thread-safe by itself; callers feed lines
 * from one reader (the methods are synchronized as a seat belt).
 * Pure: no Android types.
 */
class StreamingSecretRedactor(private val enabled: Boolean) {

    private var inPrivateKey = false

    /** How many values were masked so far. */
    var maskedCount: Int = 0
        private set

    /**
     * The text to show for [raw], or null when the line must not be shown at
     * all (the body of a private key). Never throws: on any failure inside a
     * key block the line is dropped, otherwise the line is returned as it came.
     */
    @Synchronized
    fun line(raw: String): String? {
        if (!enabled) return raw
        return try {
            if (inPrivateKey) {
                val end = PEM_END.find(raw)
                if (end == null) {
                    null
                } else {
                    inPrivateKey = false
                    val rest = raw.substring(end.range.last + 1)
                    end.value + maskLine(rest)
                }
            } else {
                val begin = PEM_BEGIN.find(raw)
                if (begin != null && PEM_END.find(raw, begin.range.last + 1) == null) {
                    inPrivateKey = true
                    maskedCount++
                    maskLine(raw.substring(0, begin.range.first)) + begin.value + "\n" + SecretRedactor.MASK
                } else {
                    maskLine(raw)
                }
            }
        } catch (_: Throwable) {
            if (inPrivateKey) null else raw
        }
    }

    private fun maskLine(text: String): String {
        if (text.isEmpty()) return text
        val result = SecretRedactor.redact(text)
        maskedCount += result.count
        return result.text
    }

    companion object {
        private val PEM_BEGIN = Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")
        private val PEM_END = Regex("-----END [A-Z0-9 ]*PRIVATE KEY-----")
    }
}
