package com.rousecontext.tunnel

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.IOException
import java.util.Base64

/**
 * Downloads the certificate (or precertificate) behind a CT log entry so
 * [CtLogMonitor] can read its SPKI (issue #754).
 *
 * crt.sh's `output=json` search lists issuer, names, serial and timestamps but no
 * key, so for crt.sh entries the monitor has to fetch the certificate by its crt.sh
 * id. Certspotter reports `pubkey_sha256` inline and never needs this.
 */
fun interface CtCertificateResolver {
    /** Return the DER bytes of the certificate crt.sh lists under [crtShId]. */
    suspend fun fetchCertificateDer(crtShId: Long): ByteArray
}

/**
 * Production [CtCertificateResolver]: `GET https://crt.sh/?d=<id>` returns the
 * certificate as PEM. A non-2xx status or a body without a PEM block throws
 * [IOException]; the monitor reports the entry as unverifiable rather than guessing.
 */
class CrtShCertificateResolver(
    private val httpClient: HttpClient = RelayApiClient.createDefaultClient(),
    private val baseUrl: String = HttpCtLogFetcher.DEFAULT_CRT_SH_URL
) : CtCertificateResolver {

    override suspend fun fetchCertificateDer(crtShId: Long): ByteArray {
        val response = httpClient.get(baseUrl) {
            parameter("d", crtShId.toString())
        }
        if (!response.status.isSuccess()) {
            throw IOException("crt.sh certificate download returned HTTP ${response.status.value}")
        }
        return pemToDer(response.bodyAsText())
    }

    internal companion object {
        private val PEM_BLOCK = Regex(
            "-----BEGIN CERTIFICATE-----(.+?)-----END CERTIFICATE-----",
            RegexOption.DOT_MATCHES_ALL
        )

        fun pemToDer(pem: String): ByteArray {
            val body = PEM_BLOCK.find(pem)?.groupValues?.get(1)
                ?: throw IOException("crt.sh certificate download contained no PEM certificate")
            return try {
                Base64.getMimeDecoder().decode(body.trim())
            } catch (e: IllegalArgumentException) {
                throw IOException("crt.sh certificate download was not valid base64", e)
            }
        }
    }
}
