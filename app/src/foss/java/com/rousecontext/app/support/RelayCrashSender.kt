package com.rousecontext.app.support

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

class RelayCrashSender(private val url: String) : ReportSender {
    override suspend fun send(json: String): SendOutcome = SendOutcome.DONE
}
