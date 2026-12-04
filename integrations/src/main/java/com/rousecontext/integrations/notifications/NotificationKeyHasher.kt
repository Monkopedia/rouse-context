package com.rousecontext.integrations.notifications

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * Supplies the HMAC key [NotificationKeyHasher] uses. Production is
 * [AndroidKeystoreHmacKeySource]; tests substitute a software key.
 */
internal fun interface HmacKeySource {
    /** Returns the existing key, creating it on first use. */
    fun getOrCreate(): SecretKey
}

/**
 * Derives the stored identity of a notification (#830): HMAC-SHA256 of
 * `StatusBarNotification.key`, hex-encoded.
 *
 * The identity is stored in the clear so a row can be matched in SQL without
 * decrypting anything. A bare hash would not be enough: the key embeds the
 * app-chosen tag, which can be a low-entropy value such as a phone number or
 * contact id, and an unsalted SHA-256 of that can be brute-forced, undoing the
 * field encryption for exactly that data. Keyed with a non-exportable
 * AndroidKeyStore secret, the digest is useless without the device.
 *
 * ## Keystore failures
 *
 * Same contract as [com.rousecontext.notifications.FieldEncryptor] (#840/#847):
 * one retry with a fresh [Mac], then the failure is thrown so the caller drops
 * that one notification. The key is loaded lazily, a failed load is retried on
 * the next call, and it is never regenerated: a replaced key would orphan every
 * stored identity.
 */
class NotificationKeyHasher internal constructor(private val keySource: HmacKeySource) {

    constructor() : this(AndroidKeystoreHmacKeySource)

    private val lock = Any()

    private var cachedKey: SecretKey? = null

    /**
     * @throws GeneralSecurityException or [ProviderException] if the keystore
     *   fails twice in a row for this call.
     */
    fun identityOf(sbnKey: String): String = try {
        hmac(sbnKey)
    } catch (e: GeneralSecurityException) {
        retryOnce(sbnKey, e)
    } catch (e: ProviderException) {
        retryOnce(sbnKey, e)
    }

    private fun retryOnce(sbnKey: String, first: Exception): String = try {
        hmac(sbnKey)
    } catch (e: GeneralSecurityException) {
        first.addSuppressed(e)
        throw first
    } catch (e: ProviderException) {
        first.addSuppressed(e)
        throw first
    }

    private fun hmac(sbnKey: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(currentKey())
        return mac.doFinal(sbnKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun currentKey(): SecretKey = synchronized(lock) {
        cachedKey ?: keySource.getOrCreate().also { cachedKey = it }
    }

    private companion object {
        const val ALGORITHM = "HmacSHA256"
    }
}

/**
 * [HmacKeySource] backed by the AndroidKeyStore alias
 * `rouse_notification_identity_key`, separate from the field-encryption key.
 */
internal object AndroidKeystoreHmacKeySource : HmacKeySource {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "rouse_notification_identity_key"

    override fun getOrCreate(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
        keyStore.load(null)
        val existingKey = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        return existingKey ?: generate()
    }

    private fun generate(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_HMAC_SHA256,
            ANDROID_KEYSTORE
        )
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }
}
