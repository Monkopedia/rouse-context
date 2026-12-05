package com.rousecontext.tunnel

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import java.io.IOException
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

/** Issue #754: crt.sh JSON lacks the SPKI, so the cert is downloaded by id. */
class CrtShCertificateResolverTest {

    @Test
    fun `downloads the certificate by crt sh id and returns its DER`(): Unit = runBlocking {
        val der = byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x01)
        val pem = "-----BEGIN CERTIFICATE-----\n" +
            Base64.getEncoder().encodeToString(der) +
            "\n-----END CERTIFICATE-----\n"
        var requestedId: String? = null
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    requestedId = request.url.parameters["d"]
                    respond(
                        ByteReadChannel(pem),
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/pkix-cert")
                    )
                }
            }
        }

        val result = CrtShCertificateResolver(httpClient = client).fetchCertificateDer(42)

        assertEquals("42", requestedId)
        assertContentEquals(der, result)
        client.close()
    }

    @Test
    fun `non-2xx throws IOException`(): Unit = runBlocking {
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    respond(ByteReadChannel("<html>502</html>"), HttpStatusCode.BadGateway)
                }
            }
        }

        assertFailsWith<IOException> {
            CrtShCertificateResolver(httpClient = client, retryDelaysMs = listOf(0, 0))
                .fetchCertificateDer(42)
        }
        client.close()
    }

    @Test
    fun `5xx is retried with backoff, then succeeds`(): Unit = runBlocking {
        val der = byteArrayOf(0x30, 0x00)
        val pem = "-----BEGIN CERTIFICATE-----\n" + Base64.getEncoder().encodeToString(der) +
            "\n-----END CERTIFICATE-----\n"
        var calls = 0
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    calls++
                    if (calls < 3) {
                        respond(ByteReadChannel("<html>502</html>"), HttpStatusCode.BadGateway)
                    } else {
                        respond(ByteReadChannel(pem), HttpStatusCode.OK)
                    }
                }
            }
        }

        val result = CrtShCertificateResolver(httpClient = client, retryDelaysMs = listOf(0, 0))
            .fetchCertificateDer(42)

        assertContentEquals(der, result)
        assertEquals(3, calls)
        client.close()
    }

    @Test
    fun `retries are bounded`(): Unit = runBlocking {
        var calls = 0
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    calls++
                    respond(ByteReadChannel("<html>503</html>"), HttpStatusCode.ServiceUnavailable)
                }
            }
        }

        assertFailsWith<IOException> {
            CrtShCertificateResolver(httpClient = client, retryDelaysMs = listOf(0, 0))
                .fetchCertificateDer(42)
        }
        assertEquals(3, calls)
        client.close()
    }

    @Test
    fun `4xx is not retried`(): Unit = runBlocking {
        var calls = 0
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    calls++
                    respond(ByteReadChannel("nope"), HttpStatusCode.NotFound)
                }
            }
        }

        assertFailsWith<IOException> {
            CrtShCertificateResolver(httpClient = client, retryDelaysMs = listOf(0, 0))
                .fetchCertificateDer(42)
        }
        assertEquals(1, calls)
        client.close()
    }

    @Test
    fun `body without a PEM block throws IOException`(): Unit = runBlocking {
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { respond(ByteReadChannel("<html>not found</html>"), HttpStatusCode.OK) }
            }
        }

        assertFailsWith<IOException> {
            CrtShCertificateResolver(httpClient = client).fetchCertificateDer(42)
        }
        client.close()
    }
}
