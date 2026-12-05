package com.rousecontext.integrations.notifications

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

/**
 * Data access object for captured notification records.
 */
@Dao
interface NotificationDao {

    @Insert
    suspend fun insert(record: NotificationRecord): Long

    @Query("UPDATE notification_records SET removedAt = :removedAt WHERE id = :id")
    suspend fun markRemoved(id: Long, removedAt: Long)

    /**
     * Newest-first rows in the time range, optionally for one package.
     *
     * There is no text predicate: `title` and `text` hold randomized
     * ciphertext, so SQL cannot match them (#753). Text search decrypts the
     * returned rows in memory instead.
     */
    @Query(
        "SELECT * FROM notification_records " +
            "WHERE postedAt >= :sinceMillis AND postedAt <= :untilMillis " +
            "AND (:packageFilter IS NULL OR packageName = :packageFilter) " +
            "ORDER BY postedAt DESC " +
            "LIMIT :limit"
    )
    suspend fun search(
        sinceMillis: Long = 0,
        untilMillis: Long = Long.MAX_VALUE,
        packageFilter: String? = null,
        limit: Int = 50
    ): List<NotificationRecord>

    /**
     * One keyset page of [search]'s rows, newest first on (`postedAt`, `id`),
     * strictly after the cursor ([beforePostedAt], [beforeId]). Pass
     * `Long.MAX_VALUE` for both to start. The `id` tie-break keeps rows that
     * share a `postedAt` from being skipped or repeated across pages (#897).
     */
    @Suppress("LongParameterList")
    @Query(
        "SELECT * FROM notification_records " +
            "WHERE postedAt >= :sinceMillis AND postedAt <= :untilMillis " +
            "AND (:packageFilter IS NULL OR packageName = :packageFilter) " +
            "AND (postedAt < :beforePostedAt " +
            "OR (postedAt = :beforePostedAt AND id < :beforeId)) " +
            "ORDER BY postedAt DESC, id DESC " +
            "LIMIT :limit"
    )
    suspend fun searchPage(
        sinceMillis: Long,
        untilMillis: Long,
        packageFilter: String?,
        beforePostedAt: Long,
        beforeId: Long,
        limit: Int
    ): List<NotificationRecord>

    @Query(
        "SELECT packageName, COUNT(*) as count FROM notification_records " +
            "WHERE postedAt >= :sinceMillis AND postedAt <= :untilMillis " +
            "GROUP BY packageName ORDER BY count DESC"
    )
    suspend fun countByPackage(sinceMillis: Long, untilMillis: Long): List<PackageCount>

    @Query(
        "SELECT COUNT(*) FROM notification_records " +
            "WHERE postedAt >= :sinceMillis AND postedAt <= :untilMillis"
    )
    suspend fun countInRange(sinceMillis: Long, untilMillis: Long): Int

    @Query("DELETE FROM notification_records WHERE postedAt < :cutoffMillis")
    suspend fun deleteOlderThan(cutoffMillis: Long): Int

    /** Find a record by its posted timestamp and package name. */
    @Query(
        "SELECT * FROM notification_records " +
            "WHERE packageName = :packageName AND postedAt = :postedAt " +
            "LIMIT 1"
    )
    suspend fun findByPackageAndTime(packageName: String, postedAt: Long): NotificationRecord?

    /**
     * The still-showing row for a notification identity (#830), if any. Rows
     * already marked removed are skipped, so a re-post after dismissal starts
     * a new row instead of reviving the old one.
     */
    @Query(
        "SELECT * FROM notification_records " +
            "WHERE notificationKey = :notificationKey AND removedAt IS NULL " +
            "ORDER BY id DESC LIMIT 1"
    )
    suspend fun findOpenByKey(notificationKey: String): NotificationRecord?

    /**
     * The still-open row captured before schema version 2 (no
     * [NotificationRecord.notificationKey]) for this package and post time.
     * The capture service adopts it on the next post of the same notification,
     * and falls back to it on removal.
     */
    @Query(
        "SELECT * FROM notification_records " +
            "WHERE notificationKey IS NULL AND removedAt IS NULL " +
            "AND packageName = :packageName AND postedAt = :postedAt " +
            "ORDER BY id DESC LIMIT 1"
    )
    suspend fun findOpenLegacy(packageName: String, postedAt: Long): NotificationRecord?

    /**
     * Applies an update of a still-showing notification to its row, setting its
     * identity (which adopts a pre-version-2 row). Leaves
     * [NotificationRecord.actionsTaken] and [NotificationRecord.removedAt]
     * alone, so an update never discards an action recorded on that row.
     */
    @Suppress("LongParameterList")
    @Query(
        "UPDATE notification_records SET title = :title, text = :text, " +
            "postedAt = :postedAt, category = :category, ongoing = :ongoing, " +
            "notificationKey = :notificationKey WHERE id = :id"
    )
    suspend fun updateContent(
        id: Long,
        title: String?,
        text: String?,
        postedAt: Long,
        category: String?,
        ongoing: Boolean,
        notificationKey: String
    )

    @Query(
        "UPDATE notification_records SET actionsTaken = :actionsTaken WHERE id = :id"
    )
    suspend fun updateActionsTaken(id: Long, actionsTaken: String)
}

/**
 * Projection for package-level notification counts.
 */
data class PackageCount(val packageName: String, val count: Int)
