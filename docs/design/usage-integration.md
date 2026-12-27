# Usage Integration

## Overview
Exposes device usage statistics to AI clients via MCP. Answers questions like "how much time did I spend on Twitter today?" or "what are my most-used apps this week?"

## Android Requirements
- `PACKAGE_USAGE_STATS` permission — requires explicit user grant in Settings > Apps > Special access > Usage access
- API: `UsageStatsManager`
- Available since API 21 (Lollipop)

## MCP Tools

All four tools take period names, not datetimes. Valid periods (local time zone):
- `today`: start of today → now
- `yesterday`: start of yesterday → start of today (the prior calendar day)
- `week`: start of today minus 7 days → now
- `month`: start of today minus 30 days → now

Every period except `yesterday` ends at the current time, so `week` and `month` include today.

All minute values are whole minutes, truncated from milliseconds.

Errors come back as an MCP error result with body `{success: false, error}`:
- A missing required param gives `"Missing required parameter '<name>'"`.
- A param of the wrong JSON type gives `"Parameter '<name>' must be ..."`.
- An unrecognised period gives `"Invalid <param>: <value>. Use: today, yesterday, week, month"` (`get_usage_events` instead gives `"Invalid since period: <value>"` or `"Invalid until period: <value>"`).

### `get_usage_summary`
Overall usage summary for a time period.
- **Params**: `period` (required), `limit` (max apps to return, default 10)
- **Returns**: `{period, total_minutes, apps: [{package, name, foreground_minutes}]}`
- `period` echoes the input string
- `total_minutes` is the period's screen time across **all** apps with usage; it does not depend on `limit`
- `apps` is the top `limit` apps, sorted by foreground time descending

### `get_app_usage`
Per-day usage for one app.
- **Params**: `package_name` (required), `period` (required)
- **Returns**: `{package, name, period, total_minutes, daily: [{date, foreground_minutes}]}`
- `name` is the app label from `PackageManager`; if the package isn't installed, it's the package name
- `date` is `YYYY-MM-DD` in local time, taken from the start of each daily stats bucket. Days with no foreground time are left out. The order is not guaranteed.
- An unknown or unused package is not an error: it returns `total_minutes: 0` and an empty `daily`

### `get_usage_events`
Raw usage events for detailed analysis.
- **Params**: `since` (required, a period name), `until` (required, a period name), `package` (optional exact-match filter), `include_system` (default false), `limit` (default 50)
- The queried range runs from the start of `since` to the end of `until`
- **Returns**: `{events: [{package, name, type, timestamp}]}`
- `type` is a snake_case name for the `UsageEvents.Event` type, such as `activity_resumed`, `activity_paused`, `user_interaction`, `screen_interactive` or `keyguard_shown`. An unmapped type becomes `unknown(<int>)`.
- `timestamp` is an ISO-8601 datetime with the device's local offset
- Events come back oldest first, and collection stops after `limit` matching events. A large range therefore returns its earliest events.
- Unless `include_system` is true, events from `com.rousecontext*`, `com.google.android.as*` and `com.google.android.ext.services*` are dropped. This filter applies only to this tool.

### `compare_usage`
Compare screen time between two periods; biggest deltas first.
- **Params**: `period1` (required), `period2` (required), `limit` (max apps, default 10)
- **Returns**: `{period1, period2, total1_minutes, total2_minutes, apps: [{package, name, period1_minutes, period2_minutes, change}]}`
- `period1` and `period2` echo the inputs
- `total1_minutes` and `total2_minutes` cover all apps; they do not depend on `limit`
- `apps` is one list of up to `limit` apps with usage in either period, sorted by the absolute change descending
- `change` is a string, `period2` minus `period1`, formatted as `"+N min"` or `"-N min"`. Zero shows as `"+0 min"`.
- The periods are the fixed ones above, so there is no "this week vs last week" comparison (`this_week` and `last_week` are rejected as invalid)

## Setup Flow
1. Integration picker entry: "Usage Stats — Let AI see your app usage patterns and screen time"
2. Tap → Usage setup screen; its grant button opens the system Usage Access settings page (`Settings.ACTION_USAGE_ACCESS_SETTINGS`)
3. On return (`ON_RESUME`), the screen re-checks the `GET_USAGE_STATS` app-op, falling back to the `PACKAGE_USAGE_STATS` grant
4. Enable is allowed only once access is granted; no additional configuration needed

## Architecture
- Lives in the `:integrations` module (`com.rousecontext.integrations.usage`); there is no separate `:usage` module
- `UsageMcpProvider` implements `McpServerProvider`; `UsageIntegration` in `:app` wires it in under the `/usage` path
- Wraps `UsageStatsManager` queries
- Resolves package names to human-readable app names via `PackageManager`
- All queries are read-only — no state modification

## Notes
- `UsageStatsManager.queryUsageStats()` returns per-app aggregated stats
- `UsageStatsManager.queryEvents()` returns individual foreground/background events
- Data is available for the last few days to weeks depending on device and Android version
- Some OEMs restrict usage stats availability
