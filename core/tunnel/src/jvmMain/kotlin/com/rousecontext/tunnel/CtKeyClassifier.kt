package com.rousecontext.tunnel

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CancellationException

/**
 * The SPKI half of the CT check (issue #754).
 *
 * For each logged certificate (a precert/cert pair counts once, grouped by serial):
 * 1. Find its key: inline on the entry (Certspotter listing) or the durable crt.sh-id
 *    cache first, with no request; expired certificates stop there. Otherwise
 *    Certspotter's per-serial facts (one request per check, only when something is
 *    missing), and a crt.sh download only as a last resort.
 * 2. A key in [knownKeys] is expected.
 * 3. A foreign key is exempt only if a log-assigned SCT timestamp shows it was logged
 *    before [installEpochMs] (a previous holder of a reused subdomain). `notBefore` is
 *    never used for this: the CA chooses it. With no SCT time anywhere it is flagged;
 *    if the time could not be fetched it is unverifiable.
 */
internal class CtKeyClassifier(
    private val domain: String,
    private val knownKeys: Set<String>,
    private val installEpochMs: Long,
    private val nowMs: Long,
    private val keyFactSource: CtKeyFactSource,
    private val cache: CtKeyFactCache,
    private val resolver: CtCertificateResolver
) {
    class Result(val foreign: List<CtLogEntry>, val unverifiable: List<CtLogEntry>)

    private var certspotterFacts: Map<String, CtKeyFact>? = null
    private var downloadsLeft = MAX_DOWNLOADS_PER_CHECK

    suspend fun classify(entries: List<CtLogEntry>): Result {
        val foreign = mutableListOf<CtLogEntry>()
        val unverifiable = mutableListOf<CtLogEntry>()
        for (group in entries.groupBy { it.groupKey() }.values) {
            when (classifyGroup(group)) {
                Verdict.EXPECTED -> Unit
                Verdict.FOREIGN -> foreign += group.first()
                Verdict.UNVERIFIABLE -> unverifiable += group.first()
            }
        }
        return Result(foreign, unverifiable)
    }

    private enum class Verdict { EXPECTED, FOREIGN, UNVERIFIABLE }

    private suspend fun classifyGroup(group: List<CtLogEntry>): Verdict {
        var fact = localFact(group)
        var failed = false
        if (fact == null) {
            val expired = group.all { e -> parseCtDate(e.notAfter)?.let { it < nowMs } == true }
            // Expired and never seen: out of scope, and not worth a third-party request.
            if (expired) return Verdict.EXPECTED
            fact = certspotterFact(group)
            if (fact == null) {
                val attempt = download(group, needTime = false)
                fact = attempt.fact
                failed = attempt.failed
            }
        }
        return when {
            fact == null -> Verdict.UNVERIFIABLE
            fact.spkiSha256 in knownKeys -> Verdict.EXPECTED
            else -> classifyForeign(group, fact, failed)
        }
    }

    private suspend fun classifyForeign(
        group: List<CtLogEntry>,
        fact: CtKeyFact,
        earlierDownloadFailed: Boolean
    ): Verdict {
        var loggedAt = fact.loggedAtEpochMs
            ?: certspotterFact(group)?.takeIf { it.spkiSha256 == fact.spkiSha256 }?.loggedAtEpochMs
        var failed = earlierDownloadFailed
        if (loggedAt == null) {
            // Only a precert seen so far: the final cert in the pair carries the SCTs.
            val attempt = download(group, needTime = true)
            loggedAt = attempt.fact?.loggedAtEpochMs
            failed = failed || attempt.failed
        }
        return when {
            loggedAt != null && loggedAt < installEpochMs -> Verdict.EXPECTED
            loggedAt == null && failed -> Verdict.UNVERIFIABLE
            else -> Verdict.FOREIGN
        }
    }

    /**
     * Key fact with no network request: inline on the entry, or from the durable cache
     * (preferring one that carries a log time). The steady-state path: once every live
     * certificate is cached, a check makes no request beyond the crt.sh search.
     */
    private suspend fun localFact(group: List<CtLogEntry>): CtKeyFact? =
        group.firstNotNullOfOrNull { it.inlineFact() }
            ?: group.filter { it.id > 0 }
                .mapNotNull { cache.get(it.id) }
                .maxByOrNull { if (it.loggedAtEpochMs != null) 1 else 0 }

    /**
     * Certspotter's fact for this group's serial. Certspotter is queried at most once
     * per check, and only when a live certificate is missing from the cache; the
     * result is cached under the group's crt.sh ids so it is never asked again.
     */
    private suspend fun certspotterFact(group: List<CtLogEntry>): CtKeyFact? {
        val serial = group.first().serialNumber.takeIf { it.isNotBlank() }
            ?.let(CtCertificates::normalizeSerial) ?: return null
        val fact = certspotterFacts()[serial] ?: return null
        group.filter { it.id > 0 }.forEach { cache.put(it.id, fact) }
        return fact
    }

    private suspend fun certspotterFacts(): Map<String, CtKeyFact> = certspotterFacts ?: try {
        keyFactSource.keyFacts(domain)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Certspotter is an optimisation here; crt.sh downloads are the fallback.
        emptyMap()
    }.also { certspotterFacts = it }

    private class Attempt(val fact: CtKeyFact?, val failed: Boolean)

    /**
     * Download crt.sh ids in [group] until one yields a key (or, with [needTime], an
     * SCT time). Results are cached durably, so each id is fetched at most once.
     */
    private suspend fun download(group: List<CtLogEntry>, needTime: Boolean): Attempt {
        var failed = false
        var found: CtKeyFact? = null
        for (entry in group.filter { it.id > 0 }) {
            val cached = cache.get(entry.id)
            val fact = cached ?: fetch(entry.id).also { if (it == null) failed = true }
            if (fact != null) found = fact
            val satisfied = fact != null && (!needTime || fact.loggedAtEpochMs != null)
            if (satisfied) return Attempt(fact, failed = false)
        }
        // Entries with no crt.sh id at all cannot be looked up: treat as a failure.
        if (group.none { it.id > 0 }) failed = true
        return Attempt(found, failed)
    }

    private suspend fun fetch(crtShId: Long): CtKeyFact? {
        if (downloadsLeft <= 0) return null
        downloadsLeft--
        return try {
            val fact = CtCertificates.keyFact(
                CtCertificates.parse(resolver.fetchCertificateDer(crtShId))
            )
            cache.put(crtShId, fact)
            fact
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        /**
         * Safety bound on crt.sh downloads per check. Only unexpired, uncached certs
         * with no Certspotter fact are downloaded, and each id at most once ever, so
         * normal renewal history (one or two live serials) never comes close.
         */
        const val MAX_DOWNLOADS_PER_CHECK = 16
    }
}

private fun CtLogEntry.inlineFact(): CtKeyFact? = spkiSha256?.takeIf { it.isNotBlank() }
    ?.let { CtKeyFact(CertKeyHistory.normalize(it), loggedAtEpochMs) }

/** Precert and final cert share a serial (RFC 6962): one group, one key. */
private fun CtLogEntry.groupKey(): Any =
    if (serialNumber.isBlank()) this else CtCertificates.normalizeSerial(serialNumber)

/** crt.sh dates have no zone (UTC); Certspotter's are ISO instants. */
internal fun parseCtDate(value: String): Long? {
    if (value.isBlank()) return null
    return try {
        Instant.parse(value).toEpochMilli()
    } catch (_: DateTimeParseException) {
        try {
            LocalDateTime.parse(value).toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
