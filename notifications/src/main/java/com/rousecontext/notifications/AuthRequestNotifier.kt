package com.rousecontext.notifications

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.rousecontext.api.R as ApiR
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Posts high-priority notifications for authorization requests.
 *
 * Each notification includes Approve and Deny actions that broadcast
 * to the configured [approveAction] and [denyAction].
 *
 * @param context Application context for building notifications.
 * @param receiverClass The BroadcastReceiver class that handles approve/deny actions.
 * @param approveAction The intent action string for approval.
 * @param denyAction The intent action string for denial.
 * @param activityClass The Activity class to open when the notification body is tapped.
 * @param extraDisplayCode The intent extra key for the display code.
 * @param extraNotificationId The intent extra key for the notification ID.
 * @param idCounter Persisted id allocator, so ids keep advancing across the
 *   process cold starts between FCM wakes (#929).
 */
class AuthRequestNotifier(
    private val context: Context,
    private val receiverClass: Class<*>,
    private val approveAction: String,
    private val denyAction: String,
    private val activityClass: Class<*>,
    private val extraDisplayCode: String = "display_code",
    private val extraNotificationId: String = "notification_id",
    private val idCounter: NotificationIdCounter =
        NotificationIdCounter.create(context, NotificationIdCounter.AUTH_REQUEST_KEY)
) {

    /**
     * Post a notification for a new authorization request.
     *
     * @param displayCode The human-readable code shown to the user.
     * @param integration The integration name requesting authorization.
     * @return The notification id it was posted under.
     */
    suspend fun post(displayCode: String, integration: String): Int {
        val notificationId = BASE_ID + idCounter.next() % ID_WINDOW

        val contentIntent = PendingIntent.getActivity(
            context,
            notificationId,
            Intent(context, activityClass).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_NAVIGATE_TO, NAVIGATE_TO_AUTH_APPROVAL)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val approveIntent = PendingIntent.getBroadcast(
            context,
            notificationId * 2,
            Intent(context, receiverClass).apply {
                action = approveAction
                putExtra(extraDisplayCode, displayCode)
                putExtra(extraNotificationId, notificationId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val denyPendingIntent = PendingIntent.getBroadcast(
            context,
            notificationId * 2 + 1,
            Intent(context, receiverClass).apply {
                action = denyAction
                putExtra(extraDisplayCode, displayCode)
                putExtra(extraNotificationId, notificationId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(
            context,
            NotificationChannels.AUTH_REQUEST_CHANNEL_ID
        )
            .setSmallIcon(ApiR.drawable.ic_stat_rouse)
            .setColor(ContextCompat.getColor(context, ApiR.color.rouse_notification_auth_accent))
            .setContentTitle(context.getString(ApiR.string.notification_auth_title))
            .setContentText(context.getString(ApiR.string.notification_auth_text, displayCode))
            .setSubText(integration)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .addAction(
                0,
                context.getString(ApiR.string.notification_auth_action_approve),
                approveIntent
            )
            .addAction(
                0,
                context.getString(ApiR.string.notification_auth_action_deny),
                denyPendingIntent
            )
            .build()

        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(notificationId, notification)
        return notificationId
    }

    /**
     * [post] from a non-suspending callback, launched in [scope]. An
     * [IOException] from the id counter's DataStore is logged and dropped:
     * the app scope has no exception handler, so letting it escape would
     * crash the app over one missed notification.
     */
    fun postIn(scope: CoroutineScope, displayCode: String, integration: String): Job =
        scope.launch {
            try {
                post(displayCode, integration)
            } catch (e: IOException) {
                Log.w(TAG, "Could not post auth request notification", e)
            }
        }

    companion object {
        private const val TAG = "AuthRequestNotifier"

        /** Notification ID offset for auth request notifications. */
        const val BASE_ID = 5000

        /**
         * Ids cycle through [ID_RANGE], the range the approval screen cancels.
         * Divides [NotificationIdCounter.WRAP_AT], so the cycle stays
         * continuous when the counter wraps.
         */
        const val ID_WINDOW = 50

        /** Every id [post] can use. */
        val ID_RANGE: IntRange = BASE_ID until BASE_ID + ID_WINDOW

        /** Intent extra key for deep-link navigation target. */
        const val EXTRA_NAVIGATE_TO = "navigate_to"

        /** Value for [EXTRA_NAVIGATE_TO] that routes to the auth approval screen. */
        const val NAVIGATE_TO_AUTH_APPROVAL = "auth_approval"
    }
}
