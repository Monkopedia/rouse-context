package com.rousecontext.integrations.health.query

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.aggregate.AggregationResultGroupedByPeriod
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
import io.mockk.coEvery
import io.mockk.mockk
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.Period
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests the requests [HealthConnectClientTotalsReader] makes and how it reads the answers. */
class HealthConnectClientTotalsReaderTest {

    private val metric = StepsRecord.COUNT_TOTAL
    private val client: HealthConnectClient = mockk()
    private val zone = ZoneId.of("America/New_York")
    private val now = ZonedDateTime.of(2026, 11, 20, 12, 0, 0, 0, zone)
    private val reader = HealthConnectClientTotalsReader(client) { now }

    private fun instant(local: String): Instant =
        LocalDateTime.parse(local).atZone(zone).toInstant()

    private fun result(steps: Long?) = AggregationResult(
        longValues = if (steps == null) emptyMap() else mapOf(metric.metricKey to steps),
        doubleValues = emptyMap(),
        dataOrigins = emptySet()
    )

    private fun slice(start: String, end: String, steps: Long?) = AggregationResultGroupedByPeriod(
        result(steps),
        LocalDateTime.parse(start),
        LocalDateTime.parse(end)
    )

    private fun daily(start: String, end: String) = AggregateGroupByPeriodRequest(
        metrics = setOf(metric),
        timeRangeFilter = TimeRangeFilter.between(
            LocalDateTime.parse(start),
            LocalDateTime.parse(end)
        ),
        timeRangeSlicer = Period.ofDays(1)
    )

    /** Answer each period request via [answer], returning the list the requests land in. */
    private fun recordRequests(
        answer: (Int) -> List<AggregationResultGroupedByPeriod> = { emptyList() }
    ): List<AggregateGroupByPeriodRequest> {
        val requests = mutableListOf<AggregateGroupByPeriodRequest>()
        coEvery { client.aggregateGroupByPeriod(any()) } coAnswers {
            requests += firstArg<AggregateGroupByPeriodRequest>()
            answer(requests.size - 1)
        }
        return requests
    }

    @Test
    fun `total asks Health Connect to aggregate exactly the range`() = runBlocking {
        val from = Instant.parse("2026-04-01T00:00:00Z")
        val to = Instant.parse("2026-04-30T12:34:56Z")
        val request = AggregateRequest(setOf(metric), TimeRangeFilter.between(from, to))
        coEvery { client.aggregate(request) } returns result(9000L)
        assertEquals(9000L, reader.total(metric, from, to))
    }

    @Test
    fun `total is null when Health Connect has no data`() = runBlocking {
        coEvery { client.aggregate(any()) } returns result(null)
        assertNull(reader.total(metric, Instant.EPOCH, Instant.EPOCH.plusSeconds(60)))
    }

    @Test
    fun `a range starting mid-day is cut at midnight so slices are calendar days`() = runBlocking {
        val requests = recordRequests { call ->
            if (call == 0) {
                listOf(slice("2026-04-10T15:00", "2026-04-11T00:00", 1L))
            } else {
                listOf(
                    slice("2026-04-11T00:00", "2026-04-12T00:00", null),
                    slice("2026-04-12T00:00", "2026-04-12T09:00", 3L)
                )
            }
        }
        val days =
            reader.dailyTotals(metric, instant("2026-04-10T15:00"), instant("2026-04-12T09:00"))
        assertEquals(
            listOf(
                daily("2026-04-10T15:00", "2026-04-11T00:00"),
                daily("2026-04-11T00:00", "2026-04-12T09:00")
            ),
            requests
        )
        assertEquals("a day without data is left out", listOf(1L, 3L), days.map { it.total })
    }

    /** Answer an exact-time request for [from] to [to] with [steps]; any other one fails. */
    private fun answerExactly(from: Instant, to: Instant, steps: Long) {
        val request = AggregateRequest(setOf(metric), TimeRangeFilter.between(from, to))
        coEvery { client.aggregate(request) } returns result(steps)
    }

    private fun exact(time: String): Instant = OffsetDateTime.parse(time).toInstant()

    @Test
    fun `a range within one day is totalled by exact time`() = runBlocking {
        val from = instant("2026-04-10T15:00")
        val to = instant("2026-04-10T18:00")
        recordRequests()
        answerExactly(from, to, 7L)
        assertEquals(
            listOf(DailyTotal(LocalDate.parse("2026-04-10"), from, to, 7L)),
            reader.dailyTotals(metric, from, to)
        )
    }

    // On 2026-11-01 New York repeats 01:00-02:00: first at -04:00, then at -05:00.

    @Test
    fun `a range that runs backwards on the local clock is still totalled`() = runBlocking {
        for ((start, end) in listOf(
            "2026-11-01T01:50:00-04:00" to "2026-11-01T01:10:00-05:00",
            "2026-11-01T01:30:00-04:00" to "2026-11-01T01:30:00-05:00"
        )) {
            val from = exact(start)
            val to = exact(end)
            answerExactly(from, to, 300L)
            assertEquals(
                listOf(DailyTotal(LocalDate.parse("2026-11-01"), from, to, 300L)),
                reader.dailyTotals(metric, from, to)
            )
        }
    }

    @Test
    fun `a longer range starting in the repeated hour keeps its whole first day`() = runBlocking {
        val from = exact("2026-11-01T01:50:00-04:00")
        val midnight = instant("2026-11-02T00:00")
        answerExactly(from, midnight, 300L)
        val requests = recordRequests { listOf(slice("2026-11-02T00:00", "2026-11-03T00:00", 5L)) }
        val days = reader.dailyTotals(metric, from, instant("2026-11-03T00:00"))
        assertEquals(listOf(300L, 5L), days.map { it.total })
        assertEquals(from to midnight, days[0].start to days[0].end)
        assertEquals(listOf(daily("2026-11-02T00:00", "2026-11-03T00:00")), requests)
    }

    @Test
    fun `a longer range ending in the repeated hour keeps its whole last day`() = runBlocking {
        val to = exact("2026-11-01T01:10:00-05:00")
        val midnight = instant("2026-11-01T00:00")
        answerExactly(midnight, to, 300L)
        val requests = recordRequests { listOf(slice("2026-10-31T00:00", "2026-11-01T00:00", 5L)) }
        val days = reader.dailyTotals(metric, instant("2026-10-31T00:00"), to)
        assertEquals(listOf(5L, 300L), days.map { it.total })
        assertEquals(midnight to to, days[1].start to days[1].end)
        assertEquals(listOf(daily("2026-10-31T00:00", "2026-11-01T00:00")), requests)
    }

    @Test
    fun `a range ending in the far future stops two days after today`() = runBlocking {
        val requests = recordRequests()
        reader.dailyTotals(
            metric,
            instant("2026-11-19T00:00"),
            Instant.parse("9999-12-31T00:00:00Z")
        )
        assertEquals(listOf(daily("2026-11-19T00:00", "2026-11-23T00:00")), requests)
    }

    @Test
    fun `a range covering all of time takes few requests`() = runBlocking {
        val requests = recordRequests()
        reader.dailyTotals(
            metric,
            Instant.parse("0001-01-01T00:00:00Z"),
            Instant.parse("9999-12-31T00:00:00Z")
        )
        assertEquals(21, requests.size)
        assertEquals(daily("1970-01-01T00:00", "1972-09-27T00:00"), requests.first())
    }

    @Test
    fun `a range entirely in the future makes no requests`() = runBlocking {
        val requests = recordRequests()
        val from = Instant.parse("9000-01-01T00:00:00Z")
        assertTrue(reader.dailyTotals(metric, from, from.plusSeconds(864_000)).isEmpty())
        assertEquals(0, requests.size)
    }

    @Test
    fun `a very long range stays under the slice limit of a single request`() = runBlocking {
        val requests = recordRequests()
        reader.dailyTotals(metric, instant("2020-01-01T00:00"), instant("2024-01-01T00:00"))
        assertEquals(
            listOf(
                daily("2020-01-01T00:00", "2022-09-27T00:00"),
                daily("2022-09-27T00:00", "2024-01-01T00:00")
            ),
            requests
        )
    }

    @Test
    fun `a range that ends before it starts is rejected`() {
        val from = Instant.parse("2026-04-10T00:00:00Z")
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { reader.dailyTotals(metric, from, from.minusSeconds(1)) }
        }
    }
}
