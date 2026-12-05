package com.rousecontext.mcp.core

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import java.security.MessageDigest
import kotlinx.serialization.json.Json

/**
 * Header carrying the TLS SNI host name of the connection a request arrived
 * on. The bridge reads it from the completed handshake and injects it next to
 * [INTERNAL_TOKEN_HEADER], after dropping any copy the client sent, so the
 * routing layer can trust it where it cannot trust `Host`. See #812.
 */
const val INTERNAL_SNI_HEADER: String = "X-Internal-Sni"

/**
 * RFC 9110 section 15.5.20: the request was directed at a server that will
 * not produce a response for its target URI. It tells a client that reused a
 * connection for another origin to retry on a fresh connection. Ktor has no
 * constant for it.
 */
val MISDIRECTED_REQUEST: HttpStatusCode = HttpStatusCode(421, "Misdirected Request")

/**
 * Turns on SNI-based routing (#812). With a policy installed, every request
 * is routed to the integration its connection's SNI names, and only if:
 *
 * - the bridge supplied exactly one non-empty [INTERNAL_SNI_HEADER];
 * - the SNI's first label is `{secret}-{integration}` and matches the secret
 *   stored for that integration ([secretForIntegration]);
 * - the `Host` header, if present, names the same host as the SNI.
 *
 * Anything else is answered with [MISDIRECTED_REQUEST] and logged at WARN
 * with integration names only, never a secret.
 */
fun interface SniPolicy {
    /**
     * The full first SNI label the device issued for [integration] (for
     * example `brave-health`), or `null` if it holds none.
     */
    suspend fun secretForIntegration(integration: String): String?
}

/** What [SniGuard] established about a request it let through. */
internal class SniRoute(val integration: String, val hostname: String)

internal val SniRouteKey = AttributeKey<SniRoute>("SniRoute")

/**
 * Ktor plugin that enforces an [SniPolicy]. Runs from `onCall`, after
 * [InternalTokenGuard] (installed first), so only bridge-forwarded requests
 * reach it, and before any route handler.
 */
internal val SniGuard = createApplicationPlugin(
    name = "SniGuard",
    createConfiguration = ::SniGuardConfig
) {
    val policy = pluginConfig.policy ?: error("SniGuard installed without a policy")
    val log = pluginConfig.log
    val rejectionJson = Json.encodeToString(
        OAuthError.serializer(),
        OAuthError(error = "misdirected_request")
    )

    onCall { call ->
        // InternalTokenGuard already answered: nothing further to decide.
        if (call.isHandled) return@onCall
        when (val verdict = verifySni(call, policy)) {
            is SniVerdict.Accepted -> call.attributes.put(SniRouteKey, verdict.route)
            is SniVerdict.Rejected -> {
                log(LogLevel.WARN, "Refused request with 421: ${verdict.reason}")
                call.respondText(
                    text = rejectionJson,
                    contentType = ContentType.Application.Json,
                    status = MISDIRECTED_REQUEST
                )
            }
        }
    }
}

/** Configuration object for [SniGuard]. */
internal class SniGuardConfig {
    var policy: SniPolicy? = null
    var log: (LogLevel, String) -> Unit = { _, _ -> }
}

internal fun Application.installSniGuard(policy: SniPolicy, log: (LogLevel, String) -> Unit) {
    install(SniGuard) {
        this.policy = policy
        this.log = log
    }
}

private sealed interface SniVerdict {
    class Accepted(val route: SniRoute) : SniVerdict

    /** [reason] names integrations only; it never carries a secret. */
    class Rejected(val reason: String) : SniVerdict
}

@Suppress("ReturnCount")
private suspend fun verifySni(call: ApplicationCall, policy: SniPolicy): SniVerdict {
    val values = call.request.headers.getAll(INTERNAL_SNI_HEADER).orEmpty()
    if (values.size != 1) {
        return SniVerdict.Rejected(
            if (values.isEmpty()) {
                "the connection carried no TLS SNI"
            } else {
                "the request carried ${values.size} SNI values"
            }
        )
    }
    val sni = normalizeHost(values.single())
        ?: return SniVerdict.Rejected("the connection carried an empty TLS SNI")
    val label = sni.substringBefore('.')
    val integration = integrationOfLabel(label)
        ?: return SniVerdict.Rejected("the TLS SNI names no integration")

    val expected = policy.secretForIntegration(integration)?.lowercase()
    if (expected == null || !constantTimeEquals(expected, label)) {
        return SniVerdict.Rejected(
            "the TLS SNI secret does not match the stored secret for integration " +
                "'${loggable(integration)}'"
        )
    }

    val hosts = call.request.headers.getAll("Host").orEmpty()
    if (hosts.size > 1) {
        return SniVerdict.Rejected("the request carried ${hosts.size} Host headers")
    }
    val host = hosts.singleOrNull()?.let(::normalizeHost)
    if (host != null && host != sni) {
        val hostIntegration = integrationOfLabel(host.substringBefore('.'))
        return SniVerdict.Rejected(
            "Host names integration '${loggable(hostIntegration ?: "none")}' but the " +
                "connection's TLS SNI names integration '${loggable(integration)}'"
        )
    }
    return SniVerdict.Accepted(SniRoute(integration = integration, hostname = sni))
}

/**
 * `{secret}-{integration}` -> `integration`, or `null` if [label] has no
 * integration part. Hostname format: `{adjective}-{integration}.{subdomain}.{domain}`.
 */
internal fun integrationOfLabel(label: String): String? {
    val parts = label.split("-", limit = 2)
    return parts.getOrNull(1)?.takeIf { parts[0].isNotEmpty() && it.isNotEmpty() }
}

/**
 * Lower-cases [raw] and strips a `:port` and a trailing root dot, so that two
 * spellings of one host compare equal. `null` if nothing is left.
 */
private fun normalizeHost(raw: String): String? = raw.trim()
    .substringBefore(':')
    .trimEnd('.')
    .lowercase()
    .takeIf { it.isNotEmpty() }

private fun constantTimeEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

/**
 * An integration name as it may appear in a log line. Integration names are
 * not secret, but the one parsed from a rejected request is client-chosen, so
 * it is reduced to a short run of safe characters.
 */
private fun loggable(name: String): String =
    name.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(MAX_LOGGED_NAME)

private const val MAX_LOGGED_NAME = 40
