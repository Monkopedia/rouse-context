package com.rousecontext.integrations.health.query

import androidx.health.connect.client.records.SleepSessionRecord
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Sleep-category record queries: sleep sessions with stage breakdowns.
 */
class SleepQueries(private val reader: RecordReader, private val totals: TotalsReader) :
    CategoryQueries {

    override val recordTypes: Set<String> = setOf("SleepSession")

    override suspend fun query(
        recordType: String,
        from: Instant,
        to: Instant,
        maxRecords: Int
    ): List<JsonObject> = when (recordType) {
        "SleepSession" -> reader.queryRecords(
            SleepSessionRecord::class,
            from,
            to,
            maxRecords
        ) { record ->
            val stagesArray = buildJsonArray {
                record.stages.forEach { stage ->
                    add(
                        buildJsonObject {
                            put("stage", mapSleepStage(stage.stage))
                            put("start", stage.startTime.toString())
                            put("end", stage.endTime.toString())
                        }
                    )
                }
            }
            listOf(
                buildJsonObject {
                    put("start_time", record.startTime.toString())
                    put("end_time", record.endTime.toString())
                    put("stages", stagesArray.toString())
                }
            )
        }
        else -> throw IllegalArgumentException("Unsupported record type: $recordType")
    }

    override suspend fun summary(from: Instant, to: Instant, granted: Set<String>): JsonObject =
        buildJsonObject {
            if ("SleepSession" in granted) {
                // Health Connect's sleep total leaves out the stages spent awake.
                val asleep =
                    totals.total(SleepSessionRecord.SLEEP_DURATION_TOTAL, from, to) ?: Duration.ZERO
                put("sleep_hours", asleep.toMinutes() / MINUTES_PER_HOUR)
            }
        }

    private fun mapSleepStage(stage: Int): String = when (stage) {
        SleepSessionRecord.STAGE_TYPE_AWAKE -> "awake"
        SleepSessionRecord.STAGE_TYPE_LIGHT -> "light"
        SleepSessionRecord.STAGE_TYPE_DEEP -> "deep"
        SleepSessionRecord.STAGE_TYPE_REM -> "rem"
        SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> "out_of_bed"
        SleepSessionRecord.STAGE_TYPE_SLEEPING -> "sleeping"
        else -> "unknown"
    }

    companion object {
        private const val MINUTES_PER_HOUR = 60.0
    }
}
