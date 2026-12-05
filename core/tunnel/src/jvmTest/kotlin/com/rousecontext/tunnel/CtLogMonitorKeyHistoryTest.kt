package com.rousecontext.tunnel

import java.io.IOException
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Issue #754: a CT log entry for the device hostname is expected only when its SPKI is
 * the device's current certificate key or one in the device's key history. Any other
 * SPKI is flagged -- including one issued by the same, allowlisted CA. The issuer
 * allowlist stays as an additional check, and #235's no-false-alert renewal behaviour
 * must hold.
 *
 * Fixtures use the real API shapes: live crt.sh `output=json` entries carry
 * `issuer_ca_id, issuer_name, common_name, name_value, id, not_before, not_after,
 * serial_number, result_count` and nothing else (no `entry_timestamp`, no key).
 * Entries are dated only by the log-assigned SCT timestamps embedded in the final
 * certificate, never by the CA-chosen `notBefore`.
 */
class CtLogMonitorKeyHistoryTest {

    private val gts = "C=US, O=Google Trust Services, CN=WR1"
    private val now = Instant.parse("2026-12-05T00:00:00Z").toEpochMilli()
    private val installEpoch = Instant.parse("2026-06-01T00:00:00Z").toEpochMilli()

    private fun daysFromNow(days: Long) = now + days * DAY_MS

    /** A crt.sh `output=json` entry, exactly the live field set. */
    private fun crtSh(
        id: Long,
        serial: String,
        notBeforeMs: Long = daysFromNow(-30),
        notAfterMs: Long = daysFromNow(60),
        issuer: String = gts
    ): String = """{"issuer_ca_id":183283,"issuer_name":"$issuer",
        "common_name":"*.abc123.rousecontext.com","name_value":"*.abc123.rousecontext.com",
        "id":$id,"not_before":"${crtShDate(notBeforeMs)}","not_after":"${crtShDate(notAfterMs)}",
        "serial_number":"$serial","result_count":2}"""

    private fun crtShFor(id: Long, cert: X509Certificate, issuer: String = gts) = crtSh(
        id = id,
        serial = CtTestCerts.serial(cert),
        notBeforeMs = cert.notBefore.time,
        notAfterMs = cert.notAfter.time,
        issuer = issuer
    )

    private inner class Harness(
        val entries: List<String>,
        val history: CertKeyHistory,
        val store: CertificateStore = SecurityCertificateStore(subdomain = "abc123"),
        val facts: Map<String, CtKeyFact>? = emptyMap(),
        val downloads: Map<Long, X509Certificate> = emptyMap(),
        val failingDownloads: Set<Long> = emptySet(),
        val cache: CtKeyFactCache = InMemoryCtKeyFactCache(),
        val timeBudgetMs: Long = 10_000
    ) {
        val downloaded = mutableListOf<Long>()
        var certspotterCalls = 0
        val monitor = CtLogMonitor(
            certificateStore = store,
            ctLogFetcher = FakeCtLogFetcher(response = entries.joinToString(",", "[", "]")),
            expectedIssuers = setOf(gts),
            baseDomain = "rousecontext.com",
            keyHistory = history,
            certResolver = { id ->
                downloaded += id
                if (id in failingDownloads) throw IOException("crt.sh returned HTTP 502")
                (downloads[id] ?: throw AssertionError("unexpected download of $id")).encoded
            },
            keyFactSource = {
                certspotterCalls++
                facts ?: throw IOException("certspotter down")
            },
            keyFactCache = cache,
            timeBudgetMs = timeBudgetMs,
            clock = { now }
        )

        suspend fun check() = monitor.check()
    }

    private fun history(vararg certs: X509Certificate) =
        InMemoryCertKeyHistory(certs.map { CertKeyRecord(CtTestCerts.spki(it), installEpoch) })

    private fun factFor(cert: X509Certificate) = CtCertificates.keyFact(cert)

    // --- certificates (keytool is slow: build each once) ---

    private val own = CtTestCerts.generate(
        notBeforeMs = daysFromNow(-30),
        sctTimestampsMs = listOf(daysFromNow(-30))
    )
    private val foreignLogged = CtTestCerts.generate(
        notBeforeMs = daysFromNow(-10),
        sctTimestampsMs = listOf(daysFromNow(-10) + 5_000, daysFromNow(-10))
    )

    @Test
    fun `same-issuer cert with a foreign SPKI is flagged`(): Unit = runBlocking {
        val h = Harness(
            entries = listOf(crtShFor(1, own), crtShFor(2, foreignLogged)),
            history = history(own),
            facts = mapOf(
                CtTestCerts.serial(own) to factFor(own),
                CtTestCerts.serial(foreignLogged) to factFor(foreignLogged)
            )
        )

        val result = h.check()

        assertIs<SecurityCheckResult.Alert>(result)
        assertTrue(result.reason.contains("key"), "must name the key mismatch: ${result.reason}")
        assertEquals(emptyList(), h.downloaded, "Certspotter facts make downloads unnecessary")
    }

    @Test
    fun `current-key cert is verified and the current key is recorded`(): Unit = runBlocking {
        val keyHistory = InMemoryCertKeyHistory()
        val h = Harness(
            entries = listOf(crtShFor(1, own)),
            history = keyHistory,
            store = PemCertificateStore("abc123", CtTestCerts.derToPem(own.encoded)),
            facts = mapOf(CtTestCerts.serial(own) to factFor(own))
        )

        assertEquals(SecurityCheckResult.Verified, h.check())
        assertEquals(listOf(CtTestCerts.spki(own)), keyHistory.entries().map { it.spkiSha256 })
    }

    @Test
    fun `historical-key cert is verified`(): Unit = runBlocking {
        val old = CtTestCerts.generate(notBeforeMs = daysFromNow(-80))
        val h = Harness(
            entries = listOf(crtShFor(1, old), crtShFor(2, own)),
            history = history(old, own),
            facts = mapOf(
                CtTestCerts.serial(old) to factFor(old),
                CtTestCerts.serial(own) to factFor(own)
            )
        )

        assertEquals(SecurityCheckResult.Verified, h.check())
    }

    @Test
    fun `renewal overlap does not alert (issue 235)`(): Unit = runBlocking {
        // Old cert still valid while the renewed one is logged; precert + cert pairs.
        val old = CtTestCerts.generate(notBeforeMs = daysFromNow(-70))
        val renewed = CtTestCerts.generate(notBeforeMs = daysFromNow(-5))
        val h = Harness(
            entries = listOf(
                crtShFor(1, old),
                crtShFor(2, old),
                crtShFor(3, renewed),
                crtShFor(4, renewed)
            ),
            history = history(old, renewed),
            facts = mapOf(
                CtTestCerts.serial(old) to factFor(old),
                CtTestCerts.serial(renewed) to factFor(renewed)
            )
        )

        assertEquals(SecurityCheckResult.Verified, h.check())
    }

    @Test
    fun `foreign cert logged before this install's first key is not flagged`(): Unit = runBlocking {
        // Reused subdomain: a previous holder's still-valid cert, SCT-dated pre-install.
        val previousHolder = CtTestCerts.generate(
            notBeforeMs = installEpoch - 20 * DAY_MS,
            validityDays = 365,
            sctTimestampsMs = listOf(installEpoch - 20 * DAY_MS)
        )
        val h = Harness(
            entries = listOf(crtShFor(1, previousHolder), crtShFor(2, own)),
            history = history(own),
            facts = mapOf(
                CtTestCerts.serial(previousHolder) to factFor(previousHolder),
                CtTestCerts.serial(own) to factFor(own)
            )
        )

        assertEquals(SecurityCheckResult.Verified, h.check())
    }

    @Test
    fun `backdated notBefore does not exempt a cert the log saw after install`(): Unit =
        runBlocking {
            // notBefore is the CA's choice; the SCT timestamp is the log's.
            val backdated = CtTestCerts.generate(
                notBeforeMs = installEpoch - 100 * DAY_MS,
                validityDays = 365,
                sctTimestampsMs = listOf(daysFromNow(-3))
            )
            val viaDownload = Harness(
                entries = listOf(crtShFor(77, backdated)),
                history = history(own),
                facts = null,
                downloads = mapOf(77L to backdated)
            )
            val viaCertspotter = Harness(
                entries = listOf(crtShFor(77, backdated)),
                history = history(own),
                facts = mapOf(CtTestCerts.serial(backdated) to factFor(backdated))
            )

            assertIs<SecurityCheckResult.Alert>(viaDownload.check())
            assertIs<SecurityCheckResult.Alert>(viaCertspotter.check())
        }

    @Test
    fun `foreign cert with no log time anywhere is flagged, not exempted`(): Unit = runBlocking {
        // Only a precertificate exists (no SCTs), backdated before the install.
        val precertOnly = CtTestCerts.generate(
            notBeforeMs = installEpoch - 100 * DAY_MS,
            validityDays = 365,
            precert = true
        )
        val h = Harness(
            entries = listOf(crtShFor(5, precertOnly)),
            history = history(own),
            facts = null,
            downloads = mapOf(5L to precertOnly)
        )

        assertIs<SecurityCheckResult.Alert>(h.check())
    }

    @Test
    fun `foreign cert whose log time could not be fetched is a warning`(): Unit = runBlocking {
        val precert = CtTestCerts.generate(
            notBeforeMs = daysFromNow(-200),
            validityDays = 365,
            precert = true
        )
        val h = Harness(
            // precert (id 5) downloads fine, final cert (id 6) fails: undecidable.
            entries = listOf(crtShFor(5, precert), crtShFor(6, precert)),
            history = history(own),
            facts = null,
            downloads = mapOf(5L to precert),
            failingDownloads = setOf(6L)
        )

        assertIs<SecurityCheckResult.Warning>(h.check())
    }

    @Test
    fun `steady state contacts crt sh search only - no Certspotter, no downloads`(): Unit =
        runBlocking {
            // Privacy (#892 review): with nothing new logged, a check must make exactly
            // the request it made before #754 -- the crt.sh search -- and nothing else.
            val cache = InMemoryCtKeyFactCache()
            val first = Harness(
                entries = listOf(crtShFor(1, own), crtShFor(2, own)),
                history = history(own),
                facts = mapOf(CtTestCerts.serial(own) to factFor(own)),
                cache = cache
            )
            assertEquals(SecurityCheckResult.Verified, first.check())
            assertEquals(1, first.certspotterCalls, "a new cert is looked up once")

            val steady = Harness(
                entries = listOf(crtShFor(1, own), crtShFor(2, own)),
                history = history(own),
                facts = mapOf(CtTestCerts.serial(own) to factFor(own)),
                cache = cache
            )
            assertEquals(SecurityCheckResult.Verified, steady.check())
            assertEquals(0, steady.certspotterCalls)
            assertEquals(emptyList(), steady.downloaded)
        }

    @Test
    fun `expired uncached certs do not trigger a Certspotter lookup`(): Unit = runBlocking {
        val h = Harness(
            entries = listOf(
                crtSh(
                    9,
                    serial = "0a",
                    notBeforeMs = daysFromNow(-200),
                    notAfterMs = daysFromNow(-110)
                )
            ),
            history = history(own),
            facts = emptyMap()
        )

        assertEquals(SecurityCheckResult.Verified, h.check())
        assertEquals(0, h.certspotterCalls)
    }

    @Test
    fun `a fake old-dated SCT next to real ones does not exempt a foreign cert`(): Unit =
        runBlocking {
            // A malicious CA can embed an extra SCT dated before the install. Clients
            // ignore an SCT whose signature doesn't verify; we don't verify, so the
            // LATEST SCT dates the entry.
            val withFakeSct = CtTestCerts.generate(
                notBeforeMs = daysFromNow(-3),
                sctTimestampsMs = listOf(
                    daysFromNow(-3),
                    daysFromNow(-3) + 1_000,
                    installEpoch - 300 * DAY_MS // fake
                )
            )
            val h = Harness(
                entries = listOf(crtShFor(5, withFakeSct)),
                history = history(own),
                facts = null,
                downloads = mapOf(5L to withFakeSct)
            )

            assertIs<SecurityCheckResult.Alert>(h.check())
        }

    @Test
    fun `crt sh entries are classified from Certspotter facts without downloads`(): Unit =
        runBlocking {
            val h = Harness(
                entries = listOf(crtShFor(1, own), crtShFor(2, own)),
                history = history(own),
                facts = mapOf(CtTestCerts.serial(own) to factFor(own))
            )

            assertEquals(SecurityCheckResult.Verified, h.check())
            assertEquals(emptyList(), h.downloaded)
        }

    @Test
    fun `Certspotter down - download once per pair, then never again`(): Unit = runBlocking {
        val cache = InMemoryCtKeyFactCache()
        val first = Harness(
            entries = listOf(crtShFor(41, own), crtShFor(42, own)),
            history = history(own),
            facts = null,
            downloads = mapOf(41L to own, 42L to own),
            cache = cache
        )
        assertEquals(SecurityCheckResult.Verified, first.check())
        assertEquals(1, first.downloaded.size, "precert/cert pair costs one download")

        val second = Harness(
            entries = listOf(crtShFor(41, own), crtShFor(42, own)),
            history = history(own),
            facts = null,
            cache = cache
        )
        assertEquals(SecurityCheckResult.Verified, second.check())
        assertEquals(emptyList(), second.downloaded, "persisted cache: fetched at most once ever")
    }

    @Test
    fun `expired certs are never downloaded`(): Unit = runBlocking {
        val h = Harness(
            entries = listOf(
                crtSh(
                    9,
                    serial = "0a",
                    notBeforeMs = daysFromNow(-200),
                    notAfterMs = daysFromNow(-110)
                )
            ),
            history = history(own),
            facts = null
        )

        assertEquals(SecurityCheckResult.Verified, h.check())
        assertEquals(emptyList(), h.downloaded)
    }

    @Test
    fun `years of renewal history never reach the download cap`(): Unit = runBlocking {
        // 20 expired renewals (precert + cert each) plus the live pair, Certspotter down.
        val expired = (1..20).flatMap { n ->
            val nb = daysFromNow(-60L * n - 100)
            listOf(
                crtSh(1000L + 2 * n, "%02x".format(n), nb, nb + 90 * DAY_MS),
                crtSh(1001L + 2 * n, "%02x".format(n), nb, nb + 90 * DAY_MS)
            )
        }
        val h = Harness(
            entries = expired + listOf(crtShFor(1, own), crtShFor(2, own)),
            history = history(own),
            facts = null,
            downloads = mapOf(1L to own, 2L to own)
        )

        assertEquals(SecurityCheckResult.Verified, h.check())
        assertEquals(1, h.downloaded.size)
    }

    @Test
    fun `SPKI unavailable is a warning - neither verified nor alert`(): Unit = runBlocking {
        val h = Harness(
            entries = listOf(crtSh(42, serial = "0c")),
            history = history(own),
            facts = null,
            failingDownloads = setOf(42L)
        )

        assertIs<SecurityCheckResult.Warning>(h.check())
    }

    @Test
    fun `alert outranks an unresolvable entry`(): Unit = runBlocking {
        val h = Harness(
            entries = listOf(crtSh(42, serial = "0d"), crtShFor(43, foreignLogged)),
            history = history(own),
            facts = mapOf(CtTestCerts.serial(foreignLogged) to factFor(foreignLogged)),
            failingDownloads = setOf(42L)
        )

        assertIs<SecurityCheckResult.Alert>(h.check())
    }

    @Test
    fun `pre-install bad issuer still alerts`(): Unit = runBlocking {
        val h = Harness(
            entries = listOf(
                crtSh(
                    1,
                    "0e",
                    daysFromNow(-400),
                    daysFromNow(-310),
                    issuer = "C=CN, O=Shady CA, CN=Evil"
                )
            ),
            history = history(own),
            facts = null
        )

        assertIs<SecurityCheckResult.Alert>(h.check())
    }

    @Test
    fun `whole check is bounded by a time budget`(): Unit = runBlocking {
        val monitor = CtLogMonitor(
            certificateStore = SecurityCertificateStore(subdomain = "abc123"),
            ctLogFetcher = FakeCtLogFetcher(response = "[${crtSh(42, "0f")}]"),
            expectedIssuers = setOf(gts),
            baseDomain = "rousecontext.com",
            keyHistory = history(own),
            certResolver = { awaitCancellation() },
            keyFactSource = { throw IOException("down") },
            keyFactCache = InMemoryCtKeyFactCache(),
            timeBudgetMs = 200,
            clock = { now }
        )

        assertIs<SecurityCheckResult.Warning>(monitor.check())
    }

    @Test
    fun `cancelling the check's scope propagates instead of reporting a warning`(): Unit =
        runBlocking {
            // The 60s budget (withTimeoutOrNull) turns ITS OWN timeout into a Warning;
            // cancellation of the caller's scope must still propagate (#674).
            val downloadStarted = CompletableDeferred<Unit>()
            val monitor = CtLogMonitor(
                certificateStore = SecurityCertificateStore(subdomain = "abc123"),
                ctLogFetcher = FakeCtLogFetcher(response = "[${crtSh(42, "11")}]"),
                expectedIssuers = setOf(gts),
                baseDomain = "rousecontext.com",
                keyHistory = history(own),
                certResolver = {
                    downloadStarted.complete(Unit)
                    awaitCancellation()
                },
                keyFactSource = { emptyMap() },
                keyFactCache = InMemoryCtKeyFactCache(),
                timeBudgetMs = 60_000,
                clock = { now }
            )
            var result: SecurityCheckResult? = null

            val job = launch { result = monitor.check() }
            downloadStarted.await()
            job.cancelAndJoin()

            assertTrue(job.isCancelled)
            assertEquals(null, result, "a cancelled check must not produce a result")
        }

    @Test
    fun `cancellation from the resolver propagates`(): Unit = runBlocking {
        val monitor = CtLogMonitor(
            certificateStore = SecurityCertificateStore(subdomain = "abc123"),
            ctLogFetcher = FakeCtLogFetcher(response = "[${crtSh(42, "10")}]"),
            expectedIssuers = setOf(gts),
            baseDomain = "rousecontext.com",
            keyHistory = history(own),
            certResolver = { throw CancellationException("scope torn down") },
            keyFactSource = { emptyMap() },
            keyFactCache = InMemoryCtKeyFactCache(),
            clock = { now }
        )

        assertFailsWith<CancellationException> { monitor.check() }
    }

    @Test
    fun `latest embedded SCT is the log time and precerts have none`() {
        assertEquals(daysFromNow(-10) + 5_000, CtCertificates.latestSctEpochMs(foreignLogged))
        val precert = CtTestCerts.generate(precert = true)
        assertEquals(null, CtCertificates.latestSctEpochMs(precert))
    }

    @Test
    fun `history merge keeps earliest first-seen and is bounded`() {
        var records = emptyList<CertKeyRecord>()
        records = CertKeyHistory.merge(records, "AA:BB", 200)
        records = CertKeyHistory.merge(records, "aabb", 100)
        assertEquals(listOf(CertKeyRecord("aabb", 100)), records)

        repeat(CertKeyHistory.MAX_ENTRIES + 5) { i ->
            records = CertKeyHistory.merge(records, "%064x".format(i), 1_000L + i)
        }
        assertEquals(CertKeyHistory.MAX_ENTRIES, records.size)
        assertTrue(records.none { it.spkiSha256 == "aabb" }, "oldest key is evicted first")
    }

    /** Store whose current PEM cert can be swapped, as a renewal does. */
    private class PemCertificateStore(subdomain: String, var pem: String) :
        CertificateStore by SecurityCertificateStore(subdomain = subdomain) {
        override suspend fun getCertificate(): String = pem
    }

    private companion object {
        const val DAY_MS = 86_400_000L

        fun crtShDate(epochMs: Long): String = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(epochMs))
    }
}
