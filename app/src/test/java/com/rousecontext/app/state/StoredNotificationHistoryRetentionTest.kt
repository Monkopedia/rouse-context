package com.rousecontext.app.state

import com.rousecontext.app.ui.viewmodels.NotificationSetupState
import com.rousecontext.app.ui.viewmodels.NotificationSetupViewModel
import com.rousecontext.integrations.notifications.NotificationDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #747: the retention window the prune worker enforces must be the one
 * the Notifications settings screen shows, including when nothing was saved.
 */
class StoredNotificationHistoryRetentionTest {

    private val settings = mockk<IntegrationSettingsStore>()
    private val dao = mockk<NotificationDao>()
    private val retention = StoredNotificationHistoryRetention(settings, dao)

    @Test
    fun `unset retention falls back to the setup screen's default`() = runBlocking {
        // An unset key returns whatever default the caller passes.
        coEvery {
            settings.getInt(
                NotificationSetupViewModel.INTEGRATION_ID,
                IntegrationSettingsStore.KEY_RETENTION_DAYS,
                any()
            )
        } answers { thirdArg() }

        assertEquals(NotificationSetupState.DEFAULT_RETENTION_DAYS, retention.retentionDays())
        assertEquals(7, retention.retentionDays())
    }

    @Test
    fun `saved retention is returned`() = runBlocking {
        coEvery {
            settings.getInt(
                NotificationSetupViewModel.INTEGRATION_ID,
                IntegrationSettingsStore.KEY_RETENTION_DAYS,
                any()
            )
        } returns 90

        assertEquals(90, retention.retentionDays())
    }

    @Test
    fun `deleteOlderThan deletes through the notification DAO`() = runBlocking {
        coEvery { dao.deleteOlderThan(1234L) } returns 3

        assertEquals(3, retention.deleteOlderThan(1234L))
        coVerify(exactly = 1) { dao.deleteOlderThan(1234L) }
    }
}
