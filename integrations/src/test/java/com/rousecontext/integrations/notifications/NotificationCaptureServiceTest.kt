package com.rousecontext.integrations.notifications

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.notifications.FieldEncryptor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.security.MessageDigest
import java.security.ProviderException
import javax.crypto.IllegalBlockSizeException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * Drives [NotificationCaptureService] through its public callbacks via a
 * Robolectric [ServiceController], verifying:
 *  - onNotificationPosted persists a [NotificationRecord]
 *  - onNotificationRemoved marks the existing record removed
 *  - Own-package notifications are skipped by all three paths
 *  - isOwnPackage helper logic
 *  - instance reference management (set on listener connect, cleared on destroy/disconnect)
 *  - onDestroy cancels the service scope
 *
 * `seedActiveNotifications` + `activeNotifications` need the framework's
 * binder and are noted as device-only.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationCaptureServiceTest {

    private lateinit var context: Context
    private lateinit var database: NotificationDatabase
    private lateinit var realDao: NotificationDao
    private lateinit var dao: SignalingDao
    private lateinit var encryptor: FieldEncryptor
    private val hasher = NotificationKeyHasher { SecretKeySpec(TEST_HMAC_KEY, "HmacSHA256") }
    private lateinit var controller: ServiceController<NotificationCaptureService>
    private lateinit var service: NotificationCaptureService

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = NotificationDatabase.createInMemory(context)
        realDao = database.notificationDao()
        dao = SignalingDao(realDao)

        // Encryptor stubbed to a pass-through so we can assert on raw values
        encryptor = mockk(relaxed = true)
        every { encryptor.encrypt(any<String>()) } answers { firstArg() }
        every { encryptor.encrypt(null) } returns null
        every { encryptor.decrypt(any<String>()) } answers { firstArg() }

        runCatching { stopKoin() }
        startKoin {
            modules(
                module {
                    single<NotificationDao> { dao }
                    single<FieldEncryptor> { encryptor }
                    single<NotificationKeyHasher> { hasher }
                }
            )
        }

        controller = Robolectric.buildService(NotificationCaptureService::class.java)
        service = controller.create().get()
    }

    @After
    fun tearDown() {
        runCatching { controller.destroy() }
        database.close()
        stopKoin()
    }

    @Suppress("LongParameterList")
    private fun mockSbn(
        key: String = "k",
        pkg: String = "com.example.app",
        title: String? = "Title",
        text: String? = "Body",
        postTime: Long = 1_000L,
        ongoing: Boolean = false,
        category: String? = null
    ): StatusBarNotification {
        val sbn = mockk<StatusBarNotification>(relaxed = true)
        every { sbn.key } returns key
        every { sbn.packageName } returns pkg
        every { sbn.postTime } returns postTime
        every { sbn.isOngoing } returns ongoing

        val notification = Notification()
        notification.category = category
        val extras = Bundle()
        if (title != null) extras.putCharSequence("android.title", title)
        if (text != null) extras.putCharSequence("android.text", text)
        notification.extras = extras
        every { sbn.notification } returns notification
        return sbn
    }

    @Test
    fun `isOwnPackage matches rousecontext packages only`() {
        assertTrue(NotificationCaptureService.isOwnPackage("com.rousecontext"))
        assertTrue(NotificationCaptureService.isOwnPackage("com.rousecontext.app"))
        assertTrue(NotificationCaptureService.isOwnPackage("com.rousecontext.foo.bar"))

        assertFalse(NotificationCaptureService.isOwnPackage("com.rouse"))
        assertFalse(NotificationCaptureService.isOwnPackage("com.slack.android"))
        assertFalse(NotificationCaptureService.isOwnPackage(""))
    }

    @Test
    fun `onNotificationPosted persists record`() = runBlocking {
        val sbn = mockSbn(
            pkg = "com.slack.android",
            title = "Hello",
            text = "World",
            postTime = 12_345L,
            ongoing = true,
            category = "msg"
        )

        service.onNotificationPosted(sbn)
        // The service launches its DAO write on Dispatchers.IO. SignalingDao
        // completes the `inserts` deferred from inside the write, so assertion
        // failures surface immediately rather than as polling timeouts.
        dao.awaitInsert()

        val records = dao.search()
        assertEquals(1, records.size)
        val record = records[0]
        assertEquals("com.slack.android", record.packageName)
        assertEquals("Hello", record.title)
        assertEquals("World", record.text)
        assertEquals(12_345L, record.postedAt)
        assertTrue(record.ongoing)
        assertEquals("msg", record.category)
    }

    @Test
    fun `onNotificationPosted skips own package`() = runBlocking {
        val sbn = mockSbn(pkg = "com.rousecontext.audit")

        service.onNotificationPosted(sbn)
        // Happens-after, not a wait: `launch` registers its child job before
        // onNotificationPosted returns, so joining the service scope here runs
        // any coroutine the call started to completion. If the own-package
        // guard regressed, the insert has landed by the time this returns and
        // the assertion below fails — an unfinished write can no longer pass
        // as an empty table.
        service.joinCaptureWork()

        assertEquals(0, dao.countInRange(0L, Long.MAX_VALUE))
    }

    @Test
    fun `onNotificationRemoved marks existing record removed`() = runBlocking {
        val sbn = mockSbn(pkg = "com.slack.android", postTime = 1_000L)
        service.onNotificationPosted(sbn)
        dao.awaitInsert()
        val before = dao.search()
        assertNull(before[0].removedAt)

        service.onNotificationRemoved(sbn)
        dao.awaitMarkRemoved()

        val after = dao.search()
        assertNotNull(after[0].removedAt)
    }

    /**
     * #830: Android re-posts the same `sbn.key` for every update (progress bars,
     * media, navigation, chat threads), each with a fresh postTime. An update
     * must update the notification's row, not add another one.
     */
    @Test
    fun `update of the same key keeps one row with the latest content`() = runBlocking {
        service.onNotificationPosted(
            mockSbn(key = "nav", pkg = "com.maps", text = "In 500 m", postTime = 1_000L)
        )
        service.onNotificationPosted(
            mockSbn(key = "nav", pkg = "com.maps", text = "In 200 m", postTime = 2_000L)
        )
        service.onNotificationPosted(
            mockSbn(key = "nav", pkg = "com.maps", text = "Turn left", postTime = 3_000L)
        )
        service.joinCaptureWork()

        val records = dao.search()
        assertEquals(1, records.size)
        assertEquals("Turn left", records[0].text)
        assertEquals(3_000L, records[0].postedAt)
        assertNull(records[0].removedAt)
    }

    @Test
    fun `distinct keys from one package keep separate rows`() = runBlocking {
        service.onNotificationPosted(mockSbn(key = "a", pkg = "com.chat", postTime = 1_000L))
        service.onNotificationPosted(mockSbn(key = "b", pkg = "com.chat", postTime = 2_000L))
        service.joinCaptureWork()

        assertEquals(2, dao.countInRange(0L, Long.MAX_VALUE))
    }

    /**
     * #830: removal used to correlate on (package, postTime), so after updates
     * only the latest duplicate was marked. The one row must be marked.
     */
    @Test
    fun `remove after updates marks the single row removed`() = runBlocking {
        service.onNotificationPosted(mockSbn(key = "dl", text = "10%", postTime = 1_000L))
        service.onNotificationPosted(mockSbn(key = "dl", text = "90%", postTime = 2_000L))
        service.onNotificationRemoved(mockSbn(key = "dl", text = "90%", postTime = 2_000L))
        service.joinCaptureWork()

        val records = dao.search()
        assertEquals(1, records.size)
        assertNotNull(records[0].removedAt)
    }

    @Test
    fun `removal is matched by key even when postTime differs`() = runBlocking {
        service.onNotificationPosted(mockSbn(key = "k1", postTime = 1_000L))
        service.onNotificationRemoved(mockSbn(key = "k1", postTime = 9_999L))
        service.joinCaptureWork()

        assertNotNull(dao.search().single().removedAt)
    }

    @Test
    fun `repost after removal starts a new row and leaves the old one removed`() = runBlocking {
        service.onNotificationPosted(mockSbn(key = "chat", text = "first", postTime = 1_000L))
        service.onNotificationRemoved(mockSbn(key = "chat", postTime = 1_000L))
        service.onNotificationPosted(mockSbn(key = "chat", text = "second", postTime = 5_000L))
        service.joinCaptureWork()

        val records = dao.search() // newest first
        assertEquals(2, records.size)
        assertEquals("second", records[0].text)
        assertNull(records[0].removedAt)
        assertEquals("first", records[1].text)
        assertNotNull(records[1].removedAt)
    }

    /**
     * The identity column is stored in the clear. It must be the keyed HMAC,
     * not the raw key and not a bare hash, which a low-entropy tag (a phone
     * number) would let anyone reverse by brute force.
     */
    @Test
    fun `stored identity is the keyed HMAC of the key`() = runBlocking {
        val rawKey = "0|com.chat|7|+15551234567|10123"
        service.onNotificationPosted(mockSbn(key = rawKey, pkg = "com.chat"))
        service.joinCaptureWork()

        val stored = dao.search().single().notificationKey
        assertNotNull(stored)
        assertFalse(stored!!.contains("5551234567"))
        assertEquals(hasher.identityOf(rawKey), stored)
        val bareSha256 = MessageDigest.getInstance("SHA-256")
            .digest(rawKey.toByteArray()).joinToString("") { "%02x".format(it) }
        assertFalse(stored == bareSha256)
    }

    /**
     * Review of #871: after the 1 -> 2 upgrade every row has a null key. A
     * notification still showing is re-delivered with the same package and
     * postTime; it must adopt its legacy row, not add a second one, so the
     * later removal marks the only row.
     */
    @Test
    fun `post of a still-showing notification adopts its legacy row`() = runBlocking {
        insertLegacyRow(pkg = "com.legacy", postedAt = 4_000L)

        service.onNotificationPosted(
            mockSbn(key = "legacy", pkg = "com.legacy", text = "now", postTime = 4_000L)
        )
        service.onNotificationRemoved(
            mockSbn(key = "legacy", pkg = "com.legacy", postTime = 4_000L)
        )
        service.joinCaptureWork()

        val row = dao.search().single()
        assertEquals(hasher.identityOf("legacy"), row.notificationKey)
        assertEquals("now", row.text)
        assertNotNull(row.removedAt)
    }

    /** Same as above, through the reconnect seed that actually runs on upgrade. */
    @Test
    fun `seeding on reconnect adopts legacy rows instead of duplicating them`() = runBlocking {
        insertLegacyRow(pkg = "com.legacy", postedAt = 4_000L)
        shadowOf(service).addActiveNotification(
            mockSbn(key = "legacy", pkg = "com.legacy", postTime = 4_000L)
        )

        service.onListenerConnected()
        service.joinCaptureWork()
        assertEquals(1, dao.countInRange(0L, Long.MAX_VALUE))

        service.onNotificationRemoved(
            mockSbn(key = "legacy", pkg = "com.legacy", postTime = 4_000L)
        )
        service.joinCaptureWork()

        val row = dao.search().single()
        assertEquals(hasher.identityOf("legacy"), row.notificationKey)
        assertNotNull(row.removedAt)
        service.onListenerDisconnected()
    }

    @Test
    fun `seeding twice keeps one row per still-showing notification`() = runBlocking {
        shadowOf(service).addActiveNotification(mockSbn(key = "a", postTime = 1_000L))
        shadowOf(service).addActiveNotification(mockSbn(key = "b", postTime = 2_000L))

        service.onListenerConnected()
        service.joinCaptureWork()
        service.onListenerConnected()
        service.joinCaptureWork()

        assertEquals(2, dao.countInRange(0L, Long.MAX_VALUE))
        service.onListenerDisconnected()
    }

    /** A removed legacy row is history, never adopted by a later post. */
    @Test
    fun `removed legacy row is not adopted`() = runBlocking {
        insertLegacyRow(pkg = "com.legacy", postedAt = 4_000L, removedAt = 4_500L)

        service.onNotificationPosted(mockSbn(key = "legacy", pkg = "com.legacy", postTime = 4_000L))
        service.joinCaptureWork()

        assertEquals(2, dao.countInRange(0L, Long.MAX_VALUE))
    }

    /**
     * #847 containment covers the identity key too: a keystore failure drops
     * that notification, does not crash, and the key load is retried on the
     * next notification rather than cached as broken or regenerated.
     */
    @Test
    fun `identity keystore failure skips the notification and retries the key later`() =
        runBlocking<Unit> {
            var calls = 0
            val flaky = NotificationKeyHasher {
                calls++
                // Fails the first identityOf outright: its attempt and its retry.
                if (calls <= 2) throw ProviderException("keystore busy")
                SecretKeySpec(TEST_HMAC_KEY, "HmacSHA256")
            }
            stopKoin()
            startKoin {
                modules(
                    module {
                        single<NotificationDao> { dao }
                        single<FieldEncryptor> { encryptor }
                        single<NotificationKeyHasher> { flaky }
                    }
                )
            }
            val c = Robolectric.buildService(NotificationCaptureService::class.java)
            val s = c.create().get()

            s.onNotificationPosted(mockSbn(key = "x", postTime = 1L))
            s.onNotificationRemoved(mockSbn(key = "x", postTime = 1L))
            s.joinCaptureWork()
            assertEquals(0, dao.countInRange(0L, Long.MAX_VALUE))

            s.onNotificationPosted(mockSbn(key = "y", postTime = 2L))
            s.joinCaptureWork()
            assertEquals(1, dao.countInRange(0L, Long.MAX_VALUE))
            c.destroy()
        }

    private suspend fun insertLegacyRow(pkg: String, postedAt: Long, removedAt: Long? = null) {
        realDao.insert(
            NotificationRecord(
                packageName = pkg,
                title = "t",
                text = "x",
                postedAt = postedAt,
                removedAt = removedAt,
                category = null,
                ongoing = false,
                notificationKey = null
            )
        )
    }

    /** Rows captured before the migration have no key; removal still finds them. */
    @Test
    fun `removal falls back to package and time for pre-migration rows`() = runBlocking {
        realDao.insert(
            NotificationRecord(
                packageName = "com.legacy",
                title = "t",
                text = "x",
                postedAt = 4_000L,
                category = null,
                ongoing = false,
                notificationKey = null
            )
        )
        service.onNotificationRemoved(
            mockSbn(key = "legacy", pkg = "com.legacy", postTime = 4_000L)
        )
        service.joinCaptureWork()

        assertNotNull(dao.search().single().removedAt)
    }

    @Test
    fun `onNotificationRemoved ignores own package`() = runBlocking {
        val sbn = mockSbn(pkg = "com.rousecontext.foo", postTime = 1_000L)
        service.onNotificationRemoved(sbn)

        service.joinCaptureWork()
        // No dao interaction, nothing to assert beyond no crash + empty table.
        assertEquals(0, dao.countInRange(0L, Long.MAX_VALUE))
    }

    @Test
    fun `onNotificationRemoved no-op when no matching record`() = runBlocking {
        val sbn = mockSbn(pkg = "com.unknown.pkg", postTime = 99_999L)

        service.onNotificationRemoved(sbn)
        // This path *does* launch: the lookup runs and finds nothing. Joining
        // the scope waits for that coroutine to finish, so the empty table is
        // an outcome rather than a race the assertion won by being early.
        service.joinCaptureWork()

        // No prior insert -> nothing to mark; table stays empty.
        assertEquals(0, dao.countInRange(0L, Long.MAX_VALUE))
    }

    @Test
    fun `joinCaptureWork awaits a sibling registered after it inspected the scope`() {
        lateinit var lateController: ServiceController<NotificationCaptureService>
        runBlocking {
            val lateDao = LateSiblingDao(realDao)
            stopKoin()
            startKoin {
                modules(
                    module {
                        single<NotificationDao> { lateDao }
                        single<FieldEncryptor> { encryptor }
                        single<NotificationKeyHasher> { hasher }
                    }
                )
            }
            lateController = Robolectric.buildService(NotificationCaptureService::class.java)
            val lateService = lateController.create().get()
            lateDao.scope = lateService.serviceScope

            // The capture coroutine parks in the DAO until `spawnGate` opens, and
            // only then launches a *sibling* into the same scope.
            lateService.onNotificationPosted(mockSbn(pkg = "com.slack.android"))

            // Queued on runBlocking's event loop, so it cannot run until this
            // coroutine suspends — which first happens inside joinCaptureWork,
            // after it has looked at the scope's children. That ordering is what
            // makes the sibling late by construction rather than by luck.
            launch { lateDao.spawnGate.complete(Unit) }

            lateService.joinCaptureWork()

            // Positive outcome: only a join that kept draining can have waited for
            // the sibling's write. A snapshot-once join returns as soon as the
            // first coroutine ends, while the sibling is still in its delay.
            assertTrue(
                "joinCaptureWork returned before the late-registered sibling finished",
                lateDao.lateInsertDone.isCompleted
            )
            assertEquals(2, realDao.countInRange(0L, Long.MAX_VALUE))
        }
        lateController.destroy()
    }

    @Test
    fun `onListenerConnected sets instance and onListenerDisconnected clears it`() {
        // The Robolectric-created service hasn't been connected to the system.
        assertNull(NotificationCaptureService.instance)

        // The full NotificationListenerService lifecycle requires system binder;
        // invoke the overrides directly to exercise our override bodies.
        // onListenerConnected will invoke seedActiveNotifications which reads
        // `activeNotifications` — a system-binder call returning null here —
        // so the swallowed-exception path exercises the try/catch as well.
        service.onListenerConnected()
        assertSame(service, NotificationCaptureService.instance)

        service.onListenerDisconnected()
        assertNull(NotificationCaptureService.instance)
    }

    @Test
    fun `onListenerDisconnected does not clear instance for another service`() {
        service.onListenerConnected()
        assertSame(service, NotificationCaptureService.instance)

        // Create a second controller, simulating a secondary instance
        val otherController = Robolectric.buildService(NotificationCaptureService::class.java)
        val other = otherController.create().get()

        other.onListenerDisconnected()
        // Should NOT have cleared `instance` because the static ref points to the first.
        assertSame(service, NotificationCaptureService.instance)

        otherController.destroy()
    }

    @Test
    fun `onDestroy cancels service scope without crashing`() {
        // Verifies the destroy path is exercised. If coroutines were still running
        // they would need cancellation; this must not throw.
        controller.destroy()
        // Re-destroy via controller should be safe; service state cleaned up.
    }

    @Test
    fun `onNotificationPosted swallows dao exceptions`() {
        // Swap in a dao that throws. Use a child service wired manually with
        // Koin, so the failure path exercises the catch block.
        val failingDao = mockk<NotificationDao>()
        coEvery { failingDao.findOpenByKey(any()) } returns null
        coEvery { failingDao.findOpenLegacy(any(), any()) } returns null
        coEvery { failingDao.insert(any()) } throws RuntimeException("boom")

        stopKoin()
        startKoin {
            modules(
                module {
                    single<NotificationDao> { failingDao }
                    single<FieldEncryptor> { encryptor }
                    single<NotificationKeyHasher> { hasher }
                }
            )
        }

        val failController = Robolectric.buildService(NotificationCaptureService::class.java)
        val failService = failController.create().get()

        val sbn = mockSbn(pkg = "com.slack.android")
        // Must not throw.
        failService.onNotificationPosted(sbn)
        runBlocking { failService.joinCaptureWork() }
        coVerify { failingDao.insert(any()) }

        failController.destroy()
    }

    @Test
    fun `onNotificationRemoved swallows dao exceptions`() {
        val failingDao = mockk<NotificationDao>()
        coEvery { failingDao.findOpenByKey(any()) } throws RuntimeException("boom")

        stopKoin()
        startKoin {
            modules(
                module {
                    single<NotificationDao> { failingDao }
                    single<FieldEncryptor> { encryptor }
                    single<NotificationKeyHasher> { hasher }
                }
            )
        }

        val failController = Robolectric.buildService(NotificationCaptureService::class.java)
        val failService = failController.create().get()

        val sbn = mockSbn(pkg = "com.slack.android")
        failService.onNotificationRemoved(sbn)
        runBlocking { failService.joinCaptureWork() }
        coVerify { failingDao.findOpenByKey(any()) }

        failController.destroy()
    }

    /**
     * #840: an AndroidKeyStore `Cipher.doFinal` failure while encrypting one
     * notification crashed the whole app (OPPO, Android 11). The failing
     * notification must be dropped, and the listener must keep capturing.
     */
    @Test
    fun `onNotificationPosted survives encryptor failure and keeps capturing`() =
        runBlocking<Unit> {
            val enc = mockk<FieldEncryptor>()
            every { enc.encrypt("poison") } throws IllegalBlockSizeException()
            every { enc.encrypt(match<String> { it != "poison" }) } answers { firstArg() }
            every { enc.encrypt(null) } returns null

            stopKoin()
            startKoin {
                modules(
                    module {
                        single<NotificationDao> { dao }
                        single<FieldEncryptor> { enc }
                        single<NotificationKeyHasher> { hasher }
                    }
                )
            }
            val encController = Robolectric.buildService(NotificationCaptureService::class.java)
            val encService = encController.create().get()

            // Must not throw.
            encService.onNotificationPosted(
                mockSbn(pkg = "com.slack.android", title = "poison", postTime = 1L)
            )
            encService.joinCaptureWork()
            assertEquals(0, dao.countInRange(0L, Long.MAX_VALUE))

            encService.onNotificationPosted(
                mockSbn(pkg = "com.slack.android", title = "fine", text = "ok", postTime = 2L)
            )
            dao.awaitInsert()

            val records = dao.search()
            assertEquals(1, records.size)
            assertEquals("fine", records[0].title)
            assertEquals(2L, records[0].postedAt)

            encController.destroy()
        }

    /**
     * #844 / #847: when capture keeps failing because the encryption key is
     * unusable, the Notifications integration shows a health warning ("Can't
     * save notification history on this device"). It clears on the next
     * notification that is saved.
     */
    @Test
    fun `repeated encryption failures raise the capture health warning, a success clears it`() =
        runBlocking<Unit> {
            val enc = mockk<FieldEncryptor>()
            every { enc.encrypt("poison") } throws IllegalBlockSizeException()
            every { enc.encrypt(match<String> { it != "poison" }) } answers { firstArg() }
            every { enc.encrypt(null) } returns null
            val health = NotificationCaptureHealth()

            stopKoin()
            startKoin {
                modules(
                    module {
                        single<NotificationDao> { dao }
                        single<FieldEncryptor> { enc }
                        single<NotificationKeyHasher> { hasher }
                        single { health }
                    }
                )
            }
            val encController = Robolectric.buildService(NotificationCaptureService::class.java)
            val encService = encController.create().get()

            repeat(NotificationCaptureHealth.CONSECUTIVE_FAILURES_TO_WARN - 1) {
                encService.onNotificationPosted(mockSbn(key = "p$it", title = "poison"))
            }
            assertFalse(health.cantSaveHistory.value)
            encService.onNotificationPosted(mockSbn(key = "p-last", title = "poison"))
            assertTrue(health.cantSaveHistory.value)

            encService.onNotificationPosted(mockSbn(key = "ok", title = "fine"))
            assertFalse(health.cantSaveHistory.value)

            encService.joinCaptureWork()
            encController.destroy()
        }

    /** A FieldEncryptor whose construction itself fails must not crash capture either. */
    @Test
    fun `onNotificationPosted survives encryptor resolution failure`() = runBlocking<Unit> {
        stopKoin()
        startKoin {
            modules(
                module {
                    single<NotificationDao> { dao }
                    single<FieldEncryptor> { throw IllegalStateException("keystore unavailable") }
                    single<NotificationKeyHasher> { hasher }
                }
            )
        }
        val encController = Robolectric.buildService(NotificationCaptureService::class.java)
        val encService = encController.create().get()

        encService.onNotificationPosted(mockSbn(pkg = "com.slack.android"))
        encService.joinCaptureWork()
        assertEquals(0, dao.countInRange(0L, Long.MAX_VALUE))

        encController.destroy()
    }

    @Test
    fun `onNotificationPosted encrypts title and body via encryptor`() {
        val enc = mockk<FieldEncryptor>()
        every { enc.encrypt(any<String>()) } answers { "enc(${firstArg<String>()})" }
        every { enc.encrypt(null) } returns null

        stopKoin()
        startKoin {
            modules(
                module {
                    single<NotificationDao> { dao }
                    single<FieldEncryptor> { enc }
                    single<NotificationKeyHasher> { hasher }
                }
            )
        }

        val encController = Robolectric.buildService(NotificationCaptureService::class.java)
        val encService = encController.create().get()

        val sbn = mockSbn(
            pkg = "com.slack.android",
            title = "plainTitle",
            text = "plainBody",
            postTime = 42L
        )
        encService.onNotificationPosted(sbn)
        runBlocking { dao.awaitInsert() }

        val record = runBlocking { dao.search() }[0]
        assertEquals("enc(plainTitle)", record.title)
        assertEquals("enc(plainBody)", record.text)

        encController.destroy()
    }
}

private val TEST_HMAC_KEY = ByteArray(32) { it.toByte() }

/**
 * DAO decorator that completes [CompletableDeferred]s when writes finish, so
 * tests can await the service's background coroutine deterministically instead
 * of polling. Each call to [awaitInsert] / [awaitMarkRemoved] consumes the
 * current deferred and resets it, enabling back-to-back awaits across multiple
 * writes within a single test.
 */
private class SignalingDao(private val delegate: NotificationDao) : NotificationDao by delegate {

    private val lock = Any()

    @Volatile
    private var insertSignal: CompletableDeferred<Unit> = CompletableDeferred()

    @Volatile
    private var markRemovedSignal: CompletableDeferred<Unit> = CompletableDeferred()

    override suspend fun insert(record: NotificationRecord): Long {
        val result = delegate.insert(record)
        synchronized(lock) { insertSignal.complete(Unit) }
        return result
    }

    override suspend fun markRemoved(id: Long, removedAt: Long) {
        delegate.markRemoved(id, removedAt)
        synchronized(lock) { markRemovedSignal.complete(Unit) }
    }

    suspend fun awaitInsert(timeoutMillis: Long = AWAIT_TIMEOUT_MILLIS) {
        val signal = synchronized(lock) { insertSignal }
        withTimeout(timeoutMillis) { signal.await() }
        synchronized(lock) {
            if (insertSignal === signal) insertSignal = CompletableDeferred()
        }
    }

    suspend fun awaitMarkRemoved(timeoutMillis: Long = AWAIT_TIMEOUT_MILLIS) {
        val signal = synchronized(lock) { markRemovedSignal }
        withTimeout(timeoutMillis) { signal.await() }
        synchronized(lock) {
            if (markRemovedSignal === signal) markRemovedSignal = CompletableDeferred()
        }
    }

    private companion object {
        const val AWAIT_TIMEOUT_MILLIS = 5_000L
    }
}

/**
 * DAO decorator that reproduces the late-registered *sibling* shape: from
 * inside the service's own capture coroutine it launches a second coroutine
 * into the same scope, so that coroutine is registered after any one-shot
 * inspection of the scope's children has already happened.
 *
 * [spawnGate] lets the test decide *when* that launch happens, so the sibling
 * is late by construction. The sibling then delays before its write: a join
 * that stopped waiting differs from one that kept waiting only in when it
 * returns, so the difference has to be made observable in time — here by
 * making the sibling slow, never by sleeping before an assertion.
 */
private class LateSiblingDao(private val delegate: NotificationDao) : NotificationDao by delegate {

    /** Service scope to launch the sibling into; set once the service exists. */
    @Volatile
    var scope: CoroutineScope? = null

    val spawnGate = CompletableDeferred<Unit>()

    val lateInsertDone = CompletableDeferred<Unit>()

    override suspend fun insert(record: NotificationRecord): Long {
        withTimeout(GATE_TIMEOUT_MILLIS) { spawnGate.await() }
        val result = delegate.insert(record)
        val siblingScope = requireNotNull(scope) { "scope must be set before the first insert" }
        siblingScope.launch {
            delay(SIBLING_DELAY_MILLIS)
            // delegate, not `this@LateSiblingDao`, so the sibling does not spawn
            // another sibling.
            delegate.insert(record.copy(id = 0, postedAt = record.postedAt + 1))
            lateInsertDone.complete(Unit)
        }
        return result
    }

    private companion object {
        const val GATE_TIMEOUT_MILLIS = 5_000L
        const val SIBLING_DELAY_MILLIS = 300L
    }
}
