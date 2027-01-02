package com.rousecontext.integrations.health.query

import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.IdentityHashMap
import kotlin.math.roundToLong
import kotlin.reflect.KClass
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList

/**
 * In-memory fake [RecordReader] and [TotalsReader] for category unit tests.
 *
 * Populate [records] via [put] with stub records keyed by their [KClass].
 * [read] honours the caller's cap and records the call, so tests can verify both
 * the time range and the bound that reached the read.
 *
 * Both views serve the same stored records: [read] hands back every app's copy,
 * while the totals walk the clock minute by minute and credit each minute to one
 * app only. That is a model of Health Connect's documented behaviour, not
 * evidence of it. What a real device does with its source priorities is not
 * exercised here.
 */
class FakeRecordReader :
    RecordReader,
    TotalsReader {

    /** Records by type. */
    private val records: MutableMap<KClass<out Record>, List<Record>> = mutableMapOf()

    /** The app that wrote each record, for records stored via [putFrom]. */
    private val writers: MutableMap<Record, String> = IdentityHashMap()

    /** Apps in the user's source order, most trusted first. */
    var sourcePriority: List<String> = emptyList()

    /** Captured read requests for assertions. */
    val reads: MutableList<ReadCall> = mutableListOf()

    fun <T : Record> put(type: KClass<T>, value: List<T>) {
        records[type] = value
    }

    /** Add records written by [app], keeping those already stored. */
    fun <T : Record> putFrom(app: String, type: KClass<T>, value: List<T>) {
        records[type] = records[type].orEmpty() + value
        value.forEach { writers[it] = app }
    }

    data class ReadCall(
        val type: KClass<out Record>,
        val from: Instant,
        val to: Instant,
        val maxRecords: Int
    )

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Record> read(
        type: KClass<T>,
        from: Instant,
        to: Instant,
        maxRecords: Int
    ): List<T> {
        reads += ReadCall(type, from, to, maxRecords)
        return ((records[type] as? List<T>) ?: emptyList()).take(maxRecords)
    }

    /**
     * When true, streams end with [Streamed.CeilingReached] — the fake standing
     * in for a reader that stopped at its record ceiling rather than at the end
     * of the range.
     */
    var streamHitsCeiling: Boolean = false

    @Suppress("UNCHECKED_CAST")
    override fun <T : Record> stream(
        type: KClass<T>,
        from: Instant,
        to: Instant
    ): Flow<Streamed<T>> {
        reads += ReadCall(type, from, to, Int.MAX_VALUE)
        val stored: List<Streamed<T>> =
            ((records[type] as? List<T>) ?: emptyList()).map { Streamed.Value(it) }
        return (if (streamHitsCeiling) stored + Streamed.CeilingReached else stored).asFlow()
    }

    override suspend fun <T : Any> total(
        metric: AggregateMetric<T>,
        from: Instant,
        to: Instant
    ): T? = creditedMinutes(metric) { it.instant }
        .filter { it.instant >= from && it.instant < to }
        .takeIf { it.isNotEmpty() }
        ?.let { metric.fromMinutes(it) }

    override suspend fun <T : Any> dailyTotals(
        metric: AggregateMetric<T>,
        from: Instant,
        to: Instant
    ): List<DailyTotal<T>> {
        val zone = ZoneId.systemDefault()
        val start = from.atZone(zone).toLocalDateTime()
        val end = to.atZone(zone).toLocalDateTime()
        return creditedMinutes(metric) { it.local }
            .filter { it.local >= start && it.local < end }
            .groupBy { it.local.toLocalDate() }
            .toSortedMap()
            .map { (date, minutes) ->
                DailyTotal(
                    date = date,
                    start = maxOf(from, date.atStartOfDay(zone).toInstant()),
                    end = minOf(to, date.plusDays(1).atStartOfDay(zone).toInstant()),
                    total = metric.fromMinutes(minutes)
                )
            }
    }

    /** One minute of one record, worth [amount] steps or minutes asleep. */
    private class Minute(
        val instant: Instant,
        val local: LocalDateTime,
        val app: String?,
        val amount: Double
    )

    /** Every recorded minute once, from the most trusted app that covers it. */
    private fun creditedMinutes(metric: AggregateMetric<*>, clock: (Minute) -> Any): List<Minute> {
        val minutes = when (metric) {
            StepsRecord.COUNT_TOTAL -> stored(StepsRecord::class).flatMap { record ->
                val length = Duration.between(record.startTime, record.endTime).toMinutes()
                minutesOf(record, record.startTime, record.endTime, record.startZoneOffset) {
                    record.count.toDouble() / length
                }
            }
            SleepSessionRecord.SLEEP_DURATION_TOTAL ->
                stored(SleepSessionRecord::class).flatMap { record ->
                    minutesOf(record, record.startTime, record.endTime, record.startZoneOffset) {
                        if (record.isAwakeAt(it)) 0.0 else 1.0
                    }
                }
            else -> error("FakeRecordReader does not model $metric")
        }
        // An app the user took off the source list does not count at all.
        val counted = minutes.filter { sourcePriority.isEmpty() || it.app in sourcePriority }
        return counted.groupBy(clock).values.map { copies ->
            copies.minBy { sourcePriority.indexOf(it.app) }
        }
    }

    private fun minutesOf(
        record: Record,
        start: Instant,
        end: Instant,
        offset: ZoneOffset?,
        amountAt: (Instant) -> Double
    ): List<Minute> = generateSequence(start) { it.plusSeconds(60) }
        .takeWhile { it < end }
        .map {
            val local = it.atZone(offset ?: ZoneId.systemDefault()).toLocalDateTime()
            Minute(it, local, writers[record], amountAt(it))
        }
        .toList()

    private fun SleepSessionRecord.isAwakeAt(instant: Instant): Boolean = stages.any {
        it.stage in AWAKE_STAGES && instant >= it.startTime && instant < it.endTime
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Record> stored(type: KClass<T>): List<T> = records[type].orEmpty() as List<T>

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> AggregateMetric<T>.fromMinutes(minutes: List<Minute>): T {
        val sum = minutes.sumOf { it.amount }.roundToLong()
        return (if (this == StepsRecord.COUNT_TOTAL) sum else Duration.ofMinutes(sum)) as T
    }

    private companion object {
        val AWAKE_STAGES = setOf(
            SleepSessionRecord.STAGE_TYPE_AWAKE,
            SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED,
            SleepSessionRecord.STAGE_TYPE_OUT_OF_BED
        )
    }
}

internal val testMetadata: Metadata by lazy {
    Metadata.manualEntry(Device(type = Device.TYPE_PHONE))
}

/**
 * Present plain values as a stream that ended because its source ran out — no
 * terminal note, so nothing cut it short.
 */
internal fun <T> Flow<T>.streamed(): Flow<Streamed<T>> = map { Streamed.Value(it) }

/** Collect a stream's payload values, dropping any terminal note. */
internal suspend fun <T> Flow<Streamed<T>>.valueList(): List<T> =
    filterIsInstance<Streamed.Value<T>>().map { it.value }.toList()
