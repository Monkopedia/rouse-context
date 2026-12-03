package com.rousecontext.integrations.external

import java.security.MessageDigest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * What a provider learns about the AI client behind a request (#843): an
 * opaque per-client id, and the client's display name only when the user
 * allowed it for this provider. Travels in the request's `_meta` under
 * [ExternalProviderPolicy.CALLER_META_KEY]. Never a token, URL or secret.
 */
@Serializable
data class CallerInfo(
    /**
     * Stable for one AI client and one provider. Derived one-way from Rouse's
     * internal OAuth client id and the integration id, so the provider cannot
     * recover the client id, and two providers see unrelated ids for the same
     * client.
     */
    @SerialName("client_id") val clientId: String? = null,
    /** The client's name (e.g. "Claude"), only if the user allowed it. */
    @SerialName("client_name") val clientName: String? = null
) {
    /** `{"com.rousecontext/caller": {...}}`, ready to merge into a request's `_meta`. */
    fun toMeta(): JsonObject = buildJsonObject {
        put(
            ExternalProviderPolicy.CALLER_META_KEY,
            json.encodeToJsonElement(serializer(), this@CallerInfo).jsonObject
        )
    }

    companion object {
        private val json = Json { explicitNulls = false }
        private const val DOMAIN = "rouse-provider-caller-v1"
        private const val ID_BYTES = 16

        /**
         * Builds the caller info for one request. [rouseClientId] is Rouse's
         * own OAuth client id (null for an unauthenticated path, which tool
         * calls never take); [clientName] is dropped unless [shareClientName].
         */
        fun of(
            integrationId: String,
            rouseClientId: String?,
            clientName: String?,
            shareClientName: Boolean
        ): CallerInfo = CallerInfo(
            clientId = rouseClientId?.let { opaqueClientId(integrationId, it) },
            clientName = clientName?.takeIf { shareClientName && it.isNotBlank() }
        )

        internal fun opaqueClientId(integrationId: String, rouseClientId: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$DOMAIN\u0000$integrationId\u0000$rouseClientId".toByteArray())
            return digest.take(ID_BYTES).joinToString("") { "%02x".format(it) }
        }
    }
}
