package com.rousecontext.app.support

/**
 * Where reporting of past exits starts, and which exits are done with (#516).
 *
 * Neither part is enough alone. The time misses an exit stamped while the clock
 * was ahead. The ids miss an exit the platform did not list when they were taken,
 * such as shortly after boot, before it has loaded its records.
 *
 * Together they still miss one case. A crash from before the opt-in is sent if it
 * was stamped in the future, the platform did not list it at opt-in, and no
 * launch saw it until the clock had caught up with its time.
 *
 * @param sinceMs when the user opted in; only later exits count.
 * @param seen exits that must not be reported (again), oldest sighting first.
 */
data class ExitBaseline(val sinceMs: Long, val seen: List<ExitId>) {

    /**
     * Whether [id] should be reported. An exit stamped after [nowMs] got its time
     * from a clock that was wrong, so whether it came before the opt-in is not
     * known, and it is not reported.
     */
    fun isPending(id: ExitId, nowMs: Long): Boolean =
        id.timestampMs > sinceMs && id.timestampMs <= nowMs && seen.none(id::isSameExitAs)

    /**
     * With [ids] added. They move to the recent end even if known, so that an
     * exit the platform still lists is the last to be dropped for space.
     */
    fun plusSeen(ids: List<ExitId>): ExitBaseline =
        copy(seen = (seen - ids.toSet() + ids.distinct()).takeLast(MAX_SEEN))

    fun encode(): String =
        (listOf("$sinceMs") + seen.map { "${it.timestampMs}:${it.pid}" }).joinToString(",")

    companion object {
        /** Well above what the platform lists: 16 exits plus its stored tombstones. */
        private const val MAX_SEEN = 256

        /** Reverses [encode]; null if [text] is not its output. */
        fun decode(text: String): ExitBaseline? {
            val parts = text.split(",")
            val sinceMs = parts.first().toLongOrNull() ?: return null
            val seen = parts.drop(1).map { part ->
                val timestampMs = part.substringBefore(':').toLongOrNull() ?: return null
                val pid = part.substringAfter(':').toIntOrNull() ?: return null
                ExitId(timestampMs, pid)
            }
            return ExitBaseline(sinceMs, seen)
        }
    }
}
