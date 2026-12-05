package com.rousecontext.integrations.notifications

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.rousecontext.notifications.FieldEncryptor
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
import org.koin.android.ext.android.getKoin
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

    private val keyHasher: NotificationKeyHasher by inject()

    /** Optional: absent in hosts (and tests) that don't show integration health (#844). */
    private val captureHealth: NotificationCaptureHealth? by lazy {
        getKoin().getOrNull<NotificationCaptureHealth>()
    }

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
                    // Per item, so one keystore failure skips one notification
                    // rather than the rest of the seed (#847).
                    val record = try {
                        recordOf(sbn)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logEncryptFailureOnce(e)
                        continue
                    }
                    captureHealth?.onCaptured()
                    // Upsert, so reconnecting re-seeds still-showing
                    // notifications into their existing rows (#830), adopting
                    // the null-keyed rows left by the 1 -> 2 migration.
                    writeLock.withLock { upsert(record) }
                }
            } catch (e: CancellationException) {
                throw e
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

        // Encryption and the identity HMAC stay on the listener thread, serial
        // as before, so a burst of notifications adds no parallel keystore
        // load. They sit inside the guard (#840/#847): a keystore failure drops
        // this one notification instead of the whole app.
        val record = try {
            recordOf(sbn)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logEncryptFailureOnce(e)
            return
        }
        captureHealth?.onCaptured()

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
            notificationKey = keyHasher.identityOf(sbn.key)
        )
    }

    /**
     * Android re-posts the same key for every update of a notification, so an
     * update rewrites the notification's still-showing row instead of adding
     * one (#830). Call with [writeLock] held.
     *
     * With no keyed row, a still-open row captured before schema version 2
     * (null key, same package and postedAt) is the same notification: it is
     * adopted, gaining the key, rather than duplicated. On upgrade the
     * reconnect seed re-delivers every notification still showing, so this is
     * what keeps those from doubling and lets their removal be recorded.
     */
    private suspend fun upsert(record: NotificationRecord) {
        val key = requireNotNull(record.notificationKey)
        val open = dao.findOpenByKey(key)
            ?: dao.findOpenLegacy(record.packageName, record.postedAt)
        if (open == null) {
            dao.insert(record)
        } else {
            dao.updateContent(
                id = open.id,
                title = record.title,
                text = record.text,
                postedAt = record.postedAt,
                category = record.category,
                ongoing = record.ongoing,
                notificationKey = key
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
     * line is enough to diagnose it. Never logs title/text/key, only the type.
     * Every failure also counts toward the capture health warning (#844).
     */
    private fun logEncryptFailureOnce(e: Exception) {
        captureHealth?.onCaptureFailed()
        if (encryptFailureLogged.compareAndSet(false, true)) {
            Log.w(TAG, "Skipping notification capture: encryption failed (${e.javaClass.name})")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (isOwnPackage(sbn.packageName)) return

        val packageName = sbn.packageName
        val postedAt = sbn.postTime
        val identity = try {
            keyHasher.identityOf(sbn.key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logEncryptFailureOnce(e)
            return
        }
        launchWrite {
            // Matched by identity, not (package, postTime): after updates the
            // removed sbn carries only the latest post's time (#830). The
            // fallback covers a pre-migration row nothing has adopted yet.
            val target = dao.findOpenByKey(identity)
                ?: dao.findOpenLegacy(packageName, postedAt)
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
    }
}
