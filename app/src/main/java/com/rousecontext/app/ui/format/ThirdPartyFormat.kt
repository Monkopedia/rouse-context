package com.rousecontext.app.ui.format

import java.math.BigDecimal
import java.math.RoundingMode

/** Locale-free pieces of third-party provider display (#851). */
object ThirdPartyFormat {

    private const val SHORT_FINGERPRINT_BYTES = 4
    private const val HEX_PER_BYTE = 2
    private const val BYTES_PER_KB = 1024L
    private const val BYTES_PER_MB = BYTES_PER_KB * BYTES_PER_KB

    /**
     * The head and tail of a SHA-256 fingerprint as colon-separated uppercase
     * byte pairs, e.g. `"7C:CD:2D:5A"` and `"91:0E:44:B3"`, for the short form
     * "7C:CD:2D:5A … 91:0E:44:B3". Separators and case in [hex] are ignored.
     * A value too short to abbreviate comes back whole as the head.
     */
    fun fingerprintParts(hex: String): Pair<String, String?> {
        val clean = hex.filter { it.isLetterOrDigit() }.uppercase()
        val pairs = clean.chunked(HEX_PER_BYTE)
        if (pairs.size <= SHORT_FINGERPRINT_BYTES * 2) return pairs.joinToString(":") to null
        return pairs.take(SHORT_FINGERPRINT_BYTES).joinToString(":") to
            pairs.takeLast(SHORT_FINGERPRINT_BYTES).joinToString(":")
    }

    /** A byte count split into a number and its unit, in binary units (4 MiB shows as "4" MB). */
    fun size(bytes: Long): Pair<String, SizeUnit> = when {
        bytes >= BYTES_PER_MB -> trimmed(bytes, BYTES_PER_MB) to SizeUnit.MB
        bytes >= BYTES_PER_KB -> trimmed(bytes, BYTES_PER_KB) to SizeUnit.KB
        else -> bytes.toString() to SizeUnit.BYTES
    }

    private fun trimmed(bytes: Long, unit: Long): String = BigDecimal(bytes)
        .divide(BigDecimal(unit), 1, RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString()

    enum class SizeUnit { BYTES, KB, MB }
}
