package com.rousecontext.notifications

import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #840: an AndroidKeyStore key can become permanently unusable (vendor keystore
 * bugs, invalid key blobs), after which every `Cipher.doFinal` throws. These
 * tests pin how [FieldEncryptor] behaves against a [FieldKeySource] seam backed
 * by software AES keys, so they run on the JVM without a real keystore.
 */
@RunWith(RobolectricTestRunner::class)
class FieldEncryptorTest {

    @Test
    fun `encrypt and decrypt round trip`() {
        val encryptor = FieldEncryptor(FakeKeySource(initial = softwareKey()))

        val ciphertext = encryptor.encrypt("hello")

        assertNotNull(ciphertext)
        assertEquals("hello", encryptor.decrypt(ciphertext))
    }

    @Test
    fun `a broken key is regenerated once after repeated encrypt failures`() {
        val source = FakeKeySource(initial = brokenKey(), regenerated = listOf(softwareKey()))
        val encryptor = FieldEncryptor(source)

        repeat(FieldEncryptor.REGENERATE_AFTER_FAILURES - 1) {
            assertThrows(GeneralSecurityException::class.java) { encryptor.encrypt("x") }
        }
        assertEquals(0, source.regenerations)

        // The threshold-th consecutive failure regenerates and retries.
        val ciphertext = encryptor.encrypt("recovered")

        assertEquals(1, source.regenerations)
        assertEquals("recovered", encryptor.decrypt(ciphertext))
    }

    @Test
    fun `regeneration happens at most once even if the new key also fails`() {
        val source = FakeKeySource(
            initial = brokenKey(),
            regenerated = List(10) { brokenKey() }
        )
        val encryptor = FieldEncryptor(source)

        repeat(FieldEncryptor.REGENERATE_AFTER_FAILURES * 5) {
            assertThrows(GeneralSecurityException::class.java) { encryptor.encrypt("x") }
        }

        assertEquals(1, source.regenerations)
    }

    @Test
    fun `an intervening success resets the failure count`() {
        val good = softwareKey()
        val source = FakeKeySource(initial = good, regenerated = listOf(softwareKey()))
        val encryptor = FieldEncryptor(source)

        // Alternate failing and succeeding calls: never enough consecutive
        // failures to justify throwing away the key.
        repeat(FieldEncryptor.REGENERATE_AFTER_FAILURES * 3) {
            source.current = brokenKey()
            encryptor.invalidateCachedKeyForTest()
            assertThrows(GeneralSecurityException::class.java) { encryptor.encrypt("x") }
            source.current = good
            encryptor.invalidateCachedKeyForTest()
            assertNotNull(encryptor.encrypt("y"))
        }

        assertEquals(0, source.regenerations)
    }

    @Test
    fun `decrypt failure returns null and never regenerates the key`() {
        val source = FakeKeySource(initial = softwareKey(), regenerated = listOf(softwareKey()))
        val encryptor = FieldEncryptor(source)
        val foreign = FieldEncryptor(FakeKeySource(initial = softwareKey())).encrypt("other")

        // Rows this key cannot read (written under another key, legacy
        // plaintext, malformed) must stay in the table untouched: decrypt
        // reports "unreadable" and never destroys the key that may still read
        // the rest of the history.
        repeat(FieldEncryptor.REGENERATE_AFTER_FAILURES * 3) {
            assertNull(encryptor.decrypt(foreign))
            assertNull(encryptor.decrypt("legacy plaintext"))
        }

        assertEquals(0, source.regenerations)
    }

    @Test
    fun `decrypt returns null when the key cannot be loaded`() {
        val encryptor = FieldEncryptor(
            object : FieldKeySource {
                override fun getOrCreate(): SecretKey =
                    throw GeneralSecurityException("keystore down")
                override fun regenerate(): SecretKey =
                    throw GeneralSecurityException("keystore down")
            }
        )

        assertNull(encryptor.decrypt("aaaa:bbbb"))
    }

    private class FakeKeySource(initial: SecretKey, regenerated: List<SecretKey> = emptyList()) :
        FieldKeySource {
        var current: SecretKey = initial
        private val pending = ArrayDeque(regenerated)
        var regenerations = 0
            private set

        override fun getOrCreate(): SecretKey = current

        override fun regenerate(): SecretKey {
            regenerations++
            current = pending.removeFirst()
            return current
        }
    }

    private companion object {
        fun softwareKey(): SecretKey = KeyGenerator.getInstance("AES").apply {
            init(256)
        }.generateKey()

        /** Wrong length for AES, so `Cipher.init` rejects it like an unusable keystore key. */
        fun brokenKey(): SecretKey = SecretKeySpec(ByteArray(5), "AES")
    }
}
