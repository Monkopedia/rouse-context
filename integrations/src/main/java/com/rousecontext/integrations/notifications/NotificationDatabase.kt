package com.rousecontext.integrations.notifications

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room database for captured device notification history.
 *
 * Separate from [com.rousecontext.notifications.audit.AuditDatabase] to keep
 * audit log schema independent of notification capture concerns.
 */
@Database(entities = [NotificationRecord::class], version = 2, exportSchema = true)
abstract class NotificationDatabase : RoomDatabase() {

    abstract fun notificationDao(): NotificationDao

    companion object {
        internal const val DB_NAME = "rouse_notifications.db"

        /**
         * #830: adds the nullable `notificationKey` identity column and its index.
         *
         * Existing rows are kept exactly as they are, duplicates included, with
         * a null key. Collapsing them is not safe: version 1 never recorded the
         * notification's identity, and the only way to guess which rows were
         * updates of one notification would be to decrypt and compare
         * title/text. New captures dedupe from here on. A pre-migration row
         * still showing is adopted (given its key) when the same notification
         * is next posted or re-seeded with the same package and postedAt, and
         * removal falls back to that match for a row not yet adopted.
         */
        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `notification_records` ADD COLUMN `notificationKey` TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_notification_records_notificationKey` " +
                        "ON `notification_records` (`notificationKey`)"
                )
            }
        }

        fun create(context: Context): NotificationDatabase = Room.databaseBuilder(
            context.applicationContext,
            NotificationDatabase::class.java,
            DB_NAME
        ).addMigrations(MIGRATION_1_2).build()

        /**
         * Create an in-memory database for testing.
         */
        fun createInMemory(context: Context): NotificationDatabase = Room.inMemoryDatabaseBuilder(
            context.applicationContext,
            NotificationDatabase::class.java
        ).allowMainThreadQueries().build()
    }
}
