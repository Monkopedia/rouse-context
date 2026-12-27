# Notifications Integration

## Overview
Surfaces device notifications to AI clients via MCP. Two modes:
- **Active**: Current notifications on the device (with actions)
- **History**: Room-backed searchable log with configurable retention

## Android Requirements
- `NotificationListenerService` — requires explicit user grant in Settings > Apps > Special access > Notification access
- OEMs aggressively kill this service; need to detect and re-prompt
- Must filter out our own audit/tunnel notifications to avoid recursion

## MCP Tools

### `list_active_notifications`
Returns currently posted notifications.
- **Params**: `filter` (optional, app package pattern)
- **Returns**: Array of `{id, package, title, text, time, actions: [{label, id}], ongoing, category}`
- Includes Rouse Context's own notifications (`com.rousecontext.*`) as context; actions and dismissal on them are refused (see below). Owner decision 2026-04-10 (41840a4f), reaffirmed 2026-11-30 (#783).

### `perform_notification_action`
Executes an action on an active notification.
- **Params**: `notification_id`, `action_id`
- **Returns**: `{success, message}`
- Must NOT allow actions on our own audit notifications

### `dismiss_notification`
Dismisses a notification.
- **Params**: `notification_id`
- **Returns**: `{success}`

### `search_notification_history`
Queries Room-backed notification history.
- **Params**: `query` (text search), `package` (filter), `since`, `until` (each an ISO 8601 instant such as `2026-08-01T09:00:00Z`, or a date-only `2026-08-01` meaning local midnight, so a date-only `until` includes midnight only and nothing later that day; `until` is inclusive; an empty or blank value means no bound; an unparseable value, or `since` after `until`, is a tool error), `limit` (default 50)
- **Returns**: Array of `{id, package, title, text, time, actions_taken: [{label, time}]}`, newest first, as the first content block. When the result was cut short, a second text content block holds a JSON object with `"truncated": true` and a `note`; the array itself is unchanged, so a caller that reads only the first block still parses it:
  - Without `query`: `{truncated, limit, note}` when more than `limit` notifications match the other filters (the tool reads `limit + 1` rows to tell). Exactly `limit` matches, or fewer, gives no second block.
  - With `query`: `{truncated, scanned, note}` when the text scan stopped at its candidate cap (5,000) or its 20 s deadline before filling `limit`.
  - With `query`, when the scan filled `limit` and candidates it never checked remain: `{truncated, limit, note}`, saying more matches *may* exist (#983). The scan still stops at the `limit`th match, so this is a hedge: the unchecked candidates may hold no further match. The tool knows exactly whether unchecked candidates remain because the last row of each full page is a lookahead that the next page starts from. This costs no extra decrypt, but each full page re-reads that one ciphertext row, and some candidate counts need one more query (with 500-row pages, 999 candidates take three queries instead of two). The worst case is 11 queries at the 5,000 cap, the same as before. A `limit` of 0 reads one row as the lookahead, so it gets the notice whenever any candidate exists, matching the no-query path. If `limit` fills on the last candidate, there is no second block. If `limit` fills on the last row inside the cap and rows lie beyond it, this notice is the one sent, not the cap notice. A response never carries more than one notice. This hedged notice has the same keys as the no-query `{truncated, limit, note}`, which is definite (the extra row was read). Only the `note` says which one it is.

### `get_notification_stats`
Summary of notification patterns.
- **Params**: `period` ("today", "week" or "month", default "today"; any other value is a tool error)
- **Returns**: `{total, by_app: [{package, count}], busiest_hour, most_frequent_app}`

## Data Model (Room)

```
@Entity
data class NotificationRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val packageName: String,
    val title: String?,
    val text: String?,
    val postedAt: Long,       // epoch millis
    val removedAt: Long?,     // when dismissed/cleared
    val category: String?,
    val ongoing: Boolean,
    val actionsTaken: String? // JSON array of {label, time}
)
```

## Setup Flow
1. Integration card shows "Requires Notification Access"
2. Tap → opens system Settings notification access page
3. On return, verify permission granted
4. Configure retention period (1 day, 1 week, 1 month, 3 months, forever)
5. Background: `NotificationListenerService` starts capturing

## Architecture
- `notifications/` module gets the `NotificationListenerService` and Room DAO
- `NotificationMcpProvider` implements `McpServerProvider` in a new `:notification-mcp` or within `:notifications`
- Service writes to Room on every `onNotificationPosted` / `onNotificationRemoved`
- Periodic cleanup job deletes records older than retention period
