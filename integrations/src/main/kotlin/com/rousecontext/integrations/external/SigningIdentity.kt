package com.rousecontext.integrations.external

import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.security.MessageDigest

/**
 * A package's signing certificates as lowercase hex SHA-256 digests.
 *
 * @property currentSigners the certificates signing the installed APK now
 * @property lineage for a single signer, its proven APK Signature Scheme v3
 *   rotation history (oldest first, current last); otherwise [currentSigners]
 */
data class SigningIdentity(
    val currentSigners: List<String>,
    val lineage: List<String>,
    val hasMultipleSigners: Boolean
) {
    /**
     * The value Rouse pins at enable time: the current signer, or for multiple
     * signers all of them, sorted and comma-joined.
     */
    val pin: String get() = currentSigners.sorted().joinToString(",")

    /**
     * Whether this identity is still the one pinned as [pinned]. A single
     * signer matches if the pinned certificate is in its proven lineage: a v3
     * key rotation is the developer proving continuity, so it is the same
     * identity (the same rule the provider library applies to Rouse's own
     * keys). Any other change, including adding or dropping a signer, does not
     * match and pauses the provider.
     */
    fun matches(pinned: String): Boolean =
        if (hasMultipleSigners) pin == pinned else pinned == pin || pinned in lineage

    /** Every digest worth checking against the blocklist. */
    val allDigests: Set<String> get() = (currentSigners + lineage).toSet()

    companion object {
        /** Reads [packageName]'s signing identity, or null if it is not installed. */
        fun read(packageManager: PackageManager, packageName: String): SigningIdentity? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = packageManager.getPackageInfo(
                    packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                ).signingInfo
                when {
                    info == null -> null
                    info.hasMultipleSigners() -> {
                        val signers = info.apkContentsSigners.map(::sha256)
                        SigningIdentity(signers, signers, hasMultipleSigners = true)
                    }
                    else -> {
                        val history = info.signingCertificateHistory.map(::sha256)
                        SigningIdentity(listOfNotNull(history.lastOrNull()), history, false)
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val signatures = packageManager.getPackageInfo(
                    packageName,
                    PackageManager.GET_SIGNATURES
                ).signatures.orEmpty().map(::sha256)
                SigningIdentity(signatures, signatures, hasMultipleSigners = signatures.size > 1)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }

        fun sha256(signature: Signature): String = MessageDigest.getInstance("SHA-256")
            .digest(signature.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
