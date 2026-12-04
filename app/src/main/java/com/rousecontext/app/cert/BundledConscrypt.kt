package com.rousecontext.app.cert

import com.rousecontext.tunnel.TlsStack
import java.security.Provider
import javax.net.ssl.SSLEngine
import org.conscrypt.Conscrypt

/**
 * The bundled Conscrypt (`org.conscrypt:conscrypt-android`) that every
 * Rouse-owned TLS connection runs on (#865).
 *
 * Why bundled: Conscrypt 2.7+ offers and prefers the post-quantum hybrid
 * X25519MLKEM768 by default, as client and as server, while the platform's
 * Conscrypt does not yet (its PQ default sits behind an unreleased flag).
 * The bundled build is used on every API level, Android 17+ included, so
 * there is one tested TLS path everywhere.
 *
 * Scoped, never global: [loadProvider] returns a private provider instance
 * that only [TlsStack] uses. It is never passed to
 * `Security.insertProviderAt`, so Firebase, Play services and the rest of the
 * process stay on the platform stack. Global insertion is also what broke
 * AndroidKeyStore keys in conscrypt#679 / #1268; scoped use keeps the device's
 * Keystore key signing through the AndroidKeyStore provider.
 *
 * Fail closed: if the native library does not load, [loadProvider] throws and
 * [TlsStack] reports itself unavailable; nothing falls back to platform TLS.
 */
object BundledConscrypt {

    const val PROVIDER_NAME = "RouseConscrypt"

    /**
     * @throws UnsatisfiedLinkError (or whatever Conscrypt recorded) if the
     *   native library could not be loaded on this device.
     */
    fun loadProvider(): Provider {
        // Rethrows the load failure Conscrypt recorded in its static init.
        Conscrypt.checkAvailability()
        return Conscrypt.newProviderBuilder().setName(PROVIDER_NAME).build()
    }

    /**
     * Advertise ALPN on a server engine from [loadProvider]'s contexts. Works on
     * every API level, unlike `SSLParameters.setApplicationProtocols`
     * (Android 29+ only; #864).
     */
    fun advertiseAlpn(engine: SSLEngine, protocols: Array<String>) {
        Conscrypt.setApplicationProtocols(engine, protocols)
    }

    /** The production stack. One per process, held by Koin. */
    fun newStack(): TlsStack = TlsStack(::loadProvider)
}
