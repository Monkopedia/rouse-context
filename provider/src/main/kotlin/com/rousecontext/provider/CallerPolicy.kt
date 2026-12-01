package com.rousecontext.provider

/** Who defines [McpProviderContract.PERMISSION_BIND_MCP_PROVIDER] on this device, and how. */
internal data class PermissionDefinition(val packageName: String, val isSignatureLevel: Boolean)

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
 *    with the same key).
 *
 * The provider's own uid is always trusted (its own tests, its own UI).
 */
internal object CallerPolicy {
    fun isTrusted(
        callingUid: Int,
        myUid: Int,
        callerHoldsPermission: Boolean,
        definition: PermissionDefinition?,
        callerPackages: Collection<String>
    ): Boolean = callingUid == myUid ||
        (
            callerHoldsPermission &&
                definition != null &&
                definition.isSignatureLevel &&
                definition.packageName in McpProviderContract.ROUSE_PACKAGE_NAMES &&
                definition.packageName in callerPackages
            )
}
