package com.rousecontext.notifications

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Supplies the AES key [FieldEncryptor] uses. Production is
 * [AndroidKeystoreFieldKeySource]; tests substitute software keys.
 */
internal fun interface FieldKeySource {
    /** Returns the existing key, creating it on first use. */
    fun getOrCreate(): SecretKey
}

/**
 * Encrypts and decrypts string fields using AES-GCM with a key stored in
 * Android Keystore. Used to protect sensitive notification and audit data at rest.
 *
 * The encrypted output is base64-encoded: `iv:ciphertext` where both parts are
 * base64url-encoded. The IV is 12 bytes (AES-GCM standard).
 *
 * ## Keystore failures (#840)
 *
 * AndroidKeyStore operations can fail transiently (Android 11 evicts in-flight
 * operation handles under load: `KeyStoreException: Invalid operation handle`
 * surfacing as `IllegalBlockSizeException` from `doFinal`). [encrypt] retries
 * once with a fresh cipher, then throws so the caller can skip that write.
 * It never returns null or plaintext in place of ciphertext, and the key is
 * never regenerated here: replacing it would make every existing row
 * permanently unreadable to recover from what is usually a transient fault.
 *
 * The key is loaded lazily, so a keystore failure surfaces inside callers'
 * guards rather than at dependency injection, and a failed load is retried on
 * the next call.
 */
class FieldEncryptor internal constructor(private val keySource: FieldKeySource) {

    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this(AndroidKeystoreFieldKeySource)

    private val lock = Any()

    private var cachedKey: SecretKey? = null

    /**
     * Encrypts a plaintext string. Returns a base64-encoded string containing
     * the IV and ciphertext, or null if the input is null.
     *
     * @throws GeneralSecurityException or [ProviderException] if the keystore
     *   fails twice in a row for this call.
     */
    fun encrypt(plaintext: String?): String? {
        if (plaintext == null) return null
        return try {
            encryptWith(currentKey(), plaintext)
        } catch (e: GeneralSecurityException) {
            retryOnce(plaintext, e)
        } catch (e: ProviderException) {
            retryOnce(plaintext, e)
        }
    }

    /**
     * Decrypts an encrypted string previously produced by [encrypt].
     * Returns null if the input is null or decryption fails.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    fun decrypt(encrypted: String?): String? {
        if (encrypted == null) return null
        return try {
            val parts = encrypted.split(":", limit = 2)
            if (parts.size != 2) return null
            val decoder = Base64.getUrlDecoder()
            val iv = decoder.decode(parts[0])
            val ciphertext = decoder.decode(parts[1])
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, currentKey(), GCMParameterSpec(GCM_TAG_LENGTH, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun currentKey(): SecretKey = synchronized(lock) {
        cachedKey ?: keySource.getOrCreate().also { cachedKey = it }
    }

    /** One retry with a fresh cipher; rethrows [first] (with the retry's failure suppressed). */
    private fun retryOnce(plaintext: String, first: Exception): String = try {
        encryptWith(currentKey(), plaintext)
    } catch (e: GeneralSecurityException) {
        first.addSuppressed(e)
        throw first
    } catch (e: ProviderException) {
        first.addSuppressed(e)
        throw first
    }

    private fun encryptWith(key: SecretKey, plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return "${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_LENGTH = 128
    }
}

/** [FieldKeySource] backed by the AndroidKeyStore alias `rouse_field_encryption_key`. */
internal object AndroidKeystoreFieldKeySource : FieldKeySource {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "rouse_field_encryption_key"
    private const val KEY_SIZE_BITS = 256

    override fun getOrCreate(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
        keyStore.load(null)
        val existingKey = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        return existingKey ?: generate()
    }

    private fun generate(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .build()

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }
}
