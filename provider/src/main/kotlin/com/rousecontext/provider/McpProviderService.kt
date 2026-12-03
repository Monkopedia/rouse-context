package com.rousecontext.provider

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.pm.Signature
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.modelcontextprotocol.kotlin.sdk.server.Server
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Base class for a third-party MCP provider: subclass it, return your MCP
 * server from [createServer], and declare the subclass in your manifest:
 *
 * ```xml
 * <service
 *     android:name=".MyProviderService"
 *     android:exported="true"
 *     android:permission="com.rousecontext.permission.BIND_MCP_PROVIDER">
 *     <intent-filter>
 *         <action android:name="com.rousecontext.action.MCP_PROVIDER" />
 *     </intent-filter>
 *     <meta-data android:name="com.rousecontext.provider.NAME" android:value="@string/name" />
 *     <meta-data android:name="com.rousecontext.provider.DESCRIPTION" android:value="@string/desc" />
 *     <meta-data android:name="com.rousecontext.provider.PROTOCOL_VERSION" android:value="1" />
 * </service>
 * ```
 *
 * The library does the rest: it answers the bind, verifies the caller on every
 * [IMcpProvider.connect] (see [CallerPolicy]), runs one MCP session per connect
 * over the handed-over socket with the stdio framing ([McpProviderSession]),
 * forwards cancellation to your tool handlers, and tears the session down on
 * EOF or when the service is destroyed.
 */
abstract class McpProviderService : LifecycleService() {

    /**
     * Builds the MCP server for ONE session. Called once per [IMcpProvider.connect],
     * on a background thread; return a fresh [Server] each time. Tool handlers run
     * on a background dispatcher and are cancelled when Rouse cancels the call or
     * the session ends.
     */
    protected abstract fun createServer(): Server

    /** Upper bound on one framed message received from Rouse. */
    protected open val maxMessageBytes: Int = StdioFramedTransport.DEFAULT_MAX_MESSAGE_BYTES

    private val binder = object : IMcpProvider.Stub() {
        override fun protocolVersion(): Int = McpProviderContract.PROTOCOL_VERSION

        override fun connect(socket: ParcelFileDescriptor?) {
            requireNotNull(socket) { "connect() needs a socket" }
            if (!isTrustedCaller(Binder.getCallingUid())) {
                closeQuietly(socket)
                throw SecurityException("caller is not Rouse Context")
            }
            startSession(socket)
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return if (intent.action == McpProviderContract.ACTION_MCP_PROVIDER) binder else null
    }

    @OptIn(DelicateCoroutinesApi::class) // CoroutineStart.ATOMIC, see below
    private fun startSession(socket: ParcelFileDescriptor) {
        // Rouse may keep its binder proxy past an idle unbind, so connect() can
        // arrive after onDestroy. Refuse it up front, releasing the socket so
        // Rouse sees EOF and an exception rather than a silent dead session.
        val alive = lifecycleScope.isActive
        if (!alive) closeQuietly(socket)
        check(alive) { "provider service is destroyed; rebind and retry" }
        // Take our own descriptors and release the one we were handed. Across
        // processes Binder already gave us a private copy, but an in-process
        // caller (e.g. the provider's own instrumentation) hands over ITS
        // object, which it may close as soon as connect() returns. Each stream
        // owns one dup; closing the input also shuts the socket down, which
        // wakes a reader blocked in read() and gives Rouse EOF.
        val readSide = socket.dup()
        val writeSide = socket.dup()
        closeQuietly(socket)
        val input = object : ParcelFileDescriptor.AutoCloseInputStream(readSide) {
            override fun close() {
                shutdownQuietly(readSide)
                super.close()
            }
        }
        val output = ParcelFileDescriptor.AutoCloseOutputStream(writeSide)
        // ATOMIC: if the scope is cancelled between the check above and here,
        // the body (and so the finally that closes both descriptors) still
        // runs; serve() then fails fast on the cancelled context.
        lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            try {
                ensureActive()
                McpProviderSession.serve(createServer(), input, output, maxMessageBytes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failing provider session must not take the provider app down;
                // Rouse sees EOF and reports a tool error.
                Log.w(TAG, "MCP provider session failed: ${e.javaClass.simpleName}")
            } finally {
                closeQuietly(input)
                closeQuietly(output)
            }
        }
    }

    /**
     * Whether [uid] may connect. Default: [CallerPolicy] against the live package
     * manager, including the pinned Rouse signing certificates. Override only to
     * make it stricter.
     */
    protected open fun isTrustedCaller(uid: Int): Boolean {
        val callerPackages = packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        // Each accepted permission name is judged on its own: the caller must
        // hold THAT name, and THAT name's definer must pass the whole policy.
        return McpProviderContract.BIND_PERMISSIONS.any { permission ->
            val definition = permissionDefinition(permission)
            CallerPolicy.isTrusted(
                callingUid = uid,
                myUid = Process.myUid(),
                callerHoldsPermission = checkCallingPermission(permission) ==
                    PackageManager.PERMISSION_GRANTED,
                definition = definition,
                callerPackages = callerPackages,
                definerSigning = definition?.let { signingCerts(it.packageName) }
            )
        }
    }

    private fun signingCerts(packageName: String): SigningCerts? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = packageManager.getPackageInfo(
                packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            ).signingInfo ?: return null
            if (info.hasMultipleSigners()) {
                SigningCerts(info.apkContentsSigners.map { sha256(it) }, hasMultipleSigners = true)
            } else {
                SigningCerts(
                    info.signingCertificateHistory.map { sha256(it) },
                    hasMultipleSigners = false
                )
            }
        } else {
            @Suppress("DEPRECATION")
            val signatures = packageManager.getPackageInfo(
                packageName,
                PackageManager.GET_SIGNATURES
            ).signatures.orEmpty()
            SigningCerts(signatures.map { sha256(it) }, hasMultipleSigners = signatures.size > 1)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun permissionDefinition(permission: String): PermissionDefinition? {
        val info = try {
            packageManager.getPermissionInfo(permission, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.protection
        } else {
            @Suppress("DEPRECATION")
            info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        }
        return PermissionDefinition(
            packageName = info.packageName,
            isSignatureLevel = base == PermissionInfo.PROTECTION_SIGNATURE
        )
    }

    private companion object {
        const val TAG = "McpProviderService"

        fun sha256(signature: Signature): String = MessageDigest.getInstance("SHA-256")
            .digest(signature.toByteArray())
            .joinToString("") { "%02x".format(it) }

        fun shutdownQuietly(fd: ParcelFileDescriptor) {
            try {
                Os.shutdown(fd.fileDescriptor, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) {
                // Not a socket, or already shut down.
            }
        }

        fun closeQuietly(closeable: java.io.Closeable) {
            try {
                closeable.close()
            } catch (_: IOException) {
                // Already closed.
            }
        }
    }
}
