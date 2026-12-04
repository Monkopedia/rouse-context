package com.rousecontext.tunnel

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * HTTP client for the relay server's registration and renewal endpoints.
 */
class RelayApiClient(
    private val baseUrl: String,
    private val httpClient: HttpClient = createDefaultClient(),
    private val subdomainPrefix: String? = null
) : ProviderBlocklistFetcher {

    /**
     * Reserve a subdomain (single-word-preferred, per issue #92) before
     * registering. The relay persists a short-TTL reservation keyed by the
     * Firebase UID extracted from [firebaseToken]. A subsequent call to
     * [register] by the same UID consumes that reservation and adopts the
     * reserved subdomain.
     *
     * The client should call this immediately before [register] during
     * onboarding. The reservation TTL is short (minutes) because the
     * relay guarantees single-use semantics: [register] deletes the
     * reservation as soon as it consumes it.
     */
    suspend fun requestSubdomain(firebaseToken: String): RelayApiResult<RequestSubdomainResponse> =
        executeRequest {
            httpClient.post("$baseUrl/request-subdomain") {
                contentType(ContentType.Application.Json)
                setBody(
                    RequestSubdomainRequest(
                        firebaseToken = firebaseToken,
                        prefix = subdomainPrefix
                    )
                )
            }
        }

    /**
     * Round 1: Register a new device with the relay server.
     * Sends Firebase auth token, FCM token, and the list of integration IDs
     * the device wants secrets provisioned for. The relay generates one
     * `{adjective}-{integrationId}` secret per entry and returns the mapping
     * in [RegisterResponse.secrets].
     */
    suspend fun register(
        firebaseToken: String,
        fcmToken: String,
        integrationIds: List<String> = emptyList(),
        pushEndpoint: String? = null
    ): RelayApiResult<RegisterResponse> = executeRequest {
        httpClient.post("$baseUrl/register") {
            contentType(ContentType.Application.Json)
            setBody(
                RegisterRequest(
                    firebaseToken = firebaseToken,
                    fcmToken = fcmToken,
                    pushEndpoint = pushEndpoint,
                    integrations = integrationIds
                )
            )
        }
    }

    /**
     * Round 1 (keypair / `foss` flavor): register a new device with no Firebase
     * token. The request carries the device public key plus a signed
     * registration proof; the relay verifies the proof, derives the key
     * thumbprint, and keys the device on it. The reservation step
     * ([requestSubdomain]) is Firebase-only, so the keypair path lets the relay
     * generate the subdomain directly. See issue #462.
     */
    suspend fun registerWithKeypair(
        credential: DeviceCredential.Keypair,
        fcmToken: String,
        integrationIds: List<String> = emptyList(),
        pushEndpoint: String? = null
    ): RelayApiResult<RegisterResponse> = executeRequest {
        httpClient.post("$baseUrl/register") {
            contentType(ContentType.Application.Json)
            setBody(
                RegisterRequest(
                    firebaseToken = null,
                    fcmToken = fcmToken,
                    pushEndpoint = pushEndpoint,
                    integrations = integrationIds,
                    publicKey = base64(credential.publicKeyDer),
                    authTimestamp = credential.registerProof.timestampSecs,
                    authNonce = credential.registerProof.nonce,
                    authSignature = credential.registerProof.signature
                )
            )
        }
    }

    /**
     * Round 2 (keypair / `foss` flavor): submit the CSR to receive both
     * certificates without a Firebase token. The relay identifies the device by
     * the thumbprint of the public key embedded in the CSR. See issue #462.
     */
    suspend fun registerCertsWithKeypair(
        csrPem: String,
        signature: String? = null
    ): RelayApiResult<CertResponse> = executeRequest {
        httpClient.post("$baseUrl/register/certs") {
            contentType(ContentType.Application.Json)
            setBody(
                CertRequest(
                    firebaseToken = null,
                    csr = csrToBase64(csrPem),
                    signature = signature
                )
            )
        }
    }

    /**
     * Renew an expired certificate using a keypair proof (`foss` flavor): the
     * CSR signature proves key possession and the keypair proof re-authenticates
     * the device against its stored public key, replacing the Firebase token.
     * See issue #462.
     */
    suspend fun renewWithKeypair(
        csrPem: String,
        subdomain: String,
        csrSignature: String,
        proof: KeypairProof
    ): RelayApiResult<RenewResponse> = executeRequest {
        httpClient.post("$baseUrl/renew") {
            contentType(ContentType.Application.Json)
            setBody(
                RenewRequest(
                    csr = csrToBase64(csrPem),
                    subdomain = subdomain,
                    signature = csrSignature,
                    authTimestamp = proof.timestampSecs,
                    authNonce = proof.nonce,
                    authSignature = proof.signature
                )
            )
        }
    }

    /**
     * Round 2: Submit CSR to receive both certificates.
     * The CSR must have CN={subdomain}.rousecontext.com.
     * Returns server cert (ACME/LE), client cert (relay CA), and relay CA cert.
     *
     * [signature] is a base64-encoded DER ECDSA signature over the raw CSR DER
     * bytes using the device's registered private key. It is required when the
     * device already has a public key on file from a prior /register/certs
     * round (proof-of-possession, see issue #201). It must be omitted on the
     * initial round-2 call for a fresh registration, where the relay binds
     * the public key for the first time.
     */
    suspend fun registerCerts(
        csrPem: String,
        firebaseToken: String,
        signature: String? = null
    ): RelayApiResult<CertResponse> = executeRequest {
        httpClient.post("$baseUrl/register/certs") {
            contentType(ContentType.Application.Json)
            setBody(
                CertRequest(
                    firebaseToken = firebaseToken,
                    csr = csrToBase64(csrPem),
                    signature = signature
                )
            )
        }
    }

    /**
     * Rotate the device's integration secrets. Authenticated via mTLS:
     * the subdomain is extracted from the client certificate on the relay
     * side and the body no longer carries it. See issue #202 — accepting a
     * subdomain from the request body turned this endpoint into an
     * unauthenticated DoS.
     *
     * [subdomain] is retained only for local call-site logging; it is not
     * transmitted in the request body.
     */
    suspend fun updateSecrets(
        subdomain: String,
        integrationIds: List<String>,
        rotateAll: Boolean = false
    ): RelayApiResult<UpdateSecretsResponse> = executeRequest {
        // subdomain is intentionally ignored for transport — the relay uses
        // the mTLS client cert CN. Passed in for caller logging only.
        @Suppress("UNUSED_VARIABLE")
        val localSubdomain = subdomain
        httpClient.post("$baseUrl/rotate-secret") {
            contentType(ContentType.Application.Json)
            setBody(UpdateSecretsRequest(integrations = integrationIds, rotateAll = rotateAll))
        }
    }

    /**
     * Renew a device certificate while the current cert is still valid ("mTLS-equivalent"
     * path): the device signs the CSR DER bytes with its registered private key. The
     * relay verifies that signature against the public key it already has on file.
     * No Firebase token is required on this path.
     */
    suspend fun renewWithMtls(
        csrPem: String,
        subdomain: String,
        signature: String
    ): RelayApiResult<RenewResponse> = executeRequest {
        httpClient.post("$baseUrl/renew") {
            contentType(ContentType.Application.Json)
            setBody(
                RenewRequest(
                    csr = csrToBase64(csrPem),
                    subdomain = subdomain,
                    signature = signature
                )
            )
        }
    }

    /**
     * Renew a device certificate using Firebase token + signature (for expired certs).
     * Firebase re-authenticates the user; the signature still proves control of the
     * registered private key.
     */
    suspend fun renewWithFirebase(
        csrPem: String,
        subdomain: String,
        firebaseToken: String,
        signature: String
    ): RelayApiResult<RenewResponse> = executeRequest {
        httpClient.post("$baseUrl/renew") {
            contentType(ContentType.Application.Json)
            setBody(
                RenewRequest(
                    csr = csrToBase64(csrPem),
                    subdomain = subdomain,
                    firebaseToken = firebaseToken,
                    signature = signature
                )
            )
        }
    }

    /**
     * Download the whole third-party provider blocklist (#852). A bare GET with
     * no query and no body: the list is checked locally by [ProviderBlocklist],
     * so the request carries nothing about the apps installed on the phone.
     */
    override suspend fun fetchProviderBlocklist(): RelayApiResult<ProviderBlocklistResponse> =
        executeRequest { httpClient.get("$baseUrl/provider-blocklist") }

    private fun base64(bytes: ByteArray): String =
        java.util.Base64.getEncoder().encodeToString(bytes)

    private fun csrToBase64(csrPem: String): String = csrPem
        .replace("-----BEGIN CERTIFICATE REQUEST-----", "")
        .replace("-----END CERTIFICATE REQUEST-----", "")
        .replace("-----BEGIN NEW CERTIFICATE REQUEST-----", "")
        .replace("-----END NEW CERTIFICATE REQUEST-----", "")
        .replace("\n", "")
        .replace("\r", "")
        .trim()

    private suspend inline fun <reified T> executeRequest(
        crossinline block: suspend () -> HttpResponse
    ): RelayApiResult<T> = try {
        val response = block()
        when (response.status.value) {
            200, 201 -> RelayApiResult.Success(response.body<T>())
            429 -> RelayApiResult.RateLimited(retryAfterSeconds = retryAfterSeconds(response))
            else -> {
                val body = try {
                    response.bodyAsText()
                } catch (_: Exception) {
                    // No cancellation rethrow (issue #646): Ktor's SaveBody
                    // plugin drains the response inside `block()` above, so by
                    // the time this runs it reads an in-memory buffer with no
                    // cancellable suspension point, and a body that genuinely
                    // fails mid-read surfaces from `block()` instead. Measured
                    // by RelayApiClientCancellationTest; a guard here would be
                    // dead code.
                    ""
                }
                RelayApiResult.Error(
                    statusCode = response.status.value,
                    message = "Relay returned ${response.status}: $body"
                )
            }
        }
    } catch (e: CancellationException) {
        // MUST stay above the broad catch (issue #646): CancellationException
        // is an Exception on the JVM, and a returned NetworkError reaches
        // OnboardingFlow, which folds it into a terminal OnboardingResult with
        // no suspension point in between -- so a cancelled onboarding would
        // hand the UI a "registration failed" outcome instead of unwinding.
        throw e
    } catch (e: Exception) {
        RelayApiResult.NetworkError(cause = e)
    }

    /**
     * The relay's requested backoff on a 429, in seconds (#785).
     *
     * Reads the standard `Retry-After` header (delay-seconds form, which is
     * all the relay sends) and falls back to the JSON envelope's
     * `retry_after_secs`, which relays older than #785 sent alone. Returns
     * null when neither names a usable delay; callers then apply their own
     * default (e.g. `CertRenewalWorker`'s fallback backoff). Either value is
     * capped at [MAX_RETRY_AFTER_SECONDS].
     */
    private suspend fun retryAfterSeconds(response: HttpResponse): Long? {
        response.headers[HttpHeaders.RetryAfter]
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it >= 0 }
            ?.let { return it.coerceAtMost(MAX_RETRY_AFTER_SECONDS) }
        val body = try {
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Unreadable body: no delay to recover, so the caller's default applies.
            return null
        }
        return try {
            lenientJson.decodeFromString<RateLimitedBody>(body).retryAfterSecs
                ?.takeIf { it >= 0 }
                ?.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** The subset of the relay's `ApiError` envelope a 429 needs. */
    @Serializable
    private data class RateLimitedBody(
        @SerialName("retry_after_secs") val retryAfterSecs: Long? = null
    )

    companion object {
        /**
         * Upper bound on a relay-supplied retry delay: one year. Well above the
         * longest legitimate delay (30-day rotation cooldown), and far below what
         * overflows WorkManager's `setInitialDelay` or `now + seconds * 1000`.
         */
        const val MAX_RETRY_AFTER_SECONDS: Long = 365L * 86_400L

        private val lenientJson = Json { ignoreUnknownKeys = true }

        fun createDefaultClient(): HttpClient = HttpClient {
            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        encodeDefaults = true
                    }
                )
            }
            install(io.ktor.client.plugins.HttpTimeout) {
                requestTimeoutMillis = 120_000
                connectTimeoutMillis = 30_000
                socketTimeoutMillis = 120_000
            }
        }
    }
}

sealed class RelayApiResult<out T> {
    data class Success<T>(val data: T) : RelayApiResult<T>()

    data class RateLimited(val retryAfterSeconds: Long?) : RelayApiResult<Nothing>()

    data class Error(val statusCode: Int, val message: String) : RelayApiResult<Nothing>()

    data class NetworkError(val cause: Exception) : RelayApiResult<Nothing>()
}

@Serializable
data class RequestSubdomainRequest(
    @SerialName("firebase_token") val firebaseToken: String,
    @SerialName("prefix") val prefix: String? = null
)

@Serializable
data class RequestSubdomainResponse(
    @SerialName("subdomain") val subdomain: String,
    @SerialName("base_domain") val baseDomain: String,
    @SerialName("fqdn") val fqdn: String,
    @SerialName("reservation_ttl_seconds") val reservationTtlSeconds: Long
)

@Serializable
data class RegisterRequest(
    @SerialName("firebase_token") val firebaseToken: String? = null,
    @SerialName("fcm_token") val fcmToken: String,
    // UnifiedPush wake path (foss flavor, issue #463). A foss device has no FCM
    // token; its push target is a UnifiedPush endpoint URL. The relay accepts
    // either a non-empty `fcm_token` or a non-empty `push_endpoint`.
    @SerialName("push_endpoint") val pushEndpoint: String? = null,
    @SerialName("integrations") val integrations: List<String> = emptyList(),
    // Keypair-auth variant (foss flavor, issue #462).
    @SerialName("public_key") val publicKey: String? = null,
    @SerialName("auth_timestamp") val authTimestamp: Long? = null,
    @SerialName("auth_nonce") val authNonce: String? = null,
    @SerialName("auth_signature") val authSignature: String? = null
)

@Serializable
data class RegisterResponse(
    @SerialName("subdomain") val subdomain: String,
    @SerialName("relay_host") val relayHost: String,
    @SerialName("secrets") val secrets: Map<String, String> = emptyMap()
)

@Serializable
data class UpdateSecretsRequest(
    @SerialName("integrations") val integrations: List<String>,
    /**
     * Forced rotation: the relay mints a fresh secret for every id in
     * [integrations] instead of preserving existing ones, so every previous
     * URL stops working. Requires a relay that understands the field; an
     * older relay ignores it and preserves.
     */
    @SerialName("rotate_all") val rotateAll: Boolean = false
)

@Serializable
data class UpdateSecretsResponse(
    @SerialName("success") val success: Boolean = true,
    @SerialName("secrets") val secrets: Map<String, String> = emptyMap()
)

@Serializable
data class CertRequest(
    @SerialName("firebase_token") val firebaseToken: String? = null,
    @SerialName("csr") val csr: String,
    @SerialName("signature") val signature: String? = null
)

@Serializable
data class CertResponse(
    @SerialName("subdomain") val subdomain: String,
    @SerialName("server_cert") val serverCert: String,
    @SerialName("client_cert") val clientCert: String,
    @SerialName("relay_ca_cert") val relayCaCert: String,
    @SerialName("relay_host") val relayHost: String
)

@Serializable
data class RenewRequest(
    @SerialName("csr") val csr: String,
    @SerialName("subdomain") val subdomain: String,
    @SerialName("firebase_token") val firebaseToken: String? = null,
    @SerialName("signature") val signature: String? = null,
    // Keypair Path B (foss flavor, issue #462).
    @SerialName("auth_timestamp") val authTimestamp: Long? = null,
    @SerialName("auth_nonce") val authNonce: String? = null,
    @SerialName("auth_signature") val authSignature: String? = null
)

@Serializable
data class RenewResponse(
    @SerialName("server_cert") val serverCert: String,
    @SerialName("client_cert") val clientCert: String,
    @SerialName("relay_ca_cert") val relayCaCert: String
)
