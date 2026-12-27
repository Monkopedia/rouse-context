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
 * #753: `search_notification_history` text queries run against decrypted
 * title/text in memory, because the stored columns hold randomized ciphertext
 * that a SQL `LIKE` can never match.
 *
 * Stored values here go through a fake cipher (`enc:` + base64), so a plaintext
 * SQL `LIKE` on the column cannot match the query the way it could if the test
 * stored plaintext.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationHistoryTextSearchTest {

    private lateinit var database: NotificationDatabase
    private lateinit var dao: NotificationDao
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
        dao = database.notificationDao()
        harness = McpToolTestHarness()
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun register(scanCap: Int = SearchNotificationHistoryTool.DEFAULT_SCAN_CAP) {
        val server = harness.createMockServer()
        server.registerTool { SearchNotificationHistoryTool(dao, encryptor, scanCap) }
    }

    @Test
    fun `text query matches title`() = runBlocking {
        register()
        insert(title = "Bank alert", text = "Card used")
        insert(title = "Lunch", text = "Pizza?")

        val titles = titlesOf(search("query" to "Bank"))

        assertEquals(listOf("Bank alert"), titles)
    }

    @Test
    fun `text query matches text body`() = runBlocking {
        register()
        insert(title = "Messages", text = "Meet at the station")
        insert(title = "Lunch", text = "Pizza?")

        val titles = titlesOf(search("query" to "station"))

        assertEquals(listOf("Messages"), titles)
    }

    @Test
    fun `text query is case-insensitive`() = runBlocking {
        register()
        insert(title = "BANK ALERT", text = "x")
        insert(title = "other", text = "nothing about the bAnK here")
        insert(title = "Lunch", text = "Pizza?")

        val titles = titlesOf(search("query" to "bank"))

        assertEquals(setOf("BANK ALERT", "other"), titles.toSet())
    }

    @Test
    fun `text query combines with package and time filters`() = runBlocking {
        register()
        insert(pkg = "com.bank", title = "Bank alert in range", postedAt = 5_000L)
        insert(pkg = "com.bank", title = "Bank alert too old", postedAt = 1_000L)
        insert(pkg = "com.other", title = "Bank alert other app", postedAt = 5_000L)
        insert(pkg = "com.bank", title = "Statement ready", postedAt = 5_000L)

        val titles = titlesOf(
            search(
                "query" to "bank alert",
                "package" to "com.bank",
                "since" to "1970-01-01T00:00:03Z",
                "until" to "1970-01-01T00:00:08Z"
            )
        )

        assertEquals(listOf("Bank alert in range"), titles)
    }

    @Test
    fun `limit is applied after matching`() = runBlocking {
        register()
        insert(title = "Bank one", postedAt = 1_000L)
        insert(title = "Bank two", postedAt = 2_000L)
        insert(title = "Bank three", postedAt = 3_000L)
        repeat(5) { insert(title = "noise $it", postedAt = 10_000L + it) }

        val titles = titlesOf(search("query" to "Bank", "limit" to 2))

        assertEquals(listOf("Bank three", "Bank two"), titles)
    }

    @Test
    fun `hitting the scan cap sets the truncation flag`() = runBlocking {
        register(scanCap = 3)
        insert(title = "Bank old", postedAt = 1_000L)
        repeat(4) { insert(title = "noise $it", postedAt = 10_000L + it) }

        val result = search("query" to "Bank")

        assertEquals(emptyList<String>(), titlesOf(result))
        val notice = truncationNotice(result)
        assertTrue("truncation notice present", notice != null)
        assertTrue(notice!!["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(3, notice["scanned"]!!.jsonPrimitive.content.toInt())
        assertTrue(notice.containsKey("note"))
    }

    @Test
    fun `limit filled within the cap with candidates left gives the hedged limit notice`() =
        runBlocking {
            // #983: this used to pin "no notice". Unchecked candidates remain
            // after the limit fills, so the result now says more may exist.
            register(scanCap = 3)
            insert(title = "Bank old", postedAt = 1_000L)
            repeat(4) { insert(title = "noise $it", postedAt = 10_000L + it) }
            insert(title = "Bank new", postedAt = 20_000L)

            val result = search("query" to "Bank", "limit" to 1)

            assertEquals(listOf("Bank new"), titlesOf(result))
            assertEquals(2, result.content.size)
            val notice = truncationNotice(result)!!
            assertTrue(notice["truncated"]!!.jsonPrimitive.boolean)
            assertEquals(1, notice["limit"]!!.jsonPrimitive.content.toInt())
            assertTrue(notice.containsKey("note"))
            assertNull(notice["scanned"])
        }

    @Test
    fun `non-decryptable row is skipped and never matched on ciphertext`() = runBlocking {
        register()
        // Not in the fake cipher's format, so decrypt returns null. The query
        // is a substring of this raw column value.
        insert(title = null, text = null, rawTitle = "garbage-Bank-ciphertext")
        insert(title = "Bank alert")

        val result = search("query" to "Bank")

        assertEquals(listOf("Bank alert"), titlesOf(result))
        assertTrue(!textOf(result).contains("garbage"))
    }

    @Test
    fun `query matching nothing returns empty with no truncation flag`() = runBlocking {
        register()
        insert(title = "Lunch", text = "Pizza?")

        val result = search("query" to "zebra")

        assertEquals("[]", textOf(result))
        assertEquals(1, result.content.size)
        assertNull(truncationNotice(result))
    }

    // ---------- helpers ----------

    private suspend fun insert(
        pkg: String = "com.test.app",
        title: String? = "T",
        text: String? = "B",
        postedAt: Long = 5_000L,
        rawTitle: String? = null
    ) {
        dao.insert(
            NotificationRecord(
                packageName = pkg,
                title = rawTitle ?: fakeEncrypt(title),
                text = fakeEncrypt(text),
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

    private companion object {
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
