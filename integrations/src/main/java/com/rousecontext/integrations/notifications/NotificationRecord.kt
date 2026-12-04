package com.rousecontext.integrations.notifications

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity representing a captured device notification.
 *
 * One row per *posting* of a notification identity: Android re-posts the same
 * `sbn.key` for every update, and those updates rewrite this row in place
 * (#830). A notification that is removed and later posted again under the same
 * key gets a new row.
 *
 * [notificationKey] is the [NotificationKeyHasher] HMAC of
 * `StatusBarNotification.key`, never the key itself: the key embeds the
 * app-chosen tag, which can carry personal data, and this column is stored in
 * the clear so it can be matched without decrypting anything. It is null for
 * rows captured before schema version 2 until the capture service adopts them.
 */
@Entity(
    tableName = "notification_records",
    indices = [Index(value = ["notificationKey"])]
)
data class NotificationRecord(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val packageName: String,
    val title: String?,
    val text: String?,
    val postedAt: Long,
    val removedAt: Long? = null,
    val category: String?,
    val ongoing: Boolean,
    val actionsTaken: String? = null,
    val notificationKey: String? = null
)
