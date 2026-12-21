package com.rousecontext.tunnel

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * One blocked third-party provider signing certificate, as served by the
 * relay's `GET /provider-blocklist` (#852).
 */
@Serializable
data class BlockedProviderCert(
    /** SHA-256 of the signing certificate's DER encoding. */
    @SerialName("sha256_cert_fingerprint") val sha256CertFingerprint: String,
    @SerialName("reason") val reason: String = ""
)

/** Wire shape of `GET /provider-blocklist`. */
@Serializable
data class ProviderBlocklistResponse(
    /** Changes whenever the list does; opaque to the app. */
    @SerialName("version") val version: String,
    @SerialName("entries") val entries: List<BlockedProviderCert> = emptyList()
)

/** Downloads the whole blocklist. Implemented by [RelayApiClient]. */
interface ProviderBlocklistFetcher {
    suspend fun fetchProviderBlocklist(): RelayApiResult<ProviderBlocklistResponse>
}

/**
 * The canonical fingerprint form used by the blocklist: 64 lowercase hex
 * characters, no separators. The relay serves this form; the app normalises
 * whatever its caller hands it (colon-separated `keytool` output, uppercase,
 * raw digest bytes) to it before comparing.
 */
object CertFingerprints {
    private const val SHA256_BYTES = 32
    private const val SHA256_HEX_CHARS = SHA256_BYTES * 2

    /**
     * Normalise [raw] to canonical form. Colons, whitespace and case are
     * ignored. Returns `null` unless the result is exactly 32 bytes of hex.
     */
    fun canonical(raw: String): String? {
        val hex = raw.filterNot { it == ':' || it.isWhitespace() }.lowercase()
        return hex.takeIf { it.length == SHA256_HEX_CHARS && it.all(::isHexDigit) }
    }

    /** Canonical form of a raw 32-byte SHA-256 digest. */
    fun canonical(digest: ByteArray): String {
        require(digest.size == SHA256_BYTES) {
            "SHA-256 digest must be $SHA256_BYTES bytes, was ${digest.size}"
        }
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun isHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f'
}

/** The cached list plus when it was fetched. */
@Serializable
data class ProviderBlocklistSnapshot(
    @SerialName("version") val version: String,
    @SerialName("entries") val entries: List<BlockedProviderCert>,
    @SerialName("fetched_at_millis") val fetchedAtMillis: Long
)

/** Persistence for the last good [ProviderBlocklistSnapshot]. */
interface ProviderBlocklistStore {
    /** The last saved snapshot, or `null` if none was saved or it is unreadable. */
    suspend fun load(): ProviderBlocklistSnapshot?

    suspend fun save(snapshot: ProviderBlocklistSnapshot)
}

/**
 * [ProviderBlocklistStore] backed by one JSON file. Writes go to a sibling temp
 * file and are moved into place, so a crash mid-write leaves the previous list.
 */
class FileProviderBlocklistStore(private val file: File) : ProviderBlocklistStore {

    override suspend fun load(): ProviderBlocklistSnapshot? = withContext(Dispatchers.IO) {
        try {
            if (file.exists()) {
                json.decodeFromString<ProviderBlocklistSnapshot>(
                    file.readText()
                )
            } else {
                null
            }
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }
    }

    override suspend fun save(snapshot: ProviderBlocklistSnapshot) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(ProviderBlocklistSnapshot.serializer(), snapshot))
        // Not java.nio.file.Files.move: that is API 26 and minSdk is 24. On API
        // 24-25 it threw NoSuchMethodError, an Error that escaped refresh() and
        // the cert-renewal worker that calls it (#866). renameTo is the same
        // rename(2) as ATOMIC_MOVE, so the replace is still atomic.
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("Could not move $tmp to $file")
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

/**
 * Local copy of the relay's blocklist of third-party MCP provider signing
 * certificates (#843, #852).
 *
 * The whole list is downloaded and checked on the device: [fetcher] sends a
 * parameterless request, and [isBlocked] never touches the network, so nothing
 * about the apps installed on the phone leaves it.
 *
 * Refreshing fails open. A fetch error of any kind (offline, relay 5xx, rate
 * limit, unparseable response) keeps the last good list, in memory and on
 * disk. Before the first successful fetch nothing is blocked.
 *
 * Thread-safe; one instance per process.
 */
class ProviderBlocklist(
    private val fetcher: ProviderBlocklistFetcher,
    private val store: ProviderBlocklistStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val refreshIntervalMillis: Long = DEFAULT_REFRESH_INTERVAL_MILLIS
) {
    /** Outcome of [refresh] / [refreshIfDue]. Never an exception. */
    sealed class RefreshResult {
        /** A new list was fetched and cached. */
        data class Updated(val version: String, val entryCount: Int) : RefreshResult()

        /** The cached list is younger than the refresh interval; nothing was fetched. */
        data object NotDue : RefreshResult()

        /** The fetch failed; the last good list is still in effect. */
        data class Failed(val reason: String) : RefreshResult()
    }

    private val loadMutex = Mutex()
    private val refreshMutex = Mutex()

    @Volatile private var loaded = false

    @Volatile private var snapshot: ProviderBlocklistSnapshot? = null

    @Volatile private var blocked: Map<String, String> = emptyMap()

    /**
     * Whether the provider signed with [certSha256] is blocked.
     *
     * Contract for #850, which calls this before enabling or binding a
     * provider, and again before every bind:
     * - [certSha256] is the SHA-256 of the provider APK's signing certificate
     *   (DER), as hex in any case, with or without `:` separators.
     * - Answers from the cached list only; it never makes a network request,
     *   so it is cheap and safe to call on every bind.
     * - Returns `false` when no list has ever been fetched (fail open).
     * - Throws [IllegalArgumentException] if [certSha256] is not 32 bytes of
     *   hex: a malformed fingerprint is a caller bug, and answering `false`
     *   would let it bind silently.
     */
    suspend fun isBlocked(certSha256: String): Boolean = blockReason(certSha256) != null

    /** [isBlocked] for a raw 32-byte SHA-256 digest. */
    suspend fun isBlocked(certSha256: ByteArray): Boolean =
        isBlocked(CertFingerprints.canonical(certSha256))

    /**
     * The relay's reason for blocking [certSha256], or `null` if it is not
     * blocked. Same contract as [isBlocked]; for the "blocked" UI.
     */
    suspend fun blockReason(certSha256: String): String? {
        val canonical = requireNotNull(CertFingerprints.canonical(certSha256)) {
            "Not a SHA-256 certificate fingerprint: '$certSha256'"
        }
        ensureLoaded()
        return blocked[canonical]
    }

    /**
     * Fetch the list if the cached copy is at least [refreshIntervalMillis]
     * old, or there is none. Called from the daily cert-renewal worker.
     */
    suspend fun refreshIfDue(): RefreshResult {
        ensureLoaded()
        val fetchedAt = snapshot?.fetchedAtMillis
        val now = clock()
        if (fetchedAt != null && now >= fetchedAt && now - fetchedAt < refreshIntervalMillis) {
            return RefreshResult.NotDue
        }
        return refresh()
    }

    /** Fetch the list now. Fails open; see the class KDoc. */
    suspend fun refresh(): RefreshResult = refreshMutex.withLock {
        ensureLoaded()
        val result = try {
            fetcher.fetchProviderBlocklist()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withLock RefreshResult.Failed("fetch threw ${e::class.simpleName}: ${e.message}")
        }
        when (result) {
            is RelayApiResult.Success -> apply(result.data)
            is RelayApiResult.Error -> RefreshResult.Failed("relay ${result.statusCode}")
            is RelayApiResult.RateLimited -> RefreshResult.Failed("rate limited")
            is RelayApiResult.NetworkError -> RefreshResult.Failed(
                "network: ${result.cause::class.simpleName}"
            )
        }
    }

    private suspend fun apply(response: ProviderBlocklistResponse): RefreshResult {
        // Drop entries whose fingerprint isn't valid rather than trusting them
        // to match anything; store the rest in canonical form.
        val entries = response.entries.mapNotNull { entry ->
            CertFingerprints.canonical(entry.sha256CertFingerprint)
                ?.let { entry.copy(sha256CertFingerprint = it) }
        }
        val next = ProviderBlocklistSnapshot(response.version, entries, clock())
        publish(next)
        try {
            store.save(next)
        } catch (_: IOException) {
            // The new list is live in memory; the next refresh retries the write.
        }
        return RefreshResult.Updated(next.version, entries.size)
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        loadMutex.withLock {
            if (loaded) return
            store.load()?.let { cached ->
                // A refresh may have published while we waited on the lock.
                if (snapshot == null) publish(cached)
            }
            loaded = true
        }
    }

    private fun publish(next: ProviderBlocklistSnapshot) {
        blocked = next.entries.associate { entry ->
            (CertFingerprints.canonical(entry.sha256CertFingerprint) ?: "") to entry.reason
        } - ""
        snapshot = next
    }

    companion object {
        /**
         * Just under a day, so the daily worker (which has a flex window)
         * refetches on each run but its same-day retries don't.
         */
        const val DEFAULT_REFRESH_INTERVAL_MILLIS: Long = 20L * 60L * 60L * 1000L
    }
}
