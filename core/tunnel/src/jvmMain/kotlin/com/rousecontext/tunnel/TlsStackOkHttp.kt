package com.rousecontext.tunnel

import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Route every TLS connection this OkHttp client makes through [tlsStack] (#865).
 *
 * Shared by both phone-to-relay paths, the mux WebSocket and the REST client,
 * so they cannot drift onto different providers.
 *
 * When the stack is unavailable the client fails closed twice over: an
 * application interceptor throws [TlsStackUnavailableException] before OkHttp
 * resolves DNS or opens a socket, and the socket factory it is given throws
 * the same exception should anything get past that. There is no platform
 * fallback.
 *
 * @param configureContext runs on the initialised context, for settings such
 *   as session caching that belong to it rather than to OkHttp.
 */
fun OkHttpClient.Builder.tlsFrom(
    tlsStack: TlsStack,
    keyManagers: Array<out KeyManager>?,
    trustManagers: Array<out TrustManager>,
    configureContext: SSLContext.() -> Unit = {}
): OkHttpClient.Builder {
    val trustManager = trustManagers.firstOrNull { it is X509TrustManager } as? X509TrustManager
        ?: error("tlsFrom requires at least one X509TrustManager")
    addInterceptor(FailClosedInterceptor(tlsStack))
    val socketFactory = when (val status = tlsStack.status) {
        is TlsStack.Status.Ready -> tlsStack.newSslContext().apply {
            init(keyManagers, trustManagers, null)
            configureContext()
        }.socketFactory
        is TlsStack.Status.Unavailable -> UnavailableSslSocketFactory(status.cause)
    }
    return sslSocketFactory(socketFactory, trustManager)
}

/** Refuses every call, before any network work, while [tlsStack] is unavailable. */
private class FailClosedInterceptor(private val tlsStack: TlsStack) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        tlsStack.requireAvailable()
        return chain.proceed(chain.request())
    }
}

/** An [SSLSocketFactory] that never makes a socket. Only used when the stack is down. */
private class UnavailableSslSocketFactory(private val cause: Throwable) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = emptyArray()
    override fun getSupportedCipherSuites(): Array<String> = emptyArray()
    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
        throw TlsStackUnavailableException(cause)
    override fun createSocket(host: String?, port: Int): Socket =
        throw TlsStackUnavailableException(cause)
    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int
    ): Socket = throw TlsStackUnavailableException(cause)
    override fun createSocket(host: InetAddress?, port: Int): Socket =
        throw TlsStackUnavailableException(cause)
    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int
    ): Socket = throw TlsStackUnavailableException(cause)
}
