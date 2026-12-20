package com.rousecontext.mcp.core

import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Status of an authorization request, returned by [AuthorizationCodeManager.getStatus].
 */
sealed class AuthorizationRequestStatus {
    data object Pending : AuthorizationRequestStatus()
    data class Approved(val code: String, val state: String) : AuthorizationRequestStatus()
    data object Denied : AuthorizationRequestStatus()
    data object Expired : AuthorizationRequestStatus()
}

/**
 * The result of [AuthorizationCodeManager.createRequest], containing the server-generated
 * identifiers the caller needs.
 */
data class AuthorizationRequest(
    val requestId: String,
    val displayCode: String,
    val integration: String
)

/**
 * A pending authorization request for display in the phone approval UI.
 */
data class PendingAuthRequest(
    val displayCode: String,
    val integration: String,
    val clientId: String,
    val clientName: String?,
    val createdAt: Long
)

private const val AUTH_REQUEST_TTL_MS = 10L * 60 * 1000 // 10 minutes

/**
 * RFC 7636 PKCE format constraints.
 * code_challenge: 43-128 chars, base64url charset (A-Z, a-z, 0-9, -, _)
 * code_verifier: 43-128 chars, unreserved charset (A-Z, a-z, 0-9, -, ., _, ~)
 */
private val CODE_CHALLENGE_REGEX = Regex("^[A-Za-z0-9_-]{43,128}$")
private val CODE_VERIFIER_REGEX = Regex("^[A-Za-z0-9_.~-]{43,128}$")

/**
 * Characters allowed in display codes. Excludes 0, O, 1, I, L to avoid ambiguity.
 */
private const val DISPLAY_CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
private const val DISPLAY_CODE_HALF_LENGTH = 6

/**
 * Manages OAuth 2.1 authorization code flow with PKCE for per-integration auth.
 *
 * The flow:
 * 1. Client sends GET /authorize with code_challenge (PKCE S256)
 * 2. Server returns HTML page with a display code and polls for approval
 * 3. Phone user approves/denies using the display code
 * 4. On approval, the polling endpoint returns an authorization code
 * 5. Client exchanges the authorization code + code_verifier at /token
 * 6. Server validates PKCE and issues an access token
 *
 * Requests expire after 10 minutes.
 */
class AuthorizationCodeManager(
    private val tokenStore: TokenStore = InMemoryTokenStore(),
    private val clock: Clock = SystemClock,
    private val auditListener: AuditListener? = null
) {

    /**
     * Called when a new authorization request is created.
     * Parameters are the display code and the integration name.
     * Set this from the app layer to trigger notifications.
     */
    var onNewRequest: ((displayCode: String, integration: String) -> Unit)? = null

    private val _newRequestFlow = MutableSharedFlow<PendingAuthRequest>(extraBufferCapacity = 1)

    /** Emits each new auth request as it arrives. Observe from UI to auto-navigate. */
    val newRequestFlow: SharedFlow<PendingAuthRequest> = _newRequestFlow.asSharedFlow()

    private val _pendingRequestsFlow = MutableStateFlow<List<PendingAuthRequest>>(emptyList())

    /**
     * Observable list of pending authorization requests. Updates whenever requests
     * are created, approved, denied, exchanged, or expire. Drives the phone
     * approval UI reactively so it doesn't need to poll.
     */
    val pendingRequestsFlow: StateFlow<List<PendingAuthRequest>> =
        _pendingRequestsFlow.asStateFlow()

    private val _ownerDecisions = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Emits when the owner approves or denies a pending request -- never when
     * a client creates one, which needs no token (#774). The tunnel's idle
     * timer counts only this as OAuth activity.
     */
    val ownerDecisions: SharedFlow<Unit> = _ownerDecisions.asSharedFlow()

    private data class PendingRequest(
        val requestId: String,
        val clientId: String,
        val codeChallenge: String,
        val codeChallengeMethod: String,
        val redirectUri: String,
        val state: String,
        val displayCode: String,
        val integration: String,
        val createdAt: Long,
        /** null = pending, true = approved, false = denied */
        var approved: Boolean? = null,
        /** Set when approved; the authorization code the client exchanges for a token. */
        var authorizationCode: String? = null
    )

    /**
     * Maps client_id to client_name, populated during /register.
     * Used to display human-readable names in the authorized clients list.
     */
    private val clientNames = ConcurrentHashMap<String, String>()

    /**
     * Maps client_id to registered redirect_uris, populated during /register.
     * Only redirect URIs registered here are allowed in /authorize requests.
     */
    private val clientRedirectUris = ConcurrentHashMap<String, Set<String>>()

    private val requests = mutableListOf<PendingRequest>()

    /**
     * Registers a client_id with its name and redirect URIs, called during /register.
     * The name is later used as the display label when issuing tokens.
     * Only http and https redirect URIs are accepted.
     *
     * @throws IllegalArgumentException if any redirect_uri has an invalid scheme.
     */
    fun registerClient(
        clientId: String,
        clientName: String,
        redirectUris: List<String> = emptyList()
    ) {
        for (uri in redirectUris) {
            val scheme = try {
                URI(uri).scheme?.lowercase()
            } catch (_: Exception) {
                null
            }
            require(scheme == "http" || scheme == "https") {
                "redirect_uri must use http or https scheme: $uri"
            }
        }
        clientNames[clientId] = clientName
        clientRedirectUris[clientId] = redirectUris.toSet()
    }

    /**
     * Creates a pending authorization request.
     * Returns the request ID and display code for the HTML page.
     *
     * @throws IllegalArgumentException if the code_challenge format is invalid per RFC 7636,
     *         or if the redirect_uri is not registered for this client.
     */
    fun createRequest(
        clientId: String,
        codeChallenge: String,
        codeChallengeMethod: String,
        redirectUri: String,
        state: String,
        integration: String
    ): AuthorizationRequest {
        require(CODE_CHALLENGE_REGEX.matches(codeChallenge)) {
            "code_challenge must be 43-128 characters, base64url charset only"
        }

        val registeredUris = clientRedirectUris[clientId]
        require(registeredUris != null && redirectUri in registeredUris) {
            "redirect_uri not registered for this client"
        }

        val requestId = UUID.randomUUID().toString()
        val displayCode = generateDisplayCode()
        val now = clock.currentTimeMillis()

        synchronized(this) {
            cleanup(now)
            requests.add(
                PendingRequest(
                    requestId = requestId,
                    clientId = clientId,
                    codeChallenge = codeChallenge,
                    codeChallengeMethod = codeChallengeMethod,
                    redirectUri = redirectUri,
                    state = state,
                    displayCode = displayCode,
                    integration = integration,
                    createdAt = now
                )
            )
            publishPendingRequestsLocked(now)
        }

        onNewRequest?.invoke(displayCode, integration)
        _newRequestFlow.tryEmit(
            PendingAuthRequest(
                displayCode = displayCode,
                integration = integration,
                clientId = clientId,
                clientName = clientNames[clientId],
                createdAt = now
            )
        )

        return AuthorizationRequest(
            requestId = requestId,
            displayCode = displayCode,
            integration = integration
        )
    }

    /**
     * Returns the current status of an authorization request.
     * Returns [AuthorizationRequestStatus.Expired] for unknown or expired requests.
     */
    fun getStatus(requestId: String): AuthorizationRequestStatus {
        synchronized(this) {
            val now = clock.currentTimeMillis()
            cleanup(now)
            val request = requests.find { it.requestId == requestId }
            if (request == null) {
                publishPendingRequestsLocked(now)
                return AuthorizationRequestStatus.Expired
            }

            val elapsed = now - request.createdAt
            if (elapsed > AUTH_REQUEST_TTL_MS) {
                requests.remove(request)
                publishPendingRequestsLocked(now)
                return AuthorizationRequestStatus.Expired
            }
            publishPendingRequestsLocked(now)

            return when (request.approved) {
                null -> AuthorizationRequestStatus.Pending
                true -> AuthorizationRequestStatus.Approved(
                    code = request.authorizationCode!!,
                    state = request.state
                )
                false -> AuthorizationRequestStatus.Denied
            }
        }
    }

    /**
     * Approves the authorization request identified by the given display code.
     * Called from the phone UI when the user taps Approve.
     * Returns true if a matching pending request was found and approved.
     */
    fun approve(displayCode: String): Boolean {
        synchronized(this) {
            val now = clock.currentTimeMillis()
            val request = requests.find {
                it.displayCode == displayCode && it.approved == null
            } ?: return false

            val elapsed = now - request.createdAt
            if (elapsed > AUTH_REQUEST_TTL_MS) {
                requests.remove(request)
                publishPendingRequestsLocked(now)
                return false
            }

            request.approved = true
            request.authorizationCode = generateAuthorizationCode()
            publishPendingRequestsLocked(now)
            _ownerDecisions.tryEmit(Unit)
            return true
        }
    }

    /**
     * Denies the authorization request identified by the given display code.
     * Called from the phone UI when the user taps Deny.
     * Returns true if a matching pending request was found and denied.
     */
    fun deny(displayCode: String): Boolean {
        synchronized(this) {
            val request = requests.find {
                it.displayCode == displayCode && it.approved == null
            } ?: return false

            request.approved = false
            publishPendingRequestsLocked(clock.currentTimeMillis())
            _ownerDecisions.tryEmit(Unit)
            return true
        }
    }

    /**
     * Exchanges an authorization code for a token pair (access + refresh).
     * Validates the PKCE code_verifier against the stored code_challenge.
     * Returns the token pair on success, null on failure.
     * The authorization code is single-use and is consumed by this call.
     */
    fun exchangeCode(authCode: String, codeVerifier: String): TokenPair? {
        if (!CODE_VERIFIER_REGEX.matches(codeVerifier)) return null

        synchronized(this) {
            val request = requests.find {
                it.authorizationCode == authCode && it.approved == true
            } ?: return null

            // Consume the code (single-use)
            requests.remove(request)
            publishPendingRequestsLocked(clock.currentTimeMillis())

            // Validate PKCE
            if (!validatePkce(codeVerifier, request.codeChallenge)) {
                return null
            }

            val clientName = clientNames[request.clientId]
            val pair = tokenStore.createTokenPair(
                request.integration,
                request.clientId,
                clientName
            )
            auditListener?.onTokenGranted(
                TokenGrantEvent(
                    timestamp = clock.currentTimeMillis(),
                    integration = request.integration,
                    clientId = request.clientId,
                    clientName = clientName,
                    grantType = "authorization_code"
                )
            )
            return pair
        }
    }

    /**
     * Returns the list of pending authorization requests for display in the phone approval UI.
     */
    fun pendingRequests(): List<PendingAuthRequest> {
        synchronized(this) {
            val now = clock.currentTimeMillis()
            return requests
                .filter { it.approved == null && (now - it.createdAt) <= AUTH_REQUEST_TTL_MS }
                .map {
                    PendingAuthRequest(
                        displayCode = it.displayCode,
                        integration = it.integration,
                        clientId = it.clientId,
                        clientName = clientNames[it.clientId],
                        createdAt = it.createdAt
                    )
                }
        }
    }

    /**
     * Removes expired pending requests. Must be called inside synchronized(this).
     */
    private fun cleanup(now: Long) {
        requests.removeAll { (now - it.createdAt) > AUTH_REQUEST_TTL_MS }
    }

    /**
     * Publishes the current pending request snapshot to [pendingRequestsFlow].
     * Must be called inside synchronized(this).
     */
    private fun publishPendingRequestsLocked(now: Long) {
        _pendingRequestsFlow.value = requests
            .filter { it.approved == null && (now - it.createdAt) <= AUTH_REQUEST_TTL_MS }
            .map {
                PendingAuthRequest(
                    displayCode = it.displayCode,
                    integration = it.integration,
                    clientId = it.clientId,
                    clientName = clientNames[it.clientId],
                    createdAt = it.createdAt
                )
            }
    }

    private fun generateDisplayCode(): String {
        val random = SecureRandom()
        val first = (1..DISPLAY_CODE_HALF_LENGTH)
            .map { DISPLAY_CODE_CHARS[random.nextInt(DISPLAY_CODE_CHARS.length)] }
            .toCharArray()
            .concatToString()
        val second = (1..DISPLAY_CODE_HALF_LENGTH)
            .map { DISPLAY_CODE_CHARS[random.nextInt(DISPLAY_CODE_CHARS.length)] }
            .toCharArray()
            .concatToString()
        return "$first-$second"
    }

    private fun generateAuthorizationCode(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.encodeBase64Url()
    }
}

/**
 * Validates PKCE S256: BASE64URL(SHA256(code_verifier)) must equal code_challenge.
 */
internal fun validatePkce(codeVerifier: String, codeChallenge: String): Boolean {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
    val computed = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    return computed == codeChallenge
}
