package com.rousecontext.integrations.health

import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.metadata.Metadata
import com.rousecontext.integrations.health.query.FakeRecordReader
import com.rousecontext.integrations.health.query.SleepQueries
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.RegisteredTool
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HealthConnectMcpServerTest {

    private lateinit var repo: FakeHealthConnectRepository
    private lateinit var mcpServer: HealthConnectMcpServer
    private lateinit var toolHandlers: Map<String, RegisteredTool>

    @Before
    fun setUp() {
        repo = FakeHealthConnectRepository()
        mcpServer = HealthConnectMcpServer(repo)

        val server = Server(
            Implementation("test-server", "0.1.0"),
            ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = null)
                )
            )
        )
        mcpServer.register(server)

        toolHandlers = server.tools
    }

    private suspend fun callTool(
        name: String,
        arguments: JsonObject = buildJsonObject {}
    ): CallToolResult {
        val registered = toolHandlers[name]
            ?: throw AssertionError("No handler for tool: $name. Available: ${toolHandlers.keys}")

        val request = CallToolRequest(
            params = io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams(
                name = name,
                arguments = arguments
            )
        )
        val noOpConnection = java.lang.reflect.Proxy.newProxyInstance(
            ClientConnection::class.java.classLoader,
            arrayOf(ClientConnection::class.java)
        ) { _, _, _ -> throw UnsupportedOperationException() } as ClientConnection
        return registered.handler.invoke(noOpConnection, request)
    }

    // --- list_record_types ---

    @Test
    fun `list_record_types returns all types with permission status`() = runBlocking {
        repo.grantedPermissions.addAll(listOf("Steps", "HeartRate"))

        val result = callTool("list_record_types")
        val text = (result.content.first() as TextContent).text!!
        val types = Json.parseToJsonElement(text).jsonArray

        assertTrue("Should have multiple types", types.size > 2)

        val stepsType = types.first {
            it.jsonObject["type"]?.jsonPrimitive?.content == "Steps"
        }
        assertEquals(
            "true",
            stepsType.jsonObject["has_permission"]!!.jsonPrimitive.content
        )
        assertEquals(
            "activity",
            stepsType.jsonObject["category"]!!.jsonPrimitive.content
        )

        val weightType = types.first {
            it.jsonObject["type"]?.jsonPrimitive?.content == "Weight"
        }
        assertEquals(
            "false",
            weightType.jsonObject["has_permission"]!!.jsonPrimitive.content
        )
    }

    // --- query_health_data ---

    @Test
    fun `query_health_data returns records for valid type`() = runBlocking {
        val stepsRecord = buildJsonObject {
            put("start_time", "2026-04-01T00:00:00Z")
            put("end_time", "2026-04-01T23:59:59Z")
            put("count", 8500)
        }
        repo.records["Steps"] = listOf(stepsRecord)

        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "Steps")
                put("since", "2026-04-01")
            }
        )

        val text = (result.content.first() as TextContent).text!!
        val json = Json.parseToJsonElement(text).jsonObject
        assertEquals("Steps", json["record_type"]!!.jsonPrimitive.content)
        assertEquals(1, json["count"]!!.jsonPrimitive.int)
        val records = json["records"]!!.jsonArray
        assertEquals(8500, records[0].jsonObject["count"]!!.jsonPrimitive.int)
    }

    @Test
    fun `query_health_data respects limit`() = runBlocking {
        val records = (1..5).map { i ->
            buildJsonObject {
                put("start_time", "2026-04-0${i}T00:00:00Z")
                put("count", i * 1000)
            }
        }
        repo.records["Steps"] = records

        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "Steps")
                put("since", "2026-04-01")
                put("limit", 2)
            }
        )

        val text = (result.content.first() as TextContent).text!!
        val json = Json.parseToJsonElement(text).jsonObject
        assertEquals(2, json["count"]!!.jsonPrimitive.int)
    }

    @Test
    fun `query_health_data reports total_count and downsampled false when small`() = runBlocking {
        repo.records["HeartRate"] = (1..3).map {
            buildJsonObject {
                put("time", "2026-04-0${it}T00:00:00Z")
                put("bpm", 60 + it)
            }
        }
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "HeartRate")
                put("since", "2026-04-01")
            }
        )
        val json = Json.parseToJsonElement(
            (result.content.first() as TextContent).text!!
        ).jsonObject
        assertEquals(3, json["count"]!!.jsonPrimitive.int)
        assertEquals(3, json["total_count"]!!.jsonPrimitive.int)
        assertEquals("false", json["downsampled"]!!.jsonPrimitive.content)
    }

    @Test
    fun `query_health_data downsamples to cap and flags downsampled`() = runBlocking {
        repo.records["BloodGlucose"] = (0 until 100).map {
            buildJsonObject {
                put("time", "2026-04-01T00:00:0${it % 10}Z")
                put("mmol_per_l", it)
            }
        }
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "BloodGlucose")
                put("since", "2026-04-01")
                put("limit", 10)
            }
        )
        val json = Json.parseToJsonElement(
            (result.content.first() as TextContent).text!!
        ).jsonObject
        assertEquals(10, json["count"]!!.jsonPrimitive.int)
        assertEquals(100, json["total_count"]!!.jsonPrimitive.int)
        assertEquals("true", json["downsampled"]!!.jsonPrimitive.content)
    }

    // --- query_health_data routed to buckets (spanning range) ---

    @Test
    fun `query_health_data over a spanning range returns buckets across the range`() = runBlocking {
        val from = java.time.Instant.parse("2026-04-01T00:00:00Z")
        repo.queryResults["BloodGlucose"] = QueryResult.Buckets(
            buckets = listOf(
                bucket(from, count = 400, avg = 5.0),
                bucket(from.plus(java.time.Duration.ofHours(12)), count = 400, avg = 9.0)
            ),
            width = java.time.Duration.ofHours(12),
            totalCount = 800,
            truncated = false
        )
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "BloodGlucose")
                put("since", "2026-04-01")
                put("until", "2026-04-02")
                put("limit", 2)
            }
        )
        assertTrue(result.isError != true)
        val json = Json.parseToJsonElement(
            (result.content.first() as TextContent).text!!
        ).jsonObject
        assertEquals("BloodGlucose", json["record_type"]!!.jsonPrimitive.content)
        assertEquals("12h", json["bucket"]!!.jsonPrimitive.content)
        assertEquals(800, json["total_count"]!!.jsonPrimitive.int)
        assertEquals("false", json["truncated"]!!.jsonPrimitive.content)
        assertEquals(2, json["buckets"]!!.jsonArray.size)
        assertEquals(null, json["records"])
        val note = json["note"]!!.jsonPrimitive.content
        assertTrue("note must explain the switch: $note", note.contains("cap of 2"))
        assertTrue("note must claim whole-range coverage: $note", note.contains("whole range"))
    }

    @Test
    fun `query_health_data note does not claim whole-range coverage when truncated`() =
        runBlocking {
            val from = java.time.Instant.parse("2026-01-01T00:00:00Z")
            // Aggregation stopped at the ceiling: the last bucket is nowhere near
            // the requested 'until', so the response must not claim the whole range.
            val lastStart = from.plus(java.time.Duration.ofDays(300))
            repo.queryResults["BloodGlucose"] = QueryResult.Buckets(
                buckets = listOf(bucket(from, count = 1, avg = 5.0), bucket(lastStart, 1, 9.0)),
                width = java.time.Duration.ofDays(1),
                totalCount = MAX_RECORDS,
                truncated = true
            )
            val result = callTool(
                "query_health_data",
                buildJsonObject {
                    put("record_type", "BloodGlucose")
                    put("since", "2026-01-01")
                    put("until", "2026-12-31")
                    put("limit", 365)
                }
            )
            val json = Json.parseToJsonElement(
                (result.content.first() as TextContent).text!!
            ).jsonObject
            assertEquals("true", json["truncated"]!!.jsonPrimitive.content)
            val note = json["note"]!!.jsonPrimitive.content
            assertTrue(
                "must not claim whole-range coverage when truncated: $note",
                !note.contains("whole range")
            )
            assertTrue("must say the ceiling was hit: $note", note.contains("$MAX_RECORDS"))
            assertTrue("must say how far it got: $note", note.contains(lastStart.toString()))
        }

    // --- query_health_data bucketed ---

    @Test
    fun `query_health_data bucket returns per-bucket stats`() = runBlocking {
        val from = java.time.Instant.parse("2026-04-01T00:00:00Z")
        repo.buckets["BloodGlucose"] = BucketResult.Success(
            listOf(
                com.rousecontext.integrations.health.query.Bucket(
                    start = from,
                    count = 2,
                    min = 5.0,
                    max = 7.0,
                    avg = 6.0
                )
            ),
            totalCount = 2
        )
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "BloodGlucose")
                put("since", "2026-04-01")
                put("bucket", "1h")
            }
        )
        assertTrue(result.isError != true)
        val json = Json.parseToJsonElement(
            (result.content.first() as TextContent).text!!
        ).jsonObject
        assertEquals("BloodGlucose", json["record_type"]!!.jsonPrimitive.content)
        assertEquals("1h", json["bucket"]!!.jsonPrimitive.content)
        val buckets = json["buckets"]!!.jsonArray
        assertEquals(1, buckets.size)
        assertEquals(2, buckets[0].jsonObject["count"]!!.jsonPrimitive.int)
        assertEquals(6.0, buckets[0].jsonObject["avg"]!!.jsonPrimitive.content.toDouble(), 0.0001)
        assertEquals(2, json["total_count"]!!.jsonPrimitive.int)
        assertEquals("false", json["truncated"]!!.jsonPrimitive.content)
        assertEquals(null, json["note"])
        // duration threaded through to the repo
        assertEquals(java.time.Duration.ofHours(1), repo.lastBucketCall!!.bucket)
    }

    @Test
    fun `query_health_data bucket flags truncation from the repository`() = runBlocking {
        val from = java.time.Instant.parse("2026-04-01T00:00:00Z")
        repo.buckets["BloodGlucose"] = BucketResult.Success(
            buckets = listOf(bucket(from, count = 2, avg = 6.0)),
            totalCount = MAX_RECORDS,
            truncated = true
        )
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "BloodGlucose")
                put("since", "2026-04-01")
                put("bucket", "1h")
            }
        )
        val json = Json.parseToJsonElement(
            (result.content.first() as TextContent).text!!
        ).jsonObject
        assertEquals("true", json["truncated"]!!.jsonPrimitive.content)
        assertTrue(json["note"]!!.jsonPrimitive.content.contains("$MAX_RECORDS"))
    }

    private fun bucket(start: java.time.Instant, count: Int, avg: Double) =
        com.rousecontext.integrations.health.query.Bucket(
            start = start,
            count = count,
            min = avg,
            max = avg,
            avg = avg
        )

    @Test
    fun `query_health_data bucket surfaces repository error`() = runBlocking {
        repo.buckets["SleepSession"] =
            BucketResult.Error("bucketing not supported for SleepSession")
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "SleepSession")
                put("since", "2026-04-01")
                put("bucket", "1h")
            }
        )
        assertTrue("should be error", result.isError == true)
        assertTrue(
            (result.content.first() as TextContent).text!!.contains("not supported")
        )
    }

    @Test
    fun `query_health_data bucket rejects bad format without reading`() = runBlocking {
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "BloodGlucose")
                put("since", "2026-04-01")
                put("bucket", "1week")
            }
        )
        assertTrue("should be error", result.isError == true)
        assertTrue((result.content.first() as TextContent).text!!.contains("Invalid 'bucket'"))
        assertEquals(null, repo.lastBucketCall)
    }

    @Test
    fun `query_health_data returns error for unknown type`() = runBlocking {
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "FakeType")
                put("since", "2026-04-01")
            }
        )

        assertTrue("Should be error", result.isError == true)
        val text = (result.content.first() as TextContent).text!!
        assertTrue(text.contains("Unknown record type"))
    }

    @Test
    fun `query_health_data returns error for invalid date`() = runBlocking {
        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "Steps")
                put("since", "not-a-date")
            }
        )

        assertTrue("Should be error", result.isError == true)
        val text = (result.content.first() as TextContent).text!!
        assertTrue(text.contains("Invalid"))
    }

    @Test
    fun `query_health_data accepts ISO datetime`() = runBlocking {
        repo.records["HeartRate"] = listOf(
            buildJsonObject {
                put("time", "2026-04-03T10:30:00Z")
                put("bpm", 72)
            }
        )

        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "HeartRate")
                put("since", "2026-04-03T00:00:00Z")
                put("until", "2026-04-04T00:00:00Z")
            }
        )

        val text = (result.content.first() as TextContent).text!!
        val json = Json.parseToJsonElement(text).jsonObject
        assertEquals(1, json["count"]!!.jsonPrimitive.int)
    }

    // --- get_health_summary ---

    @Test
    fun `get_health_summary returns summary for valid period`() = runBlocking {
        repo.summaryResponse = buildJsonObject {
            put("steps_total", 42000)
            put("avg_heart_rate", 68)
            put("sleep_hours", 7.5)
        }

        val result = callTool(
            "get_health_summary",
            buildJsonObject { put("period", "week") }
        )

        val text = (result.content.first() as TextContent).text!!
        val json = Json.parseToJsonElement(text).jsonObject
        assertEquals(42000, json["steps_total"]!!.jsonPrimitive.int)
    }

    @Test
    fun `get_health_summary today anchors range to local start of today`() = runBlocking {
        val before = java.time.Instant.now()
        callTool("get_health_summary", buildJsonObject { put("period", "today") })
        val after = java.time.Instant.now()

        // #496: zone is local (not UTC) and the window starts at the start of
        // today in the local zone.
        val zone = java.time.ZoneId.systemDefault()
        val expectedStart = java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant()
        assertEquals(expectedStart, repo.lastSummaryFrom)

        val to = repo.lastSummaryTo!!
        assertTrue("end should be ~now", !to.isBefore(before) && !to.isAfter(after))
    }

    @Test
    fun `get_health_summary week anchors 7 days before local start of today`() = runBlocking {
        callTool("get_health_summary", buildJsonObject { put("period", "week") })

        val zone = java.time.ZoneId.systemDefault()
        val startOfToday = java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant()
        val expectedStart = startOfToday.minus(7, java.time.temporal.ChronoUnit.DAYS)
        assertEquals(expectedStart, repo.lastSummaryFrom)
    }

    @Test
    fun `get_health_summary month anchors 30 days before local start of today`() = runBlocking {
        callTool("get_health_summary", buildJsonObject { put("period", "month") })

        val zone = java.time.ZoneId.systemDefault()
        val startOfToday = java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant()
        val expectedStart = startOfToday.minus(30, java.time.temporal.ChronoUnit.DAYS)
        assertEquals(expectedStart, repo.lastSummaryFrom)
    }

    @Test
    fun `get_health_summary returns error for invalid period`() = runBlocking {
        val result = callTool(
            "get_health_summary",
            buildJsonObject { put("period", "year") }
        )

        assertTrue("Should be error", result.isError == true)
        val text = (result.content.first() as TextContent).text!!
        assertTrue(text.contains("Invalid period"))
    }

    @Test
    fun `get_health_summary explains sleep_hours and how to get a whole night`() {
        val description = toolHandlers.getValue("get_health_summary").tool.description!!
        assertTrue(description, description.contains("sleep_hours is time asleep"))
        assertTrue(description, description.contains("SleepSession"))
    }

    @Test
    fun `SleepSession since before bedtime returns the whole night`() = runBlocking {
        val bedtime = Instant.parse("2026-04-10T23:00:00Z")
        val night = SleepSessionRecord(
            startTime = bedtime,
            startZoneOffset = ZoneOffset.UTC,
            endTime = bedtime.plusSeconds(8 * 3600),
            endZoneOffset = ZoneOffset.UTC,
            metadata = Metadata.manualEntry()
        )
        val records = FakeRecordReader().apply { put(SleepSessionRecord::class, listOf(night)) }
        val server = Server(
            Implementation("test-server", "0.1.0"),
            ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = null)))
        )
        HealthConnectMcpServer(
            RealHealthConnectRepository(
                categoriesProvider = { listOf(SleepQueries(records, records)) },
                grantedPermissionsProvider = { setOf("SleepSession") },
                historicalReadGrantedProvider = { false }
            )
        ).register(server)
        toolHandlers = server.tools

        val result = callTool(
            "query_health_data",
            buildJsonObject {
                put("record_type", "SleepSession")
                put("since", "2026-04-10T18:00:00Z")
            }
        )
        val json = Json.parseToJsonElement((result.content.first() as TextContent).text!!)
        val session = json.jsonObject["records"]!!.jsonArray.single().jsonObject
        assertEquals("2026-04-10T23:00:00Z", session["start_time"]!!.jsonPrimitive.content)
        assertEquals("2026-04-11T07:00:00Z", session["end_time"]!!.jsonPrimitive.content)
        // Health Connect picks raw records by start time, so 'since' must reach it unchanged.
        assertEquals(Instant.parse("2026-04-10T18:00:00Z"), records.reads.single().from)
    }

    // --- parseInstant ---

    @Test
    fun `parseInstant handles ISO datetime`() {
        val instant = HealthConnectMcpServer.parseInstant("2026-04-01T12:00:00Z")
        assertNotNull(instant)
    }

    @Test
    fun `parseInstant handles date only`() {
        val instant = HealthConnectMcpServer.parseInstant("2026-04-01")
        assertNotNull(instant)
    }

    @Test
    fun `parseInstant returns null for garbage`() {
        assertEquals(null, HealthConnectMcpServer.parseInstant("not-a-date"))
    }

    @Test
    fun `parseInstant returns null for null input`() {
        assertEquals(null, HealthConnectMcpServer.parseInstant(null))
    }

    // --- registration ---

    @Test
    fun `registers all three tools`() {
        assertEquals(
            setOf("list_record_types", "query_health_data", "get_health_summary"),
            toolHandlers.keys
        )
    }
}
