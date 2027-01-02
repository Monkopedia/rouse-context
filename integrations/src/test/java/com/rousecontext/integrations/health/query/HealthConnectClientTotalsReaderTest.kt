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
import java.time.LocalDateTime
import java.time.Period
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Tests the requests [HealthConnectClientTotalsReader] makes and how it reads the answers. */
class HealthConnectClientTotalsReaderTest {

    private val metric = StepsRecord.COUNT_TOTAL
    private val client: HealthConnectClient = mockk()
    private val reader = HealthConnectClientTotalsReader(client)

    private fun instant(local: String): Instant =
        LocalDateTime.parse(local).atZone(ZoneId.systemDefault()).toInstant()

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

    @Test
    fun `a range within one day is a single request`() = runBlocking {
        val requests = recordRequests()
        reader.dailyTotals(metric, instant("2026-04-10T15:00"), instant("2026-04-10T18:00"))
        assertEquals(listOf(daily("2026-04-10T15:00", "2026-04-10T18:00")), requests)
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
