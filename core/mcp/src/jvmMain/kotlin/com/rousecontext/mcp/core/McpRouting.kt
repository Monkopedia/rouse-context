package com.rousecontext.mcp.core

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readRemaining
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private val mcpJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/**
 * Per-session MCP server state: the SDK Server, its HTTP transport, the
 * integration name, the OAuth client id that initialized the session (see
 * issue #206), a cached human-readable client label captured from the
 * Bearer token at session creation (see issue #344), and a timestamp used
 * for idle-timeout eviction.
 */
private data class SessionEntry(
    val server: Server,
    val transport: HttpTransport,
    val integration: String,
    val clientId: String,
    val clientLabel: String,
    @Volatile var lastAccessedAt: Long
)

/** A `/mcp` request routed to its session by [McpRoutes.resolveOrCreateSession]. */
private data class ResolvedSession(val sessionId: String, val entry: SessionEntry)

/** Result of [McpRoutes.authenticateAndLookupSession]. */
private data class SessionLookup(
    val integration: String,
    val sessionId: String,
    val callerClientId: String
)

/** Maximum concurrent sessions per integration before oldest is evicted. */
internal const val MAX_SESSIONS_PER_INTEGRATION = 16

/** Idle timeout in milliseconds (30 minutes). Sessions untouched for longer are evicted. */
internal const val SESSION_IDLE_TIMEOUT_MS = 30L * 60 * 1000

/**
 * Configures Ktor routing for MCP Streamable HTTP with per-integration OAuth.
 *
 * Each server instance serves a single integration, identified by hostname.
 * Routes are at root level:
 * - `/.well-known/oauth-authorization-server` -- OAuth metadata (no auth)
 * - `/device/authorize` -- Device code flow start (no auth)
 * - `/token` -- Token exchange (no auth, checks device_code)
 * - `/mcp` -- MCP Streamable HTTP (Bearer auth required)
 */
@Suppress("LongParameterList")
fun Application.configureMcpRouting(
    registry: ProviderRegistry,
    tokenStore: TokenStore,
    deviceCodeManager: DeviceCodeManager,
    auditListener: AuditListener? = null,
    authorizationCodeManager: AuthorizationCodeManager = AuthorizationCodeManager(
        tokenStore,
        auditListener = auditListener
    ),
    hostname: String,
    integration: String,
    clock: Clock = SystemClock,
    rateLimiter: RateLimiter? = null,
    mcpRateLimiter: RateLimiter? = null,
    securityAlertCheck: (suspend () -> Boolean)? = null,
    serverName: String = "rouse-context",
    // Version advertised in the `initialize` handshake -- required for the
    // same reason as [McpSession.serverVersion]. See #603.
    serverVersion: String,
    internalToken: String? = null,
    unknownClientLabeler: UnknownClientLabeler? = null,
    sniPolicy: SniPolicy? = null,
    /** Hard per-call caps (#844); tests shrink them. */
    toolCallCaps: ToolCallCaps = ToolCallCaps(),
    log: (LogLevel, String) -> Unit = { _, _ -> }
): McpRoutes {
    // Installed BEFORE ContentNegotiation so it intercepts well-known and
    // OAuth endpoints before any downstream plugin has a chance to parse
    // bodies. Only active when the caller supplies a token; tests that
    // don't care leave it null. See issue #177.
    if (internalToken != null) {
        installInternalTokenGuard(internalToken)
    }
    // After the token guard, so only bridge-forwarded requests are judged,
    // and before every route. See #812 and [SniPolicy].
    if (sniPolicy != null) {
        installSniGuard(sniPolicy, log)
    }

    install(ContentNegotiation) {
        json(mcpJson)
    }

    val routes = McpRoutes(
        registry = registry,
        tokenStore = tokenStore,
        deviceCodeManager = deviceCodeManager,
        authorizationCodeManager = authorizationCodeManager,
        auditListener = auditListener,
        hostname = hostname,
        integration = integration,
        clock = clock,
        rateLimiter = rateLimiter,
        mcpRateLimiter = mcpRateLimiter,
        securityAlertCheck = securityAlertCheck,
        serverName = serverName,
        serverVersion = serverVersion,
        unknownClientLabeler = unknownClientLabeler,
        sniEnforced = sniPolicy != null,
        toolCallCaps = toolCallCaps,
        log = log
    )

    routing {
        get("/.well-known/oauth-protected-resource/{path...}") {
            with(routes) { call.handleProtectedResourceMetadata() }
        }
        get("/.well-known/oauth-authorization-server/{path...}") {
            with(routes) { call.handleAuthorizationServerMetadata() }
        }
        get("/.well-known/oauth-authorization-server") {
            with(routes) { call.handleAuthorizationServerMetadata() }
        }
        post("/register") { with(routes) { call.handleRegister() } }
        post("/device/authorize") { with(routes) { call.handleDeviceAuthorize() } }
        get("/authorize") { with(routes) { call.handleAuthorize() } }
        get("/authorize/status") { with(routes) { call.handleAuthorizeStatus() } }
        post("/token") { with(routes) { call.handleToken() } }
        post("/mcp") { with(routes) { call.handleMcp() } }
        delete("/mcp") { with(routes) { call.handleMcpDelete() } }
    }
    return routes
}

/**
 * Holds dependencies and implements one handler method per MCP/OAuth route.
 *
 * Each handler is a suspend extension on [RoutingCall] so it has direct access to the
 * Ktor call context via `with(routes) { call.handleX() }` from the wire-up block.
 */
@Suppress("LongParameterList")
class McpRoutes(
    private val registry: ProviderRegistry,
    private val tokenStore: TokenStore,
    private val deviceCodeManager: DeviceCodeManager,
    private val authorizationCodeManager: AuthorizationCodeManager,
    private val auditListener: AuditListener?,
    private val hostname: String,
    private val integration: String,
    private val clock: Clock,
    private val rateLimiter: RateLimiter?,
    private val mcpRateLimiter: RateLimiter?,
    private val securityAlertCheck: (suspend () -> Boolean)?,
    private val serverName: String,
    private val serverVersion: String,
    private val unknownClientLabeler: UnknownClientLabeler? = null,
    /** True when an [SniPolicy] is installed: route by SNI, never by `Host` (#812). */
    private val sniEnforced: Boolean = false,
    private val toolCallCaps: ToolCallCaps = ToolCallCaps(),
    private val log: (LogLevel, String) -> Unit
) {
    // Per-session MCP servers, keyed by "$integration:$sessionId"
    private val sessions = mutableMapOf<String, SessionEntry>()
    private val sessionsMutex = Mutex()

    /**
     * Builds the [HttpTransport] for a new session. Production always uses a
     * plain [HttpTransport]; `core:mcp` tests substitute one that records its
     * `close()` so the session close paths ([shutdown], [sweepExpiredSessions],
     * [evictOldestIfNeeded]) are observable at all — nothing else in the module
     * can see a transport, because [sessions] and [SessionEntry] are private.
     * Must be set before the first session is created. See issue #571.
     */
    internal var transportFactory: () -> HttpTransport = { HttpTransport() }

    /**
     * What [SniGuard] established for this request, or `null` when no
     * [SniPolicy] is installed. With one installed the guard has already
     * answered every request it could not verify, so a missing route here is
     * a wiring defect and fails closed rather than falling back to `Host`.
     */
    private fun RoutingCall.sniRoute(): SniRoute? {
        val route = attributes.getOrNull(SniRouteKey)
        check(route != null || !sniEnforced) { "SNI enforced but no SNI route resolved" }
        return route
    }

    // Resolve the public hostname: the connection's SNI when routing by SNI
    // (#812), otherwise the request's Host header, falling back to the
    // configured hostname. This allows a single MCP session to serve
    // multiple integration hostnames correctly.
    private fun RoutingCall.resolveHostname(): String = sniRoute()?.hostname
        ?: request.headers["Host"]?.takeIf { it.isNotEmpty() }
        ?: hostname

    // Resolve the integration name: from the connection's TLS SNI when an
    // [SniPolicy] is installed (production), which [SniGuard] has already
    // checked against the stored secret and against Host (#812). Without one
    // (tests that do not exercise routing), from the Host header.
    // Hostname format: {adjective}-{integration}.{subdomain}.{domain}
    // e.g. "exact-health.abc123.rousecontext.com" -> "health"
    // Falls back to the configured integration parameter.
    private fun RoutingCall.resolveIntegration(): String {
        sniRoute()?.let { return it.integration }
        val host = request.headers["Host"]
            ?.substringBefore(":") // strip port if present
            ?.takeIf { it.isNotEmpty() }
            ?: return integration
        val firstLabel = host.split(".").firstOrNull() ?: return integration
        val parts = firstLabel.split("-", limit = 2)
        return if (parts.size == 2) parts[1] else integration
    }

    // Helper: if a security alert is active, block the request with 503.
    private suspend fun RoutingCall.rejectIfSecurityAlert(): Boolean {
        // Issue #419 finding #1: securityAlertCheck is `suspend` so request
        // handlers can wait for the underlying DataStore-backed alert flag to
        // emit its first value before deciding. A pre-#419 synchronous read
        // returned the initialValue=false default during the brief cold-start
        // window between process spawn and first DataStore emission, which
        // bypassed the alert gate for the very first request after wake.
        if (securityAlertCheck?.invoke() == true) {
            respond(
                HttpStatusCode.ServiceUnavailable,
                OAuthError("security_alert")
            )
            return true
        }
        return false
    }

    /**
     * Sweeps sessions that have been idle longer than [SESSION_IDLE_TIMEOUT_MS].
     * Called inline before session lookup so tests with a [FakeClock] can observe
     * eviction without a background coroutine.
     *
     * Removes the expired entries from the map under [sessionsMutex], then closes
     * their transports after releasing it — the same shape as [shutdown] and the
     * cap eviction in [evictOldestIfNeeded]. This runs on every `/mcp` request
     * and [sessionsMutex] guards every other session lookup, so a close that ever
     * blocks, suspends, or takes a lock of its own must not do so while holding it.
     * Eviction stays atomic with respect to the map; only the close moves out.
     * See issue #560.
     */
    internal suspend fun sweepExpiredSessions() {
        val now = clock.currentTimeMillis()
        val expired: List<SessionEntry>
        sessionsMutex.withLock {
            val expiredKeys = sessions.entries
                .filter { now - it.value.lastAccessedAt > SESSION_IDLE_TIMEOUT_MS }
                .map { it.key }
            expired = expiredKeys.mapNotNull { sessions.remove(it) }
        }
        for (entry in expired) {
            try {
                entry.transport.close()
            } catch (_: Exception) {
                // best-effort cleanup
            }
        }
    }

    /**
     * Gracefully shuts down all active MCP sessions: takes and clears the
     * session map under its mutex, then closes each session's [HttpTransport]
     * outside the lock, so a slow close cannot block other session traffic.
     *
     * There is no stream to end here. `/mcp` is POST and DELETE only, and an
     * SSE response is a response *form* of POST — [respondMcpResponse] writes
     * a single frame with `respondText` when the client sends
     * `Accept: text/event-stream`, so the HTTP response has already completed
     * before this runs. [HttpTransport.close] invokes the transport's close
     * handler and holds no socket of its own.
     *
     * Safe to call when no sessions exist and safe to call multiple times.
     * See issue #446.
     */
    suspend fun shutdown() {
        val entries: List<SessionEntry>
        sessionsMutex.withLock {
            entries = sessions.values.toList()
            sessions.clear()
        }
        for (entry in entries) {
            try {
                entry.transport.close()
            } catch (_: Exception) {
                // best-effort cleanup
            }
        }
    }

    /**
     * Enforces [MAX_SESSIONS_PER_INTEGRATION] by evicting the oldest session
     * for the given integration when the cap is reached. Called while holding
     * [sessionsMutex]. Returns the evicted entry (if any) so the caller can
     * close its transport outside the lock.
     */
    private fun evictOldestIfNeeded(integration: String): SessionEntry? {
        val integrationEntries = sessions.entries
            .filter { it.value.integration == integration }
        if (integrationEntries.size >= MAX_SESSIONS_PER_INTEGRATION) {
            val oldest = integrationEntries.minByOrNull { it.value.lastAccessedAt }
            if (oldest != null) {
                return sessions.remove(oldest.key)
            }
        }
        return null
    }

    // RFC 9728: Protected Resource Metadata.
    // Claude's MCP client discovers OAuth by requesting:
    //   GET /.well-known/oauth-protected-resource/mcp
    suspend fun RoutingCall.handleProtectedResourceMetadata() {
        val ri = resolveIntegration()
        if (registry.providerForPath(ri) == null) {
            respond(HttpStatusCode.NotFound)
            return
        }
        val baseUrl = "https://${resolveHostname()}"
        respond(
            ProtectedResourceMetadata(
                resource = "$baseUrl/mcp",
                authorizationServers = listOf(baseUrl)
            )
        )
    }

    // RFC 8414: OAuth authorization server metadata.
    suspend fun RoutingCall.handleAuthorizationServerMetadata() {
        val ri = resolveIntegration()
        if (registry.providerForPath(ri) == null) {
            respond(HttpStatusCode.NotFound)
            return
        }
        val metadata = buildOAuthMetadata(resolveHostname())
        respond(metadata)
    }

    // RFC 7591 Dynamic Client Registration -- accepts any client and
    // returns a client_id. We don't enforce client authentication for the
    // device code flow, so this is a simple pass-through.
    @Suppress("LongMethod", "ReturnCount")
    suspend fun RoutingCall.handleRegister() {
        if (rejectIfSecurityAlert()) return
        val ri = resolveIntegration()
        if (registry.providerForPath(ri) == null) {
            respond(HttpStatusCode.NotFound)
            return
        }
        if (rateLimiter != null && !rateLimiter.tryAcquire("$ri/register")) {
            respond(HttpStatusCode.TooManyRequests)
            return
        }

        val body = try {
            val text = withTimeout(5000) {
                receiveText()
            }
            mcpJson.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            log(
                LogLevel.WARN,
                "McpRouting: /register body read failed: " +
                    "${e::class.simpleName}: ${e.message}"
            )
            respondText(
                "{}",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest
            )
            return
        }

        // Validate redirect_uris: only http/https schemes allowed
        val rawUris = (body["redirect_uris"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.content }
            ?: emptyList()
        val validUris = rawUris.filter { uri ->
            try {
                val scheme = URI(uri).scheme?.lowercase()
                scheme == "http" || scheme == "https"
            } catch (_: Exception) {
                false
            }
        }
        if (validUris.isEmpty()) {
            respond(
                HttpStatusCode.BadRequest,
                OAuthError(
                    error = "invalid_redirect_uri",
                    errorDescription = "At least one http or https redirect_uri is required"
                )
            )
            return
        }
        val redirectUris = validUris

        val clientId = UUID.randomUUID().toString()
        // Per issue #345: when DCR omits `client_name`, assign a monotonic
        // `Unknown (#N)` label keyed on the freshly-minted `client_id` so
        // the client is still attributable in audit rows and the authorized
        // clients list. Falls back to the literal "unknown" only when no
        // labeler is configured (older tests / embed paths).
        val clientName = body["client_name"]?.jsonPrimitive?.content
            ?: unknownClientLabeler?.labelFor(clientId)
            ?: "unknown"
        try {
            authorizationCodeManager.registerClient(clientId, clientName, redirectUris)
        } catch (e: IllegalArgumentException) {
            respondText(
                mcpJson.encodeToString(
                    OAuthError.serializer(),
                    OAuthError(
                        error = "invalid_redirect_uri",
                        errorDescription = e.message ?: "Invalid redirect_uri"
                    )
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest
            )
            return
        }
        val response = ClientRegistrationResponse(
            clientId = clientId,
            clientName = clientName,
            redirectUris = validUris,
            grantTypes = listOf(
                "authorization_code",
                "urn:ietf:params:oauth:grant-type:device_code"
            ),
            responseTypes = listOf("code")
        )
        respondText(
            mcpJson.encodeToString(ClientRegistrationResponse.serializer(), response),
            ContentType.Application.Json,
            HttpStatusCode.Created
        )
    }

    // Device code authorize -- no auth required
    suspend fun RoutingCall.handleDeviceAuthorize() {
        if (rejectIfSecurityAlert()) return
        val ri = resolveIntegration()
        if (registry.providerForPath(ri) == null) {
            respond(HttpStatusCode.NotFound)
            return
        }
        if (rateLimiter != null && !rateLimiter.tryAcquire("$ri/device_authorize")) {
            respond(HttpStatusCode.TooManyRequests)
            return
        }

        val response = deviceCodeManager.authorize(ri)
        respond(
            DeviceAuthorizationResponse(
                deviceCode = response.deviceCode,
                userCode = response.userCode,
                verificationUri = "https://${resolveHostname()}/device",
                expiresIn = DEVICE_CODE_EXPIRES_IN_SECONDS,
                interval = response.interval.toLong()
            )
        )
    }

    // Authorization code flow -- returns HTML page with display code
    @Suppress("LongMethod", "ReturnCount", "CyclomaticComplexMethod")
    suspend fun RoutingCall.handleAuthorize() {
        if (rejectIfSecurityAlert()) return
        val ri = resolveIntegration()
        if (registry.providerForPath(ri) == null) {
            respond(HttpStatusCode.NotFound)
            return
        }
        if (rateLimiter != null && !rateLimiter.tryAcquire("$ri/authorize")) {
            respond(HttpStatusCode.TooManyRequests)
            return
        }

        val responseType = request.queryParameters["response_type"]
        val clientId = request.queryParameters["client_id"]
        val codeChallenge = request.queryParameters["code_challenge"]
        val codeChallengeMethod = request.queryParameters["code_challenge_method"]
        val redirectUri = request.queryParameters["redirect_uri"]
        val state = request.queryParameters["state"]

        val validRequest = responseType == "code" && codeChallengeMethod == "S256"
        val allParamsPresent = clientId != null &&
            codeChallenge != null &&
            redirectUri != null &&
            state != null
        if (!validRequest || !allParamsPresent) {
            respond(HttpStatusCode.BadRequest)
            return
        }

        // Validate redirect_uri scheme
        val uriScheme = try {
            URI(redirectUri!!).scheme?.lowercase()
        } catch (_: Exception) {
            null
        }
        if (uriScheme != "http" && uriScheme != "https") {
            respond(HttpStatusCode.BadRequest)
            return
        }

        // Non-null guaranteed by allParamsPresent check above
        val authRequest = try {
            authorizationCodeManager.createRequest(
                clientId = clientId!!,
                codeChallenge = codeChallenge!!,
                codeChallengeMethod = codeChallengeMethod!!,
                redirectUri = redirectUri,
                state = state!!,
                integration = ri
            )
        } catch (_: IllegalArgumentException) {
            respond(HttpStatusCode.BadRequest)
            return
        }

        val html = buildAuthorizePage(
            displayCode = authRequest.displayCode,
            requestId = authRequest.requestId,
            redirectUri = redirectUri,
            hostname = resolveHostname(),
            integration = ri
        )
        response.headers.append("X-Frame-Options", "DENY")
        response.headers.append(
            "Content-Security-Policy",
            "frame-ancestors 'none'; default-src 'self'; " +
                "script-src 'unsafe-inline'; " +
                "style-src 'unsafe-inline'; " +
                "img-src 'self' data:"
        )
        response.headers.append("X-Content-Type-Options", "nosniff")
        response.headers.append(
            "Strict-Transport-Security",
            "max-age=31536000"
        )
        respondText(html, ContentType.Text.Html)
    }

    // Authorization status polling -- JSON endpoint for JS on the HTML page
    suspend fun RoutingCall.handleAuthorizeStatus() {
        val requestId = request.queryParameters["request_id"]
        if (requestId == null) {
            respond(HttpStatusCode.BadRequest)
            return
        }

        val status = authorizationCodeManager.getStatus(requestId)
        val statusResponse: AuthorizationStatusResponse = when (status) {
            is AuthorizationRequestStatus.Pending ->
                AuthorizationStatusResponse.Pending
            is AuthorizationRequestStatus.Approved ->
                AuthorizationStatusResponse.Approved(
                    code = status.code,
                    state = status.state
                )
            is AuthorizationRequestStatus.Denied ->
                AuthorizationStatusResponse.Denied
            is AuthorizationRequestStatus.Expired ->
                AuthorizationStatusResponse.Expired
        }
        respondText(
            mcpJson.encodeToString(AuthorizationStatusResponse.serializer(), statusResponse),
            ContentType.Application.Json
        )
    }

    // Token exchange -- handles both authorization_code and device_code.
    //
    // Intentionally NOT rate-limited: device-code clients poll this endpoint
    // at `interval` seconds (RFC 8628) until the user approves or denies, so
    // legitimate usage may produce many requests per client. Misuse is bounded
    // by `/authorize` and `/device/authorize` rate limits above, which gate
    // the codes that `/token` can redeem.
    @Suppress("LongMethod", "ReturnCount", "CyclomaticComplexMethod")
    suspend fun RoutingCall.handleToken() {
        if (rejectIfSecurityAlert()) return
        val ri = resolveIntegration()
        if (registry.providerForPath(ri) == null) {
            respond(HttpStatusCode.NotFound)
            return
        }

        val params = when (val body = parseTokenRequestParams(this)) {
            is TokenRequestBody.Parsed -> body.params
            TokenRequestBody.TooLarge -> {
                respond(HttpStatusCode.PayloadTooLarge)
                return
            }
            TokenRequestBody.Malformed -> {
                respond(HttpStatusCode.BadRequest)
                return
            }
        }

        val grantType = params["grant_type"]

        when (grantType) {
            "authorization_code" -> {
                val code = params["code"]
                val codeVerifier = params["code_verifier"]
                if (code == null || codeVerifier == null) {
                    respond(HttpStatusCode.BadRequest)
                    return
                }
                val pair = authorizationCodeManager.exchangeCode(code, codeVerifier)
                if (pair != null) {
                    respond(
                        TokenResponse(
                            accessToken = pair.accessToken,
                            expiresIn = pair.expiresIn,
                            refreshToken = pair.refreshToken
                        )
                    )
                } else {
                    respond(
                        HttpStatusCode.BadRequest,
                        OAuthError("invalid_grant")
                    )
                }
            }
            "urn:ietf:params:oauth:grant-type:device_code" -> {
                val deviceCode = params["device_code"]
                if (deviceCode == null) {
                    respond(HttpStatusCode.BadRequest)
                    return
                }
                respondToDeviceCodePoll(this, deviceCodeManager, deviceCode)
            }
            "refresh_token" -> {
                val refreshTokenValue = params["refresh_token"]
                if (refreshTokenValue == null) {
                    respond(HttpStatusCode.BadRequest)
                    return
                }
                val pair = tokenStore.refreshToken(
                    ri,
                    refreshTokenValue
                )
                if (pair != null) {
                    respond(
                        TokenResponse(
                            accessToken = pair.accessToken,
                            expiresIn = pair.expiresIn,
                            refreshToken = pair.refreshToken
                        )
                    )
                } else {
                    respond(
                        HttpStatusCode.BadRequest,
                        OAuthError("invalid_grant")
                    )
                }
            }
            else -> {
                respond(
                    HttpStatusCode.BadRequest,
                    OAuthError("unsupported_grant_type")
                )
            }
        }
    }

    // MCP Streamable HTTP -- Bearer auth required, session-routed via Mcp-Session-Id.
    /**
     * Sends the `401` + `WWW-Authenticate` challenge that every `/mcp` auth
     * failure returns. Extracted because four call sites built this identical
     * response inline — two in [handleMcp] and two in
     * [authenticateAndLookupSession] — and a challenge that drifts between
     * them is a spec-compliance bug waiting to happen.
     */
    private suspend fun RoutingCall.respondUnauthorized() {
        response.headers.append(
            "WWW-Authenticate",
            "Bearer resource_metadata=\"https://${resolveHostname()}" +
                "/.well-known/oauth-protected-resource\""
        )
        respond(HttpStatusCode.Unauthorized)
    }

    /**
     * Extracts and validates the bearer token for [ri].
     *
     * Returns the token, or null after responding `401` when the header is
     * missing, malformed, or the token does not validate. Callers must return
     * immediately on null — the response has already been sent.
     */
    private suspend fun RoutingCall.authenticateBearer(ri: String): String? {
        val authHeader = request.headers["Authorization"]
        val token = authHeader?.removePrefix("Bearer ")?.takeIf {
            authHeader.startsWith("Bearer ")
        }
        if (token == null || !tokenStore.validateToken(ri, token)) {
            respondUnauthorized()
            return null
        }
        return token
    }

    /**
     * Resolves the DCR client id used for session-ownership enforcement
     * (issue #206).
     *
     * Must be non-null for a token that just passed [authenticateBearer], so a
     * lookup failure indicates a store inconsistency and is treated as `401`.
     * Returns null after responding.
     */
    private suspend fun RoutingCall.resolveCallerClientId(ri: String, token: String): String? {
        val callerClientId = tokenStore.resolveClientId(ri, token)
        if (callerClientId == null) {
            respondUnauthorized()
            return null
        }
        return callerClientId
    }

    /**
     * Resolves the stable, human-readable client label captured once at session
     * creation so every audit event in the session carries the same identifier
     * (issue #344).
     *
     * Falls back to the literal [UNKNOWN_CLIENT_LABEL] only when the bearer is
     * anonymous or unresolvable — authenticated clients always get a concrete
     * label, either the DCR `client_name` or an `Unknown (#N)` labeler
     * assignment (issue #345).
     *
     * Applies the #345 lazy migration in place: pre-#345 DCR rows persisted the
     * literal `"unknown"`, which is upgraded on first resolve so both this
     * session's audit rows and the authorized-clients list see the new label.
     */
    private suspend fun resolveClientLabel(
        ri: String,
        token: String,
        callerClientId: String
    ): String {
        val storedLabel = tokenStore.resolveClientLabel(ri, token)
        return when {
            storedLabel == null -> UNKNOWN_CLIENT_LABEL
            storedLabel == LEGACY_UNKNOWN_LABEL && unknownClientLabeler != null -> {
                val upgraded = unknownClientLabeler.labelFor(callerClientId)
                tokenStore.upgradeClientLabel(ri, callerClientId, upgraded)
                upgraded
            }
            else -> storedLabel
        }
    }

    /**
     * Creates a fresh session entry bound to [callerClientId], installing it at
     * [key] and closing whatever the size cap evicted.
     */
    private suspend fun newSessionEntry(
        ri: String,
        key: String,
        provider: McpServerProvider,
        callerClientId: String,
        clientLabel: String
    ): SessionEntry {
        val (newServer, newTransport) =
            createIntegrationServer(provider, serverName, serverVersion, transportFactory)
        val entry = SessionEntry(
            server = newServer,
            transport = newTransport,
            integration = ri,
            clientId = callerClientId,
            clientLabel = clientLabel,
            lastAccessedAt = clock.currentTimeMillis()
        )
        val evicted = sessionsMutex.withLock {
            val removed = evictOldestIfNeeded(ri)
            sessions[key] = entry
            removed
        }
        try {
            evicted?.transport?.close()
        } catch (_: Exception) {
            // best-effort cleanup
        }
        return entry
    }

    /**
     * Routes a `/mcp` request to its session, by `Mcp-Session-Id`:
     * - `initialize` without a session id creates a new session;
     * - any request carrying a session id looks up the existing session,
     *   recreating it under that id if the process lost it (device restart,
     *   app reinstall) — bound to the current caller;
     * - anything else without a session id is a `400`.
     *
     * Returns null after responding when the request cannot be routed, which
     * covers both the `400` above and the ownership rejection below.
     *
     * **Session-to-client binding (issue #206):** a session is owned by the
     * client id that created it. A different client — even one holding a valid
     * token for the same integration — must not reuse the session id. The
     * rejection is a `404`, matching unknown-session-id behaviour so session
     * existence is not leaked.
     */
    @Suppress("ReturnCount")
    private suspend fun RoutingCall.resolveOrCreateSession(
        ri: String,
        provider: McpServerProvider,
        method: String?,
        incomingSessionId: String?,
        callerClientId: String,
        clientLabel: String
    ): ResolvedSession? {
        if (method == "initialize" && incomingSessionId == null) {
            val newSessionId = UUID.randomUUID().toString()
            val entry = newSessionEntry(
                ri = ri,
                key = "$ri:$newSessionId",
                provider = provider,
                callerClientId = callerClientId,
                clientLabel = clientLabel
            )
            return ResolvedSession(newSessionId, entry)
        }

        if (incomingSessionId == null) {
            // Non-initialize without Mcp-Session-Id
            respond(HttpStatusCode.BadRequest)
            return null
        }

        val key = "$ri:$incomingSessionId"
        val existing = sessionsMutex.withLock { sessions[key] }
        if (existing != null) {
            if (existing.clientId != callerClientId) {
                respond(HttpStatusCode.NotFound)
                return null
            }
            existing.lastAccessedAt = clock.currentTimeMillis()
            return ResolvedSession(incomingSessionId, existing)
        }

        val recreated = newSessionEntry(
            ri = ri,
            key = key,
            provider = provider,
            callerClientId = callerClientId,
            clientLabel = clientLabel
        )
        return ResolvedSession(incomingSessionId, recreated)
    }

    /**
     * Reads and parses the JSON-RPC request body.
     *
     * Returns null after responding on a read timeout (`-32700`, `400`) or on
     * a body that is not valid JSON (`-32700`), so malformed requests get a
     * proper JSON-RPC error before any session routing happens.
     */
    private suspend fun RoutingCall.readJsonRpcBody(): Pair<String, JsonObject>? {
        val requestBody = try {
            withTimeout(MCP_REQUEST_TIMEOUT_MS) {
                receiveText()
            }
        } catch (e: Exception) {
            log(
                LogLevel.WARN,
                "McpRouting: /mcp body read failed: " +
                    "${e::class.simpleName}: ${e.message}"
            )
            respondText(
                mcpJson.encodeToString(
                    JsonObject.serializer(),
                    jsonRpcError(JsonNull, -32700, "Request body read timeout")
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest
            )
            return null
        }

        val parsed = try {
            mcpJson.parseToJsonElement(requestBody).jsonObject
        } catch (_: Exception) {
            null
        }

        if (parsed == null) {
            respondText(
                mcpJson.encodeToString(
                    JsonObject.serializer(),
                    jsonRpcError(JsonNull, -32700, "Parse error")
                ),
                ContentType.Application.Json
            )
            return null
        }

        return requestBody to parsed
    }

    /**
     * POST /mcp — the Streamable HTTP request path.
     *
     * The prologue (auth, client identity, body parse, session routing) is
     * factored into the helpers above so this reads as orchestration and each
     * step is separable. The helpers are private, so they are still reached
     * only through a full request from `jvmTest` — the extraction bought
     * reviewability, not direct unit-testability. Making the auth and
     * session-ownership rules callable in isolation would need them to be
     * `internal`, which is a deliberate follow-up rather than something this
     * refactor delivered.
     *
     * `ReturnCount` stays suppressed: the prologue is a chain of guard clauses
     * that each respond and return, and the only way to satisfy the limit is to
     * nest them, which trades a flat readable sequence for a pyramid. The
     * `LongMethod` and `CyclomaticComplexMethod` suppressions this function
     * used to carry are gone.
     */
    @Suppress("ReturnCount")
    suspend fun RoutingCall.handleMcp() {
        if (rejectIfSecurityAlert()) return
        val ri = resolveIntegration()
        val provider = registry.providerForPath(ri)
            ?: run {
                respond(HttpStatusCode.NotFound)
                return
            }
        if (mcpRateLimiter != null &&
            !mcpRateLimiter.tryAcquire("$ri/mcp")
        ) {
            respond(HttpStatusCode.TooManyRequests)
            return
        }

        val token = authenticateBearer(ri) ?: return
        val callerClientId = resolveCallerClientId(ri, token) ?: return

        // Client name (from DCR) for user-facing labels in tools that prompt
        // the user -- e.g. outreach's "X wants to open Y" notification.
        val clientName = tokenStore.resolveClientName(ri, token)

        val (requestBody, parsed) = readJsonRpcBody() ?: return

        val isNotification = !parsed.containsKey("id")
        val method = parsed["method"]?.jsonPrimitive?.contentOrNull
        val incomingSessionId = request.headers["Mcp-Session-Id"]

        // Sweep expired sessions on every request (only the scan and removal are
        // under the mutex, which is cheap; transports close after it is released).
        // Also ensures tests with FakeClock see evictions without a background job.
        sweepExpiredSessions()

        val clientLabel = resolveClientLabel(ri, token, callerClientId)

        val resolved = resolveOrCreateSession(
            ri = ri,
            provider = provider,
            method = method,
            incomingSessionId = incomingSessionId,
            callerClientId = callerClientId,
            clientLabel = clientLabel
        ) ?: return
        val session = resolved.entry

        // Set the Mcp-Session-Id response header
        response.headers.append("Mcp-Session-Id", resolved.sessionId)

        if (isNotification) {
            withContext(McpClientContext(clientName, callerClientId)) {
                dispatchNotification(session.transport, requestBody)
            }
            respond(HttpStatusCode.Accepted)
        } else {
            val context = McpClientContext(clientName, callerClientId, parsed.requestIdOrNull())
            val responseJson = dispatchAndAudit(
                DispatchRequest(requestBody, parsed, method, ri, provider, session),
                context
            )
            respondMcpResponse(responseJson)
        }
    }

    private class DispatchRequest(
        val body: String,
        val parsed: JsonObject,
        val method: String?,
        val integration: String,
        val provider: McpServerProvider,
        val session: SessionEntry
    )

    /**
     * Dispatches one JSON-RPC request with a response and emits its audit
     * events. A built-in `tools/call` runs under the hard caps (#844); the
     * tool-call audit event carries the sizes and any cap hit.
     */
    private suspend fun dispatchAndAudit(
        request: DispatchRequest,
        context: McpClientContext
    ): String {
        val startMs = clock.currentTimeMillis()
        val observation = ToolCallObservation()
        val transport = request.session.transport
        val dispatched = withContext(context + observation) {
            if (request.method == "tools/call" && !request.provider.enforcesCallCaps) {
                dispatchCappedToolCall(transport, request.body, request.parsed, request.provider)
            } else {
                val response = dispatchJsonRpc(transport, request.body)
                CappedResponse(response, utf8Length(response))
            }
        }

        if (auditListener != null) {
            emitAuditEvent(
                auditListener,
                request.parsed,
                dispatched.json,
                request.integration,
                request.session.clientLabel,
                startMs,
                clock,
                log,
                ToolCallMeasures(
                    requestBytes = utf8Length(request.body),
                    responseBytes = dispatched.producedBytes,
                    capHit = observation.capHit,
                    providerStopped = observation.providerStopped
                )
            )
        }
        return dispatched.json
    }

    /**
     * Runs one built-in `tools/call` under the hard caps (#844). Past
     * [ToolCallCaps.timeoutMs] the call is cancelled; a response over
     * [ToolCallCaps.maxResponseBytes] is discarded. Either way the AI client
     * gets a tool error naming the integration, and [ToolCallObservation.capHit]
     * is set for the audit entry.
     *
     * The tool runs in a child so the timeout cancels it. A tool blocked in
     * non-cancellable I/O holds the HTTP response until it returns, and the
     * AI client then still gets the cut-off error, not the late result.
     */
    private suspend fun dispatchCappedToolCall(
        transport: HttpTransport,
        requestBody: String,
        parsed: JsonObject,
        provider: McpServerProvider
    ): CappedResponse = coroutineScope {
        val observation = checkNotNull(coroutineContext[ToolCallObservation])
        val id = parsed["id"] ?: JsonNull
        val call = async { dispatchJsonRpc(transport, requestBody) }
        val response = withTimeoutOrNull(toolCallCaps.timeoutMs) { call.await() }
        if (response == null) {
            call.cancel()
            observation.capHit = CapHit.TIMEOUT
            val error = toolErrorResponse(
                id,
                ToolCallCaps.timeoutMessage(provider.displayName, toolCallCaps.timeoutMs)
            )
            return@coroutineScope CappedResponse(error, utf8Length(error))
        }
        val size = utf8Length(response)
        if (size > toolCallCaps.maxResponseBytes) {
            observation.capHit = CapHit.RESPONSE_TOO_LARGE
            val tool = parsed["params"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                ?: "this tool"
            log(LogLevel.WARN, "McpRouting: ${provider.id}/$tool response over the size cap")
            val error = toolErrorResponse(
                id,
                ToolCallCaps.responseTooLargeMessage(
                    provider.displayName,
                    tool,
                    size,
                    toolCallCaps.maxResponseBytes
                )
            )
            return@coroutineScope CappedResponse(error, size)
        }
        CappedResponse(response, size)
    }

    /**
     * Respond with the MCP JSON-RPC response, choosing between
     * `application/json` and `text/event-stream` based on the client's
     * `Accept` header. Per Streamable HTTP spec, clients send
     * `Accept: application/json, text/event-stream`; the server may
     * respond with either. Some proxies (e.g. Anthropic's) require the
     * SSE form, so we prefer event-stream when the client accepts it.
     */
    private suspend fun RoutingCall.respondMcpResponse(responseJson: String) {
        val accept = request.headers["Accept"].orEmpty()
        if (accept.contains("text/event-stream", ignoreCase = true)) {
            val sse = "event: message\ndata: $responseJson\n\n"
            respondText(sse, ContentType.Text.EventStream)
        } else {
            respondText(responseJson, ContentType.Application.Json)
        }
    }

    /**
     * Common auth + session lookup for DELETE /mcp. Returns the
     * resolved [SessionLookup] on success, or null if an error response
     * has already been sent.
     */
    @Suppress("ReturnCount")
    private suspend fun RoutingCall.authenticateAndLookupSession(): SessionLookup? {
        if (rejectIfSecurityAlert()) return null
        val ri = resolveIntegration()
        if (registry.providerForPath(ri) == null) {
            respond(HttpStatusCode.NotFound)
            return null
        }

        val token = authenticateBearer(ri) ?: return null

        // Ordering matters and is preserved from before the extraction: the
        // missing-session-id 400 is reported before the client-id 401, so a
        // DELETE without the header keeps returning 400 rather than 401.
        val incomingSessionId = request.headers["Mcp-Session-Id"]
        if (incomingSessionId == null) {
            respond(HttpStatusCode.BadRequest)
            return null
        }

        val callerClientId = resolveCallerClientId(ri, token) ?: return null

        return SessionLookup(ri, incomingSessionId, callerClientId)
    }

    // DELETE /mcp -- session teardown (Streamable HTTP spec).
    suspend fun RoutingCall.handleMcpDelete() {
        val lookup = authenticateAndLookupSession() ?: return
        val key = "${lookup.integration}:${lookup.sessionId}"
        val entry = sessionsMutex.withLock { sessions.remove(key) }
        if (entry == null) {
            respond(HttpStatusCode.NotFound)
            return
        }
        if (entry.clientId != lookup.callerClientId) {
            // Put it back -- wrong client
            sessionsMutex.withLock { sessions[key] = entry }
            respond(HttpStatusCode.NotFound)
            return
        }

        try {
            entry.transport.close()
        } catch (_: Exception) {
            // best-effort cleanup
        }
        respond(HttpStatusCode.OK)
    }
}

private suspend fun respondToDeviceCodePoll(
    call: RoutingCall,
    deviceCodeManager: DeviceCodeManager,
    deviceCode: String
) {
    val result = deviceCodeManager.poll(deviceCode)
    when (result.status) {
        DeviceCodeStatus.APPROVED -> {
            val pair = result.tokenPair!!
            call.respond(
                TokenResponse(
                    accessToken = pair.accessToken,
                    expiresIn = pair.expiresIn,
                    refreshToken = pair.refreshToken
                )
            )
        }
        DeviceCodeStatus.AUTHORIZATION_PENDING -> {
            call.respond(
                HttpStatusCode.BadRequest,
                OAuthError("authorization_pending")
            )
        }
        DeviceCodeStatus.SLOW_DOWN -> {
            call.respond(
                HttpStatusCode.BadRequest,
                OAuthError("slow_down")
            )
        }
        DeviceCodeStatus.ACCESS_DENIED -> {
            call.respond(
                HttpStatusCode.BadRequest,
                OAuthError("access_denied")
            )
        }
        DeviceCodeStatus.EXPIRED_TOKEN -> {
            call.respond(
                HttpStatusCode.BadRequest,
                OAuthError("expired_token")
            )
        }
        DeviceCodeStatus.INVALID_CODE -> {
            call.respond(
                HttpStatusCode.BadRequest,
                OAuthError("invalid_grant")
            )
        }
    }
}

/** The JSON-RPC id of a request, or null when absent or not a valid id. */
private fun JsonObject.requestIdOrNull(): RequestId? = try {
    get("id")?.let { mcpJson.decodeFromJsonElement(RequestId.serializer(), it) }
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

/**
 * Creates a fresh SDK [Server] + [HttpTransport] pair for a single MCP session.
 */
private suspend fun createIntegrationServer(
    provider: McpServerProvider,
    serverName: String,
    serverVersion: String,
    transportFactory: () -> HttpTransport
): Pair<Server, HttpTransport> {
    val server = Server(
        Implementation(name = serverName, version = serverVersion),
        ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = false),
                resources = ServerCapabilities.Resources(
                    subscribe = false,
                    listChanged = false
                )
            )
        )
    )
    provider.register(server)

    val transport = transportFactory()
    val session = server.createSession(transport)
    provider.configureSession(session)

    return Pair(server, transport)
}

/**
 * Dispatches a raw JSON-RPC request string through the SDK Server via HttpTransport.
 * Returns the JSON-RPC response string.
 */
internal suspend fun dispatchNotification(transport: HttpTransport, requestBody: String) {
    val message = try {
        mcpJson.decodeFromString(JSONRPCMessage.serializer(), requestBody)
    } catch (_: Exception) {
        return
    }
    transport.handleNotification(message)
}

internal suspend fun dispatchJsonRpc(transport: HttpTransport, requestBody: String): String {
    val message = try {
        mcpJson.decodeFromString(JSONRPCMessage.serializer(), requestBody)
    } catch (_: Exception) {
        return mcpJson.encodeToString(
            JsonObject.serializer(),
            jsonRpcError(JsonNull, -32700, "Parse error")
        )
    }

    return try {
        val response = transport.handleRequest(message)
        mcpJson.encodeToString(JSONRPCMessage.serializer(), response)
    } catch (e: Exception) {
        mcpJson.encodeToString(
            JsonObject.serializer(),
            jsonRpcError(JsonNull, -32603, e.message ?: "Internal error")
        )
    }
}

/** Outcome of a size-bounded body read. See [receiveBoundedText]. */
private sealed interface BoundedBody {
    /** The complete body, which was at or under the cap. */
    data class Text(val value: String) : BoundedBody

    /** The body exceeded the cap and was NOT read past the cap. */
    data object TooLarge : BoundedBody

    /** The body could not be read: timed out, or the connection failed. */
    data object Unreadable : BoundedBody
}

/**
 * Reads at most [maxBytes] of the request body, failing closed.
 *
 * Two guards, because either one alone leaves a hole:
 *
 *  - A `Content-Length` already above the cap is rejected BEFORE the body is
 *    touched at all, so the cheap case stays cheap.
 *  - The read itself then goes through [readBounded], which takes exactly
 *    `maxBytes + 1` bytes off the channel. A chunked body, or one whose
 *    `Content-Length` understates what is actually sent, therefore still
 *    cannot make this process accumulate more than a single byte past the cap.
 *
 * The read is also wrapped in a timeout, for the same reason `/register` and
 * `/mcp` wrap theirs: a size cap alone does not stop a client dripping bytes
 * slowly and holding the request coroutine open indefinitely.
 *
 * [TimeoutCancellationException] is caught first and by its own narrow type.
 * It IS a [CancellationException], so it has to be taken before the rethrow
 * clause below -- but the rethrow clause has to stay, and stay above the broad
 * one, or cancellation of the enclosing scope would be swallowed here too
 * (`CancellationException` extends `IllegalStateException` on the JVM; see
 * `scripts/check-cancellation-catch-order.sh`).
 */
private suspend fun RoutingCall.receiveBoundedText(maxBytes: Int): BoundedBody {
    val declared = request.contentLength()
    if (declared != null && declared > maxBytes) return BoundedBody.TooLarge
    val bytes = try {
        withTimeout(TOKEN_BODY_TIMEOUT_MS) {
            receiveChannel().readBounded(maxBytes)
        }
    } catch (_: TimeoutCancellationException) {
        return BoundedBody.Unreadable
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return BoundedBody.Unreadable
    }
    return if (bytes == null) {
        BoundedBody.TooLarge
    } else {
        BoundedBody.Text(bytes.decodeToString())
    }
}

/**
 * Takes at most `maxBytes + 1` bytes off this channel, returning null if the
 * extra sentinel byte came back -- which proves the remaining content is longer
 * than [maxBytes] WITHOUT having read it.
 *
 * Reading the sentinel rather than checking a length afterwards is the whole
 * point: `readRemaining()` with no bound would accumulate the entire body in
 * memory first and only then discover it was too big, which is the defect this
 * is fixing (#761). The distinction is invisible from the outside -- both shapes
 * answer 413 -- so it is pinned by a direct test of this function rather than
 * through the endpoint.
 */
internal suspend fun ByteReadChannel.readBounded(maxBytes: Int): ByteArray? {
    val bytes = readRemaining((maxBytes + 1).toLong()).readByteArray()
    return if (bytes.size > maxBytes) null else bytes
}

/**
 * Outcome of reading and parsing a `/token` request body.
 *
 * "Too large" is kept distinct from "malformed" so the endpoint can answer 413
 * rather than 400: a client that gets 400 for a body it considers well-formed
 * has no way to discover that the size was the problem.
 */
private sealed interface TokenRequestBody {
    data class Parsed(val params: Map<String, String?>) : TokenRequestBody
    data object TooLarge : TokenRequestBody
    data object Malformed : TokenRequestBody
}

/**
 * Parses token request parameters from either a form-encoded or a JSON body.
 *
 * Both branches read through [receiveBoundedText], so neither can accumulate an
 * unbounded body. Capping only the JSON branch would leave the common path
 * open: `application/x-www-form-urlencoded` is the default for OAuth token
 * requests, and is what every client we have seen actually sends.
 *
 * The form branch parses the bounded text with [parseUrlEncodedParameters]
 * rather than calling `receiveParameters()`, which would read the channel
 * itself and defeat the cap. The two decode identically; that equivalence is
 * pinned by `TokenBodyLimitTest`, not assumed.
 */
private suspend fun parseTokenRequestParams(call: RoutingCall): TokenRequestBody {
    val text = when (val body = call.receiveBoundedText(MAX_TOKEN_BODY_BYTES)) {
        is BoundedBody.Text -> body.value
        BoundedBody.TooLarge -> return TokenRequestBody.TooLarge
        BoundedBody.Unreadable -> return TokenRequestBody.Malformed
    }
    return try {
        val isForm = call.request.contentType()
            .match(ContentType.Application.FormUrlEncoded)
        val params = if (isForm) {
            // `plusIsSpace = true` is NOT optional and NOT the default: in
            // `application/x-www-form-urlencoded` a `+` means a space, and
            // `receiveParameters()` decodes it that way. Leaving the default
            // here would have silently changed the value of every form field
            // containing a `+`. The equivalence test caught exactly that.
            val parsed = text.parseUrlEncodedParameters(plusIsSpace = true)
            parsed.names().associateWith { parsed[it] }
        } else {
            mcpJson.parseToJsonElement(text).jsonObject.mapValues { (_, v) ->
                if (v is JsonNull) null else v.jsonPrimitive.content
            }
        }
        TokenRequestBody.Parsed(params)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        TokenRequestBody.Malformed
    }
}

/**
 * Builds the HTML page for the authorization code flow.
 * Shows the display code and polls for approval status via JavaScript.
 */
@Suppress("LongMethod")
internal fun buildAuthorizePage(
    displayCode: String,
    requestId: String,
    redirectUri: String,
    hostname: String,
    integration: String
): String {
    val statusUrl = "https://$hostname/authorize/status?request_id=$requestId"
    return """
        <!DOCTYPE html>
        <html lang="en">
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>Rouse Context - Authorize</title>
            <style>
                * { margin: 0; padding: 0; box-sizing: border-box; }
                body {
                    font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto,
                                 sans-serif;
                    background: #f5f5f5;
                    display: flex;
                    justify-content: center;
                    align-items: center;
                    min-height: 100vh;
                    color: #333;
                }
                .card {
                    background: white;
                    border-radius: 12px;
                    padding: 48px;
                    box-shadow: 0 2px 12px rgba(0,0,0,0.1);
                    text-align: center;
                    max-width: 520px;
                    width: 90%;
                }
                .logo { font-size: 24px; font-weight: 700; margin-bottom: 24px; }
                .code {
                    font-size: 36px;
                    font-weight: 700;
                    font-family: 'SF Mono', 'Fira Code', monospace;
                    letter-spacing: 4px;
                    margin: 24px 0;
                    padding: 16px;
                    background: #f0f0f0;
                    border-radius: 8px;
                }
                .instruction {
                    color: #666;
                    margin-bottom: 24px;
                    line-height: 1.5;
                }
                .spinner {
                    width: 32px; height: 32px;
                    border: 3px solid #e0e0e0;
                    border-top-color: #333;
                    border-radius: 50%;
                    animation: spin 0.8s linear infinite;
                    margin: 16px auto;
                }
                @keyframes spin { to { transform: rotate(360deg); } }
                #status { margin-top: 16px; color: #666; }
                .error { color: #c00; }
                .success { color: #080; }
            </style>
        </head>
        <body>
            <div class="card">
                <img src="data:image/png;base64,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" width="64" height="64" alt="Rouse Context" style="border-radius: 16px; margin-bottom: 12px; display: block; margin-left: auto; margin-right: auto;" />
                <div class="logo">Rouse Context</div>
                <p class="instruction">Approve this request on your device</p>
                <div class="code">$displayCode</div>
                <p class="instruction">
                    Check your phone for a notification with this code
                </p>
                <div class="spinner" id="spinner"></div>
                <div id="status">Waiting for approval...</div>
            </div>
            <script>
                var statusUrl = '${htmlEscapeForJs(statusUrl)}';
                var redirectBase = '${htmlEscapeForJs(redirectUri)}';
                var poll = setInterval(async function() {
                    try {
                        var resp = await fetch(statusUrl);
                        var data = await resp.json();
                        if (data.status === 'approved') {
                            clearInterval(poll);
                            document.getElementById('spinner').style.display = 'none';
                            document.getElementById('status').className = 'success';
                            document.getElementById('status').textContent = 'Approved! Redirecting...';
                            var redirect = new URL(redirectBase);
                            redirect.searchParams.set('code', data.code);
                            redirect.searchParams.set('state', data.state);
                            window.location.href = redirect.toString();
                        } else if (data.status === 'denied') {
                            clearInterval(poll);
                            document.getElementById('spinner').style.display = 'none';
                            document.getElementById('status').className = 'error';
                            document.getElementById('status').textContent = 'Request denied';
                        } else if (data.status === 'expired') {
                            clearInterval(poll);
                            document.getElementById('spinner').style.display = 'none';
                            document.getElementById('status').className = 'error';
                            document.getElementById('status').textContent = 'Request expired';
                        }
                    } catch (e) {
                        // Ignore transient fetch errors
                    }
                }, 1000);
            </script>
        </body>
        </html>
    """.trimIndent()
}

/**
 * Emits audit events for every JSON-RPC request.
 *
 * Fires [AuditListener.onRequest] for every method. When the method is
 * `tools/call`, additionally fires [AuditListener.onToolCall] with the
 * specialized tool-call payload.
 *
 * All failures are swallowed: audit is best-effort and must never cause a
 * request to fail.
 */
@Suppress("TooGenericExceptionCaught", "LongParameterList")
private suspend fun emitAuditEvent(
    auditListener: AuditListener,
    request: JsonObject,
    responseJson: String,
    integration: String,
    clientLabel: String,
    startMs: Long,
    clock: Clock,
    log: (LogLevel, String) -> Unit,
    measures: ToolCallMeasures = ToolCallMeasures()
) {
    val method = try {
        request["method"]?.jsonPrimitive?.content
    } catch (_: Exception) {
        null
    } ?: return

    val durationMs = clock.currentTimeMillis() - startMs

    emitRequestEvent(
        auditListener,
        request,
        responseJson,
        integration,
        method,
        startMs,
        durationMs,
        log
    )

    if (method == "tools/call") {
        emitToolCallEvent(
            auditListener,
            request,
            responseJson,
            integration,
            clientLabel,
            startMs,
            durationMs,
            log,
            measures
        )
    }
}

@Suppress("TooGenericExceptionCaught", "LongParameterList")
private suspend fun emitRequestEvent(
    auditListener: AuditListener,
    request: JsonObject,
    responseJson: String,
    integration: String,
    method: String,
    startMs: Long,
    durationMs: Long,
    log: (LogLevel, String) -> Unit
) {
    try {
        val params = request["params"]
        val resultBytes = if (responseJson.isEmpty()) null else responseJson.length
        auditListener.onRequest(
            McpRequestEvent(
                sessionId = integration,
                providerId = integration,
                timestamp = startMs,
                method = method,
                params = params,
                resultBytes = resultBytes,
                durationMs = durationMs
            )
        )
    } catch (e: Exception) {
        log(LogLevel.ERROR, "Audit: failed to emit onRequest event: ${e.message}")
    }
}

@Suppress("TooGenericExceptionCaught", "ReturnCount", "LongParameterList")
private suspend fun emitToolCallEvent(
    auditListener: AuditListener,
    request: JsonObject,
    responseJson: String,
    integration: String,
    clientLabel: String,
    startMs: Long,
    durationMs: Long,
    log: (LogLevel, String) -> Unit,
    measures: ToolCallMeasures
) {
    try {
        val params = request["params"]?.jsonObject ?: return
        val toolName = params["name"]?.jsonPrimitive?.content ?: return
        val arguments = params["arguments"]?.jsonObject
            ?.mapValues { (_, v) -> v }
            ?: emptyMap()

        val result = parseToolCallResult(responseJson)

        auditListener.onToolCall(
            ToolCallEvent(
                sessionId = integration,
                providerId = integration,
                timestamp = startMs,
                toolName = toolName,
                arguments = arguments,
                result = result,
                durationMs = durationMs,
                clientLabel = clientLabel,
                requestBytes = measures.requestBytes,
                responseBytes = measures.responseBytes,
                capHit = measures.capHit,
                providerStopped = measures.providerStopped
            )
        )
    } catch (e: Exception) {
        // Audit is best-effort; never fail the request due to audit errors
        log(LogLevel.ERROR, "Audit: failed to emit tool-call event: ${e.message}")
    }
}

/** A dispatched response, and the size the tool produced before any cap replaced it. */
private class CappedResponse(val json: String, val producedBytes: Int)

/** Per-call numbers for the tool-call audit event (#844). */
private data class ToolCallMeasures(
    val requestBytes: Int = 0,
    val responseBytes: Int = 0,
    val capHit: CapHit? = null,
    val providerStopped: Boolean = false
)

/** A JSON-RPC success response carrying a tool error with [message]. */
private fun toolErrorResponse(id: JsonElement, message: String): String = mcpJson.encodeToString(
    JsonObject.serializer(),
    buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "result",
            buildJsonObject {
                put(
                    "content",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", message)
                            }
                        )
                    }
                )
                put("isError", true)
            }
        )
    }
)

/** UTF-8 byte length of [s] without allocating the encoded bytes. */
internal fun utf8Length(s: String): Int {
    var bytes = 0
    var i = 0
    while (i < s.length) {
        val c = s[i]
        bytes += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            Character.isHighSurrogate(c) &&
                i + 1 < s.length &&
                Character.isLowSurrogate(s[i + 1]) -> {
                i++
                4
            }
            else -> 3
        }
        i++
    }
    return bytes
}

private fun parseToolCallResult(responseJson: String): CallToolResult {
    val responseObj = mcpJson.parseToJsonElement(responseJson).jsonObject
    val error = responseObj["error"]
    val isError = error != null && error !is JsonNull
    val resultObj = responseObj["result"]?.jsonObject

    return if (isError) {
        val errorMsg = error?.jsonObject?.get("message")?.jsonPrimitive?.content
            ?: "Unknown error"
        CallToolResult(
            content = listOf(TextContent(errorMsg)),
            isError = true
        )
    } else {
        val contentArray = resultObj?.get("content")?.jsonArray
        val textContent = contentArray?.mapNotNull { element ->
            val obj = element.jsonObject
            val text = obj["text"]?.jsonPrimitive?.content
            text?.let { TextContent(it) }
        } ?: emptyList()
        val resultIsError = resultObj?.get("isError")?.jsonPrimitive?.content == "true"
        CallToolResult(content = textContent, isError = resultIsError)
    }
}

/**
 * HTML-escapes a string for safe embedding inside a JavaScript string literal
 * within an HTML `<script>` tag. Escapes &, <, >, ", ', /, and backslash.
 */
internal fun htmlEscapeForJs(value: String): String {
    val sb = StringBuilder(value.length)
    for (ch in value) {
        when (ch) {
            '&' -> sb.append("\\x26")
            '<' -> sb.append("\\x3c")
            '>' -> sb.append("\\x3e")
            '"' -> sb.append("\\x22")
            '\'' -> sb.append("\\x27")
            '\\' -> sb.append("\\\\")
            '/' -> sb.append("\\x2f")
            else -> sb.append(ch)
        }
    }
    return sb.toString()
}

/** Timeout for reading the MCP request body and dispatching it (30 seconds). */
private const val MCP_REQUEST_TIMEOUT_MS = 30_000L

/**
 * Maximum accepted `/token` request body, in bytes (#761).
 *
 * Sized from what this codebase actually sends rather than picked as a round
 * number. Every OAuth credential here is 32 random bytes rendered base64url --
 * 43 characters -- from [AuthorizationCodeManager], [DeviceCodeManager] and the
 * token store, and `client_id` is a UUID, 36 characters. The largest token
 * request RFC 6749/7636 permit against this server is therefore an
 * `authorization_code` grant carrying a 43-character `code`, a `code_verifier`
 * at RFC 7636's 128-character maximum, a UUID `client_id` and a `redirect_uri`:
 * 268 bytes before the redirect URI. `TokenBodyLimitTest` measures that against
 * the real generators instead of trusting this comment.
 *
 * 4096 leaves roughly 3.8 KB for a `redirect_uri`, well past the ~2 KB that
 * browsers and intermediaries impose on a URL anyway, and is deliberately below
 * the 8192 bytes Ktor CIO already accepts unconditionally for a SINGLE request
 * header line. That is the anchor: with this cap a `/token` body can never be
 * the largest thing this endpoint has already agreed to buffer, so the body
 * stops being the dominant memory term rather than merely being smaller.
 */
internal const val MAX_TOKEN_BODY_BYTES = 4096

/**
 * Read timeout for the `/token` request body.
 *
 * Matches `/register`'s 5 seconds: both carry a few hundred bytes from a client
 * that has already completed a TLS handshake, so anything slower is not a real
 * client. `/mcp` is the one that legitimately needs 30s, because its body is a
 * tool call rather than a credential exchange.
 */
private const val TOKEN_BODY_TIMEOUT_MS = 5_000L

/** RFC 8628 device code lifetime (10 minutes). Matches [DeviceCodeManager]. */
private const val DEVICE_CODE_EXPIRES_IN_SECONDS = 600L

private fun jsonRpcError(id: JsonElement, code: Int, message: String): JsonObject =
    buildJsonObject {
        put("jsonrpc", "2.0")
        put(
            "error",
            buildJsonObject {
                put("code", code)
                put("message", message)
            }
        )
        put("id", id)
    }
