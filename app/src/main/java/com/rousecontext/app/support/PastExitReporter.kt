package com.rousecontext.app.support

/**
 * Reports process deaths that no in-process handler can see, by asking the
 * platform at the next launch why earlier processes died. Issue #516.
 *
 * Bound only by the FOSS `DistributionModule`. The google distribution has no
 * binding: Crashlytics covers native crashes there.
 */
fun interface PastExitReporter {
    suspend fun reportPastExits()
}
