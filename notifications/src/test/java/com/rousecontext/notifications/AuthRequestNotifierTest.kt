package com.rousecontext.notifications

import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class AuthRequestNotifierTest {

    private lateinit var context: Context
    private lateinit var manager: NotificationManager
    private lateinit var notifier: AuthRequestNotifier
    private lateinit var scope: CoroutineScope

    @get:Rule
    val tmpDir = TemporaryFolder()

    /** Dummy receiver class for tests. */
    class TestReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: android.content.Intent?) {
            // No-op for testing
        }
    }

    /** Dummy activity class for tests. */
    class TestActivity : Activity()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(NotificationManager::class.java)
        NotificationChannels.createAll(context)
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        notifier = notifierWith(counterIn(scope))
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun counterIn(scope: CoroutineScope) = NotificationIdCounter(
        PreferenceDataStoreFactory.create(scope = scope) {
            File(tmpDir.root, "counter.preferences_pb")
        },
        NotificationIdCounter.AUTH_REQUEST_KEY
    )

    private fun notifierWith(counter: NotificationIdCounter) = AuthRequestNotifier(
        context = context,
        receiverClass = TestReceiver::class.java,
        approveAction = "com.test.APPROVE",
        denyAction = "com.test.DENY",
        activityClass = TestActivity::class.java,
        idCounter = counter
    )

    @Test
    fun `post creates a notification with correct channel`() = runBlocking<Unit> {
        notifier.post("ABC-123", "health")

        val shadowManager = Shadows.shadowOf(manager)
        val notification = shadowManager.getNotification(AuthRequestNotifier.BASE_ID)
        assertNotNull("Notification should be posted", notification)
        assertEquals(
            NotificationChannels.AUTH_REQUEST_CHANNEL_ID,
            notification.channelId
        )
    }

    @Test
    fun `post includes display code in notification text`() = runBlocking<Unit> {
        notifier.post("XYZ-789", "notifications")

        val shadowManager = Shadows.shadowOf(manager)
        val notification = shadowManager.getNotification(AuthRequestNotifier.BASE_ID)
        assertNotNull(notification)
        val extras = notification.extras
        val text = extras.getCharSequence("android.text")?.toString() ?: ""
        assertTrue(
            "Notification text should contain the display code, was: $text",
            text.contains("XYZ-789")
        )
    }

    @Test
    fun `post includes two action buttons`() = runBlocking<Unit> {
        notifier.post("TEST", "health")

        val shadowManager = Shadows.shadowOf(manager)
        val notification = shadowManager.getNotification(AuthRequestNotifier.BASE_ID)
        assertNotNull(notification)
        assertEquals(2, notification.actions.size)
        assertEquals("Approve", notification.actions[0].title.toString())
        assertEquals("Deny", notification.actions[1].title.toString())
    }

    @Test
    fun `contentIntent carries navigate_to extra for auth approval`() = runBlocking<Unit> {
        notifier.post("NAV-TEST", "health")

        val shadowManager = Shadows.shadowOf(manager)
        val notification = shadowManager.getNotification(AuthRequestNotifier.BASE_ID)
        assertNotNull("Notification should be posted", notification)

        val shadowPendingIntent = Shadows.shadowOf(notification.contentIntent)
        val savedIntent = shadowPendingIntent.savedIntent
        assertEquals(
            "contentIntent must carry navigate_to=auth_approval",
            AuthRequestNotifier.NAVIGATE_TO_AUTH_APPROVAL,
            savedIntent.getStringExtra(AuthRequestNotifier.EXTRA_NAVIGATE_TO)
        )
    }

    @Test
    fun `consecutive posts use different notification IDs`() = runBlocking<Unit> {
        notifier.post("CODE-1", "health")
        notifier.post("CODE-2", "health")

        val shadowManager = Shadows.shadowOf(manager)
        val first = shadowManager.getNotification(AuthRequestNotifier.BASE_ID)
        val second = shadowManager.getNotification(AuthRequestNotifier.BASE_ID + 1)
        assertNotNull("First notification should exist", first)
        assertNotNull("Second notification should exist", second)
    }

    @Test
    fun `cold start with same backing store keeps notification ids distinct`() = runBlocking<Unit> {
        // Issue #929: the id came from an in-memory counter, so a request
        // posted after the process was killed and respawned reused
        // BASE_ID and replaced an unhandled request from the earlier process.
        val firstId = notifier.post("CODE-1", "health")
        val job = scope.coroutineContext.job
        scope.cancel()
        job.join()

        val coldStartScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val secondId = notifierWith(counterIn(coldStartScope)).post("CODE-2", "health")
            assertNotEquals(firstId, secondId)
            assertEquals(2, Shadows.shadowOf(manager).allNotifications.size)
        } finally {
            coldStartScope.cancel()
        }
    }

    @Test
    fun `ids stay inside the window the approval screen cancels, across counter wrap`() =
        runBlocking<Unit> {
            val counter = counterIn(scope)
            val wrapping = notifierWith(counter)
            counter.seedForTest(NotificationIdCounter.WRAP_AT - 1)

            val last = wrapping.post("CODE-1", "health")
            val wrapped = wrapping.post("CODE-2", "health")

            assertEquals(AuthRequestNotifier.ID_RANGE.last, last)
            assertEquals(AuthRequestNotifier.ID_RANGE.first, wrapped)
        }

    @Test
    fun `postIn swallows a DataStore IOException instead of crashing the scope`() =
        runBlocking<Unit> {
            val failingStore = object : DataStore<Preferences> {
                override val data: Flow<Preferences> = flowOf(emptyPreferences())
                override suspend fun updateData(
                    transform: suspend (t: Preferences) -> Preferences
                ): Preferences = throw IOException("disk full")
            }
            val escaped = CompletableDeferred<Throwable>()
            val appLikeScope = CoroutineScope(
                SupervisorJob() + CoroutineExceptionHandler { _, e -> escaped.complete(e) }
            )
            try {
                notifierWith(NotificationIdCounter(failingStore))
                    .postIn(appLikeScope, "CODE-1", "health")
                    .join()

                assertFalse("IOException escaped the scope", escaped.isCompleted)
                assertEquals(0, Shadows.shadowOf(manager).allNotifications.size)
            } finally {
                appLikeScope.cancel()
            }
        }
}
