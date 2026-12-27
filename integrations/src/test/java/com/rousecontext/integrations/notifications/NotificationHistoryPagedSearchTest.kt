package com.rousecontext.integrations.notifications

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.integrations.testing.McpToolTestHarness
import com.rousecontext.mcp.tool.registerTool
import com.rousecontext.notifications.FieldEncryptor
import io.mockk.every
import io.mockk.mockk
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #897: text search reads candidates in keyset pages of [PAGE] rows instead of
 * loading `scanCap + 1` rows at once. Results and the truncation flag must
 * match the single-load behaviour of #753 across page boundaries, the scan
 * must stop once `limit` matches are found, and no candidate query may ask for
 * more than one page.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationHistoryPagedSearchTest {

    private lateinit var database: NotificationDatabase
    private lateinit var recording: RecordingDao
    private lateinit var harness: McpToolTestHarness

    private val fakeConnection: ClientConnection = mockk(relaxed = true)

    private val encryptor: FieldEncryptor = mockk {
        every { decrypt(any()) } answers { fakeDecrypt(firstArg()) }
        every { decrypt(null) } returns null
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = NotificationDatabase.createInMemory(context)
        recording = RecordingDao(database.notificationDao())
        harness = McpToolTestHarness()
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun register(scanCap: Int) {
        val server = harness.createMockServer()
        server.registerTool { SearchNotificationHistoryTool(recording, encryptor, scanCap, PAGE) }
    }

    /** Each clock read advances [stepMs], so the deadline lands after a known number of rows. */
    private fun registerWithClock(deadlineMs: Long, stepMs: Long) {
        var now = 0L
        val server = harness.createMockServer()
        server.registerTool {
            SearchNotificationHistoryTool(
                recording,
                encryptor,
                scanCap = 100,
                pageSize = PAGE,
                deadlineMs = deadlineMs,
                nowMs = { now.also { now += stepMs } }
            )
        }
    }

    @Test
    fun `the default search deadline is 20 s, under the 30 s hard cap (#844)`() {
        assertEquals(20_000L, SearchNotificationHistoryTool.DEFAULT_SEARCH_DEADLINE_MS)
        assertTrue(
            SearchNotificationHistoryTool.DEFAULT_SEARCH_DEADLINE_MS <
                com.rousecontext.mcp.core.ToolCallCaps.TIMEOUT_MS
        )
    }

    @Test
    fun `a search past its deadline returns the matches so far, flagged truncated (#844)`() =
        runBlocking {
            // Start read + one read per row; a 1 s step and a 5.5 s deadline
            // allow 5 rows before the deadline stops the scan.
            registerWithClock(deadlineMs = 5_500, stepMs = 1_000)
            // Newest first: rows 19..0; matches at 18 and 15 (inside the
            // first five) and at 3 (past the deadline).
            for (i in 0 until 20) {
                val title = if (i in setOf(18, 15, 3)) "Bank $i" else "noise $i"
                insert(title = title, postedAt = 1_000L + i)
            }

            val result = search("query" to "Bank")

            assertEquals(listOf("Bank 18", "Bank 15"), titlesOf(result))
            val notice = truncationNotice(result)!!
            assertTrue(notice["truncated"]!!.jsonPrimitive.boolean)
            assertEquals(5, notice["scanned"]!!.jsonPrimitive.content.toInt())
            assertTrue(
                notice["note"]!!.jsonPrimitive.content,
                notice["note"]!!.jsonPrimitive.content.contains("seconds")
            )
        }

    @Test
    fun `a search that finishes inside its deadline is not truncated`() = runBlocking {
        registerWithClock(deadlineMs = 1_000_000, stepMs = 1_000)
        for (i in 0 until 6) insert(title = "noise $i", postedAt = 1_000L + i)
        insert(title = "Bank", postedAt = 500L)

        val result = search("query" to "Bank")

        assertEquals(listOf("Bank"), titlesOf(result))
        assertEquals(null, truncationNotice(result))
    }

    @Test
    fun `matches spread across pages come back newest first`() = runBlocking {
        register(scanCap = 20)
        // 11 rows over four pages of 3; matches on pages 1, 2 and 4.
        for (i in 0 until 11) {
            val title = if (i in setOf(1, 4, 9)) "Bank $i" else "noise $i"
            insert(title = title, postedAt = 1_000L + i)
        }

        val result = search("query" to "Bank")

        assertEquals(listOf("Bank 9", "Bank 4", "Bank 1"), titlesOf(result))
        assertNull(truncationNotice(result))
        assertPageSized()
    }

    @Test
    fun `postedAt ties across a page boundary are neither skipped nor repeated`() = runBlocking {
        register(scanCap = 20)
        repeat(7) { insert(title = "Bank tie $it", postedAt = 5_000L) }
        insert(title = "Bank older", postedAt = 1_000L)

        val titles = titlesOf(search("query" to "Bank"))

        assertEquals(8, titles.size)
        assertEquals((0 until 7).map { "Bank tie $it" }.toSet(), titles.take(7).toSet())
        assertEquals("Bank older", titles.last())
        assertPageSized()
    }

    @Test
    fun `truncated when the cap ends mid-page and more rows exist`() = runBlocking {
        register(scanCap = 7)
        insert(title = "Bank old", postedAt = 1_000L)
        repeat(7) { insert(title = "noise $it", postedAt = 10_000L + it) }

        val result = search("query" to "Bank")

        assertEquals(emptyList<String>(), titlesOf(result))
        assertTruncated(result, scanned = 7)
        assertPageSized()
    }

    @Test
    fun `truncated when the cap lands on a page boundary and more rows exist`() = runBlocking {
        register(scanCap = 6)
        insert(title = "Bank old", postedAt = 1_000L)
        repeat(6) { insert(title = "noise $it", postedAt = 10_000L + it) }

        val result = search("query" to "Bank")

        assertEquals(emptyList<String>(), titlesOf(result))
        assertTruncated(result, scanned = 6)
        assertPageSized()
    }

    @Test
    fun `not truncated when exactly cap rows exist`() = runBlocking {
        register(scanCap = 6)
        insert(title = "Bank oldest", postedAt = 1_000L)
        repeat(5) { insert(title = "noise $it", postedAt = 10_000L + it) }

        val result = search("query" to "Bank")

        assertEquals(listOf("Bank oldest"), titlesOf(result))
        assertNull(truncationNotice(result))
        assertPageSized()
    }

    @Test
    fun `match on the last row inside the cap is found and still flags truncation`() = runBlocking {
        register(scanCap = 7)
        insert(title = "Bank beyond cap", postedAt = 1_000L)
        insert(title = "Bank at cap", postedAt = 2_000L)
        repeat(6) { insert(title = "noise $it", postedAt = 10_000L + it) }

        val result = search("query" to "Bank", "limit" to 5)

        assertEquals(listOf("Bank at cap"), titlesOf(result))
        assertTruncated(result, scanned = 7)
        assertPageSized()
    }

    @Test
    fun `limit filled at the cap with rows beyond it gives only the limit notice`() = runBlocking {
        // #983: this used to pin "no notice". The limit and the cap stop
        // the scan on the same row; a candidate past the cap is unchecked,
        // so the hedged limit notice fires, and the cap notice (which
        // means "fewer than limit found") does not.
        register(scanCap = 7)
        insert(title = "Bank beyond cap", postedAt = 1_000L)
        insert(title = "Bank at cap", postedAt = 2_000L)
        repeat(6) { insert(title = "noise $it", postedAt = 10_000L + it) }

        val result = search("query" to "Bank", "limit" to 1)

        assertEquals(listOf("Bank at cap"), titlesOf(result))
        assertLimitNotice(result, limit = 1)
        assertPageSized()
    }

    @Test
    fun `limit filled on the last row inside the cap with nothing beyond it gives no notice`() =
        runBlocking {
            register(scanCap = 7)
            insert(title = "Bank at cap", postedAt = 2_000L)
            repeat(6) { insert(title = "noise $it", postedAt = 10_000L + it) }

            val result = search("query" to "Bank", "limit" to 1)

            assertEquals(listOf("Bank at cap"), titlesOf(result))
            assertEquals(1, result.content.size)
            assertPageSized()
        }

    @Test
    fun `limit filled mid-page with rows left in that page gives the limit notice`() = runBlocking {
        register(scanCap = 20)
        // Newest first: Bank a, Bank b, noise (same page of 3).
        insert(title = "noise", postedAt = 1_000L)
        insert(title = "Bank b", postedAt = 2_000L)
        insert(title = "Bank a", postedAt = 3_000L)

        val result = search("query" to "Bank", "limit" to 2)

        assertEquals(listOf("Bank a", "Bank b"), titlesOf(result))
        assertLimitNotice(result, limit = 2)
        assertPageSized()
    }

    @Test
    fun `limit filled on the last row of a page with another page left gives the limit notice`() =
        runBlocking {
            register(scanCap = 20)
            // Older rows exist on a later page only.
            repeat(4) { insert(title = "noise $it", postedAt = 1_000L + it) }
            for (i in 0 until PAGE) insert(title = "Bank $i", postedAt = 10_000L + i)

            val result = search("query" to "Bank", "limit" to PAGE)

            assertEquals((PAGE - 1 downTo 0).map { "Bank $it" }, titlesOf(result))
            assertLimitNotice(result, limit = PAGE)
            assertPageSized()
        }

    @Test
    fun `limit filled on exactly the last candidate gives no notice`() = runBlocking {
        register(scanCap = 20)
        insert(title = "Bank old", postedAt = 1_000L)
        insert(title = "noise", postedAt = 2_000L)
        insert(title = "Bank new", postedAt = 3_000L)

        val result = search("query" to "Bank", "limit" to 2)

        assertEquals(listOf("Bank new", "Bank old"), titlesOf(result))
        assertEquals(1, result.content.size)
        assertPageSized()
    }

    @Test
    fun `limit filled on the last candidate at a whole-page boundary gives no notice`() =
        runBlocking {
            register(scanCap = 20)
            // Exactly two pages' worth of candidates; the last one fills the limit.
            for (i in 0 until 2 * PAGE) {
                val title = if (i == 0 || i == 2 * PAGE - 1) "Bank $i" else "noise $i"
                insert(title = title, postedAt = 1_000L + i)
            }

            val result = search("query" to "Bank", "limit" to 2)

            assertEquals(listOf("Bank ${2 * PAGE - 1}", "Bank 0"), titlesOf(result))
            assertEquals(1, result.content.size)
            assertPageSized()
        }

    @Test
    fun `limit not filled gives no notice`() = runBlocking {
        register(scanCap = 20)
        for (i in 0 until 7) {
            val title = if (i in setOf(2, 5)) "Bank $i" else "noise $i"
            insert(title = title, postedAt = 1_000L + i)
        }

        val result = search("query" to "Bank", "limit" to 3)

        assertEquals(listOf("Bank 5", "Bank 2"), titlesOf(result))
        assertEquals(1, result.content.size)
        assertPageSized()
    }

    @Test
    fun `limit filled before the deadline gives only the limit notice`() = runBlocking {
        // 1 s per clock read, 5.5 s deadline: about five rows fit before it.
        registerWithClock(deadlineMs = 5_500, stepMs = 1_000)
        for (i in 0 until 20) {
            val title = if (i in setOf(19, 17)) "Bank $i" else "noise $i"
            insert(title = title, postedAt = 1_000L + i)
        }

        val result = search("query" to "Bank", "limit" to 2)

        assertEquals(listOf("Bank 19", "Bank 17"), titlesOf(result))
        assertLimitNotice(result, limit = 2)
    }

    @Test
    fun `limit 0 with candidates gives the limit notice from a one-row probe`() = runBlocking {
        register(scanCap = 20)
        repeat(5) { insert(title = "Bank $it", postedAt = 1_000L + it) }

        val result = search("query" to "Bank", "limit" to 0)

        assertEquals(emptyList<String>(), titlesOf(result))
        assertLimitNotice(result, limit = 0)
        assertEquals("one one-row probe", listOf(1), recording.limits)
    }

    @Test
    fun `limit 0 with no candidates gives no notice`() = runBlocking {
        register(scanCap = 20)

        val result = search("query" to "Bank", "limit" to 0)

        assertEquals(emptyList<String>(), titlesOf(result))
        assertEquals(1, result.content.size)
    }

    @Test
    fun `stops reading once limit matches are found`() = runBlocking {
        register(scanCap = 5000)
        repeat(50) { insert(title = "noise $it", postedAt = 1_000L + it) }
        insert(title = "Bank two", postedAt = 100_000L)
        insert(title = "Bank one", postedAt = 100_001L)

        val result = search("query" to "Bank", "limit" to 2)

        assertEquals(listOf("Bank one", "Bank two"), titlesOf(result))
        // #983: older candidates are left unchecked, so the hedged notice
        // fires; it costs no extra read or decrypt.
        assertLimitNotice(result, limit = 2)
        assertEquals("one page read", 1, recording.limits.size)
        assertTrue("at most one page of rows read", recording.rowsRead <= PAGE)
        assertPageSized()
    }

    @Test
    fun `filters still apply on every page`() = runBlocking {
        register(scanCap = 20)
        for (i in 0 until 10) {
            insert(pkg = "com.bank", title = "Bank $i", postedAt = 5_000L + i)
            insert(pkg = "com.other", title = "Bank other $i", postedAt = 5_000L + i)
        }
        insert(pkg = "com.bank", title = "Bank too old", postedAt = 1_000L)

        val titles = titlesOf(
            search(
                "query" to "Bank",
                "package" to "com.bank",
                "since" to "1970-01-01T00:00:03Z"
            )
        )

        assertEquals((9 downTo 0).map { "Bank $it" }, titles)
        assertPageSized()
    }

    // ---------- helpers ----------

    private fun assertPageSized() {
        assertTrue("candidate query issued", recording.limits.isNotEmpty())
        assertTrue(
            "every candidate query asks for at most $PAGE rows: ${recording.limits}",
            recording.limits.all { it <= PAGE }
        )
    }

    /** #983: exactly one extra block, the hedged `{truncated, limit, note}` notice. */
    private fun assertLimitNotice(result: CallToolResult, limit: Int) {
        assertEquals("one notice block", 2, result.content.size)
        val notice = truncationNotice(result)
        assertTrue("limit notice present", notice != null)
        assertTrue(notice!!["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(limit, notice["limit"]!!.jsonPrimitive.content.toInt())
        assertNull("not the scan-cap or deadline notice", notice["scanned"])
        val note = notice["note"]!!.jsonPrimitive.content
        assertTrue(note, note.contains("may exist"))
    }

    private fun assertTruncated(result: CallToolResult, scanned: Int) {
        assertEquals("one notice block", 2, result.content.size)
        val notice = truncationNotice(result)
        assertTrue("truncation notice present", notice != null)
        assertTrue(notice!!["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(scanned, notice["scanned"]!!.jsonPrimitive.content.toInt())
    }

    private suspend fun insert(pkg: String = "com.test.app", title: String, postedAt: Long) {
        recording.insert(
            NotificationRecord(
                packageName = pkg,
                title = fakeEncrypt(title),
                text = fakeEncrypt("body"),
                postedAt = postedAt,
                category = null,
                ongoing = false
            )
        )
    }

    private suspend fun search(vararg args: Pair<String, Any>): CallToolResult {
        val json = buildJsonObject {
            for ((k, v) in args) {
                when (v) {
                    is String -> put(k, JsonPrimitive(v))
                    is Int -> put(k, JsonPrimitive(v))
                    else -> error("Unsupported arg type: ${v::class}")
                }
            }
        }
        val result = harness.callTool(
            name = "search_notification_history",
            arguments = json,
            connection = fakeConnection
        )
        assertTrue("tool call succeeded", result.isError != true)
        return result
    }

    private fun textOf(result: CallToolResult): String =
        (result.content.first() as TextContent).text!!

    private fun titlesOf(result: CallToolResult): List<String> =
        Json.parseToJsonElement(textOf(result)).jsonArray.map {
            it.jsonObject["title"]!!.jsonPrimitive.content
        }

    private fun truncationNotice(result: CallToolResult): JsonObject? = result.content
        .drop(1)
        .mapNotNull { (it as? TextContent)?.text }
        .map { Json.parseToJsonElement(it).jsonObject }
        .firstOrNull { it.containsKey("truncated") }

    /** Records the row limit of every candidate query the tool issues. */
    private class RecordingDao(private val delegate: NotificationDao) :
        NotificationDao by delegate {
        val limits = mutableListOf<Int>()
        var rowsRead = 0

        override suspend fun search(
            sinceMillis: Long,
            untilMillis: Long,
            packageFilter: String?,
            limit: Int
        ): List<NotificationRecord> {
            limits += limit
            return delegate.search(sinceMillis, untilMillis, packageFilter, limit)
                .also { rowsRead += it.size }
        }

        override suspend fun searchPage(
            sinceMillis: Long,
            untilMillis: Long,
            packageFilter: String?,
            beforePostedAt: Long,
            beforeId: Long,
            limit: Int
        ): List<NotificationRecord> {
            limits += limit
            return delegate.searchPage(
                sinceMillis,
                untilMillis,
                packageFilter,
                beforePostedAt,
                beforeId,
                limit
            ).also { rowsRead += it.size }
        }
    }

    private companion object {
        const val PAGE = 3
        const val PREFIX = "enc:"

        fun fakeEncrypt(plain: String?): String? = plain?.let {
            PREFIX + Base64.getEncoder().encodeToString(it.toByteArray())
        }

        fun fakeDecrypt(stored: String?): String? {
            if (stored == null || !stored.startsWith(PREFIX)) return null
            return String(Base64.getDecoder().decode(stored.removePrefix(PREFIX)))
        }
    }
}
