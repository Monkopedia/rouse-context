package com.rousecontext.provider

/** Who defines [McpProviderContract.PERMISSION_BIND_MCP_PROVIDER] on this device, and how. */
internal data class PermissionDefinition(val packageName: String, val isSignatureLevel: Boolean)

/**
 * A package's signing certificates as SHA-256 hex digests.
 *
 * For a single signer, [certSha256] is its proven signing lineage (oldest
 * first, current last), or just the one certificate below API 28. For
 * multiple signers it is every current signer.
 */
internal data class SigningCerts(val certSha256: List<String>, val hasMultipleSigners: Boolean)

/**
 * Decides whether a binder caller of [IMcpProvider.connect] is Rouse Context.
 *
 * Android's `android:permission` on the service only proves "the caller holds a
 * permission named BIND_MCP_PROVIDER". It says nothing about WHO defined that
 * name. If some other app was installed first and defined the same name at
 * `normal` level, it can grant itself the permission and bind (classic
 * install-order permission squatting), and Rouse can then never be installed
 * alongside it. So on top of the manifest requirement, a caller is trusted only
 * if ALL of these hold:
 *
 * 1. it holds the permission;
 * 2. the permission is defined by a known Rouse package
 *    ([McpProviderContract.ROUSE_PACKAGE_NAMES]) at `signature` level;
 * 3. the calling uid IS that defining package (not merely another app signed
 *    with the same key);
 * 4. that package is signed by a pinned Rouse certificate
 *    ([McpProviderContract.ROUSE_SIGNING_CERT_SHA256]). This is what stops an
 *    app published under a Rouse package name with someone else's key, on a
 *    device where the real Rouse is not installed.
 *
 * Key rotation: for a single signer, any certificate in the package's proven
 * v3 signing lineage counts, so a Rouse key rotated FROM a pinned key keeps
 * working without a library release. Multiple signers are trusted only if
 * every signer is pinned.
 *
 * The provider's own uid is always trusted (its own tests, its own UI).
 */
internal object CallerPolicy {
    fun isTrusted(
        callingUid: Int,
        myUid: Int,
        callerHoldsPermission: Boolean,
        definition: PermissionDefinition?,
        callerPackages: Collection<String>,
        definerSigning: SigningCerts?
    ): Boolean = callingUid == myUid ||
        (
            callerHoldsPermission &&
                definition != null &&
                definition.isSignatureLevel &&
                definition.packageName in McpProviderContract.ROUSE_PACKAGE_NAMES &&
                definition.packageName in callerPackages &&
                isPinned(definerSigning)
            )

    private fun isPinned(signing: SigningCerts?): Boolean {
        if (signing == null || signing.certSha256.isEmpty()) return false
        val pinned = McpProviderContract.ROUSE_SIGNING_CERT_SHA256
        val digests = signing.certSha256.map(::normalize)
        return if (signing.hasMultipleSigners) {
            digests.all { it in pinned }
        } else {
            digests.any { it in pinned }
        }
    }

    private fun normalize(digest: String): String = digest.replace(":", "").lowercase()
}
