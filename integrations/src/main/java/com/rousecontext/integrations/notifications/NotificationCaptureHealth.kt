package com.rousecontext.integrations.notifications

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether notification capture is currently able to save history (#844,
 * follow-up from #847/#840). When the encryption key is unusable, every
 * notification is skipped without a crash, which on its own would be silent:
 * this turns a run of failures into a health warning on the Notifications
 * integration ("Can't save notification history on this device").
 *
 * In memory for the process. Set after [CONSECUTIVE_FAILURES_TO_WARN]
 * consecutive failures (each already a retried encrypt), cleared by the next
 * notification that is captured.
 */
class NotificationCaptureHealth {
    private val consecutiveFailures = AtomicInteger()
    private val _cantSaveHistory = MutableStateFlow(false)

    val cantSaveHistory: StateFlow<Boolean> = _cantSaveHistory.asStateFlow()

    fun onCaptured() {
        consecutiveFailures.set(0)
        _cantSaveHistory.value = false
    }

    fun onCaptureFailed() {
        if (consecutiveFailures.incrementAndGet() >= CONSECUTIVE_FAILURES_TO_WARN) {
            _cantSaveHistory.value = true
        }
    }

    companion object {
        /** Failures in a row, with no notification saved between, before the warning shows. */
        const val CONSECUTIVE_FAILURES_TO_WARN: Int = 3
    }
}
