package com.rousecontext.tunnel

import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Abstraction for fetching CT log data. In production, hits crt.sh over HTTPS.
 * In tests, returns canned responses.
 */
interface CtLogFetcher {
    /** Fetch CT log entries for [domain] as raw JSON. */
    suspend fun fetch(domain: String): String
}

/**
 * Monitors Certificate Transparency logs via crt.sh to detect unauthorized
 * certificate issuance for this device's subdomain.
 *
 * Two checks, both of which must pass (issue #754):
 * - **Key:** an entry is expected only when its SPKI is one of this install's
 *   certified keys ([keyHistory]). Any other key is an [SecurityCheckResult.Alert],
 *   even from an allowlisted CA. A foreign key whose log-assigned SCT time predates
 *   the install's first key is exempt (the subdomain may have had a previous holder).
 *   An entry whose key or log time cannot be read produces a
 *   [SecurityCheckResult.Warning]. See [CtKeyClassifier].
 * - **Issuer:** every entry's issuer must be in [expectedIssuers].
 *
 * The whole check is bounded by [timeBudgetMs]; overrunning it is a Warning.
 *
 * Network errors or malformed responses produce [SecurityCheckResult.Warning]
 * since the check cannot be completed.
 *
 * A **cancelled** check is not a degraded one and must not produce a Warning:
 * the check was never run, so there is nothing to report. Both suspend calls
 * below rethrow cancellation ahead of their broad catch (issue #646). The layer
 * directly beneath already does this -- see [CompositeCtLogFetcher] -- and
 * swallowing it one frame up would defeat that entirely.
 */
@Suppress("LongParameterList") // sources, cache, budget and clock are all test seams
class CtLogMonitor(
    private val certificateStore: CertificateStore,
    private val ctLogFetcher: CtLogFetcher,
    private val expectedIssuers: Set<String>,
    private val baseDomain: String,
    private val keyHistory: CertKeyHistory,
    private val certResolver: CtCertificateResolver,
    private val keyFactSource: CtKeyFactSource = CtKeyFactSource.NONE,
    private val keyFactCache: CtKeyFactCache = InMemoryCtKeyFactCache(),
    private val timeBudgetMs: Long = DEFAULT_TIME_BUDGET_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Query CT logs for certificates issued to this device's subdomain and verify
     * each carries one of this install's keys and comes from an expected issuer.
     */
    suspend fun check(): SecurityCheckResult = withTimeoutOrNull(timeBudgetMs) { runCheck() }
        ?: SecurityCheckResult.Warning(
            "CT log check did not finish within ${timeBudgetMs / MS_PER_SECOND}s"
        )

    // One early return and one cancellation rethrow per failure stage (#674, #754).
    @Suppress("ReturnCount", "ThrowsCount")
    private suspend fun runCheck(): SecurityCheckResult {
        val subdomain = try {
            certificateStore.getSubdomain()
        } catch (e: CancellationException) {
            // MUST stay above the broad catch: CancellationException is an
            // Exception on the JVM, so catching Exception alone would refile a
            // scope teardown as a user-facing security warning.
            throw e
        } catch (e: Exception) {
            return SecurityCheckResult.Warning(
                "Could not retrieve subdomain: ${e.message}"
            )
        }

        if (subdomain == null) {
            // Issue #228: no subdomain means the device has not yet completed
            // onboarding (or is between reinstall and re-onboarding). That is
            // not a security issue, so MUST NOT fire a user notification.
            return SecurityCheckResult.Skipped("No subdomain configured")
        }

        val domain = "$subdomain.$baseDomain"
        val responseBody: String
        try {
            responseBody = ctLogFetcher.fetch(domain)
        } catch (e: CancellationException) {
            // As above. CompositeCtLogFetcher rethrows cancellation from both
            // of its own catches; this is the frame that used to swallow it.
            throw e
        } catch (e: Exception) {
            return SecurityCheckResult.Warning(
                "Could not reach CT log service: ${e.message}"
            )
        }

        val entries: List<CtLogEntry>
        try {
            entries = json.decodeFromString<List<CtLogEntry>>(responseBody)
        } catch (e: CancellationException) {
            // `decodeFromString` does not suspend, so this cannot fire today; it
            // keeps the clause order the #674 gate requires if that ever changes.
            throw e
        } catch (e: Exception) {
            return SecurityCheckResult.Warning(
                "Malformed CT log response: ${e.message}"
            )
        }

        if (entries.isEmpty()) {
            return SecurityCheckResult.Verified
        }

        return classify(domain, entries)
    }

    /**
     * Issuer allowlist over EVERY entry (kept as an additional check, including entries
     * that predate this install) plus the SPKI check of [checkKeys]. An alert from
     * either wins over an unverifiable key (issue #754).
     */
    private suspend fun classify(domain: String, entries: List<CtLogEntry>): SecurityCheckResult {
        val unexpectedIssuers = entries
            .filter { it.issuerName !in expectedIssuers }
            .map { it.issuerName }
            .distinct()
        val keyCheck = checkKeys(domain, entries)

        val alerts = buildList {
            if (unexpectedIssuers.isNotEmpty()) {
                add("Unexpected certificate issuer(s) for $domain: $unexpectedIssuers")
            }
            if (keyCheck.foreign.isNotEmpty()) {
                add(
                    "Certificate(s) for $domain with a key this device never held: " +
                        keyCheck.foreign.joinToString { it.describe() }
                )
            }
        }
        return when {
            alerts.isNotEmpty() -> SecurityCheckResult.Alert(alerts.joinToString("; "))
            keyCheck.unverifiable.isNotEmpty() -> SecurityCheckResult.Warning(
                "Could not verify the key or log time of ${keyCheck.unverifiable.size} CT log " +
                    "certificate(s) for $domain: " +
                    keyCheck.unverifiable.joinToString { it.describe() }
            )
            else -> SecurityCheckResult.Verified
        }
    }

    /**
     * Issue #754: classify entries by SPKI against this install's key history; see
     * [CtKeyClassifier]. The current stored cert's key is recorded first, so the first
     * run after upgrade (and any renewal not yet recorded) is covered.
     */
    private suspend fun checkKeys(
        domain: String,
        entries: List<CtLogEntry>
    ): CtKeyClassifier.Result {
        recordCurrentKey()
        val history = keyHistory.entries()
        if (history.isEmpty()) {
            // No certified key yet (provisioning pending): nothing to compare against.
            return CtKeyClassifier.Result(emptyList(), emptyList())
        }
        return CtKeyClassifier(
            domain = domain,
            knownKeys = history.map { it.spkiSha256 }.toSet(),
            installEpochMs = history.minOf { it.firstSeenEpochMs },
            nowMs = clock(),
            keyFactSource = keyFactSource,
            cache = keyFactCache,
            resolver = certResolver
        ).classify(entries)
    }

    private suspend fun recordCurrentKey() {
        try {
            val pem = certificateStore.getCertificate() ?: return
            val leaf = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8)))
                as X509Certificate
            keyHistory.record(
                CertKeyHistory.spkiSha256(leaf),
                minOf(clock(), leaf.notBefore.time)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Unparseable or missing stored cert: nothing to record. The history
            // still holds whatever issuance and renewal recorded.
        }
    }

    private companion object {
        /**
         * Outer bound on one whole check: crt.sh with its retries (~13s), the
         * Certspotter fallback, and any certificate downloads.
         */
        const val DEFAULT_TIME_BUDGET_MS = 60_000L
        const val MS_PER_SECOND = 1_000L
    }
}

private fun CtLogEntry.describe(): String = buildString {
    append(issuerName.ifBlank { "unknown issuer" })
    if (serialNumber.isNotBlank()) append(" serial ").append(serialNumber)
    if (id > 0) append(" (crt.sh ").append(id).append(')')
}

@Serializable
internal data class CtLogEntry(
    @SerialName("issuer_ca_id") val issuerCaId: Long = 0,
    @SerialName("issuer_name") val issuerName: String = "",
    @SerialName("common_name") val commonName: String = "",
    @SerialName("name_value") val nameValue: String = "",
    val id: Long = 0,
    @SerialName("not_before") val notBefore: String = "",
    @SerialName("not_after") val notAfter: String = "",
    @SerialName("serial_number") val serialNumber: String = "",
    /** SHA-256 of the SPKI, when the source supplies it (Certspotter). Not a crt.sh field. */
    @SerialName("spki_sha256") val spkiSha256: String? = null,
    /** Earliest embedded SCT time, when the source has the cert (Certspotter). Not a crt.sh field. */
    @SerialName("logged_at_ms") val loggedAtEpochMs: Long? = null
)
