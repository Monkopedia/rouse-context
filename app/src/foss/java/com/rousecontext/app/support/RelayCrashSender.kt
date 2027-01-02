package com.rousecontext.app.support

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What became of a report handed to a [ReportSender]. */
enum class SendOutcome {
    /** The relay took it, or refused it for good. Never send it again. */
    DONE,

    /** It did not get through. Try again on a later launch. */
    RETRY
}

fun interface ReportSender {
    suspend fun send(json: String): SendOutcome
}

/**
 * POSTs a report to the relay's `/crash` endpoint, the one ACRA uses.
 *
 * Not sent through ACRA: it would add its own report fields to the payload, and
 * it sends from another process without saying whether that worked, which the
 * caller needs in order to report each exit once.
 */
class RelayCrashSender(
    private val url: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ReportSender {

    override suspend fun send(json: String): SendOutcome = withContext(ioDispatcher) {
        try {
            outcomeOf(post(json.toByteArray()))
        } catch (_: IOException) {
            SendOutcome.RETRY
        }
    }

    private fun post(body: ByteArray): Int {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/json")
            // The platform default names the device model and OS build.
            connection.setRequestProperty("User-Agent", "RouseContext")
            connection.outputStream.use { it.write(body) }
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun outcomeOf(status: Int): SendOutcome = when (status) {
        in 200..299 -> SendOutcome.DONE
        HTTP_REQUEST_TIMEOUT, HTTP_TOO_MANY_REQUESTS -> SendOutcome.RETRY
        // The same bytes would be refused again on every launch.
        in 400..499 -> SendOutcome.DONE
        else -> SendOutcome.RETRY
    }

    private companion object {
        const val TIMEOUT_MS = 15_000
        const val HTTP_REQUEST_TIMEOUT = 408
        const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
