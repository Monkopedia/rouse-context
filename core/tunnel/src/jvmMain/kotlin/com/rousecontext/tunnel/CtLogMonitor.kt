package com.rousecontext.tunnel

import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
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
 *   even from an allowlisted CA. Entries logged before the install's first key are
 *   out of scope (the subdomain may have had a previous holder). An entry whose key
 *   cannot be read produces a [SecurityCheckResult.Warning].
 * - **Issuer:** every entry's issuer must be in [expectedIssuers].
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
class CtLogMonitor(
    private val certificateStore: CertificateStore,
    private val ctLogFetcher: CtLogFetcher,
    private val expectedIssuers: Set<String>,
    private val baseDomain: String,
    private val keyHistory: CertKeyHistory,
    private val certResolver: CtCertificateResolver,
    private val clock: () -> Long = System::currentTimeMillis
) {

    private val json = Json { ignoreUnknownKeys = true }

    /** crt.sh id -> SPKI. A logged certificate never changes, so entries never go stale. */
    private val spkiCache = ConcurrentHashMap<Long, String>()

    /**
     * Query CT logs for certificates issued to this device's subdomain and verify
     * each carries one of this install's keys and comes from an expected issuer.
     */
    suspend fun check(): SecurityCheckResult {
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
        } catch (e: Exception) {
            // No cancellation rethrow here on purpose: `decodeFromString` is not
            // a suspend function, so no coroutine cancellation can reach this
            // clause. A guard here would be dead code (issue #646).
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
        val keyCheck = checkKeys(entries)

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
                "Could not read the key of ${keyCheck.unverifiable.size} CT log " +
                    "certificate(s) for $domain: " +
                    keyCheck.unverifiable.joinToString { it.describe() }
            )
            else -> SecurityCheckResult.Verified
        }
    }

    /**
     * Issue #754: classify entries by SPKI against this install's key history.
     *
     * - The current stored cert's key is recorded first, so the first run after
     *   upgrade (and any renewal not yet recorded) is covered.
     * - Entries logged before the install's earliest recorded key are out of scope:
     *   subdomains are reused across installs (re-registration, and freed names are
     *   handed out again), so those certs belong to a previous holder. The CT log
     *   timestamp is preferred over `notBefore`, which the CA chooses.
     * - In-scope entries without an inline SPKI (crt.sh) are downloaded by crt.sh
     *   id, once per (issuer, serial) so a precert/cert pair costs one request.
     *   An entry whose key cannot be read is reported as unverifiable: never
     *   silently verified, never alerted.
     */
    private suspend fun checkKeys(entries: List<CtLogEntry>): KeyCheck {
        recordCurrentKey()
        val history = keyHistory.entries()
        if (history.isEmpty()) {
            // No certified key yet (provisioning pending): every logged cert predates
            // this install's first key, so there is nothing to compare.
            return KeyCheck(emptyList(), emptyList())
        }
        val knownKeys = history.map { it.spkiSha256 }.toSet()
        val installEpochMs = history.minOf { it.firstSeenEpochMs }

        val inScope = entries.filter { entry ->
            val loggedAt = entry.loggedAtEpochMs()
            loggedAt == null || loggedAt >= installEpochMs
        }
        val groups = inScope.groupBy { it.identityKey() }.values

        val foreign = mutableListOf<CtLogEntry>()
        val unverifiable = mutableListOf<CtLogEntry>()
        val budget = DownloadBudget(MAX_DOWNLOADS_PER_CHECK)
        for (group in groups) {
            val spki = group.firstNotNullOfOrNull { it.spkiSha256?.ifBlank { null } }
                ?.let(CertKeyHistory::normalize)
                ?: downloadSpki(group, budget)
            when {
                spki == null -> unverifiable += group.first()
                spki !in knownKeys -> foreign += group.first()
            }
        }
        return KeyCheck(foreign, unverifiable)
    }

    /**
     * Try each crt.sh id in [group] (a precert/cert pair) until one yields a key.
     * Entries without a crt.sh id, or past the per-check [budget], yield null.
     */
    private suspend fun downloadSpki(group: List<CtLogEntry>, budget: DownloadBudget): String? =
        group.asSequence()
            .filter { it.id > 0 }
            .takeWhile { budget.take() }
            .firstNotNullOfOrNull { resolveSpki(it.id) }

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

    private suspend fun resolveSpki(crtShId: Long): String? {
        spkiCache[crtShId]?.let { return it }
        return try {
            val der = certResolver.fetchCertificateDer(crtShId)
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            CertKeyHistory.spkiSha256(cert).also { spki ->
                if (spkiCache.size >= MAX_CACHED_SPKIS) spkiCache.clear()
                spkiCache[crtShId] = spki
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private class KeyCheck(val foreign: List<CtLogEntry>, val unverifiable: List<CtLogEntry>)

    private class DownloadBudget(private var remaining: Int) {
        fun take(): Boolean = (remaining > 0).also { if (it) remaining-- }
    }

    private companion object {
        /** Bound on crt.sh certificate downloads per check; the rest are unverifiable. */
        const val MAX_DOWNLOADS_PER_CHECK = 16

        /** Bound on the process-lifetime crt.sh id -> SPKI cache. */
        const val MAX_CACHED_SPKIS = 256
    }
}

/** Precert and final cert share issuer + serial (RFC 6962), hence one key. */
private fun CtLogEntry.identityKey(): Any =
    if (serialNumber.isBlank()) this else issuerName to serialNumber.lowercase()

private fun CtLogEntry.describe(): String = buildString {
    append(issuerName.ifBlank { "unknown issuer" })
    if (serialNumber.isNotBlank()) append(" serial ").append(serialNumber)
    if (id > 0) append(" (crt.sh ").append(id).append(')')
}

/**
 * When the entry reached the log: crt.sh's `entry_timestamp` (set by the log, so the
 * CA cannot backdate it), else `not_before` (Certspotter). Null when neither parses,
 * which keeps the entry in scope.
 */
internal fun CtLogEntry.loggedAtEpochMs(): Long? =
    parseCtTimestamp(entryTimestamp) ?: parseCtTimestamp(notBefore)

private fun parseCtTimestamp(value: String): Long? {
    if (value.isBlank()) return null
    return try {
        Instant.parse(value).toEpochMilli()
    } catch (_: DateTimeParseException) {
        try {
            // crt.sh omits the zone; its timestamps are UTC.
            LocalDateTime.parse(value).toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}

@Serializable
internal data class CtLogEntry(
    @SerialName("issuer_ca_id") val issuerCaId: Long = 0,
    @SerialName("issuer_name") val issuerName: String = "",
    @SerialName("common_name") val commonName: String = "",
    @SerialName("name_value") val nameValue: String = "",
    val id: Long = 0,
    @SerialName("entry_timestamp") val entryTimestamp: String = "",
    @SerialName("not_before") val notBefore: String = "",
    @SerialName("not_after") val notAfter: String = "",
    @SerialName("serial_number") val serialNumber: String = "",
    @SerialName("spki_sha256") val spkiSha256: String? = null
)
