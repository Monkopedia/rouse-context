package com.rousecontext.integrations.external

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.rousecontext.provider.IMcpProvider
import com.rousecontext.provider.McpProviderContract
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Opens a [ProviderLink] to a provider service with real Binder calls:
 *
 * 1. `bindService` (BIND_AUTO_CREATE) on the explicit [component] with
 *    [McpProviderContract.ACTION_MCP_PROVIDER];
 * 2. `linkToDeath` on the returned binder;
 * 3. `protocolVersion()`, refusing anything outside
 *    [ExternalProviderPolicy.SUPPORTED_PROTOCOL_VERSIONS] WITHOUT calling connect;
 * 4. `connect()` with one end of `ParcelFileDescriptor.createSocketPair()`,
 *    keeping the other.
 *
 * BIND_AUTO_CREATE only, deliberately NOT BIND_NOT_FOREGROUND: while Rouse
 * runs its foreground service, the bound provider shares that priority, so it
 * gets foreground CPU and keeps network access under Doze (which is exactly
 * when an FCM wake brings Rouse up). Reliability of the call wins; the
 * priority sharing is limited by the short idle unbind
 * ([ExternalProviderPolicy.IDLE_UNBIND_MS]).
 *
 * The binder handshake (steps 2-4) runs in its own job in [scope] on
 * [ioDispatcher], never the main thread, and [open] only AWAITS it, with
 * [handshakeTimeoutMs]. A binder transaction cannot be interrupted, so a
 * provider whose `protocolVersion()` never returns would otherwise hold the
 * caller (and the connection lock) forever. On timeout or cancellation the
 * service is unbound and the call fails; if the abandoned handshake ever does
 * finish, its socket is closed. Rouse's socket
 * streams shut the socket down before closing, which is what wakes a reader
 * blocked in `read()` (closing the descriptor alone does not) and gives the
 * provider EOF.
 */
class AndroidProviderLinkFactory(
    private val context: Context,
    private val component: ComponentName,
    private val providerName: String,
    private val scope: CoroutineScope,
    private val handshakeTimeoutMs: Long = ExternalProviderPolicy.CONNECT_TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ProviderLinkFactory {

    override suspend fun open(): ProviderLink {
        val binding = Binding()
        val intent = Intent(McpProviderContract.ACTION_MCP_PROVIDER).setComponent(component)
        val bound = try {
            context.bindService(intent, binding, BIND_FLAGS)
        } catch (e: SecurityException) {
            binding.unbind()
            throw ProviderException.StartFailed(providerName, "Android refused the binding", e)
        }
        if (!bound) {
            binding.unbind()
            throw ProviderException.NotInstalled(providerName)
        }
        var handshake: Deferred<Result<ProviderLink>>? = null
        try {
            val binder = withTimeoutOrNull(handshakeTimeoutMs) { binding.connected.await() }
                ?: throw ProviderException.StartFailed(providerName, "it didn't start")
            // A supervisor child: an unexpected failure in the handshake must
            // not cancel the scope it runs in.
            val job = SupervisorJob(scope.coroutineContext[Job])
            val started = scope.async(ioDispatcher + job) {
                try {
                    Result.success(handshake(binding, binder))
                } catch (e: ProviderException) {
                    Result.failure(e)
                }
            }
            started.invokeOnCompletion { job.complete() }
            handshake = started
            val link = withTimeoutOrNull(handshakeTimeoutMs) { started.await() }
                ?: throw ProviderException.StartFailed(providerName, "it didn't answer")
            handshake = null
            return link.getOrThrow()
        } catch (e: CancellationException) {
            handshake?.let(::abandon)
            withContext(NonCancellable) { binding.unbind() }
            throw e
        } catch (e: ProviderException) {
            // Includes the handshake's own timeout: a late link must be closed too.
            handshake?.let(::abandon)
            binding.unbind()
            throw e
        }
    }

    private fun handshake(binding: Binding, binder: IBinder): ProviderLink {
        val provider = IMcpProvider.Stub.asInterface(binder)
        val version = readVersion(binding, binder, provider)
        if (version !in ExternalProviderPolicy.SUPPORTED_PROTOCOL_VERSIONS) {
            throw ProviderException.UnsupportedProtocol(providerName, version)
        }
        val ours = connectSocket(provider)
        return ParcelSocketLink(
            socket = ours,
            onDeathHook = { block ->
                binding.deathCallback = block
                // Died before the callback was set: run it now (it is idempotent).
                if (binding.hasDied || !binder.isBinderAlive) block()
            },
            onClose = {
                try {
                    binder.unlinkToDeath(binding, 0)
                } catch (_: NoSuchElementException) {
                    // Already dead or never linked.
                }
                binding.unbind()
            }
        )
    }

    private fun abandon(handshake: Deferred<Result<ProviderLink>>) {
        handshake.invokeOnCompletion { cause ->
            if (cause == null) handshake.getCompleted().getOrNull()?.close()
        }
    }

    private fun readVersion(binding: Binding, binder: IBinder, provider: IMcpProvider): Int = try {
        binder.linkToDeath(binding, 0)
        provider.protocolVersion()
    } catch (e: RemoteException) {
        throw ProviderException.StartFailed(providerName, "it stopped while starting", e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        // Binder relays a provider's IllegalArgumentException, NPE etc. to us.
        // Any of them is a failed start for this provider, never a Rouse crash.
        throw ProviderException.StartFailed(providerName, "it failed while starting", e)
    }

    /** Hands the provider one end of a fresh socketpair and returns the other. */
    private fun connectSocket(provider: IMcpProvider): ParcelFileDescriptor {
        val pair = ParcelFileDescriptor.createSocketPair()
        val failure: ProviderException? = try {
            provider.connect(pair[1])
            null
        } catch (e: RemoteException) {
            ProviderException.StartFailed(providerName, "it stopped while connecting", e)
        } catch (e: SecurityException) {
            ProviderException.StartFailed(providerName, "it refused Rouse Context", e)
        } catch (e: CancellationException) {
            closeQuietly(pair[0])
            throw e
        } catch (e: IllegalStateException) {
            ProviderException.StartFailed(providerName, "it was shutting down", e)
        } catch (e: RuntimeException) {
            ProviderException.StartFailed(providerName, "it failed while connecting", e)
        } finally {
            // Binder sent the provider its own copy; ours is no longer needed.
            closeQuietly(pair[1])
        }
        if (failure != null) {
            closeQuietly(pair[0])
            throw failure
        }
        return pair[0]
    }

    private inner class Binding :
        ServiceConnection,
        IBinder.DeathRecipient {
        val connected = CompletableDeferred<IBinder>()
        private val unbound = AtomicBoolean(false)

        @Volatile
        var deathCallback: (() -> Unit)? = null
        private val died = AtomicBoolean(false)
        val hasDied: Boolean get() = died.get()

        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) {
                connected.completeExceptionally(
                    ProviderException.StartFailed(providerName, "it returned no service")
                )
            } else {
                connected.complete(service)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binderDied()
        }

        override fun onBindingDied(name: ComponentName?) {
            connected.completeExceptionally(ProviderException.Stopped(providerName))
            binderDied()
        }

        override fun onNullBinding(name: ComponentName?) {
            connected.completeExceptionally(
                ProviderException.StartFailed(providerName, "it returned no service")
            )
        }

        override fun binderDied() {
            if (died.compareAndSet(false, true)) deathCallback?.invoke()
        }

        fun unbind() {
            if (!unbound.compareAndSet(false, true)) return
            try {
                context.unbindService(this)
            } catch (_: IllegalArgumentException) {
                // Never bound (bindService returned false or threw).
            }
        }
    }

    private companion object {
        const val BIND_FLAGS = Context.BIND_AUTO_CREATE

        fun closeQuietly(closeable: java.io.Closeable) {
            try {
                closeable.close()
            } catch (_: IOException) {
                // Already closed.
            }
        }
    }
}
