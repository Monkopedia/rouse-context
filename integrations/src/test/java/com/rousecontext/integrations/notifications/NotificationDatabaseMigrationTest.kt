package com.rousecontext.integrations.notifications

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #830: version 1 → 2 adds the `notificationKey` identity column. Builds a
 * database exactly as Room created it at version 1 (DDL and identity hash
 * copied from the version-1 generated `NotificationDatabase_Impl`), fills it,
 * then opens it through the production [NotificationDatabase.create] path.
 *
 * Pre-existing rows are kept as they are, duplicates included: their identity
 * was never recorded, and recovering it would mean decrypting title/text.
 *
 * Title/text hold real AES-GCM ciphertext in `FieldEncryptor`'s `iv:ciphertext`
 * base64url shape (with a software key standing in for the keystore one), and
 * are decrypted after the upgrade to show the bytes survived untouched.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationDatabaseMigrationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(NotificationDatabase.DB_NAME)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(NotificationDatabase.DB_NAME)
    }

    private fun createVersion1Database() {
        val file = context.getDatabasePath(NotificationDatabase.DB_NAME)
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL(V1_CREATE_TABLE)
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS room_master_table " +
                "(id INTEGER PRIMARY KEY,identity_hash TEXT)"
        )
        db.execSQL(
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) " +
                "VALUES(42, '$V1_IDENTITY_HASH')"
        )
        // Two duplicate rows of one updated notification (the #830 shape), the
        // later one removed, plus an unrelated row with actions recorded.
        db.insert("notification_records", null, v1Row("com.maps", "In 500 m", 1_000L, null, null))
        db.insert(
            "notification_records",
            null,
            v1Row("com.maps", "In 200 m", 2_000L, 2_500L, null)
        )
        db.insert(
            "notification_records",
            null,
            v1Row("com.chat", "See you at 6", 3_000L, null, """["reply"]""")
        )
        db.version = 1
        db.close()
    }

    private fun v1Row(
        pkg: String,
        text: String,
        postedAt: Long,
        removedAt: Long?,
        actionsTaken: String?
    ) = ContentValues().apply {
        put("packageName", pkg)
        put("title", encrypt("Title"))
        put("text", encrypt(text))
        put("postedAt", postedAt)
        if (removedAt != null) put("removedAt", removedAt)
        put("category", "msg")
        put("ongoing", 1)
        if (actionsTaken != null) put("actionsTaken", actionsTaken)
    }

    @Test
    fun `migration 1 to 2 preserves every existing row unchanged`() = runBlocking {
        createVersion1Database()

        val database = NotificationDatabase.create(context)
        try {
            val rows = database.notificationDao().search() // newest first
            assertEquals(3, rows.size)

            val chat = rows[0]
            assertEquals("com.chat", chat.packageName)
            assertEquals("See you at 6", decrypt(chat.text))
            assertEquals(3_000L, chat.postedAt)
            assertEquals("""["reply"]""", chat.actionsTaken)
            assertNull(chat.removedAt)

            val mapsLater = rows[1]
            assertEquals("In 200 m", decrypt(mapsLater.text))
            assertEquals(2_500L, mapsLater.removedAt)

            val mapsEarlier = rows[2]
            assertEquals("In 500 m", decrypt(mapsEarlier.text))
            assertEquals("Title", decrypt(mapsEarlier.title))
            assertEquals("msg", mapsEarlier.category)
            assertEquals(true, mapsEarlier.ongoing)
            assertNull(mapsEarlier.removedAt)

            rows.forEach { assertNull(it.notificationKey) }
        } finally {
            database.close()
        }
    }

    @Test
    fun `migrated database accepts keyed rows and finds them by key`() = runBlocking {
        createVersion1Database()

        val database = NotificationDatabase.create(context)
        try {
            val dao = database.notificationDao()
            dao.insert(
                NotificationRecord(
                    packageName = "com.maps",
                    title = null,
                    text = null,
                    postedAt = 4_000L,
                    category = null,
                    ongoing = false,
                    notificationKey = "digest"
                )
            )
            assertEquals(4_000L, dao.findOpenByKey("digest")?.postedAt)
            assertEquals(4, dao.countInRange(0L, Long.MAX_VALUE))
        } finally {
            database.close()
        }
    }

    /** Same algorithm and encoding as FieldEncryptor, with a software key. */
    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, fieldKey)
        val enc = Base64.getUrlEncoder().withoutPadding()
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return "${enc.encodeToString(cipher.iv)}:${enc.encodeToString(ct)}"
    }

    private fun decrypt(stored: String?): String {
        val (iv, ct) = requireNotNull(stored).split(":", limit = 2)
        val dec = Base64.getUrlDecoder()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, fieldKey, GCMParameterSpec(GCM_TAG_BITS, dec.decode(iv)))
        return String(cipher.doFinal(dec.decode(ct)), Charsets.UTF_8)
    }

    private val fieldKey = SecretKeySpec(ByteArray(32) { (it * 7).toByte() }, "AES")

    private companion object {
        const val GCM_TAG_BITS = 128
        const val V1_CREATE_TABLE =
            "CREATE TABLE IF NOT EXISTS `notification_records` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`packageName` TEXT NOT NULL, `title` TEXT, `text` TEXT, " +
                "`postedAt` INTEGER NOT NULL, `removedAt` INTEGER, `category` TEXT, " +
                "`ongoing` INTEGER NOT NULL, `actionsTaken` TEXT)"
        const val V1_IDENTITY_HASH = "8714fce89ecec1823670968f8f5d95db"
    }
}
