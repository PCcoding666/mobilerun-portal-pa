package com.mobilerun.portal.call

/**
 * Pure-JVM validators for phone numbers and DTMF digit strings used by `/pa/call/...`
 * HTTP endpoints and `/pa/call/ws` WebSocket commands.
 */
object PortalCallValidators {
    private val PHONE_NUMBER_REGEX = Regex("""^\+?[0-9*# -]{3,32}$""")
    private val DTMF_DIGITS_REGEX = Regex("""^[0-9*#,]+$""")
    private const val MAX_DTMF_LENGTH = 64

    fun isValidPhoneNumber(raw: String?): Boolean {
        if (raw == null) return false
        val trimmed = raw.trim()
        if (!PHONE_NUMBER_REGEX.matches(trimmed)) return false
        val dialableCount = trimmed.count { it in '0'..'9' || it == '*' || it == '#' }
        return dialableCount >= 3
    }

    fun normalizePhoneNumber(raw: String): String {
        val trimmed = raw.trim()
        val sb = StringBuilder(trimmed.length)
        for (ch in trimmed) {
            if (ch == '+' && sb.isEmpty()) {
                sb.append(ch)
            } else if (ch in '0'..'9' || ch == '*' || ch == '#') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun isValidDtmfDigits(raw: String?): Boolean {
        if (raw.isNullOrEmpty() || raw.length > MAX_DTMF_LENGTH) return false
        return DTMF_DIGITS_REGEX.matches(raw)
    }
}
