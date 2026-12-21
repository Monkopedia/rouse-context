package com.rousecontext.tunnel

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

private const val FP_A = "aa11223344556677889900aabbccddeeff00112233445566778899aabbccddee"
private const val FP_B = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
private typealias Blocklist = RelayApiResult<ProviderBlocklistResponse>
private const val HOUR_MS = 60L * 60L * 1000L

class ProviderBlocklistTest {

    private val dir: File = Files.createTempDirectory("blocklist").toFile()
    private val file = File(dir, "provider_blocklist.json")

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private class FakeFetcher(var result: RelayApiResult<ProviderBlocklistResponse>) :
        ProviderBlocklistFetcher {
        var calls = 0
        override suspend fun fetchProviderBlocklist(): RelayApiResult<ProviderBlocklistResponse> {
            calls++
            return result
        }
    }

    private class ThrowingFetcher : ProviderBlocklistFetcher {
        override suspend fun fetchProviderBlocklist(): Blocklist = error("boom")
    }

    private fun response(version: String, vararg fps: String) = RelayApiResult.Success(
        ProviderBlocklistResponse(
            version = version,
            entries = fps.map { BlockedProviderCert(it, "reason for $it") }
        )
    )

    private fun colonUpper(hex: String) = hex.uppercase().chunked(2).joinToString(":")

    // --- Canonical form ---

    @Test
    fun `canonical form is lowercase hex without separators`() {
        assertEquals(FP_A, CertFingerprints.canonical(colonUpper(FP_A)))
        assertEquals(FP_A, CertFingerprints.canonical(FP_A.uppercase()))
        assertEquals(FP_A, CertFingerprints.canonical(" $FP_A "))
        assertEquals(FP_A, CertFingerprints.canonical(hexToBytes(FP_A)))
    }

    @Test
    fun `canonical form rejects anything that is not 32 bytes of hex`() {
        assertNull(CertFingerprints.canonical(FP_A.dropLast(2)))
        assertNull(CertFingerprints.canonical("zz".repeat(32)))
        assertNull(CertFingerprints.canonical(""))
        assertFailsWith<IllegalArgumentException> { CertFingerprints.canonical(ByteArray(31)) }
    }

    // --- isBlocked ---

    @Test
    fun `isBlocked matches fingerprints in any accepted form`(): Unit = runBlocking {
        val blocklist = ProviderBlocklist(
            fetcher = FakeFetcher(response("v1", colonUpper(FP_A))),
            store = FileProviderBlocklistStore(file),
            clock = { 0L }
        )
        blocklist.refresh()

        assertTrue(blocklist.isBlocked(FP_A))
        assertTrue(blocklist.isBlocked(FP_A.uppercase()))
        assertTrue(blocklist.isBlocked(colonUpper(FP_A)))
        assertTrue(blocklist.isBlocked(hexToBytes(FP_A)))
        assertFalse(blocklist.isBlocked(FP_B))
        assertEquals("reason for ${colonUpper(FP_A)}", blocklist.blockReason(FP_A))
        assertNull(blocklist.blockReason(FP_B))
    }

    @Test
    fun `isBlocked rejects a malformed fingerprint instead of answering false`(): Unit =
        runBlocking {
            val blocklist = ProviderBlocklist(
                fetcher = FakeFetcher(response("v1")),
                store = FileProviderBlocklistStore(file),
                clock = { 0L }
            )
            assertFailsWith<IllegalArgumentException> { blocklist.isBlocked("not-a-cert") }
        }

    @Test
    fun `nothing is blocked before the first successful fetch`(): Unit = runBlocking {
        val blocklist = ProviderBlocklist(
            fetcher = FakeFetcher(RelayApiResult.NetworkError(java.io.IOException("offline"))),
            store = FileProviderBlocklistStore(file),
            clock = { 0L }
        )
        assertFalse(blocklist.isBlocked(FP_A))
    }

    // --- Cache persistence ---

    @Test
    fun `the cache persists across instances`(): Unit = runBlocking {
        ProviderBlocklist(
            fetcher = FakeFetcher(response("v1", FP_A)),
            store = FileProviderBlocklistStore(file),
            clock = { 0L }
        ).refresh()

        val offline = FakeFetcher(RelayApiResult.NetworkError(java.io.IOException("offline")))
        val reloaded = ProviderBlocklist(
            fetcher = offline,
            store = FileProviderBlocklistStore(file),
            clock = { 0L }
        )
        assertTrue(reloaded.isBlocked(FP_A))
        assertEquals(0, offline.calls, "isBlocked must never hit the network")
    }

    @Test
    fun `a corrupt cache file reads as no list`(): Unit = runBlocking {
        file.writeText("{ not json")
        val store = FileProviderBlocklistStore(file)
        assertNull(store.load())
    }

    // The store moves its temp file with File.renameTo, not java.nio.file
    // (API 26, minSdk 24, #866). renameTo reports failure as `false`, so these
    // pin that it still replaces the file and that a failed move still throws.

    @Test
    fun `save replaces the previous file and leaves no temp file`(): Unit = runBlocking {
        val store = FileProviderBlocklistStore(file)
        store.save(ProviderBlocklistSnapshot("v1", emptyList(), 1L))
        store.save(ProviderBlocklistSnapshot("v2", emptyList(), 2L))

        assertEquals("v2", store.load()?.version)
        assertEquals(listOf(file.name), dir.list()?.toList())
    }

    @Test
    fun `save throws IOException when the file cannot be replaced`(): Unit = runBlocking {
        // A non-empty directory in the way: no rename can replace it.
        File(file, "occupied").apply { parentFile.mkdirs() }.writeText("x")
        val store = FileProviderBlocklistStore(file)

        assertFailsWith<java.io.IOException> {
            store.save(ProviderBlocklistSnapshot("v1", emptyList(), 1L))
        }
        assertEquals(listOf(file.name), dir.list()?.toList(), "temp file must be cleaned up")
    }

    // --- Fail open on fetch errors ---

    @Test
    fun `a fetch error keeps the last good list`(): Unit = runBlocking {
        var now = 0L
        val fetcher = FakeFetcher(response("v1", FP_A))
        val blocklist = ProviderBlocklist(
            fetcher = fetcher,
            store = FileProviderBlocklistStore(file),
            clock = { now }
        )
        assertIs<ProviderBlocklist.RefreshResult.Updated>(blocklist.refresh())

        for (failure in listOf(
            RelayApiResult.NetworkError(java.io.IOException("offline")),
            RelayApiResult.Error(500, "internal"),
            RelayApiResult.RateLimited(60L)
        )) {
            fetcher.result = failure
            now += 25 * HOUR_MS
            assertIs<ProviderBlocklist.RefreshResult.Failed>(blocklist.refreshIfDue())
            assertTrue(blocklist.isBlocked(FP_A), "in memory after $failure")
            val reloaded = ProviderBlocklist(fetcher, FileProviderBlocklistStore(file), { now })
            assertTrue(reloaded.isBlocked(FP_A), "on disk after $failure")
        }
    }

    @Test
    fun `an unexpected exception from the fetcher keeps the last good list`(): Unit = runBlocking {
        val store = FileProviderBlocklistStore(file)
        ProviderBlocklist(FakeFetcher(response("v1", FP_A)), store, { 0L }).refresh()
        val blocklist = ProviderBlocklist(ThrowingFetcher(), store, { 0L })
        assertIs<ProviderBlocklist.RefreshResult.Failed>(blocklist.refresh())
        assertTrue(blocklist.isBlocked(FP_A))
    }

    @Test
    fun `a malformed entry from the relay is dropped, not trusted`(): Unit = runBlocking {
        val blocklist = ProviderBlocklist(
            fetcher = FakeFetcher(response("v1", FP_A, "garbage")),
            store = FileProviderBlocklistStore(file),
            clock = { 0L }
        )
        blocklist.refresh()
        assertTrue(blocklist.isBlocked(FP_A))
    }

    @Test
    fun `a successful fetch replaces the list, including unblocking`(): Unit = runBlocking {
        val fetcher = FakeFetcher(response("v1", FP_A))
        val blocklist = ProviderBlocklist(fetcher, FileProviderBlocklistStore(file), { 0L })
        blocklist.refresh()
        fetcher.result = response("v2", FP_B)
        blocklist.refresh()
        assertFalse(blocklist.isBlocked(FP_A))
        assertTrue(blocklist.isBlocked(FP_B))
    }

    // --- Once a day ---

    @Test
    fun `refreshIfDue fetches about once a day`(): Unit = runBlocking {
        var now = 1_000L
        val fetcher = FakeFetcher(response("v1", FP_A))
        val blocklist = ProviderBlocklist(fetcher, FileProviderBlocklistStore(file), { now })

        assertIs<ProviderBlocklist.RefreshResult.Updated>(blocklist.refreshIfDue())
        now += 2 * HOUR_MS
        assertEquals(ProviderBlocklist.RefreshResult.NotDue, blocklist.refreshIfDue())
        assertEquals(1, fetcher.calls)

        now += 22 * HOUR_MS
        assertIs<ProviderBlocklist.RefreshResult.Updated>(blocklist.refreshIfDue())
        assertEquals(2, fetcher.calls)
    }

    @Test
    fun `a failed fetch is retried on the next call`(): Unit = runBlocking {
        val fetcher = FakeFetcher(RelayApiResult.NetworkError(java.io.IOException("offline")))
        val blocklist = ProviderBlocklist(fetcher, FileProviderBlocklistStore(file), { 0L })
        blocklist.refreshIfDue()
        fetcher.result = response("v1", FP_A)
        assertIs<ProviderBlocklist.RefreshResult.Updated>(blocklist.refreshIfDue())
        assertTrue(blocklist.isBlocked(FP_A))
    }

    @Test
    fun `the last fetch time survives a restart`(): Unit = runBlocking {
        val first = FakeFetcher(response("v1", FP_A))
        ProviderBlocklist(first, FileProviderBlocklistStore(file), { 0L }).refreshIfDue()

        val second = FakeFetcher(response("v2", FP_B))
        val restarted = ProviderBlocklist(second, FileProviderBlocklistStore(file), { HOUR_MS })
        assertEquals(ProviderBlocklist.RefreshResult.NotDue, restarted.refreshIfDue())
        assertEquals(0, second.calls)
    }

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
