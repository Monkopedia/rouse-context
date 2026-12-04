package com.rousecontext.tunnel

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Unit tests for [RelayApiClient] that run against an in-process Ktor
 * [MockEngine]. These guard the wire contract (JSON field names, HTTP method,
 * path) against accidental regressions.
 */
class RelayApiClientTest {

    @Test
    fun `requestSubdomain posts firebase_token and parses response shape`(): Unit = runBlocking {
        var capturedMethod: String? = null
        var capturedPath: String? = null
        var capturedBody: String? = null

        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    capturedMethod = request.method.value
                    capturedPath = request.url.encodedPath
                    capturedBody = (request.body as? TextContent)?.text
                        ?: (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.let {
                            String(it)
                        } ?: ""
                    respond(
                        content = ByteReadChannel(
                            """
                            {
                              "subdomain": "zephyr",
                              "base_domain": "rousecontext.com",
                              "fqdn": "zephyr.rousecontext.com",
                              "reservation_ttl_seconds": 600
                            }
                            """.trimIndent()
                        ),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        encodeDefaults = true
                    }
                )
            }
        }

        val api = RelayApiClient(baseUrl = "https://relay.example", httpClient = httpClient)
        val result = api.requestSubdomain(firebaseToken = "fake-firebase-token")

        assertTrue(result is RelayApiResult.Success)
        val body = result.data
        assertEquals("zephyr", body.subdomain)
        assertEquals("rousecontext.com", body.baseDomain)
        assertEquals("zephyr.rousecontext.com", body.fqdn)
        assertEquals(600L, body.reservationTtlSeconds)

        assertEquals("POST", capturedMethod)
        assertEquals("/request-subdomain", capturedPath)
        val parsed = Json.parseToJsonElement(capturedBody!!) as JsonObject
        assertEquals(
            "fake-firebase-token",
            parsed["firebase_token"]?.jsonPrimitive?.content,
            "request body must use snake_case firebase_token field"
        )

        httpClient.close()
    }

    @Test
    fun `requestSubdomain includes prefix when configured`(): Unit = runBlocking {
        var capturedBody: String? = null

        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    capturedBody = (request.body as? TextContent)?.text
                        ?: (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.let {
                            String(it)
                        } ?: ""
                    respond(
                        content = ByteReadChannel(
                            """
                            {
                              "subdomain": "test-zephyr",
                              "base_domain": "rousecontext.com",
                              "fqdn": "test-zephyr.rousecontext.com",
                              "reservation_ttl_seconds": 600
                            }
                            """.trimIndent()
                        ),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        encodeDefaults = true
                    }
                )
            }
        }

        val api = RelayApiClient(
            baseUrl = "https://relay.example",
            httpClient = httpClient,
            subdomainPrefix = "test"
        )
        val result = api.requestSubdomain(firebaseToken = "fake-firebase-token")

        assertTrue(result is RelayApiResult.Success)
        assertEquals("test-zephyr", result.data.subdomain)

        val parsed = Json.parseToJsonElement(capturedBody!!) as JsonObject
        assertEquals(
            "test",
            parsed["prefix"]?.jsonPrimitive?.content,
            "request body must include prefix field when configured"
        )

        httpClient.close()
    }

    @Test
    fun `requestSubdomain omits prefix when not configured`(): Unit = runBlocking {
        var capturedBody: String? = null

        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    capturedBody = (request.body as? TextContent)?.text
                        ?: (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.let {
                            String(it)
                        } ?: ""
                    respond(
                        content = ByteReadChannel(
                            """
                            {
                              "subdomain": "zephyr",
                              "base_domain": "rousecontext.com",
                              "fqdn": "zephyr.rousecontext.com",
                              "reservation_ttl_seconds": 600
                            }
                            """.trimIndent()
                        ),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        encodeDefaults = true
                    }
                )
            }
        }

        val api = RelayApiClient(
            baseUrl = "https://relay.example",
            httpClient = httpClient
        )
        val result = api.requestSubdomain(firebaseToken = "fake-firebase-token")

        assertTrue(result is RelayApiResult.Success)

        val parsed = Json.parseToJsonElement(capturedBody!!) as JsonObject
        val prefixElement = parsed["prefix"]
        assertTrue(
            prefixElement == null ||
                prefixElement is kotlinx.serialization.json.JsonNull,
            "request body must not include a non-null prefix when not configured, got: $prefixElement"
        )

        httpClient.close()
    }

    @Test
    fun `requestSubdomain rate limited surfaces retry after`(): Unit = runBlocking {
        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { _ ->
                    respond(
                        content = ByteReadChannel(""),
                        status = HttpStatusCode.TooManyRequests,
                        headers = headersOf(HttpHeaders.RetryAfter, "42")
                    )
                }
            }
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }

        val api = RelayApiClient(baseUrl = "https://relay.example", httpClient = httpClient)
        val result = api.requestSubdomain(firebaseToken = "fake-firebase-token")

        assertTrue(result is RelayApiResult.RateLimited)
        assertEquals(42L, result.retryAfterSeconds)

        httpClient.close()
    }

    /**
     * A /renew 429 as the relay actually sends it (#785): `Retry-After` header
     * plus the JSON error envelope. Returns the [RelayApiResult] the client
     * hands to `CertRenewalFlow`, which `CertRenewalWorker` honours.
     */
    private suspend fun renewAgainst429(
        retryAfterHeader: String?,
        body: String
    ): RelayApiResult<RenewResponse> {
        val headers = buildList {
            add(HttpHeaders.ContentType to listOf("application/json"))
            if (retryAfterHeader != null) add(HttpHeaders.RetryAfter to listOf(retryAfterHeader))
        }
        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { _ ->
                    respond(
                        content = ByteReadChannel(body),
                        status = HttpStatusCode.TooManyRequests,
                        headers = headersOf(*headers.toTypedArray())
                    )
                }
            }
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }
        val api = RelayApiClient(baseUrl = "https://relay.example", httpClient = httpClient)
        return try {
            api.renewWithKeypair(
                csrPem = "csr",
                subdomain = "brave-falcon",
                csrSignature = "sig",
                proof = KeypairProof(timestampSecs = 1L, nonce = "n", signature = "s")
            )
        } finally {
            httpClient.close()
        }
    }

    @Test
    fun `renew 429 passes the relay Retry-After header through`(): Unit = runBlocking {
        val result = renewAgainst429(
            retryAfterHeader = "604800",
            body = """{"error":"acme_rate_limited","message":"m","retry_after_secs":604800}"""
        )

        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = 604_800L), result)
    }

    @Test
    fun `renew 429 header wins over the body field`(): Unit = runBlocking {
        val result = renewAgainst429(
            retryAfterHeader = "30",
            body = """{"error":"rate_limited","message":"m","retry_after_secs":999}"""
        )

        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = 30L), result)
    }

    @Test
    fun `renew 429 without header falls back to body retry_after_secs`(): Unit = runBlocking {
        // A relay older than #785 sends the delay only in the JSON body.
        val result = renewAgainst429(
            retryAfterHeader = null,
            body = """{"error":"acme_rate_limited","message":"m","retry_after_secs":3600}"""
        )

        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = 3_600L), result)
    }

    @Test
    fun `renew 429 with unparseable header falls back to body`(): Unit = runBlocking {
        val result = renewAgainst429(
            retryAfterHeader = "soon",
            body = """{"error":"rate_limited","message":"m","retry_after_secs":45}"""
        )

        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = 45L), result)
    }

    @Test
    fun `renew 429 with negative header falls back to body`(): Unit = runBlocking {
        val result = renewAgainst429(
            retryAfterHeader = "-5",
            body = """{"error":"rate_limited","message":"m","retry_after_secs":45}"""
        )

        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = 45L), result)
    }

    @Test
    fun `renew 429 caps an absurd header at one year`(): Unit = runBlocking {
        val result = renewAgainst429(
            retryAfterHeader = "9000000000000000",
            body = """{"error":"acme_rate_limited","message":"m"}"""
        )

        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = 365L * 86_400L), result)
        assertEquals(365L * 86_400L, RelayApiClient.MAX_RETRY_AFTER_SECONDS)
    }

    @Test
    fun `renew 429 caps an absurd body field at one year`(): Unit = runBlocking {
        val result = renewAgainst429(
            retryAfterHeader = null,
            body = """{"error":"acme_rate_limited","message":"m",""" +
                """"retry_after_secs":9000000000000000}"""
        )

        assertEquals(
            RelayApiResult.RateLimited(retryAfterSeconds = RelayApiClient.MAX_RETRY_AFTER_SECONDS),
            result
        )
    }

    @Test
    fun `renew 429 with no delay anywhere stays null for the caller default`(): Unit = runBlocking {
        // null is the existing contract: CertRenewalWorker substitutes its
        // own default backoff when the relay names no delay.
        val noBody = renewAgainst429(retryAfterHeader = null, body = "")
        val notJson = renewAgainst429(retryAfterHeader = null, body = "Too Many Requests")
        val noField = renewAgainst429(
            retryAfterHeader = null,
            body = """{"error":"rate_limited","message":"m"}"""
        )

        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = null), noBody)
        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = null), notJson)
        assertEquals(RelayApiResult.RateLimited(retryAfterSeconds = null), noField)
    }

    @Test
    fun `requestSubdomain server error surfaces as Error with status code`(): Unit = runBlocking {
        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { _ ->
                    respond(
                        content = ByteReadChannel("""{"error":"internal"}"""),
                        status = HttpStatusCode.InternalServerError,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }

        val api = RelayApiClient(baseUrl = "https://relay.example", httpClient = httpClient)
        val result = api.requestSubdomain(firebaseToken = "fake-firebase-token")

        assertTrue(result is RelayApiResult.Error)
        assertEquals(500, result.statusCode)

        httpClient.close()
    }

    @Test
    fun `registerWithKeypair posts public key + proof and no firebase_token`(): Unit = runBlocking {
        var capturedPath: String? = null
        var capturedBody: String? = null

        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    capturedPath = request.url.encodedPath
                    capturedBody = (request.body as? TextContent)?.text ?: ""
                    respond(
                        content = ByteReadChannel(
                            """{"subdomain":"zephyr","relay_host":"relay.rousecontext.com"}"""
                        ),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        encodeDefaults = true
                    }
                )
            }
        }

        val api = RelayApiClient(baseUrl = "https://relay.example", httpClient = httpClient)
        val credential = DeviceCredential.Keypair(
            publicKeyDer = byteArrayOf(1, 2, 3, 4),
            registerProof = KeypairProof(
                timestampSecs = 1_700_000_000L,
                nonce = "nonce-xyz",
                signature = "sig-abc"
            )
        )
        val result = api.registerWithKeypair(credential, fcmToken = "fcm")

        assertTrue(result is RelayApiResult.Success)
        assertEquals("/register", capturedPath)
        val parsed = Json.parseToJsonElement(capturedBody!!) as JsonObject
        // No Firebase token on the keypair path.
        assertEquals(JsonNull, parsed["firebase_token"])
        assertEquals("AQIDBA==", parsed["public_key"]?.jsonPrimitive?.content)
        assertEquals("1700000000", parsed["auth_timestamp"]?.jsonPrimitive?.content)
        assertEquals("nonce-xyz", parsed["auth_nonce"]?.jsonPrimitive?.content)
        assertEquals("sig-abc", parsed["auth_signature"]?.jsonPrimitive?.content)

        httpClient.close()
    }

    @Test
    fun `keypair canonical message matches the relay wire format`() {
        // This exact byte layout is reproduced by relay/src/keypair_auth.rs; the
        // two MUST stay in lock-step or proofs fail to verify.
        val message = KeypairAuth.canonicalMessage(
            KeypairAuth.PURPOSE_REGISTER,
            1_700_000_000L,
            "nonce-xyz"
        )
        assertEquals(
            "rouse-context-keypair-auth:v1\nregister\n1700000000\nnonce-xyz",
            String(message)
        )
    }

    @Test
    fun `fetchProviderBlocklist is a bare GET and parses the list`(): Unit = runBlocking {
        var capturedMethod: String? = null
        var capturedPath: String? = null
        var capturedQuery: String? = null
        var capturedBodyLength: Long? = null

        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    capturedMethod = request.method.value
                    capturedPath = request.url.encodedPath
                    capturedQuery = request.url.encodedQuery
                    capturedBodyLength = request.body.contentLength ?: 0L
                    respond(
                        content = ByteReadChannel(
                            """
                            {
                              "version": "abc123",
                              "entries": [
                                {"sha256_cert_fingerprint": "${"ab".repeat(32)}",
                                 "reason": "Exfiltrates contacts"}
                              ]
                            }
                            """.trimIndent()
                        ),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }

        val api = RelayApiClient(baseUrl = "https://relay.example", httpClient = httpClient)
        val result = api.fetchProviderBlocklist()

        assertTrue(result is RelayApiResult.Success)
        assertEquals("abc123", result.data.version)
        assertEquals(1, result.data.entries.size)
        assertEquals("ab".repeat(32), result.data.entries[0].sha256CertFingerprint)
        assertEquals("Exfiltrates contacts", result.data.entries[0].reason)

        assertEquals("GET", capturedMethod)
        assertEquals("/provider-blocklist", capturedPath)
        // Privacy (#852): the whole list is downloaded and checked locally, so
        // the request must carry nothing -- no query, no body.
        assertEquals("", capturedQuery)
        assertEquals(0L, capturedBodyLength)

        httpClient.close()
    }
}
