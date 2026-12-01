package com.rousecontext.notifications

import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #840: AndroidKeyStore operations can fail transiently under load. These tests
 * pin how [FieldEncryptor] rides that out, against a [FieldKeySource] seam
 * backed by software AES keys so they run without a real keystore.
 *
 * Cipher failures are injected through [FlakyKey]: the SAME key object whose
 * encoded bytes are unusable while it is failing, so `Cipher.init` throws
 * (`InvalidKeyException`, a [GeneralSecurityException] like the field's
 * `IllegalBlockSizeException`) and recovers without any key change. Exact
 * failure counts use key-load failures, since one `Cipher.init` may query the
 * key several times while trying providers.
 */
@RunWith(RobolectricTestRunner::class)
class FieldEncryptorTest {

    @Test
    fun `encrypt and decrypt round trip`() {
        val encryptor = FieldEncryptor { softwareKey() }

        val ciphertext = encryptor.encrypt("hello")

        assertNotNull(ciphertext)
        assertEquals("hello", encryptor.decrypt(ciphertext))
    }

    @Test
    fun `a transient failure episode leaves the key and existing rows intact`() {
        val key = FlakyKey(softwareKey())
        val source = CountingKeySource(key)
        val encryptor = FieldEncryptor(source)
        val oldRow = encryptor.encrypt("written before the episode")

        // A long episode: far more failures than any per-call retry absorbs.
        key.failing = true
        repeat(EPISODE_LENGTH) {
            assertThrows(GeneralSecurityException::class.java) { encryptor.encrypt("x") }
        }
        key.failing = false

        assertEquals(1, source.loads)
        assertSame(key, source.lastLoaded)
        assertEquals("written before the episode", encryptor.decrypt(oldRow))
        assertEquals("after", encryptor.decrypt(encryptor.encrypt("after")))
    }

    @Test
    fun `a single keystore failure is absorbed by one retry`() {
        val key = softwareKey()
        var failLoads = 1
        val encryptor = FieldEncryptor {
            if (failLoads-- > 0) throw GeneralSecurityException("transient") else key
        }

        assertEquals("ok", encryptor.decrypt(encryptor.encrypt("ok")))
    }

    @Test
    fun `two failures in one call throw, and the next call recovers`() {
        val key = softwareKey()
        var failLoads = 2
        val encryptor = FieldEncryptor {
            if (failLoads-- > 0) throw GeneralSecurityException("keystore down") else key
        }

        assertThrows(GeneralSecurityException::class.java) { encryptor.encrypt("x") }
        assertEquals("y", encryptor.decrypt(encryptor.encrypt("y")))
    }

    @Test
    fun `decrypt failure returns null`() {
        val encryptor = FieldEncryptor { softwareKey() }
        val foreign = FieldEncryptor { softwareKey() }.encrypt("other")

        assertNull(encryptor.decrypt(foreign))
        assertNull(encryptor.decrypt("legacy plaintext"))
    }

    @Test
    fun `decrypt returns null when the key cannot be loaded`() {
        val encryptor = FieldEncryptor { throw GeneralSecurityException("keystore down") }

        assertNull(encryptor.decrypt("aaaa:bbbb"))
    }

    private class CountingKeySource(private val key: SecretKey) : FieldKeySource {
        var loads = 0
            private set
        var lastLoaded: SecretKey? = null
            private set

        override fun getOrCreate(): SecretKey {
            loads++
            return key.also { lastLoaded = it }
        }
    }

    /** Wraps a real key; while [failing], every `Cipher.init` sees an invalid key. */
    private class FlakyKey(private val delegate: SecretKey) : SecretKey {
        @Volatile
        var failing = false

        override fun getAlgorithm(): String = delegate.algorithm

        override fun getFormat(): String = delegate.format

        override fun getEncoded(): ByteArray =
            if (failing) ByteArray(INVALID_AES_KEY_LENGTH) else delegate.encoded
    }

    private companion object {
        const val EPISODE_LENGTH = 20
        const val INVALID_AES_KEY_LENGTH = 5

        fun softwareKey(): SecretKey = KeyGenerator.getInstance("AES").apply {
            init(256)
        }.generateKey()
    }
}
