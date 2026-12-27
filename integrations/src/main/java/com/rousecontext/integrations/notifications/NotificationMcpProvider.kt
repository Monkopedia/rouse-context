package com.rousecontext.integrations.notifications

import android.service.notification.StatusBarNotification
import com.rousecontext.integrations.common.PeriodParser
import com.rousecontext.mcp.core.McpServerProvider
import com.rousecontext.mcp.tool.McpTool
import com.rousecontext.mcp.tool.ToolResult
import com.rousecontext.mcp.tool.registerTool
import com.rousecontext.notifications.FieldEncryptor
import io.modelcontextprotocol.kotlin.sdk.server.Server
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * MCP server provider that exposes device notifications as tools.
 *
 * Tools:
 * - `list_active_notifications` - current notifications on the device
 * - `perform_notification_action` - fire an action on a notification
 * - `dismiss_notification` - dismiss a notification
 * - `search_notification_history` - query Room-backed history
 * - `get_notification_stats` - aggregate notification statistics
 *
 * Tools are authored with the [McpTool] DSL; this provider just wires
 * dependencies and registers them.
 *
 * @param dao Room DAO for notification history queries
 * @param activeNotificationSource callback to retrieve active StatusBarNotifications
 * @param actionPerformer callback to perform a notification action by key + action index
 * @param notificationDismisser callback to dismiss a notification by key
 * @param allowActions consulted on every call to the action and dismiss tools.
 *   Suspending and re-evaluated per invocation so the user's "allow AI to act
 *   on notifications" consent applies immediately, and so the caller can await
 *   an asynchronously-loaded preference instead of reading a default that the
 *   user never chose. Defaults to denying: a provider constructed without an
 *   explicit consent source must not act on the user's notifications.
 */
class NotificationMcpProvider(
    private val dao: NotificationDao,
    private val activeNotificationSource: () -> Array<StatusBarNotification>,
    private val actionPerformer: (key: String, actionIndex: Int) -> Boolean,
    private val notificationDismisser: (key: String) -> Boolean,
    private val fieldEncryptor: FieldEncryptor? = null,
    private val allowActions: suspend () -> Boolean = { false }
) : McpServerProvider {

    override val id = "notifications"
    override val displayName = "Notifications"

    override fun register(server: Server) {
        server.registerTool { ListActiveNotificationsTool(activeNotificationSource) }
        server.registerTool {
            PerformNotificationActionTool(
                activeNotificationSource = activeNotificationSource,
                actionPerformer = actionPerformer,
                allowActions = allowActions
            )
        }
        server.registerTool {
            DismissNotificationTool(
                activeNotificationSource = activeNotificationSource,
                notificationDismisser = notificationDismisser,
                allowActions = allowActions
            )
        }
        server.registerTool { SearchNotificationHistoryTool(dao, fieldEncryptor) }
        server.registerTool { GetNotificationStatsTool(dao) }
    }

    companion object {
        internal const val DEFAULT_SEARCH_LIMIT = 50

        internal fun errActionsDisabled(): String = NotificationJson.encodeToString(
            NotificationStatusMessage(
                success = false,
                message = "Notification actions are disabled by the user."
            )
        )
    }
}

// ---------- tools ----------

internal class ListActiveNotificationsTool(
    private val activeNotificationSource: () -> Array<StatusBarNotification>
) : McpTool() {
    override val name = "list_active_notifications"
    override val description = "List posted notifications."

    val filter by stringParam("filter", "").optional()

    override suspend fun execute(): ToolResult {
        val f = filter
        val notifications = activeNotificationSource()
            .filter { sbn -> f == null || sbn.packageName.contains(f, ignoreCase = true) }

        val result = buildJsonArray {
            for (sbn in notifications) {
                add(sbnToJson(sbn))
            }
        }
        return ToolResult.Success(result.toString())
    }
}

internal class PerformNotificationActionTool(
    private val activeNotificationSource: () -> Array<StatusBarNotification>,
    private val actionPerformer: (key: String, actionIndex: Int) -> Boolean,
    private val allowActions: suspend () -> Boolean
) : McpTool() {
    override val name = "perform_notification_action"
    override val description = "Invoke an action button on an active notification."

    val notificationKey by stringParam("notification_key", "Key from list_active_notifications")
        .required()
    val actionIndex by intParam("action_index", "0-based").required()

    override suspend fun execute(): ToolResult {
        if (!allowActions()) {
            return ToolResult.Error(NotificationMcpProvider.errActionsDisabled())
        }

        // Block actions on our own notifications
        val isOwn = activeNotificationSource().any {
            it.key == notificationKey && NotificationCaptureService.isOwnPackage(it.packageName)
        }
        if (isOwn) {
            return ToolResult.Error(
                NotificationJson.encodeToString(
                    NotificationStatusMessage(
                        success = false,
                        message = "Cannot act on Rouse Context notifications"
                    )
                )
            )
        }

        val success = actionPerformer(notificationKey, actionIndex)
        val message = if (success) "Action performed" else "Failed to perform action"
        return ToolResult.Success(
            NotificationJson.encodeToString(
                NotificationStatusMessage(success = success, message = message)
            )
        )
    }
}

internal class DismissNotificationTool(
    private val activeNotificationSource: () -> Array<StatusBarNotification>,
    private val notificationDismisser: (key: String) -> Boolean,
    private val allowActions: suspend () -> Boolean
) : McpTool() {
    override val name = "dismiss_notification"
    override val description = "Dismiss an active notification by key."

    val notificationKey by stringParam("notification_key", "").required()

    override suspend fun execute(): ToolResult {
        if (!allowActions()) {
            return ToolResult.Error(NotificationMcpProvider.errActionsDisabled())
        }

        // Block dismissing our own notifications
        val isOwn = activeNotificationSource().any {
            it.key == notificationKey && NotificationCaptureService.isOwnPackage(it.packageName)
        }
        if (isOwn) {
            return ToolResult.Error(
                NotificationJson.encodeToString(
                    NotificationStatusMessage(
                        success = false,
                        message = "Cannot dismiss Rouse Context notifications"
                    )
                )
            )
        }

        val success = notificationDismisser(notificationKey)
        return ToolResult.Success(
            NotificationJson.encodeToString(NotificationSuccess(success = success))
        )
    }
}

/**
 * `search_notification_history`.
 *
 * `title` and `text` are stored as randomized ciphertext, so a text [query]
 * cannot be matched in SQL (#753). Instead the cheap SQL filters (package,
 * time range) select the newest [scanCap] candidates, read in keyset pages of
 * [pageSize] so only one page of ciphertext is resident at a time (#897).
 * Each page is decrypted and matched in memory; [limit] applies to the
 * matches, and reading stops once it is reached. When the cap cut the scan
 * short, a second content block reports it so a partial result is never
 * silent. The first block stays the JSON array of records. When the limit
 * stopped the scan with unchecked candidates left, the same block holds a
 * hedged `{truncated, limit, note}`: more matches may exist (#983).
 *
 * Without a text query, the newest [limit] rows come straight from SQL. One
 * extra row is requested, and when it comes back the same second block
 * reports `truncated` with the `limit` that cut the result short (#974).
 *
 * Rows that fail to decrypt are skipped (#847): never matched on ciphertext.
 *
 * The scan also stops at [deadlineMs] (#844), well inside the 30 s hard cap
 * every tool call has: the matches found so far come back with the same
 * `truncated` notice, rather than the whole call being cut off as an error.
 */
internal class SearchNotificationHistoryTool(
    private val dao: NotificationDao,
    private val fieldEncryptor: FieldEncryptor?,
    private val scanCap: Int = DEFAULT_SCAN_CAP,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val deadlineMs: Long = DEFAULT_SEARCH_DEADLINE_MS,
    private val nowMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI }
) : McpTool() {
    init {
        // A full page's last row is a lookahead, never checked in that page,
        // so a page of one row would make no progress.
        require(pageSize >= 2) { "pageSize must be at least 2, was $pageSize" }
    }

    override val name = "search_notification_history"
    override val description = "Search notification history by text, package, or time range."

    val query by stringParam("query", "Text in title or body").optional()
    val packageFilter by stringParam("package", "").optional()
    val since by stringParam("since", TIME_BOUND_DESCRIPTION).optional()
    val until by stringParam("until", "$TIME_BOUND_DESCRIPTION; inclusive").optional()
    val limit by intParam("limit", "Default 50").optional()

    override suspend fun execute(): ToolResult {
        val (sinceMillis, untilMillis) = when (val window = resolveWindow()) {
            is TimeWindow.Invalid -> return window.error
            is TimeWindow.Valid -> window.sinceMillis to window.untilMillis
        }
        val lim = limit ?: NotificationMcpProvider.DEFAULT_SEARCH_LIMIT
        val q = query?.takeIf { it.isNotEmpty() }

        if (q == null) {
            // #974: ask for one row past the limit, so a returned extra row
            // shows the limit cut the result short. A negative limit is
            // SQLite's "no limit" and cannot truncate; MAX_VALUE cannot grow.
            val canTruncate = lim in 0 until Int.MAX_VALUE
            val rows = dao.search(
                sinceMillis = sinceMillis,
                untilMillis = untilMillis,
                packageFilter = packageFilter,
                limit = if (canTruncate) lim + 1 else lim
            )
            val truncated = canTruncate && rows.size > lim
            val records = if (truncated) rows.take(lim) else rows
            val result = buildJsonArray {
                for (record in records) add(recordToJson(record, fieldEncryptor))
            }
            val extra = if (truncated) listOf(limitNotice(lim)) else emptyList()
            return ToolResult.Success(result.toString(), extraContent = extra)
        }

        val outcome = scanPages(
            CandidateFilter(sinceMillis, untilMillis, packageFilter),
            q.lowercase(Locale.ROOT),
            lim
        )

        val result = buildJsonArray {
            for (match in outcome.matches) add(decryptedToJson(match))
        }
        return ToolResult.Success(
            result.toString(),
            extraContent = listOfNotNull(notice(outcome, lim))
        )
    }

    /** At most one notice: the three outcomes cannot coincide. */
    private fun notice(outcome: MatchOutcome, limit: Int): String? = when {
        outcome.timedOut -> deadlineNotice(outcome.scanned, deadlineMs)
        outcome.truncated -> truncationNotice(scanCap)
        outcome.limitFilledWithMore -> textLimitNotice(limit)
        else -> null
    }

    private sealed interface TimeWindow {
        class Valid(val sinceMillis: Long, val untilMillis: Long) : TimeWindow
        class Invalid(val error: ToolResult) : TimeWindow
    }

    /**
     * #623: a present-but-unparseable bound, or `since` after `until`, is an
     * argument error, never a silently substituted window. An absent or blank
     * bound (some clients send empty strings) is unbounded on that side.
     */
    private fun resolveWindow(): TimeWindow {
        val sinceArg = since?.takeIf { it.isNotBlank() }
        val untilArg = until?.takeIf { it.isNotBlank() }
        val sinceMillis = if (sinceArg == null) {
            0L
        } else {
            parseIsoToMillis(sinceArg)
                ?: return TimeWindow.Invalid(invalidTimeBound("since", sinceArg))
        }
        val untilMillis = if (untilArg == null) {
            Long.MAX_VALUE
        } else {
            parseIsoToMillis(untilArg)
                ?: return TimeWindow.Invalid(invalidTimeBound("until", untilArg))
        }
        if (sinceMillis > untilMillis) {
            return TimeWindow.Invalid(
                notificationArgumentError(
                    "Invalid range: since ($sinceArg) is after until ($untilArg)."
                )
            )
        }
        return TimeWindow.Valid(sinceMillis, untilMillis)
    }

    private class DecryptedRecord(
        val record: NotificationRecord,
        val title: String?,
        val text: String?
    )

    private class MatchOutcome(
        val matches: List<DecryptedRecord>,
        val truncated: Boolean,
        val timedOut: Boolean = false,
        val scanned: Int = 0,
        val limitFilledWithMore: Boolean = false
    )

    private class CandidateFilter(
        val sinceMillis: Long,
        val untilMillis: Long,
        val packageFilter: String?
    )

    /**
     * Reads candidates newest first in keyset pages on (`postedAt`, `id`),
     * decrypting and matching each page before fetching the next, and stops
     * once [limit] matches are found or [scanCap] rows have been checked.
     * Runs on [Dispatchers.IO]: each decrypt is a keystore operation.
     *
     * Each request asks for one row more than the cap still allows (never more
     * than [pageSize]), so once the cap is reached an extra row, if returned,
     * shows that older candidates exist. That sets [MatchOutcome.truncated]
     * exactly as the single-load version did: fewer than [limit] matches and
     * more than [scanCap] candidates.
     *
     * The last row of every full page is that lookahead, not only at the cap
     * (#983): it is not checked in that page, and the next page starts from
     * it. So when [limit] fills, an unchecked row in hand means older
     * candidates exist, and none means none do. That sets
     * [MatchOutcome.limitFilledWithMore]. It costs no extra decrypt, but each
     * full page re-reads that one ciphertext row, and some candidate counts
     * need one more query than before (with 500-row pages, 999 rows take three
     * queries instead of two). The worst case stays 11 queries at the default
     * cap, as before, because the cap already had its one-row probe.
     *
     * A [limit] of 0 fills before any row is checked, so it reads a single row
     * as that lookahead: the same notice as the no-query path, no decrypt.
     *
     * The clock is read before each row; once [deadlineMs] has passed with
     * more rows to check, the scan stops and reports [MatchOutcome.timedOut].
     */
    private suspend fun scanPages(
        filter: CandidateFilter,
        needle: String,
        limit: Int
    ): MatchOutcome = withContext(Dispatchers.IO) {
        val scan = Scan(limit, deadline = nowMs() + deadlineMs)
        var beforePostedAt = Long.MAX_VALUE
        var beforeId = Long.MAX_VALUE
        var exhausted = false
        var probe = limit == 0
        while (probe || (!scan.done && !exhausted)) {
            ensureActive()
            val request = if (probe) 1 else minOf(pageSize, scanCap - scan.scanned + 1)
            probe = false
            val page = dao.searchPage(
                sinceMillis = filter.sinceMillis,
                untilMillis = filter.untilMillis,
                packageFilter = filter.packageFilter,
                beforePostedAt = beforePostedAt,
                beforeId = beforeId,
                limit = request
            )
            exhausted = page.size < request
            val checkable = if (exhausted) page.size else page.size - 1
            val checked = scanPage(scan, page, checkable, needle)
            scan.unchecked = checked < page.size
            scan.moreBeyondCap = scan.scanned == scanCap && scan.unchecked
            page.getOrNull(checked - 1)?.let {
                beforePostedAt = it.postedAt
                beforeId = it.id
            }
        }
        val limitFilled = scan.matches.size >= limit
        MatchOutcome(
            scan.matches,
            truncated = scan.timedOut || (!limitFilled && scan.moreBeyondCap),
            timedOut = scan.timedOut,
            scanned = scan.scanned,
            limitFilledWithMore = limitFilled && scan.unchecked
        )
    }

    /** Progress of one text search across its pages. */
    private class Scan(val limit: Int, val deadline: Long) {
        val matches = mutableListOf<DecryptedRecord>()
        var scanned = 0
        var moreBeyondCap = false

        /** The last page read holds rows the scan did not check. */
        var unchecked = false
        var timedOut = false
        val done: Boolean get() = matches.size >= limit || moreBeyondCap || timedOut
    }

    /**
     * Decrypts and matches the first [checkable] rows of [page], stopping at
     * the limit, cap or deadline. Returns how many rows it checked.
     */
    private suspend fun scanPage(
        scan: Scan,
        page: List<NotificationRecord>,
        checkable: Int,
        needle: String
    ): Int {
        var checked = 0
        while (scan.matches.size < scan.limit && scan.scanned < scanCap && checked < checkable) {
            currentCoroutineContext().ensureActive()
            if (nowMs() >= scan.deadline) {
                scan.timedOut = true
                break
            }
            scan.scanned++
            val decrypted = decryptOrNull(page[checked++])
            if (decrypted != null && decrypted.contains(needle)) scan.matches += decrypted
        }
        return checked
    }

    /**
     * Null when a stored field fails to decrypt, or when there is no
     * encryptor: such a row cannot be matched safely.
     */
    private fun decryptOrNull(record: NotificationRecord): DecryptedRecord? {
        val encryptor = fieldEncryptor ?: return null
        val title = record.title?.let { encryptor.decrypt(it) ?: return null }
        val text = record.text?.let { encryptor.decrypt(it) ?: return null }
        return DecryptedRecord(record, title, text)
    }

    private fun DecryptedRecord.contains(needle: String): Boolean =
        title?.lowercase(Locale.ROOT)?.contains(needle) == true ||
            text?.lowercase(Locale.ROOT)?.contains(needle) == true

    private fun decryptedToJson(match: DecryptedRecord) =
        recordJson(match.record, match.title, match.text)

    companion object {
        /** Most candidate rows a text query decrypts before giving up (#753). */
        const val DEFAULT_SCAN_CAP = 5000

        /** Candidate rows read per keyset page during a text search (#897). */
        const val DEFAULT_PAGE_SIZE = 500

        /**
         * How long a text search may scan before returning what it has
         * (#844): under the 30 s hard cap, leaving room for the response.
         */
        const val DEFAULT_SEARCH_DEADLINE_MS = 20_000L

        private const val NANOS_PER_MILLI = 1_000_000L
        private const val MS_PER_SECOND = 1_000L

        private fun deadlineNotice(scanned: Int, deadlineMs: Long): String = buildJsonObject {
            put("truncated", JsonPrimitive(true))
            put("scanned", JsonPrimitive(scanned))
            put(
                "note",
                JsonPrimitive(
                    "Text search stopped after ${deadlineMs / MS_PER_SECOND} seconds, having " +
                        "checked the $scanned most recent notifications matching the other " +
                        "filters. Older matches may exist; narrow with since, until or " +
                        "package to search further back."
                )
            )
        }.toString()

        private fun limitNotice(limit: Int): String = buildJsonObject {
            put("truncated", JsonPrimitive(true))
            put("limit", JsonPrimitive(limit))
            put(
                "note",
                JsonPrimitive(
                    "Only the $limit most recent notifications matching the filters " +
                        "were returned; older ones exist. Raise limit, or narrow with " +
                        "since, until or package."
                )
            )
        }.toString()

        private fun textLimitNotice(limit: Int): String = buildJsonObject {
            put("truncated", JsonPrimitive(true))
            put("limit", JsonPrimitive(limit))
            put(
                "note",
                JsonPrimitive(
                    "Text search stopped at limit ($limit matches); older notifications " +
                        "were not checked, so more matches may exist. Narrow the query, " +
                        "or raise limit."
                )
            )
        }.toString()

        private fun truncationNotice(scanCap: Int): String = buildJsonObject {
            put("truncated", JsonPrimitive(true))
            put("scanned", JsonPrimitive(scanCap))
            put(
                "note",
                JsonPrimitive(
                    "Text search checked only the $scanCap most recent notifications " +
                        "matching the other filters. Older matches may exist; narrow " +
                        "with since, until or package to search further back."
                )
            )
        }.toString()
    }
}

internal class GetNotificationStatsTool(private val dao: NotificationDao) : McpTool() {
    override val name = "get_notification_stats"
    override val description = "Notification counts, top apps, and busiest hour for a period."

    val period by stringParam(
        "period",
        PeriodParser.PERIOD_DESCRIPTION + " (default today)"
    ).optional()

    override suspend fun execute(): ToolResult {
        val periodStr = period ?: "today"
        // #623: an unknown period is rejected, as the usage and health
        // providers do, rather than answered with today's counts.
        val range = PeriodParser.parse(periodStr)
            ?: return notificationArgumentError(
                "Invalid period: $periodStr. Must be today, week, or month."
            )
        val sinceMillis = range.startMillis
        val untilMillis = range.endMillis

        val total = dao.countInRange(sinceMillis, untilMillis)
        val byApp = dao.countByPackage(sinceMillis, untilMillis)

        val mostFrequent = byApp.firstOrNull()?.packageName ?: "none"

        val result = buildJsonObject {
            put("total", JsonPrimitive(total))
            put(
                "by_app",
                buildJsonArray {
                    for (pc in byApp) {
                        add(
                            buildJsonObject {
                                put("package", JsonPrimitive(pc.packageName))
                                put("count", JsonPrimitive(pc.count))
                            }
                        )
                    }
                }
            )
            put("most_frequent_app", JsonPrimitive(mostFrequent))
            put("period", JsonPrimitive(periodStr))
        }
        return ToolResult.Success(result.toString())
    }
}

// ---------- formatting helpers ----------

private fun sbnToJson(sbn: StatusBarNotification) = buildJsonObject {
    put("key", JsonPrimitive(sbn.key))
    put("package", JsonPrimitive(sbn.packageName))
    val extras = sbn.notification.extras
    put("title", JsonPrimitive(extras.getCharSequence("android.title")?.toString() ?: ""))
    put("text", JsonPrimitive(extras.getCharSequence("android.text")?.toString() ?: ""))
    put("time", JsonPrimitive(sbn.postTime))
    put("ongoing", JsonPrimitive(sbn.isOngoing))
    put("category", JsonPrimitive(sbn.notification.category ?: ""))

    val actions = sbn.notification.actions
    put(
        "actions",
        buildJsonArray {
            if (actions != null) {
                for ((index, action) in actions.withIndex()) {
                    add(
                        buildJsonObject {
                            put("label", JsonPrimitive(action.title?.toString() ?: ""))
                            put("id", JsonPrimitive(index))
                        }
                    )
                }
            }
        }
    )
}

// #383: NEVER fall back to record.title / record.text — those columns
// hold ciphertext at rest. Returning ciphertext over MCP would leak
// base64 blobs into the AI response and burn tokens for nothing.
private fun recordToJson(record: NotificationRecord, fieldEncryptor: FieldEncryptor?) = recordJson(
    record,
    title = fieldEncryptor?.decrypt(record.title),
    text = fieldEncryptor?.decrypt(record.text)
)

/** [title] and [text] are already-decrypted plaintext, or null. */
private fun recordJson(record: NotificationRecord, title: String?, text: String?) =
    buildJsonObject {
        put("id", JsonPrimitive(record.id))
        put("package", JsonPrimitive(record.packageName))
        put("title", JsonPrimitive(title ?: ""))
        put("text", JsonPrimitive(text ?: ""))
        put("time", JsonPrimitive(record.postedAt))
        put("removed_at", JsonPrimitive(record.removedAt ?: 0L))
        put("category", JsonPrimitive(record.category ?: ""))
        put("ongoing", JsonPrimitive(record.ongoing))
        put("actions_taken", JsonPrimitive(record.actionsTaken ?: "[]"))
    }

/**
 * Accepted `since` / `until` formats: an ISO 8601 instant, or an ISO date,
 * which means the start of that day in local time (so a date-only `until`
 * includes local midnight and nothing later that day).
 */
private const val TIME_BOUND_DESCRIPTION =
    "ISO 8601 instant (2026-08-01T09:00:00Z) or date (2026-08-01 = local midnight)"

/** Epoch millis for [iso], or null when it is neither an ISO instant nor an ISO date. */
private fun parseIsoToMillis(iso: String): Long? = try {
    Instant.parse(iso).toEpochMilli()
} catch (_: DateTimeParseException) {
    try {
        LocalDate.parse(iso)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }
}

private fun invalidTimeBound(argument: String, value: String): ToolResult =
    notificationArgumentError(
        "Invalid $argument: $value. Expected an ISO 8601 instant " +
            "(e.g. 2026-08-01T09:00:00Z) or date (e.g. 2026-08-01)."
    )

private fun notificationArgumentError(message: String): ToolResult = ToolResult.Error(
    NotificationJson.encodeToString(NotificationStatusMessage(success = false, message = message))
)
