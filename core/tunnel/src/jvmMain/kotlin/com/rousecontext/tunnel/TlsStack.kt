package com.rousecontext.tunnel

import java.io.IOException
import java.security.Provider
import javax.net.ssl.SSLContext

/**
 * The one place every Rouse-owned [SSLContext] comes from (#865).
 *
 * Both TLS legs -- phone to relay (mux WebSocket and REST) and AI client to
 * phone (the end-to-end session [TlsAcceptor] terminates) -- must run on the
 * same TLS provider, one that negotiates the post-quantum hybrid
 * X25519MLKEM768. On Android that is the bundled Conscrypt; this module stays
 * provider-agnostic and takes the provider as [loadProvider].
 *
 * The provider is scoped: contexts are built with
 * `SSLContext.getInstance("TLS", provider)`. It is never installed with
 * `Security.insertProviderAt`, so the rest of the process (Firebase, Play
 * services, third-party HTTPS) keeps the platform stack.
 *
 * **Fail closed.** If the provider cannot load (a missing or broken native
 * library), there is no fallback to the platform or classical TLS. [status]
 * becomes [Status.Unavailable] for the life of the process, [newSslContext]
 * throws [TlsStackUnavailableException], and every caller refuses to connect
 * or accept. The owner's decision on #865: "if conscrypt won't load then error
 * out and don't do anything".
 *
 * [loadProvider] runs at most once, on the first read of [status].
 */
class TlsStack(loadProvider: () -> Provider) {

    sealed interface Status {
        /** The provider loaded; build contexts from [provider]. */
        class Ready(val provider: Provider) : Status

        /** The provider failed to load; nothing may connect or accept. */
        class Unavailable(val cause: Throwable) : Status
    }

    val status: Status by lazy {
        try {
            Status.Ready(loadProvider())
        } catch (e: Exception) {
            Status.Unavailable(e)
        } catch (e: LinkageError) {
            // UnsatisfiedLinkError (native library missing for this ABI, or
            // refused by the loader) and NoClassDefFoundError (a class whose
            // static init already failed) are Errors, not Exceptions.
            Status.Unavailable(e)
        }
    }

    val isAvailable: Boolean get() = status is Status.Ready

    /**
     * Throws [TlsStackUnavailableException] if the provider did not load.
     * Called before any network work so a failed stack makes no connection
     * attempt at all.
     */
    fun requireAvailable() {
        val current = status
        if (current is Status.Unavailable) throw TlsStackUnavailableException(current.cause)
    }

    /**
     * A new, uninitialised `TLS` [SSLContext] from the provider.
     *
     * @throws TlsStackUnavailableException if the provider did not load.
     */
    fun newSslContext(): SSLContext = when (val current = status) {
        is Status.Ready -> SSLContext.getInstance(TLS_PROTOCOL, current.provider)
        is Status.Unavailable -> throw TlsStackUnavailableException(current.cause)
    }

    private companion object {
        const val TLS_PROTOCOL = "TLS"
    }
}

/**
 * The TLS provider failed to load, so Rouse refuses to connect or accept
 * (#865). An [IOException] so the network paths that already treat transport
 * failures as "no connection" handle it without a new branch; it is not a
 * transient failure, though, and retrying cannot clear it.
 */
class TlsStackUnavailableException(cause: Throwable) :
    IOException("Secure TLS stack unavailable; refusing to connect: $cause", cause)
