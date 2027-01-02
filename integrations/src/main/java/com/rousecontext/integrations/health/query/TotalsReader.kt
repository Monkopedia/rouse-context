package com.rousecontext.integrations.health.query

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Period
import java.time.ZoneId

/**
 * Seam for Health Connect's own totals.
 *
 * Every app that writes to Health Connect keeps its own records, so a phone and a
 * watch that both count the same walk store it twice. Summing raw records from
 * [RecordReader] therefore double-counts; Health Connect's aggregation counts each
 * moment once, from the source the user ranked highest. Anything reported as a
 * total MUST come from here.
 *
 * A record that straddles the edge of a range contributes only the part inside it.
 */
interface TotalsReader {

    /** Total of [metric] over the range, or null when the range holds no data. */
    suspend fun <T : Any> total(metric: AggregateMetric<T>, from: Instant, to: Instant): T?

    /**
     * Total of [metric] for each local calendar day in the range, in date order.
     * Days without data are left out. The first and last day cover only the part
     * of the day that is inside the range.
     */
    suspend fun <T : Any> dailyTotals(
        metric: AggregateMetric<T>,
        from: Instant,
        to: Instant
    ): List<DailyTotal<T>>
}

/** [total] for the part of one local calendar day from [start] to [end]. */
data class DailyTotal<T : Any>(val start: LocalDateTime, val end: LocalDateTime, val total: T)

/** [TotalsReader] backed by a [HealthConnectClient]. */
internal class HealthConnectClientTotalsReader(private val client: HealthConnectClient) :
    TotalsReader {

    override suspend fun <T : Any> total(
        metric: AggregateMetric<T>,
        from: Instant,
        to: Instant
    ): T? = client.aggregate(
        AggregateRequest(setOf(metric), TimeRangeFilter.between(from, to))
    )[metric]

    override suspend fun <T : Any> dailyTotals(
        metric: AggregateMetric<T>,
        from: Instant,
        to: Instant
    ): List<DailyTotal<T>> {
        require(from.isBefore(to)) { "end time needs be after start time" }
        val zone = ZoneId.systemDefault()
        val end = to.atZone(zone).toLocalDateTime()
        var start = from.atZone(zone).toLocalDateTime()
        return buildList {
            while (start.isBefore(end)) {
                // Health Connect counts days from the start of the filter, so a range
                // that begins mid-day is read up to midnight first. Every later slice
                // then is a calendar day.
                val days = if (start.toLocalTime() ==
                    LocalTime.MIDNIGHT
                ) {
                    MAX_DAYS_PER_REQUEST
                } else {
                    1
                }
                val sliceEnd = minOf(end, start.toLocalDate().plusDays(days).atStartOfDay())
                val slices = client.aggregateGroupByPeriod(
                    AggregateGroupByPeriodRequest(
                        metrics = setOf(metric),
                        timeRangeFilter = TimeRangeFilter.between(start, sliceEnd),
                        timeRangeSlicer = Period.ofDays(1)
                    )
                )
                for (slice in slices) {
                    slice.result[metric]?.let {
                        add(DailyTotal(slice.startTime, slice.endTime, it))
                    }
                }
                start = sliceEnd
            }
        }
    }

    companion object {
        /**
         * Days asked for in one request. Health Connect rejects a request for more
         * than 5000 slices, so a range reaching back decades is split.
         */
        const val MAX_DAYS_PER_REQUEST = 1000L
    }
}
