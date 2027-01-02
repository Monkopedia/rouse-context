package com.rousecontext.e2e

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.health.connect.AggregateRecordsRequest
import android.health.connect.AggregateRecordsResponse
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.InsertRecordsResponse
import android.health.connect.TimeInstantRangeFilter
import android.health.connect.datatypes.AggregationType
import android.health.connect.datatypes.Metadata
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.SleepSessionRecord
import android.health.connect.datatypes.StepsRecord
import android.os.Bundle
import android.os.OutcomeReceiver
import android.util.Log
import android.widget.TextView
import java.time.Instant

/**
 * Drives the platform Health Connect API from `am start` extras and answers in
 * logcat as `E2EHelper: <id> ok <value>` or `E2EHelper: <id> error <reason>`.
 *
 * Times are epoch seconds. `stages` is `type:start:end,...` with the platform's
 * [SleepSessionRecord.StageType] numbers.
 */
class WriterActivity : Activity() {

    private val health by lazy { getSystemService(HealthConnectManager::class.java) }

    /** The request waiting for window focus to read the clipboard. */
    private var clipboardRequest: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = packageName })
        if (savedInstanceState == null) run(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        run(intent)
    }

    private fun run(intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        try {
            when (val op = intent.getStringExtra("op")) {
                "permissions" -> requestPermissions(PERMISSIONS, 1)
                "granted" -> answer(id, PERMISSIONS.count(::isGranted).toString())
                "steps" -> insert(
                    id,
                    StepsRecord.Builder(
                        Metadata.Builder().build(),
                        intent.time("start"),
                        intent.time("end"),
                        intent.getStringExtra("count")!!.toLong()
                    ).build()
                )
                "sleep" -> insert(id, sleepSession(intent))
                "aggregate-steps" -> aggregate(id, intent, StepsRecord.STEPS_COUNT_TOTAL)
                "aggregate-sleep" ->
                    aggregate(id, intent, SleepSessionRecord.SLEEP_DURATION_TOTAL)
                "clipboard" -> {
                    clipboardRequest = id
                    if (hasWindowFocus()) answerClipboard()
                }
                else -> fail(id, "unknown op $op")
            }
        } catch (e: IllegalArgumentException) {
            fail(id, e.toString())
        }
    }

    /** Android lets only the focused app read the clipboard. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) answerClipboard()
    }

    private fun answerClipboard() {
        val id = clipboardRequest ?: return
        clipboardRequest = null
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        answer(id, clip?.getItemAt(0)?.text?.toString() ?: "<empty>")
    }

    private fun isGranted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun sleepSession(intent: Intent): SleepSessionRecord {
        val stages = intent.getStringExtra("stages")!!.split(",").map { stage ->
            val (type, start, end) = stage.split(":").map(String::toLong)
            SleepSessionRecord.Stage(
                Instant.ofEpochSecond(start),
                Instant.ofEpochSecond(end),
                type.toInt()
            )
        }
        return SleepSessionRecord.Builder(
            Metadata.Builder().build(),
            intent.time("start"),
            intent.time("end")
        ).setStages(stages).build()
    }

    private fun insert(id: String, record: Record) {
        health.insertRecords(
            listOf(record),
            mainExecutor,
            outcome<InsertRecordsResponse>(id) { it.records.size.toString() }
        )
    }

    private fun aggregate(id: String, intent: Intent, type: AggregationType<Long>) {
        val range = TimeInstantRangeFilter.Builder()
            .setStartTime(intent.time("start"))
            .setEndTime(intent.time("end"))
            .build()
        health.aggregate(
            AggregateRecordsRequest.Builder<Long>(range).addAggregationType(type).build(),
            mainExecutor,
            outcome<AggregateRecordsResponse<Long>>(id) { it.get(type).toString() }
        )
    }

    private fun <T> outcome(id: String, describe: (T) -> String) =
        object : OutcomeReceiver<T, HealthConnectException> {
            override fun onResult(result: T) = answer(id, describe(result))
            override fun onError(error: HealthConnectException) =
                fail(id, "code=${error.errorCode} ${error.message}")
        }

    private fun Intent.time(name: String): Instant =
        Instant.ofEpochSecond(requireNotNull(getStringExtra(name)) { "no $name" }.toLong())

    private fun answer(id: String, value: String) {
        Log.i(TAG, "$id ok $value")
    }

    private fun fail(id: String, reason: String) {
        Log.e(TAG, "$id error $reason")
    }

    private companion object {
        const val TAG = "E2EHelper"
        val PERMISSIONS = arrayOf(
            "android.permission.health.WRITE_STEPS",
            "android.permission.health.READ_STEPS",
            "android.permission.health.WRITE_SLEEP",
            "android.permission.health.READ_SLEEP"
        )
    }
}
