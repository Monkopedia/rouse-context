package com.rousecontext.integrations.notifications

import java.security.KeyStoreException
import java.security.ProviderException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationKeyHasherTest {

    private fun key(seed: Int) = SecretKeySpec(ByteArray(32) { (it + seed).toByte() }, "HmacSHA256")

    @Test
    fun `identity is deterministic per key and hex encoded`() {
        val hasher = NotificationKeyHasher { key(1) }
        val a = hasher.identityOf("0|com.chat|7|tag|10123")
        assertEquals(a, hasher.identityOf("0|com.chat|7|tag|10123"))
        assertEquals(64, a.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `different notification keys give different identities`() {
        val hasher = NotificationKeyHasher { key(1) }
        assertNotEquals(hasher.identityOf("0|p|1|null|1"), hasher.identityOf("0|p|2|null|1"))
    }

    @Test
    fun `identity depends on the device secret`() {
        assertNotEquals(
            NotificationKeyHasher { key(1) }.identityOf("same"),
            NotificationKeyHasher { key(2) }.identityOf("same")
        )
    }

    @Test
    fun `key load failure propagates and is retried on the next call`() {
        var calls = 0
        val hasher = NotificationKeyHasher {
            calls++
            if (calls <= 2) throw ProviderException("keystore unavailable")
            key(1)
        }
        // One call = first attempt + one retry, both failing.
        assertThrows(ProviderException::class.java) { hasher.identityOf("k") }
        assertEquals(2, calls)
        // The failure is not cached: the next call loads the key again.
        assertEquals(NotificationKeyHasher { key(1) }.identityOf("k"), hasher.identityOf("k"))
    }

    @Test
    fun `a single transient failure is absorbed by the retry`() {
        var calls = 0
        val hasher = NotificationKeyHasher {
            calls++
            if (calls == 1) throw KeyStoreException("transient")
            key(1)
        }
        assertEquals(NotificationKeyHasher { key(1) }.identityOf("k"), hasher.identityOf("k"))
    }
}
