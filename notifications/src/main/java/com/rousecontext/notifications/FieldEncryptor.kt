package com.rousecontext.notifications

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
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
internal interface FieldKeySource {
    /** Returns the existing key, creating it on first use. */
    fun getOrCreate(): SecretKey

    /**
     * Discards the current key and creates a new one. Everything encrypted
     * under the old key becomes permanently unreadable.
     */
    fun regenerate(): SecretKey
}

/**
 * Encrypts and decrypts string fields using AES-GCM with a key stored in
 * Android Keystore. Used to protect sensitive notification and audit data at rest.
 *
 * The encrypted output is base64-encoded: `iv:ciphertext` where both parts are
 * base64url-encoded. The IV is 12 bytes (AES-GCM standard).
 *
 * ## Unusable keys (#840)
 *
 * AndroidKeyStore keys can become permanently unusable (vendor keystore bugs,
 * an invalidated key blob), after which every `Cipher.doFinal` throws, e.g.
 * `IllegalBlockSizeException`. [encrypt] still throws on failure so callers
 * can choose to skip the write — it never returns plaintext or null in place
 * of ciphertext. After [REGENERATE_AFTER_FAILURES] consecutive encrypt
 * failures with no success in between, the key is regenerated once per
 * instance (a process-wide Koin singleton) and the call retried. The guard
 * bounds the damage: a failing replacement key is never regenerated again in
 * the same process.
 *
 * [decrypt] failures never count toward regeneration: a row this key cannot
 * read (legacy plaintext, malformed, written under an earlier key) says
 * nothing about whether the key still reads the rest of the history.
 */
class FieldEncryptor internal constructor(private val keySource: FieldKeySource) {

    @Suppress("UnusedPrivateProperty", "UNUSED_PARAMETER")
    constructor(context: Context) : this(AndroidKeystoreFieldKeySource)

    private val lock = Any()

    /** Loaded lazily so a keystore failure surfaces inside callers' guards, not at injection. */
    private var cachedKey: SecretKey? = null

    private var consecutiveEncryptFailures = 0

    private var regenerated = false

    /**
     * Encrypts a plaintext string. Returns a base64-encoded string containing
     * the IV and ciphertext, or null if the input is null.
     *
     * @throws GeneralSecurityException or [ProviderException] if the keystore
     *   cannot encrypt, after any one-time key regeneration has been attempted.
     */
    fun encrypt(plaintext: String?): String? {
        if (plaintext == null) return null
        return try {
            encryptWith(currentKey(), plaintext).also { onEncryptSuccess() }
        } catch (e: GeneralSecurityException) {
            retryAfterFailure(plaintext, e)
        } catch (e: ProviderException) {
            retryAfterFailure(plaintext, e)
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

    /** Drops the cached key so the next operation reloads it from [keySource]. */
    internal fun invalidateCachedKeyForTest() {
        synchronized(lock) { cachedKey = null }
    }

    private fun currentKey(): SecretKey = synchronized(lock) {
        cachedKey ?: keySource.getOrCreate().also { cachedKey = it }
    }

    private fun onEncryptSuccess() {
        synchronized(lock) { consecutiveEncryptFailures = 0 }
    }

    /**
     * Records [failure]; on the threshold-th consecutive failure, regenerates
     * the key once and retries. Otherwise rethrows [failure].
     */
    private fun retryAfterFailure(plaintext: String, failure: Exception): String {
        val freshKey = synchronized(lock) {
            consecutiveEncryptFailures++
            if (regenerated || consecutiveEncryptFailures < REGENERATE_AFTER_FAILURES) {
                null
            } else {
                // Set before regenerating so a throwing regenerate() cannot loop.
                regenerated = true
                consecutiveEncryptFailures = 0
                Log.w(TAG, "Encryption key unusable; regenerating once", failure)
                try {
                    keySource.regenerate().also { cachedKey = it }
                } catch (e: GeneralSecurityException) {
                    failure.addSuppressed(e)
                    null
                } catch (e: ProviderException) {
                    failure.addSuppressed(e)
                    null
                }
            }
        } ?: throw failure
        return encryptWith(freshKey, plaintext).also { onEncryptSuccess() }
    }

    private fun encryptWith(key: SecretKey, plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return "${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"
    }

    companion object {
        private const val TAG = "FieldEncryptor"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH = 128

        /** Consecutive encrypt failures before the key is regenerated (once). */
        internal const val REGENERATE_AFTER_FAILURES = 3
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

    override fun regenerate(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
        keyStore.load(null)
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        return generate()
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
