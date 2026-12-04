package com.rousecontext.integrations.notifications

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.rousecontext.notifications.FieldEncryptor
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.android.ext.android.inject

/**
 * Captures device notifications and persists them to Room for MCP history queries.
 *
 * Requires the user to explicitly grant notification access in
 * Settings > Apps > Special access > Notification access.
 *
 * Excludes notifications from our own package (com.rousecontext.*) to avoid
 * recursion with audit/tunnel notifications.
 */
class NotificationCaptureService : NotificationListenerService() {

    /**
     * Scope every capture coroutine runs in.
     *
     * Not private only so tests can launch into it directly to build coroutine
     * arrangements the callbacks alone cannot produce — see [joinCaptureWork].
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val dao: NotificationDao by inject()

    private val encryptor: FieldEncryptor by inject()

    /**
     * Serializes every history write (#830). Each one is a read-then-write on a
     * notification's row ([upsert], removal), so two overlapping updates of
     * one key would otherwise both miss the row and both insert. The mutex is
     * fair, and [launchWrite] reaches it on the caller's thread, so writes
     * also apply in the order the system delivered the callbacks: a removal
     * can no longer overtake the post it removes.
     */
    private val writeLock = Mutex()

    override fun onListenerConnected() {
        instance = this
        seedActiveNotifications()
    }

    /**
     * Captures all currently active notifications into Room when the listener
     * first connects. Without this, notifications posted before the service
     * started would never appear in history queries.
     */
    private fun seedActiveNotifications() {
        serviceScope.launch {
            try {
                val active = activeNotifications ?: return@launch
                val candidates = active.filter { !isOwnPackage(it.packageName) }
                for (sbn in candidates) {
                    // Upsert, so reconnecting re-seeds still-showing
                    // notifications into their existing rows (#830).
                    val record = recordOf(sbn)
                    writeLock.withLock { upsert(record) }
                }
            } catch (_: Exception) {
                // Best-effort seeding - don't crash the listener service
            }
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) {
            instance = null
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (isOwnPackage(sbn.packageName)) return

        // Encryption stays on the listener thread, serial as before, so a burst
        // of notifications adds no parallel keystore load. It sits inside the
        // guard (#840): a keystore failure drops this one notification instead
        // of the whole app.
        val record = try {
            recordOf(sbn)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logEncryptFailureOnce(e)
            return
        }

        launchWrite { upsert(record) }
    }

    private fun recordOf(sbn: StatusBarNotification): NotificationRecord {
        val extras = sbn.notification.extras
        return NotificationRecord(
            packageName = sbn.packageName,
            title = encryptor.encrypt(extras.getCharSequence("android.title")?.toString()),
            text = encryptor.encrypt(extras.getCharSequence("android.text")?.toString()),
            postedAt = sbn.postTime,
            category = sbn.notification.category,
            ongoing = sbn.isOngoing,
            notificationKey = identityOf(sbn.key)
        )
    }

    /**
     * Android re-posts the same key for every update of a notification, so an
     * update rewrites the notification's still-showing row instead of adding
     * one (#830). Call with [writeLock] held.
     */
    private suspend fun upsert(record: NotificationRecord) {
        val open = record.notificationKey?.let { dao.findOpenByKey(it) }
        if (open == null) {
            dao.insert(record)
        } else {
            dao.updateContent(
                id = open.id,
                title = record.title,
                text = record.text,
                postedAt = record.postedAt,
                category = record.category,
                ongoing = record.ongoing
            )
        }
    }

    /**
     * Launches a best-effort history write under [writeLock].
     *
     * [CoroutineStart.UNDISPATCHED] runs the coroutine on the caller's thread
     * up to its first suspension, so it queues on the fair [writeLock] in the
     * order the callbacks arrived; a dispatched start would let the IO pool
     * reorder a post and its removal.
     */
    private fun launchWrite(block: suspend () -> Unit) {
        serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                writeLock.withLock { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort persistence - don't crash the listener service
            }
        }
    }

    /**
     * Warns once per process: a dead key fails every notification, and one
     * line is enough to diagnose it. Never logs title/text, only the type.
     */
    private fun logEncryptFailureOnce(e: Exception) {
        if (encryptFailureLogged.compareAndSet(false, true)) {
            Log.w(TAG, "Skipping notification capture: encryption failed (${e.javaClass.name})")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (isOwnPackage(sbn.packageName)) return

        val packageName = sbn.packageName
        val postedAt = sbn.postTime
        val key = sbn.key
        launchWrite {
            // Matched by identity, not (package, postTime): after updates the
            // removed sbn carries only the latest post's time (#830).
            val target = dao.findOpenByKey(identityOf(key))
                ?: dao.findByPackageAndTime(packageName, postedAt)
                    // Fallback for rows captured before the key column existed.
                    ?.takeIf { it.notificationKey == null && it.removedAt == null }
            if (target != null) {
                dao.markRemoved(target.id, System.currentTimeMillis())
            }
        }
    }

    /**
     * Drains [serviceScope]: returns once the scope holds no live coroutine.
     *
     * [kotlinx.coroutines.launch] registers its child job with the scope
     * *synchronously*, before the launching call returns. So a caller on the
     * thread that just invoked [onNotificationPosted], [onNotificationRemoved]
     * or [onListenerConnected] sees any coroutine those callbacks started, and
     * joining it establishes a happens-after point: when this returns, that
     * work has run to completion — or was never started at all.
     *
     * Tests that assert *nothing* was persisted need exactly that. There is no
     * signal to await on a write that by design never happens, and a fixed
     * sleep would let an unfinished write pass as an empty table.
     *
     * The children are re-read on every pass rather than snapshotted once. A
     * single snapshot covers nested launches (a job does not complete until its
     * children do) but not a *sibling* launched into this same scope from
     * inside another of its coroutines: that one registers after the snapshot
     * and would be missed, silently returning the guarantee above to the state
     * the fixed sleep was in.
     *
     * The loop is deliberately unbounded. It terminates for every coroutine
     * this service starts — each is a finite, best-effort DAO write — but a
     * coroutine that never completes, or one that keeps re-launching into the
     * scope, would hang it. That is the right failure for a test-only helper:
     * a hung test names itself in a thread dump, whereas a bounded drain would
     * quietly return early and hand back exactly the false green this join
     * exists to prevent.
     */
    @VisibleForTesting
    internal suspend fun joinCaptureWork() {
        while (true) {
            val children = serviceScope.coroutineContext.job.children.toList()
            if (children.isEmpty()) return
            children.forEach { it.join() }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    companion object {
        private const val OWN_PACKAGE_PREFIX = "com.rousecontext"
        private const val TAG = "NotificationCapture"

        private val encryptFailureLogged = AtomicBoolean(false)

        /**
         * Reference to the connected service instance, if any.
         * Used by [NotificationMcpProvider] to access active notifications.
         */
        @Volatile
        var instance: NotificationCaptureService? = null
            private set

        fun isOwnPackage(packageName: String): Boolean = packageName.startsWith(OWN_PACKAGE_PREFIX)

        /**
         * The stored identity of a notification: SHA-256 of
         * `StatusBarNotification.key`, hex-encoded. Deterministic, so it can be
         * matched in SQL without decrypting anything, and one-way, so the
         * app-chosen tag inside the key is not kept in the clear.
         */
        internal fun identityOf(sbnKey: String): String = MessageDigest.getInstance("SHA-256")
            .digest(sbnKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
