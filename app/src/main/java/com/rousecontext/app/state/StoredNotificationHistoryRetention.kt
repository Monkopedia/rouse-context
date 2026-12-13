package com.rousecontext.app.state

import com.rousecontext.app.ui.viewmodels.NotificationSetupState
import com.rousecontext.app.ui.viewmodels.NotificationSetupViewModel
import com.rousecontext.integrations.notifications.NotificationDao
import com.rousecontext.work.NotificationHistoryRetention

/**
 * Backs [com.rousecontext.work.NotificationRetentionWorker] with the saved
 * retention setting and the notification database (issue #747).
 *
 * An unset setting means the same window the Notifications setup screen
 * shows as selected, so the screen and the pruning cannot disagree.
 */
class StoredNotificationHistoryRetention(
    private val settings: IntegrationSettingsStore,
    private val dao: NotificationDao
) : NotificationHistoryRetention {

    override suspend fun retentionDays(): Int = settings.getInt(
        NotificationSetupViewModel.INTEGRATION_ID,
        IntegrationSettingsStore.KEY_RETENTION_DAYS,
        NotificationSetupState.DEFAULT_RETENTION_DAYS
    )

    override suspend fun deleteOlderThan(cutoffMillis: Long): Int =
        dao.deleteOlderThan(cutoffMillis)
}
