package com.rousecontext.tunnel

import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Composite [CtLogFetcher] that tries [primary] (crt.sh) first and falls back to
 * [fallback] (Certspotter) on any failure. crt.sh frequently returns 502/503 for
 * minutes at a time -- longer than [HttpCtLogFetcher]'s retry window -- which used
 * to surface a false "Could not reach CT log service" warning even though the
 * certificate set was unchanged. Querying a second, independent CT source on
 * primary failure turns those crt.sh outages into silent successful checks while
 * preserving real security coverage.
 *
 * crt.sh gets [primaryTimeoutMs] of the check's overall budget, so a hanging crt.sh
 * falls back instead of timing the whole check out.
 *
 * If BOTH sources fail, the PRIMARY's exception is rethrown so the monitor's
 * existing "Could not reach CT log service: <crt.sh message>" warning text stays
 * meaningful. Coroutine cancellation is never swallowed.
 */
class CompositeCtLogFetcher(
    private val primary: CtLogFetcher,
    private val fallback: CtLogFetcher,
    private val primaryTimeoutMs: Long = DEFAULT_PRIMARY_TIMEOUT_MS
) : CtLogFetcher {

    override suspend fun fetch(domain: String): String = try {
        // withTimeoutOrNull: only crt.sh's OWN timeout becomes a fallback; an outer
        // cancellation still propagates (issue #754, #674).
        withTimeoutOrNull(primaryTimeoutMs) { primary.fetch(domain) }
            ?: throw IOException(
                "crt.sh did not respond within ${primaryTimeoutMs / MS_PER_SECOND}s"
            )
    } catch (e: CancellationException) {
        throw e
    } catch (primaryError: Exception) {
        try {
            fallback.fetch(domain)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Both sources failed: surface the primary (crt.sh) error so the
            // monitor's warning wording stays accurate.
            throw primaryError
        }
    }

    companion object {
        /** crt.sh's share of the check's 60s budget; its own retries take ~13s. */
        const val DEFAULT_PRIMARY_TIMEOUT_MS = 20_000L
        private const val MS_PER_SECOND = 1_000L
    }
}
