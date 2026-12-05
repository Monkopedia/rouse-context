package com.rousecontext.tunnel

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.IOException
import java.security.cert.X509Certificate
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Certspotter source, in two roles.
 *
 * As a [CtKeyFactSource] it is the primary source of certificate keys and log times
 * for the CT key check (issue #754): with `expand=cert` each issuance carries the
 * certificate itself, so crt.sh entries (which list no key) are matched by serial
 * without a per-certificate crt.sh download.
 *
 * As a fallback [CtLogFetcher] it lists certificates
 * issued to the device's subdomain. Used by [CompositeCtLogFetcher] only after
 * the primary crt.sh source has already failed: crt.sh (community-run) returns
 * 502/503 for minutes at a time, outlasting [HttpCtLogFetcher]'s retry window,
 * which would otherwise surface a false "Could not reach CT log service" warning.
 *
 * Certspotter returns a JSON array of issuance objects, each with `pubkey_sha256`
 * (the SPKI digest [CtLogMonitor] matches against the key history) and a nested
 * `issuer.name` DN string. VERIFIED against live data: that string is
 * byte-identical to crt.sh's `issuer_name` (same `C=US, O=..., CN=...` DN order
 * and comma-space separators), so no normalization is needed -- we map each
 * issuance's `issuer.name` straight into a crt.sh-shaped [CtLogEntry.issuerName].
 * The translated JSON is then parsed by [CtLogMonitor] exactly as a crt.sh
 * response would be, keeping the monitor and the crt.sh path 100% untouched.
 *
 * Error handling mirrors [HttpCtLogFetcher]: a non-2xx status throws an
 * [IOException]; network errors propagate. No internal retry -- the composite
 * only reaches this source after crt.sh failed, and we stay within the 30s
 * security-check worker budget.
 */
class CertspotterCtLogFetcher(
    private val httpClient: HttpClient = RelayApiClient.createDefaultClient(),
    private val baseUrl: String = DEFAULT_CERTSPOTTER_URL
) : CtLogFetcher,
    CtKeyFactSource {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun fetch(domain: String): String {
        // Map each issuance into a crt.sh-shaped entry, plus the key facts the
        // monitor's SPKI check needs (issue #754): `pubkey_sha256` (SHA-256 of the
        // DER SPKI -- verified against an expanded live cert), the serial, and the
        // earliest SCT time embedded in the expanded cert. `id` stays 0 on purpose:
        // a Certspotter id is not a crt.sh id and must never reach the crt.sh
        // certificate download.
        val entries = issuances(domain).map { (issuance, cert) ->
            CtLogEntry(
                issuerName = issuance.issuer.name,
                notBefore = issuance.notBefore,
                notAfter = issuance.notAfter,
                serialNumber = cert?.let(CtCertificates::serialOf).orEmpty(),
                spkiSha256 = issuance.pubkeySha256 ?: cert?.let(CertKeyHistory::spkiSha256),
                loggedAtEpochMs = cert?.let(CtCertificates::earliestSctEpochMs)
            )
        }
        return json.encodeToString(entries)
    }

    /**
     * Key facts by serial, so crt.sh entries (which carry no key) can be classified
     * without downloading each certificate from crt.sh.
     */
    override suspend fun keyFacts(domain: String): Map<String, CtKeyFact> =
        issuances(domain).mapNotNull { (issuance, cert) ->
            if (cert == null) return@mapNotNull null
            val spki = issuance.pubkeySha256?.let(CertKeyHistory::normalize)
                ?: CertKeyHistory.spkiSha256(cert)
            CtCertificates.serialOf(cert) to
                CtKeyFact(spki, CtCertificates.earliestSctEpochMs(cert))
        }.toMap()

    private suspend fun issuances(
        domain: String
    ): List<Pair<CertspotterIssuance, X509Certificate?>> {
        val response = httpClient.get(baseUrl) {
            parameter("domain", domain)
            parameter("include_subdomains", "true")
            parameter("expand", "issuer")
            parameter("expand", "cert")
        }
        if (!response.status.isSuccess()) {
            throw IOException("certspotter returned HTTP ${response.status.value}")
        }
        return json.decodeFromString<List<CertspotterIssuance>>(response.bodyAsText())
            .map { it to it.cert?.data?.let(::parseCertOrNull) }
    }

    private fun parseCertOrNull(base64: String): X509Certificate? = try {
        CtCertificates.parse(Base64.getDecoder().decode(base64))
    } catch (e: CancellationException) {
        // Not reachable (no suspension point), kept for the #674 clause order.
        throw e
    } catch (_: Exception) {
        null
    }

    @Serializable
    private data class CertspotterIssuance(
        val issuer: CertspotterIssuer = CertspotterIssuer(),
        @SerialName("pubkey_sha256") val pubkeySha256: String? = null,
        @SerialName("not_before") val notBefore: String = "",
        @SerialName("not_after") val notAfter: String = "",
        val cert: CertspotterCert? = null
    )

    @Serializable
    private data class CertspotterIssuer(@SerialName("name") val name: String = "")

    @Serializable
    private data class CertspotterCert(val type: String = "", val data: String = "")

    companion object {
        /** Public Certspotter issuances query endpoint. */
        const val DEFAULT_CERTSPOTTER_URL = "https://api.certspotter.com/v1/issuances"
    }
}
