package com.dayflowapp.mobile.domain.util

/**
 * Validates and normalizes category colors to strict 6-digit #RRGGBB hex
 * matching the DayFlow backend contract (^#[0-9a-fA-F]{6}$).
 */
object CategoryColorValidator {
    private val HEX_6_REGEX = Regex("^#[0-9a-fA-F]{6}$")
    private val HEX_3_REGEX = Regex("^#[0-9a-fA-F]{3}$")
    private val HEX_8_REGEX = Regex("^#[0-9a-fA-F]{8}$")

    const val DEFAULT_HEX = "#64748B"

    fun isValidHex6(raw: String?): Boolean {
        return raw != null && HEX_6_REGEX.matches(raw.trim())
    }

    fun normalizeToHex6(raw: String?): String {
        if (raw.isNullOrBlank()) return DEFAULT_HEX
        val trimmed = raw.trim()
        val withHash = if (trimmed.startsWith("#")) trimmed else "#$trimmed"
        return when {
            HEX_6_REGEX.matches(withHash) -> withHash.uppercase()
            HEX_3_REGEX.matches(withHash) -> {
                val r = withHash[1]
                val g = withHash[2]
                val b = withHash[3]
                "#$r$r$g$g$b$b".uppercase()
            }
            HEX_8_REGEX.matches(withHash) -> {
                // Strip leading alpha channel (#AARRGGBB -> #RRGGBB)
                "#" + withHash.substring(3).uppercase()
            }
            else -> DEFAULT_HEX
        }
    }
}
