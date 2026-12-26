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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #974: a `search_notification_history` call without a text query is capped
 * at `limit` (default 50). When the cap cut the result short, a second content
 * block must say so; the first block stays the bare JSON array of records.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationHistoryLimitTruncationTest {

    private lateinit var database: NotificationDatabase
    private lateinit var dao: NotificationDao
    private lateinit var harness: McpToolTestHarness

    private val fakeConnection: ClientConnection = mockk(relaxed = true)

    // Stored titles are plaintext here; the identity "cipher" lets the
    // tests read titles back to check which rows were kept.
    private val encryptor: FieldEncryptor = mockk {
        every { decrypt(any()) } answers { firstArg() }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = NotificationDatabase.createInMemory(context)
        dao = database.notificationDao()
        harness = McpToolTestHarness()
        harness.createMockServer().registerTool { SearchNotificationHistoryTool(dao, encryptor) }
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `60 records with the default limit returns the newest 50 and flags truncation`() =
        runBlocking {
            insertRecords(60)

            val result = search()

            assertEquals((59 downTo 10).map { "n$it" }, titlesOf(result))
            val notice = truncationNotice(result)
            assertNotNull("truncation notice present", notice)
            assertTrue(notice!!["truncated"]!!.jsonPrimitive.boolean)
            assertEquals(50, notice["limit"]!!.jsonPrimitive.int)
            assertTrue(notice.containsKey("note"))
        }

    @Test
    fun `exactly 50 records with the default limit has no truncation notice`() = runBlocking {
        insertRecords(50)

        val result = search()

        assertEquals(50, titlesOf(result).size)
        assertEquals(1, result.content.size)
        assertNull(truncationNotice(result))
    }

    @Test
    fun `fewer than 50 records has no truncation notice`() = runBlocking {
        insertRecords(7)

        val result = search()

        assertEquals(7, titlesOf(result).size)
        assertEquals(1, result.content.size)
    }

    @Test
    fun `explicit limit below the record count flags truncation at that limit`() = runBlocking {
        insertRecords(12)

        val result = search("limit" to 10)

        assertEquals((11 downTo 2).map { "n$it" }, titlesOf(result))
        val notice = truncationNotice(result)
        assertNotNull("truncation notice present", notice)
        assertEquals(10, notice!!["limit"]!!.jsonPrimitive.int)
    }

    @Test
    fun `explicit limit equal to the record count has no truncation notice`() = runBlocking {
        insertRecords(10)

        val result = search("limit" to 10)

        assertEquals(10, titlesOf(result).size)
        assertEquals(1, result.content.size)
    }

    @Test
    fun `truncation counts only rows matching the filters`() = runBlocking {
        insertRecords(5, pkg = "com.wanted")
        insertRecords(20, pkg = "com.other")

        val result = search("package" to "com.wanted", "limit" to 5)

        assertEquals(5, titlesOf(result).size)
        assertEquals(1, result.content.size)
    }

    // ---------- helpers ----------

    private suspend fun insertRecords(count: Int, pkg: String = "com.test.app") {
        for (i in 0 until count) {
            dao.insert(
                NotificationRecord(
                    packageName = pkg,
                    title = "n$i",
                    text = "body",
                    postedAt = 1_000L + i,
                    category = null,
                    ongoing = false
                )
            )
        }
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
}
