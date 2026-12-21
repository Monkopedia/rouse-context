package com.rousecontext.tunnel

import javax.net.ssl.SSLEngine
import org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement

/**
 * Advertise ALPN on a server-mode [SSLEngine] across the whole supported
 * Android range (#864, #865).
 *
 * `SSLParameters.setApplicationProtocols` is Java 9 API. Android added it in
 * API 29; minSdk is 24. On API 24-28 the call links to nothing and ART throws
 * [NoSuchMethodError] -- an `Error`, so it sailed past `TlsAcceptor.accept`'s
 * `catch (e: Exception)` and killed every inbound session. This module is
 * plain JVM, so Android lint never saw the call.
 *
 * | caller                          | path                                      |
 * |---------------------------------|-------------------------------------------|
 * | app (bundled Conscrypt, #865)   | `Conscrypt.setApplicationProtocols`, every API level |
 * | no hook: JVM, Android 29+       | `SSLParameters.setApplicationProtocols`   |
 * | no hook: Android 24-28          | none: ALPN is not advertised              |
 *
 * The app's server engines always come from the bundled Conscrypt (it fails
 * closed rather than fall back to the platform stack), so it passes that
 * provider's static setter and no version branch is taken. That replaced the
 * reflective calls into the platform's hidden `com.android.org.conscrypt`
 * that #867 used for API 26-28: there is no platform engine left to reach.
 * This module stays provider-agnostic, hence the hook rather than a direct
 * `org.conscrypt` call.
 *
 * Not advertising is safe for this server: RFC 7301 section 3.2 says a client
 * whose offer gets no ALPN reply proceeds without one, and HTTP clients then
 * speak HTTP/1.1 (measured on #867: curl, Python `urllib`, Node `fetch`, Go
 * `net/http`).
 */
internal object ServerAlpn {
    const val FIRST_SDK_WITH_SSL_PARAMETERS_ALPN = 29

    /** Which mechanism, if any, advertised the protocols. For tests. */
    enum class Outcome { BUNDLED_PROVIDER, SSL_PARAMETERS, NOT_ADVERTISED }

    /**
     * @param sdkInt the Android API level, or `null` off Android (desktop JVM,
     *   where the standard API always exists).
     * @param bundledProvider the bundled TLS provider's ALPN setter, used on
     *   every level when present; `null` takes the standard-API path.
     */
    fun advertise(
        engine: SSLEngine,
        protocols: Array<String>,
        sdkInt: Int?,
        bundledProvider: ((SSLEngine, Array<String>) -> Unit)? = null
    ): Outcome {
        if (bundledProvider != null) {
            bundledProvider(engine, protocols)
            return Outcome.BUNDLED_PROVIDER
        }
        if (sdkInt == null || sdkInt >= FIRST_SDK_WITH_SSL_PARAMETERS_ALPN) {
            setViaSslParameters(engine, protocols)
            return Outcome.SSL_PARAMETERS
        }
        return Outcome.NOT_ADVERTISED
    }

    // API 29. Reached only past the sdkInt check in [advertise], which the
    // bytecode API check (`checkAndroidApi`, #866) cannot see; hence the marker.
    @IgnoreJRERequirement
    private fun setViaSslParameters(engine: SSLEngine, protocols: Array<String>) {
        val params = engine.sslParameters
        params.applicationProtocols = protocols
        engine.sslParameters = params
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
