package com.rousecontext.mcp.core

import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Status of a device code poll request.
 */
enum class DeviceCodeStatus {
    AUTHORIZATION_PENDING,
    SLOW_DOWN,
    APPROVED,
    ACCESS_DENIED,
    EXPIRED_TOKEN,
    INVALID_CODE
}

/**
 * Response from [DeviceCodeManager.authorize].
 */
data class DeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val interval: Int = DEFAULT_POLL_INTERVAL_SECONDS
)

/**
 * Result of [DeviceCodeManager.poll].
 */
data class DeviceCodePollResult(val status: DeviceCodeStatus, val tokenPair: TokenPair? = null)

private const val DEFAULT_POLL_INTERVAL_SECONDS = 5
private const val DEVICE_CODE_TTL_MS = 10L * 60 * 1000 // 10 minutes

/**
 * Characters allowed in user codes. Excludes 0, O, 1, I, L to avoid ambiguity.
 */
private const val USER_CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
private const val USER_CODE_HALF_LENGTH = 6

/**
 * Manages OAuth 2.1 device authorization grant (RFC 8628) for per-integration auth.
 *
 * Each integration gets independent device codes and tokens. A device code expires
 * after 10 minutes. The user approves or denies via the app UI using the user_code.
 *
 * Each authorisation is its own client: it gets a random UUID clientId, as dynamic
 * client registration does, so it can be revoked on its own (#825). The device flow
 * carries no client name, so when [unknownClientLabeler] is set the token is labelled
 * `Unknown (#N)`, as a DCR client with no `client_name` is. Tokens issued before #825
 * all share [LEGACY_SHARED_CLIENT_ID] and are left as they are.
 */
class DeviceCodeManager(
    private val tokenStore: TokenStore = InMemoryTokenStore(),
    private val clock: Clock = SystemClock,
    private val auditListener: AuditListener? = null,
    private val unknownClientLabeler: UnknownClientLabeler? = null
) {

    private data class PendingCode(
        val deviceCode: String,
        val userCode: String,
        val integrationId: String,
        val createdAt: Long,
        val clientId: String,
        // null = pending, true = approved, false = denied
        var approved: Boolean? = null,
        var lastPolledAt: Long? = null
    )

    private val pendingCodes = mutableListOf<PendingCode>()

    /**
     * Called when a new device authorization request is created.
     * Parameters are the user code and the integration the request was made
     * against -- the one passed to [authorize], never a session-wide default.
     * Set this from the app layer to trigger notifications.
     */
    var onNewRequest: ((userCode: String, integration: String) -> Unit)? = null

    private val _pendingCodesFlow = MutableStateFlow<List<PendingDeviceCode>>(emptyList())

    /**
     * Observable list of device codes awaiting approval. Mirrors
     * [AuthorizationCodeManager.pendingRequestsFlow] so the approval UI can
     * render both flows from a single list without polling.
     */
    val pendingCodesFlow: StateFlow<List<PendingDeviceCode>> = _pendingCodesFlow.asStateFlow()

    private val _ownerDecisions = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Emits when the owner approves or denies a pending code -- never when a
     * client creates or polls one, which needs no token (#774). The tunnel's
     * idle timer counts only this as OAuth activity.
     */
    val ownerDecisions: SharedFlow<Unit> = _ownerDecisions.asSharedFlow()

    /**
     * Creates a new device code + user code pair for the given integration.
     * Returns the codes and polling interval.
     */
    fun authorize(integrationId: String): DeviceCodeResponse {
        val deviceCode = generateDeviceCode()
        val userCode = generateUserCode()
        val now = clock.currentTimeMillis()

        synchronized(this) {
            cleanup(now)
            pendingCodes.add(
                PendingCode(
                    deviceCode = deviceCode,
                    userCode = userCode,
                    integrationId = integrationId,
                    createdAt = now,
                    clientId = UUID.randomUUID().toString()
                )
            )
            publishPendingCodesLocked(now)
        }

        // Outside the lock, mirroring AuthorizationCodeManager.createRequest: the
        // app-layer listener posts a notification and must not run under it.
        // `integrationId` is the one the request resolved to, never a default.
        onNewRequest?.invoke(userCode, integrationId)

        return DeviceCodeResponse(
            deviceCode = deviceCode,
            userCode = userCode
        )
    }

    /**
     * Polls the status of a device code. Called by the MCP client.
     *
     * On approval the code is consumed under the lock, so only one poll can be
     * granted for it; the client label and token are created after the lock is
     * released because [UnknownClientLabeler.labelFor] suspends.
     */
    suspend fun poll(deviceCode: String): DeviceCodePollResult =
        when (val step = synchronized(this) { pollLocked(deviceCode) }) {
            is PollStep.Done -> step.result
            is PollStep.Grant -> grant(step.code)
        }

    /** Outcome of the locked part of [poll]. */
    private sealed interface PollStep {
        data class Done(val result: DeviceCodePollResult) : PollStep
        data class Grant(val code: PendingCode) : PollStep
    }

    /** Must be called inside synchronized(this). */
    private fun pollLocked(deviceCode: String): PollStep {
        val now = clock.currentTimeMillis()
        val pending = pendingCodes.find { it.deviceCode == deviceCode }
            ?: return PollStep.Done(DeviceCodePollResult(DeviceCodeStatus.INVALID_CODE))

        val elapsed = now - pending.createdAt
        if (elapsed > DEVICE_CODE_TTL_MS) {
            pendingCodes.remove(pending)
            publishPendingCodesLocked(now)
            return PollStep.Done(DeviceCodePollResult(DeviceCodeStatus.EXPIRED_TOKEN))
        }

        // RFC 8628 §3.5: slow_down if client polls faster than the issued interval
        val lastPoll = pending.lastPolledAt
        pending.lastPolledAt = now
        if (lastPoll != null && (now - lastPoll) < DEFAULT_POLL_INTERVAL_SECONDS * 1000L) {
            return PollStep.Done(DeviceCodePollResult(DeviceCodeStatus.SLOW_DOWN))
        }

        return when (pending.approved) {
            null -> PollStep.Done(DeviceCodePollResult(DeviceCodeStatus.AUTHORIZATION_PENDING))
            true -> {
                pendingCodes.remove(pending)
                PollStep.Grant(pending)
            }
            false -> {
                pendingCodes.remove(pending)
                PollStep.Done(DeviceCodePollResult(DeviceCodeStatus.ACCESS_DENIED))
            }
        }
    }

    private suspend fun grant(approved: PendingCode): DeviceCodePollResult {
        val clientName = unknownClientLabeler?.labelFor(approved.clientId)
        val pair = tokenStore.createTokenPair(
            approved.integrationId,
            approved.clientId,
            clientName
        )
        auditListener?.onTokenGranted(
            TokenGrantEvent(
                timestamp = clock.currentTimeMillis(),
                integration = approved.integrationId,
                clientId = approved.clientId,
                clientName = clientName,
                grantType = "device_code"
            )
        )
        return DeviceCodePollResult(DeviceCodeStatus.APPROVED, tokenPair = pair)
    }

    /**
     * Approves the device code identified by the given user code.
     * Called from the app UI when the user taps Approve.
     */
    fun approve(userCode: String) {
        synchronized(this) {
            val code = pendingCodes.find { it.userCode == userCode }
            val decided = code != null && code.approved == null
            code?.approved = true
            publishPendingCodesLocked(clock.currentTimeMillis())
            if (decided) _ownerDecisions.tryEmit(Unit)
        }
    }

    /**
     * Denies the device code identified by the given user code.
     * Called from the app UI when the user taps Deny.
     */
    fun deny(userCode: String) {
        synchronized(this) {
            val code = pendingCodes.find { it.userCode == userCode }
            val decided = code != null && code.approved == null
            code?.approved = false
            publishPendingCodesLocked(clock.currentTimeMillis())
            if (decided) _ownerDecisions.tryEmit(Unit)
        }
    }

    /**
     * Returns the list of pending device codes for display in the approval UI.
     */
    fun pendingCodes(): List<PendingDeviceCode> {
        synchronized(this) {
            return snapshotLocked(clock.currentTimeMillis())
        }
    }

    /**
     * Republishes [pendingCodesFlow]. Must be called inside synchronized(this).
     */
    private fun publishPendingCodesLocked(now: Long) {
        _pendingCodesFlow.value = snapshotLocked(now)
    }

    /**
     * Unresolved, unexpired codes as of [now]. Must be called inside synchronized(this).
     */
    private fun snapshotLocked(now: Long): List<PendingDeviceCode> = pendingCodes
        .filter { it.approved == null && (now - it.createdAt) <= DEVICE_CODE_TTL_MS }
        .map {
            PendingDeviceCode(
                userCode = it.userCode,
                integrationId = it.integrationId,
                createdAt = it.createdAt,
                clientId = it.clientId
            )
        }

    /**
     * Removes expired pending codes. Must be called inside synchronized(this).
     */
    private fun cleanup(now: Long) {
        pendingCodes.removeAll { (now - it.createdAt) > DEVICE_CODE_TTL_MS }
    }

    private fun generateDeviceCode(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.encodeBase64Url()
    }

    private fun generateUserCode(): String {
        val random = SecureRandom()
        val first = (1..USER_CODE_HALF_LENGTH)
            .map { USER_CODE_CHARS[random.nextInt(USER_CODE_CHARS.length)] }
            .toCharArray()
            .concatToString()
        val second = (1..USER_CODE_HALF_LENGTH)
            .map { USER_CODE_CHARS[random.nextInt(USER_CODE_CHARS.length)] }
            .toCharArray()
            .concatToString()
        return "$first-$second"
    }

    companion object {
        /**
         * The clientId every device-code grant shared before #825. Tokens issued
         * under it are not migrated, so revoking one of them still revokes all of
         * them on that integration until they expire or the clients re-authorise.
         */
        const val LEGACY_SHARED_CLIENT_ID = "device-code-client"
    }
}

/**
 * A pending device code awaiting user approval, for display in the UI.
 * [clientId] is the id the token will be granted under if approved.
 */
data class PendingDeviceCode(
    val userCode: String,
    val integrationId: String,
    val createdAt: Long,
    val clientId: String
)
