package com.rousecontext.integrations.external

/**
 * The relay-served kill switch for third-party providers (#852): signing
 * certificate fingerprints that must never be enabled or bound.
 *
 * The list itself is `ProviderBlocklist` in `:core:tunnel` (#854), fetched
 * daily and matched locally; the app binds this to its `isBlocked`.
 */
fun interface ProviderBlocklistCheck {
    /** Whether [certSha256] (lowercase hex SHA-256) is blocked. */
    suspend fun isBlocked(certSha256: String): Boolean

    companion object {
        /** Nothing blocked (tests, and callers with no list). */
        val None: ProviderBlocklistCheck = ProviderBlocklistCheck { false }
    }
}

/** Whether any of [digests] is blocked. */
internal suspend fun ProviderBlocklistCheck.anyBlocked(digests: Collection<String>): Boolean {
    for (digest in digests) {
        if (isBlocked(digest)) return true
    }
    return false
}
