package com.rousecontext.notifications.audit

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.rousecontext.mcp.core.CapHit

/**
 * Room entity representing a single MCP tool call audit record.
 *
 * @property clientLabel Human-readable label for the AI client that invoked
 *   the tool, captured once per MCP session from the OAuth Bearer token
 *   (issue #344). Nullable so rows created before the v3 -> v4 migration
 *   survive unchanged.
 * @property capHit the [CapHit] name when the call hit a hard cap and the AI
 *   client got a tool error instead (#844); null otherwise and for rows from
 *   before the v4 -> v5 migration.
 */
@Entity(tableName = "audit_entries")
data class AuditEntry(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val toolName: String,
    val provider: String,
    val timestampMillis: Long,
    val durationMillis: Long,
    val success: Boolean,
    val errorMessage: String? = null,
    val argumentsJson: String? = null,
    val resultJson: String? = null,
    val clientLabel: String? = null,
    val capHit: String? = null
)

/** [AuditEntry.capHit] as a [CapHit]; null when unset or unrecognised. */
val AuditEntry.capHitOrNull: CapHit?
    get() = capHit?.let { name -> CapHit.entries.firstOrNull { it.name == name } }
