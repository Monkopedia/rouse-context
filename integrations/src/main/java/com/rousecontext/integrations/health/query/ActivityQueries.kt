package com.rousecontext.integrations.health.query

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.CyclingPedalingCadenceRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Activity-category record queries: steps, calories, distance, exercise, etc.
 */
class ActivityQueries(private val reader: RecordReader, private val totals: TotalsReader) :
    CategoryQueries {

    private val dateFormatter: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    override val recordTypes: Set<String> = setOf(
        "Steps",
        "ActiveCaloriesBurned",
        "TotalCaloriesBurned",
        "BasalMetabolicRate",
        "Distance",
        "ElevationGained",
        "FloorsClimbed",
        "ExerciseSession",
        "Speed",
        "Power",
        "CyclingPedalingCadence",
        "StepsCadence",
        "WheelchairPushes"
    )

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    override suspend fun query(
        recordType: String,
        from: Instant,
        to: Instant,
        maxRecords: Int
    ): List<JsonObject> = when (recordType) {
        "Steps" -> querySteps(from, to)
        "ActiveCaloriesBurned" -> reader.queryRecords(
            ActiveCaloriesBurnedRecord::class,
            from,
            to,
            maxRecords
        ) { record ->
            listOf(
                buildJsonObject {
                    put("start_time", record.startTime.toString())
                    put("end_time", record.endTime.toString())
                    put("kcal", record.energy.inKilocalories)
                }
            )
        }
        "TotalCaloriesBurned" -> reader.queryRecords(
            TotalCaloriesBurnedRecord::class,
            from,
            to,
            maxRecords
        ) { record ->
            listOf(
                buildJsonObject {
                    put("start_time", record.startTime.toString())
                    put("end_time", record.endTime.toString())
                    put("kcal", record.energy.inKilocalories)
                }
            )
        }
        "BasalMetabolicRate" -> reader.queryRecords(
            BasalMetabolicRateRecord::class,
            from,
            to,
            maxRecords,
            sortByTime = true
        ) { record ->
            listOf(
                buildJsonObject {
                    put("time", record.time.toString())
                    put("watts", record.basalMetabolicRate.inWatts)
                    put("kcal_per_day", record.basalMetabolicRate.inKilocaloriesPerDay)
                }
            )
        }
        "Distance" -> reader.queryRecords(
            DistanceRecord::class,
            from,
            to,
            maxRecords
        ) { record ->
            listOf(
                buildJsonObject {
                    put("start_time", record.startTime.toString())
                    put("end_time", record.endTime.toString())
                    put("meters", record.distance.inMeters)
                }
            )
        }
        "ElevationGained" -> reader.queryRecords(
            ElevationGainedRecord::class,
            from,
            to,
            maxRecords
        ) { record ->
            listOf(
                buildJsonObject {
                    put("start_time", record.startTime.toString())
                    put("end_time", record.endTime.toString())
                    put("meters", record.elevation.inMeters)
                }
            )
        }
        "FloorsClimbed" -> reader.queryRecords(
            FloorsClimbedRecord::class,
            from,
            to,
            maxRecords
        ) { record ->
            listOf(
                buildJsonObject {
                    put("start_time", record.startTime.toString())
                    put("end_time", record.endTime.toString())
                    put("floors", record.floors)
                }
            )
        }
        "ExerciseSession" -> reader.queryRecords(
            ExerciseSessionRecord::class,
            from,
            to,
            maxRecords
        ) { record ->
            listOf(
                buildJsonObject {
                    put("start_time", record.startTime.toString())
                    put("end_time", record.endTime.toString())
                    put("exercise_type", record.exerciseType)
                    record.title?.let { put("title", it) }
                }
            )
        }
        "Speed" -> reader.queryRecords(
            SpeedRecord::class,
            from,
            to,
            maxRecords,
            sortByTime = true
        ) { record ->
            record.samples.map { sample ->
                buildJsonObject {
                    put("time", sample.time.toString())
                    put("meters_per_second", sample.speed.inMetersPerSecond)
                }
            }
        }
        "Power" -> reader.queryRecords(
            PowerRecord::class,
            from,
            to,
            maxRecords,
            sortByTime = true
        ) { record ->
            record.samples.map { sample ->
                buildJsonObject {
                    put("time", sample.time.toString())
                    put("watts", sample.power.inWatts)
                }
            }
        }
        "CyclingPedalingCadence" -> reader.queryRecords(
            CyclingPedalingCadenceRecord::class,
            from,
            to,
            maxRecords,
            sortByTime = true
        ) { record ->
            record.samples.map { sample ->
                buildJsonObject {
                    put("time", sample.time.toString())
                    put("rpm", sample.revolutionsPerMinute)
                }
            }
        }
        "StepsCadence" -> reader.queryRecords(
            StepsCadenceRecord::class,
            from,
            to,
            maxRecords,
            sortByTime = true
        ) { record ->
            record.samples.map { sample ->
                buildJsonObject {
                    put("time", sample.time.toString())
                    put("steps_per_minute", sample.rate)
                }
            }
        }
        "WheelchairPushes" -> reader.queryRecords(
            WheelchairPushesRecord::class,
            from,
            to,
            maxRecords
        ) { record ->
            listOf(
                buildJsonObject {
                    put("start_time", record.startTime.toString())
                    put("end_time", record.endTime.toString())
                    put("count", record.count)
                }
            )
        }
        else -> throw IllegalArgumentException("Unsupported record type: $recordType")
    }

    override suspend fun summary(from: Instant, to: Instant, granted: Set<String>): JsonObject =
        buildJsonObject {
            if ("Steps" in granted) {
                put("steps_total", totals.total(StepsRecord.COUNT_TOTAL, from, to) ?: 0L)
            }
        }

    /**
     * Steps are returned as a per-day rollup, so the size of the response is
     * bounded by the number of days in the range and the caller's record cap does
     * not apply. Health Connect does the totalling, so no raw records are read and
     * no record ceiling can cut a day short.
     */
    private suspend fun querySteps(from: Instant, to: Instant): List<JsonObject> {
        val zone = ZoneId.systemDefault()
        return totals.dailyTotals(StepsRecord.COUNT_TOTAL, from, to).map { day ->
            buildJsonObject {
                put("start_time", day.start.atZone(zone).toInstant().toString())
                put("end_time", day.end.atZone(zone).toInstant().toString())
                put("date", day.start.format(dateFormatter))
                put("count", day.total)
            }
        }
    }
}
