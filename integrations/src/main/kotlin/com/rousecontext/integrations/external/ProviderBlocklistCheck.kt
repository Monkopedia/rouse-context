package com.rousecontext.integrations.external

/**
 * The relay-served kill switch for third-party providers (#852): signing
 * certificate fingerprints that must never be enabled or bound.
 *
 * The list itself (`ProviderBlocklist` in `:core:tunnel`, fetched daily and
 * matched locally) is #854. Until that lands this is wired to [None]; the app
 * swaps in an adapter over `ProviderBlocklist.isBlocked` with no other change.
 */
fun interface ProviderBlocklistCheck {
    /** Whether [certSha256] (lowercase hex SHA-256) is blocked. */
    fun isBlocked(certSha256: String): Boolean

    companion object {
        /** Nothing blocked: the fail-open default before a list exists (#854). */
        val None: ProviderBlocklistCheck = ProviderBlocklistCheck { false }
    }
}
