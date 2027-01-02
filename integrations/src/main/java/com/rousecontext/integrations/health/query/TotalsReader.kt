package com.rousecontext.integrations.health.query

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Period
import java.time.ZoneId
import java.time.ZonedDateTime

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
     * of the day that is inside the range. Days before 1970, or too far ahead to
     * hold data, are ignored.
     */
    suspend fun <T : Any> dailyTotals(
        metric: AggregateMetric<T>,
        from: Instant,
        to: Instant
    ): List<DailyTotal<T>>
}

/** [total] for the part of the local calendar day [date] from [start] to [end]. */
data class DailyTotal<T : Any>(
    val date: LocalDate,
    val start: Instant,
    val end: Instant,
    val total: T
)

/** [TotalsReader] backed by a [HealthConnectClient]. */
internal class HealthConnectClientTotalsReader(
    private val client: HealthConnectClient,
    private val now: () -> ZonedDateTime = ZonedDateTime::now
) : TotalsReader {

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
        val now = now()
        val zone = now.zone
        val first = maxOf(from, EARLIEST_DAY.atStartOfDay(zone).toInstant())
        val last = minOf(to, now.toLocalDate().plusDays(DAYS_KEPT).atStartOfDay(zone).toInstant())
        if (!first.isBefore(last)) return emptyList()

        var start = first.atZone(zone).toLocalDateTime()
        val end = last.atZone(zone).toLocalDateTime()
        val firstDay = start.toLocalDate()
        val lastDay = end.toLocalDate()
        if (!firstDay.isBefore(lastDay)) {
            return listOfNotNull(dayByExactTime(metric, firstDay, first, last))
        }
        // When clocks go back, a local time in the repeated hour names two moments. A
        // range that starts or ends in that hour has that day totalled by exact time.
        return buildList {
            if (zone.repeats(start)) {
                val nextDay = firstDay.plusDays(1)
                val midnight = nextDay.atStartOfDay(zone).toInstant()
                dayByExactTime(metric, firstDay, first, midnight)?.let { add(it) }
                start = nextDay.atStartOfDay()
            }
            if (zone.repeats(end)) {
                addAll(daysByLocalTime(metric, start, lastDay.atStartOfDay(), zone))
                val midnight = lastDay.atStartOfDay(zone).toInstant()
                dayByExactTime(metric, lastDay, midnight, last)?.let { add(it) }
            } else {
                addAll(daysByLocalTime(metric, start, end, zone))
            }
        }
    }

    private suspend fun <T : Any> dayByExactTime(
        metric: AggregateMetric<T>,
        date: LocalDate,
        start: Instant,
        end: Instant
    ): DailyTotal<T>? {
        if (!start.isBefore(end)) return null
        return total(metric, start, end)?.let { DailyTotal(date, start, end, it) }
    }

    private suspend fun <T : Any> daysByLocalTime(
        metric: AggregateMetric<T>,
        from: LocalDateTime,
        to: LocalDateTime,
        zone: ZoneId
    ): List<DailyTotal<T>> = buildList {
        var start = from
        while (start.isBefore(to)) {
            // Health Connect counts days from the start of the filter, so a range that
            // begins mid-day is read up to midnight first. Every later slice then is a
            // calendar day.
            val atMidnight = start.toLocalTime() == LocalTime.MIDNIGHT
            val days = if (atMidnight) MAX_DAYS_PER_REQUEST else 1
            val sliceEnd = minOf(to, start.toLocalDate().plusDays(days).atStartOfDay())
            val slices = client.aggregateGroupByPeriod(
                AggregateGroupByPeriodRequest(
                    metrics = setOf(metric),
                    timeRangeFilter = TimeRangeFilter.between(start, sliceEnd),
                    timeRangeSlicer = Period.ofDays(1)
                )
            )
            for (slice in slices) {
                val total = slice.result[metric] ?: continue
                add(
                    DailyTotal(
                        date = slice.startTime.toLocalDate(),
                        start = slice.startTime.atZone(zone).toInstant(),
                        end = slice.endTime.atZone(zone).toInstant(),
                        total = total
                    )
                )
            }
            start = sliceEnd
        }
    }

    private fun ZoneId.repeats(time: LocalDateTime): Boolean = rules.getValidOffsets(time).size > 1

    companion object {
        /**
         * Days asked for in one request. Health Connect rejects a request for more
         * than 5000 slices, so a range reaching back decades is split.
         */
        const val MAX_DAYS_PER_REQUEST = 1000L

        /**
         * Nothing is recorded before this, so a start of year 1 costs no more
         * requests than a start of 1970.
         */
        private val EARLIEST_DAY: LocalDate = LocalDate.ofEpochDay(0)

        /**
         * Days kept from today on: today and the two after it. Health Connect
         * refuses records that start in the future, but it files each one under the
         * local date where it was made, and the clock in another time zone can be up
         * to 26 hours ahead of the phone's. Later days cannot hold data, and asking
         * for them would use up the request quota.
         */
        private const val DAYS_KEPT = 3L
    }
}
