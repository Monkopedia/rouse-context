package com.rousecontext.tunnel

import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Issue #754: a CT log entry for the device hostname is expected only when its SPKI is
 * the device's current certificate key or one in the device's key history. Any other
 * SPKI is flagged -- including one issued by the same, allowlisted CA. The issuer
 * allowlist stays as an additional check, and #235's no-false-alert renewal behaviour
 * must hold.
 */
class CtLogMonitorKeyHistoryTest {

    private val gts = "C=US, O=Google Trust Services, CN=WR1"
    private val expectedIssuers = setOf(gts)

    private val installEpoch = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
    private val keyA = "aa".repeat(32)
    private val keyB = "bb".repeat(32)
    private val foreignKey = "ff".repeat(32)

    private fun entry(
        id: Long = 0,
        issuer: String = gts,
        spki: String? = null,
        entryTimestamp: String = "2026-03-01T00:00:00.123",
        notBefore: String = "2026-03-01T00:00:00",
        serial: String = ""
    ): String {
        val spkiField = if (spki == null) "" else ""","spki_sha256":"$spki""""
        return """{"issuer_ca_id":1,"issuer_name":"$issuer",
            "common_name":"*.abc123.rousecontext.com","name_value":"*.abc123.rousecontext.com",
            "id":$id,"entry_timestamp":"$entryTimestamp","not_before":"$notBefore",
            "not_after":"2026-06-01T00:00:00","serial_number":"$serial"$spkiField}"""
    }

    private fun monitor(
        entries: List<String>,
        history: CertKeyHistory,
        store: CertificateStore = SecurityCertificateStore(subdomain = "abc123"),
        resolver: CtCertificateResolver = CtCertificateResolver {
            throw AssertionError("resolver must not be called for entries carrying an SPKI")
        }
    ) = CtLogMonitor(
        certificateStore = store,
        ctLogFetcher = FakeCtLogFetcher(response = entries.joinToString(",", "[", "]")),
        expectedIssuers = expectedIssuers,
        baseDomain = "rousecontext.com",
        keyHistory = history,
        certResolver = resolver
    )

    private fun history(vararg keys: Pair<String, Long>) =
        InMemoryCertKeyHistory(keys.map { CertKeyRecord(it.first, it.second) })

    @Test
    fun `same-issuer cert with a foreign SPKI is flagged`(): Unit = runBlocking {
        val result = monitor(
            entries = listOf(
                entry(id = 1, spki = keyA, serial = "01"),
                entry(id = 2, spki = foreignKey, serial = "02")
            ),
            history = history(keyA to installEpoch)
        ).check()

        assertIs<SecurityCheckResult.Alert>(result)
        assertTrue(
            result.reason.contains("key"),
            "alert must name the key mismatch, not an issuer: ${result.reason}"
        )
    }

    @Test
    fun `current-key cert is verified and the current key is recorded`(): Unit = runBlocking {
        val current = generateCert(startDate = "2026/02/01 00:00:00")
        val currentSpki = CertKeyHistory.spkiSha256(current)
        val keyHistory = InMemoryCertKeyHistory()
        val store = PemCertificateStore(subdomain = "abc123", pem = derToPem(current.encoded))

        val result = monitor(
            entries = listOf(entry(id = 1, spki = currentSpki, serial = "01")),
            history = keyHistory,
            store = store
        ).check()

        assertEquals(SecurityCheckResult.Verified, result)
        assertEquals(
            listOf(currentSpki),
            keyHistory.entries().map { it.spkiSha256 },
            "first run after upgrade must seed the history with the current key"
        )
    }

    @Test
    fun `historical-key cert is verified`(): Unit = runBlocking {
        val result = monitor(
            entries = listOf(
                entry(id = 1, spki = keyA, serial = "01", entryTimestamp = "2026-01-02T00:00:00"),
                entry(id = 2, spki = keyB, serial = "02", entryTimestamp = "2026-05-01T00:00:00")
            ),
            history = history(keyA to installEpoch, keyB to installEpoch + DAY_MS * 100)
        ).check()

        assertEquals(SecurityCheckResult.Verified, result)
    }

    @Test
    fun `renewal overlap with old and new certs both logged does not alert (issue 235)`(): Unit =
        runBlocking {
            // Renewal: the old cert is still valid when the new one is logged. Both keys
            // are in the history (and the device normally renews with the same key).
            val result = monitor(
                entries = listOf(
                    entry(
                        id = 1,
                        spki = keyA,
                        serial = "01",
                        entryTimestamp = "2026-01-02T00:00:00"
                    ),
                    entry(
                        id = 2,
                        spki = keyA,
                        serial = "01",
                        entryTimestamp = "2026-01-02T00:00:01"
                    ),
                    entry(
                        id = 3,
                        spki = keyA,
                        serial = "02",
                        entryTimestamp = "2026-03-01T00:00:00"
                    ),
                    entry(
                        id = 4,
                        spki = keyB,
                        serial = "03",
                        entryTimestamp = "2026-03-02T00:00:00"
                    )
                ),
                history = history(keyA to installEpoch, keyB to installEpoch + DAY_MS * 60)
            ).check()

            assertEquals(SecurityCheckResult.Verified, result)
        }

    @Test
    fun `renewal stored by the store is recorded before the next check`(): Unit = runBlocking {
        // A renewal swaps the stored cert. The monitor records whatever cert is current,
        // so a renewed key is in the history on the very next check even if nothing else
        // recorded it.
        val old = generateCert(startDate = "2026/01/01 00:00:00")
        val renewed = generateCert(startDate = "2026/03/01 00:00:00")
        val keyHistory = InMemoryCertKeyHistory()
        val store = PemCertificateStore(subdomain = "abc123", pem = derToPem(old.encoded))
        val entries = listOf(
            entry(id = 1, spki = CertKeyHistory.spkiSha256(old), serial = "01"),
            entry(id = 2, spki = CertKeyHistory.spkiSha256(renewed), serial = "02")
        )
        monitor(entries, keyHistory, store).check()
        store.pem = derToPem(renewed.encoded)

        val result = monitor(entries, keyHistory, store).check()

        assertEquals(SecurityCheckResult.Verified, result)
    }

    @Test
    fun `foreign-key entry logged before this install's first key is not flagged`(): Unit =
        runBlocking {
            // A reused subdomain: a previous install held it and its certs are in CT.
            val result = monitor(
                entries = listOf(
                    entry(
                        id = 1,
                        spki = foreignKey,
                        serial = "01",
                        entryTimestamp = "2025-06-01T00:00:00",
                        notBefore = "2025-06-01T00:00:00"
                    ),
                    entry(id = 2, spki = keyA, serial = "02")
                ),
                history = history(keyA to installEpoch)
            ).check()

            assertEquals(SecurityCheckResult.Verified, result)
        }

    @Test
    fun `pre-install entry from an unexpected issuer still alerts`(): Unit = runBlocking {
        // The issuer allowlist stays an additional check over every entry.
        val result = monitor(
            entries = listOf(
                entry(
                    id = 1,
                    issuer = "C=CN, O=Shady CA, CN=Evil",
                    spki = foreignKey,
                    entryTimestamp = "2025-06-01T00:00:00",
                    notBefore = "2025-06-01T00:00:00"
                )
            ),
            history = history(keyA to installEpoch)
        ).check()

        assertIs<SecurityCheckResult.Alert>(result)
    }

    @Test
    fun `log timestamp wins over a backdated notBefore`(): Unit = runBlocking {
        // notBefore is chosen by the CA; the CT log timestamp is not. A foreign cert
        // backdated to before the install but logged after it is still flagged.
        val result = monitor(
            entries = listOf(
                entry(
                    id = 1,
                    spki = foreignKey,
                    entryTimestamp = "2026-04-01T00:00:00",
                    notBefore = "2025-01-01T00:00:00"
                )
            ),
            history = history(keyA to installEpoch)
        ).check()

        assertIs<SecurityCheckResult.Alert>(result)
    }

    @Test
    fun `crt sh entry without SPKI is resolved by id - own key verified`(): Unit = runBlocking {
        val own = generateCert()
        val fetched = mutableListOf<Long>()
        val result = monitor(
            entries = listOf(
                // precertificate and final certificate share a serial: one download.
                entry(id = 41, serial = "0a"),
                entry(id = 42, serial = "0a")
            ),
            history = history(CertKeyHistory.spkiSha256(own) to installEpoch),
            resolver = { id ->
                fetched += id
                own.encoded
            }
        ).check()

        assertEquals(SecurityCheckResult.Verified, result)
        assertEquals(1, fetched.size, "precert/cert pair must cost one download: $fetched")
    }

    @Test
    fun `crt sh entry without SPKI is resolved by id - foreign key flagged`(): Unit = runBlocking {
        val foreign = generateCert()
        val result = monitor(
            entries = listOf(entry(id = 42, serial = "0b")),
            history = history(keyA to installEpoch),
            resolver = { foreign.encoded }
        ).check()

        assertIs<SecurityCheckResult.Alert>(result)
    }

    @Test
    fun `SPKI unavailable is a warning - neither verified nor alert`(): Unit = runBlocking {
        val result = monitor(
            entries = listOf(entry(id = 42, serial = "0c")),
            history = history(keyA to installEpoch),
            resolver = { throw IOException("crt.sh returned HTTP 502") }
        ).check()

        assertIs<SecurityCheckResult.Warning>(result)
    }

    @Test
    fun `entry with neither SPKI nor crt sh id is a warning`(): Unit = runBlocking {
        val result = monitor(
            entries = listOf(entry(id = 0)),
            history = history(keyA to installEpoch)
        ).check()

        assertIs<SecurityCheckResult.Warning>(result)
    }

    @Test
    fun `alert outranks an unresolvable entry`(): Unit = runBlocking {
        val result = monitor(
            entries = listOf(
                entry(id = 42, serial = "0d"),
                entry(id = 0, spki = foreignKey, serial = "0e")
            ),
            history = history(keyA to installEpoch),
            resolver = { throw IOException("down") }
        ).check()

        assertIs<SecurityCheckResult.Alert>(result)
    }

    @Test
    fun `pre-install entries are not downloaded`(): Unit = runBlocking {
        val result = monitor(
            entries = listOf(
                entry(
                    id = 7,
                    serial = "01",
                    entryTimestamp = "2025-06-01T00:00:00",
                    notBefore = "2025-06-01T00:00:00"
                )
            ),
            history = history(keyA to installEpoch)
        ).check()

        assertEquals(SecurityCheckResult.Verified, result)
    }

    @Test
    fun `cancellation from the resolver propagates`(): Unit = runBlocking {
        val m = monitor(
            entries = listOf(entry(id = 42, serial = "0f")),
            history = history(keyA to installEpoch),
            resolver = { throw CancellationException("scope torn down") }
        )

        assertFailsWith<CancellationException> { m.check() }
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

        fun derToPem(der: ByteArray): String = "-----BEGIN CERTIFICATE-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) +
            "\n-----END CERTIFICATE-----\n"

        fun generateCert(startDate: String? = null): X509Certificate {
            val file = File.createTempFile("ct-key-", ".p12")
            file.delete()
            val args = mutableListOf(
                "keytool", "-genkeypair", "-alias", "k",
                // RSA, not EC: keytool's EC path is less portable across CI JDKs.
                "-keyalg", "RSA", "-keysize", "2048",
                "-sigalg", "SHA256withRSA",
                "-dname", "CN=*.abc123.rousecontext.com",
                "-validity", "90",
                "-storetype", "PKCS12", "-keystore", file.absolutePath,
                "-storepass", "test123", "-keypass", "test123"
            )
            if (startDate != null) args += listOf("-startdate", startDate)
            val process = ProcessBuilder(args).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            require(process.waitFor() == 0) { "keytool failed: $output" }
            val keyStore = KeyStore.getInstance("PKCS12")
            file.inputStream().use { keyStore.load(it, "test123".toCharArray()) }
            file.delete()
            return keyStore.getCertificate("k") as X509Certificate
        }
    }
}
