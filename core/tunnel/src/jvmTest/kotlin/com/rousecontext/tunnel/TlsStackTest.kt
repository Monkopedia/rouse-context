package com.rousecontext.tunnel

import java.security.Security
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.conscrypt.Conscrypt

/** The fail-closed provider holder behind every Rouse SSLContext (#865). */
class TlsStackTest {

    @Test
    fun `contexts come from the scoped provider without installing it`() {
        val provider = Conscrypt.newProviderBuilder().setName("RouseConscryptTest").build()
        val stack = TlsStack { provider }

        val context = stack.newSslContext()

        assertTrue(stack.isAvailable)
        assertSame(provider, context.provider)
        assertNull(
            Security.getProvider("RouseConscryptTest"),
            "the provider must never be installed process-wide"
        )
    }

    @Test
    fun `a native load failure makes the stack unavailable instead of crashing`() {
        val linkError = UnsatisfiedLinkError("dlopen failed: libconscrypt_jni.so")
        val stack = TlsStack { throw linkError }

        val status = stack.status

        assertFalse(stack.isAvailable)
        assertIs<TlsStack.Status.Unavailable>(status)
        assertSame(linkError, status.cause)
    }

    @Test
    fun `an unavailable stack refuses to build contexts`() {
        val stack = TlsStack { throw IllegalStateException("no provider") }

        val error = assertFailsWith<TlsStackUnavailableException> { stack.newSslContext() }
        assertFailsWith<TlsStackUnavailableException> { stack.requireAvailable() }
        assertIs<IllegalStateException>(error.cause)
    }

    @Test
    fun `the provider loads once`() {
        var loads = 0
        val stack = TlsStack {
            loads++
            Conscrypt.newProvider()
        }

        repeat(3) { stack.newSslContext() }
        stack.requireAvailable()

        assertEquals(1, loads)
    }
}
