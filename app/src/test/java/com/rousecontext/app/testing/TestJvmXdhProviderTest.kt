package com.rousecontext.app.testing

import java.security.KeyPairGenerator
import java.security.Security
import java.security.spec.NamedParameterSpec
import org.conscrypt.OpenSSLProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Guards the `jdk.security.provider.preferred` override that `:app`'s test
 * JVMs load from `app/test-jvm.security` (#971).
 *
 * Robolectric's default `ConscryptMode.ON` inserts Conscrypt at JCA priority 1
 * and leaves it there for the rest of the test JVM. Since #865 that is
 * Conscrypt 2.10.0 (2.5.2 before), which registers an `XDH` KeyPairGenerator
 * that rejects every `AlgorithmParameterSpec`. When Robolectric later
 * downloads an `android-all-instrumented` jar it does so over the JDK's
 * SunJSSE (the default `SSLSocketFactory` was cached by the JVM's first
 * download, before Conscrypt was installed), and SunJSSE's X25519 key share
 * calls `KeyPairGenerator.getInstance("XDH").initialize(NamedParameterSpec)`
 * -> Conscrypt -> "Could not generate XDH keypair". Every test class that
 * needed an uncached SDK jar then failed in `classMethod`.
 *
 * Plain JUnit on purpose: it installs Conscrypt itself, the way Robolectric
 * does, so it does not depend on which test ran before it in the JVM.
 */
class TestJvmXdhProviderTest {

    private var insertedConscrypt = false

    @Before
    fun installConscryptLikeRobolectric() {
        if (Security.getProvider(CONSCRYPT) == null) {
            Security.insertProviderAt(OpenSSLProvider(), 1)
            insertedConscrypt = true
        }
    }

    @After
    fun removeConscrypt() {
        if (insertedConscrypt) Security.removeProvider(CONSCRYPT)
    }

    @Test
    fun `XDH key pairs come from SunEC even with Conscrypt at priority 1`() {
        assertEquals(CONSCRYPT, Security.getProviders().first().name)

        val generator = KeyPairGenerator.getInstance("XDH")

        assertEquals(SUN_EC, generator.provider.name)
        // The exact call SunJSSE makes for an X25519 key share.
        generator.initialize(NamedParameterSpec.X25519)
        generator.generateKeyPair()
    }

    private companion object {
        const val CONSCRYPT = "Conscrypt"
        const val SUN_EC = "SunEC"
    }
}
