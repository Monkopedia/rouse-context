package com.rousecontext.integrations.external

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * A provider the user enabled. Persisted; the signing pin is what identifies
 * the provider from then on (#843).
 */
@Serializable
data class ExternalProviderRecord(
    val packageName: String,
    val integrationId: String,
    val displayName: String,
    /** [SigningIdentity.pin] at enable time. */
    val pinnedCert: String,
    /** Non-null when the provider is paused and must be re-added by the user. */
    val paused: PauseReason? = null,
    /** Whether the user allowed passing the AI client's display name (#843). */
    val shareClientName: Boolean = false
) {
    val isActive: Boolean get() = paused == null

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val listSerializer = ListSerializer(serializer())

        fun encodeList(records: List<ExternalProviderRecord>): String =
            json.encodeToString(listSerializer, records)

        /** Decodes [text]; a corrupt value reads as no records rather than crashing. */
        fun decodeList(text: String?): List<ExternalProviderRecord> {
            if (text.isNullOrBlank()) return emptyList()
            return try {
                json.decodeFromString(listSerializer, text)
            } catch (_: kotlinx.serialization.SerializationException) {
                emptyList()
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
        }
    }
}

@Serializable
enum class PauseReason {
    /** The installed app is no longer signed by the pinned certificate. */
    SIGNING_CHANGED
}

/** Persistence for [ExternalProviderRecord]s. */
interface ExternalProviderRecordStore {
    val records: Flow<List<ExternalProviderRecord>>
    suspend fun update(transform: (List<ExternalProviderRecord>) -> List<ExternalProviderRecord>)
}

/** The device facts the manager needs, behind an interface so tests can fake them. */
interface ProviderEnvironment {
    fun discover(): List<DiscoveredProvider>
    fun find(packageName: String): DiscoveredProvider?
    fun signingIdentity(packageName: String): SigningIdentity?
    fun linkFactory(provider: DiscoveredProvider): ProviderLinkFactory
}
