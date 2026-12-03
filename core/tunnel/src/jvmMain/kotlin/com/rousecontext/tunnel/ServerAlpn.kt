package com.rousecontext.tunnel

import javax.net.ssl.SSLEngine

/**
 * Advertise ALPN on a server-mode [SSLEngine] across the whole supported
 * Android range (#864).
 *
 * `SSLParameters.setApplicationProtocols` is Java 9 API. Android added it in
 * API 29; minSdk is 24. On API 24-28 the call links to nothing and ART throws
 * [NoSuchMethodError] -- an `Error`, so it sailed past `TlsAcceptor.accept`'s
 * `catch (e: Exception)` and killed every inbound session. This module is
 * plain JVM, so Android lint never saw the call.
 *
 * | platform          | path                                                   |
 * |-------------------|--------------------------------------------------------|
 * | JVM, Android 29+  | `SSLParameters.setApplicationProtocols`                |
 * | Android 28        | `com.android.org.conscrypt.Conscrypt.setApplicationProtocols(SSLEngine, String[])` |
 * | Android 26-27     | `com.android.org.conscrypt.Conscrypt$Engines.setAlpnProtocols(SSLEngine, String[])` |
 * | Android 24-25     | none: ALPN is not advertised                           |
 *
 * The 26-28 entry points are public static methods of the platform's
 * repackaged Conscrypt (AOSP `external/conscrypt`, tags android-8.0.0_r1,
 * android-8.1.0_r1, android-9.0.0_r1), reached by reflection because they
 * are not SDK API. On 24-25 the only hook is a package-private field of a
 * hidden class, which is not worth the fragility. Any reflective failure --
 * class absent, hidden-API denial on 28, a non-Conscrypt engine -- falls back
 * to not advertising.
 *
 * Not advertising is safe for this server: RFC 7301 section 3.2 says a client
 * whose offer gets no ALPN reply proceeds without one, and HTTP clients then
 * speak HTTP/1.1. Measured against a no-ALPN TLS server: curl (also with
 * `--http2`), Python `urllib` offering `h2,http/1.1`, Node `fetch` and Go
 * `net/http` with `ForceAttemptHTTP2` all completed HTTP/1.x requests. The
 * cost on 24-25 is only that the negotiated protocol is implicit.
 *
 * A bundled Conscrypt (#865) would make `Conscrypt.setApplicationProtocols`
 * available on every level and replace the reflective branch.
 */
internal object ServerAlpn {
    const val FIRST_SDK_WITH_SSL_PARAMETERS_ALPN = 29

    /** Which mechanism, if any, advertised the protocols. For tests. */
    enum class Outcome { SSL_PARAMETERS, PLATFORM_CONSCRYPT, NOT_ADVERTISED }

    /**
     * @param sdkInt the Android API level, or `null` off Android (desktop JVM,
     *   where the standard API always exists).
     * @param platformConscrypt the below-29 fallback; returns whether it set
     *   the protocols. A parameter so tests can observe the branch.
     */
    fun advertise(
        engine: SSLEngine,
        protocols: Array<String>,
        sdkInt: Int?,
        platformConscrypt: (SSLEngine, Array<String>) -> Boolean = ::setViaPlatformConscrypt
    ): Outcome {
        if (sdkInt == null || sdkInt >= FIRST_SDK_WITH_SSL_PARAMETERS_ALPN) {
            val params = engine.sslParameters
            params.applicationProtocols = protocols
            engine.sslParameters = params
            return Outcome.SSL_PARAMETERS
        }
        return if (platformConscrypt(engine, protocols)) {
            Outcome.PLATFORM_CONSCRYPT
        } else {
            Outcome.NOT_ADVERTISED
        }
    }

    private val PLATFORM_ENTRY_POINTS = listOf(
        // API 28
        "com.android.org.conscrypt.Conscrypt" to "setApplicationProtocols",
        // API 26-27
        "com.android.org.conscrypt.Conscrypt\$Engines" to "setAlpnProtocols"
    )

    private fun setViaPlatformConscrypt(engine: SSLEngine, protocols: Array<String>): Boolean =
        PLATFORM_ENTRY_POINTS.any { (className, methodName) ->
            try {
                Class.forName(className)
                    .getMethod(methodName, SSLEngine::class.java, Array<String>::class.java)
                    .invoke(null, engine, protocols)
                true
            } catch (_: ReflectiveOperationException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: LinkageError) {
                false
            }
        }
}

/**
 * The Android API level this process runs on, or `null` off Android.
 *
 * `:core:tunnel` is a JVM module and cannot reference `android.os.Build`, so it
 * reads the public `Build.VERSION.SDK_INT` field reflectively. Used only as the
 * default for [TlsAcceptor]'s injected `sdkInt`; tests pass a level directly.
 */
internal object AndroidSdk {
    val current: Int? by lazy {
        try {
            Class.forName("android.os.Build\$VERSION").getField("SDK_INT").getInt(null)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }
}
