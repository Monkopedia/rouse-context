package com.rousecontext.tunnel

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.delay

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
    private val baseUrl: String = HttpCtLogFetcher.DEFAULT_CRT_SH_URL,
    private val retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS
) : CtCertificateResolver {

    override suspend fun fetchCertificateDer(crtShId: Long): ByteArray {
        // crt.sh's download endpoint flaps with 502/503 far more than its search does.
        // 5xx and network failures are retried on [retryDelaysMs]; 4xx is final.
        var lastError: IOException? = null
        for (attempt in 0..retryDelaysMs.size) {
            if (attempt > 0) delay(retryDelaysMs[attempt - 1])
            val response = try {
                httpClient.get(baseUrl) { parameter("d", crtShId.toString()) }
            } catch (e: IOException) {
                lastError = e
                continue
            }
            val status = response.status.value
            when {
                response.status.isSuccess() -> return pemToDer(response.bodyAsText())
                status in SERVER_ERRORS ->
                    lastError =
                        IOException("crt.sh certificate download returned HTTP $status")
                else -> throw IOException("crt.sh certificate download returned HTTP $status")
            }
        }
        throw lastError ?: IOException("crt.sh certificate download failed")
    }

    internal companion object {
        /** Backoff before each retry of a 5xx or network failure: 1s, then 3s. */
        val DEFAULT_RETRY_DELAYS_MS: List<Long> = listOf(1_000L, 3_000L)
        private val SERVER_ERRORS = 500..599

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
