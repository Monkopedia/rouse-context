package com.rousecontext.integrations.external

import android.content.Context
import kotlinx.coroutines.CoroutineScope

/**
 * [ProviderEnvironment] over the real package manager and Binder.
 *
 * [bindPermission] is the bind permission THIS Rouse build defines:
 * `<applicationId>.permission.BIND_MCP_PROVIDER`, which is exactly
 * `McpProviderContract.PERMISSION_BIND_MCP_PROVIDER` for release Rouse and
 * `com.rousecontext.debug.permission.BIND_MCP_PROVIDER` for debug Rouse (see
 * docs/design/third-party-providers.md, "Debug builds"). Only providers whose
 * service requires it are discovered, so release Rouse never sees a provider
 * built for debug Rouse and vice versa.
 */
class AndroidProviderEnvironment(
    private val context: Context,
    /** Owns abandoned binder handshakes (see [AndroidProviderLinkFactory]). */
    private val scope: CoroutineScope,
    private val bindPermission: String = bindPermissionFor(context.packageName)
) : ProviderEnvironment {

    private val discovery = ProviderDiscovery(
        packageManager = context.packageManager,
        requiredPermission = bindPermission,
        ownPackageName = context.packageName
    )

    override fun discover(): List<DiscoveredProvider> = discovery.discover()

    override fun find(packageName: String): DiscoveredProvider? = discovery.find(packageName)

    override fun signingIdentity(packageName: String): SigningIdentity? =
        SigningIdentity.read(context.packageManager, packageName)

    override fun linkFactory(provider: DiscoveredProvider): ProviderLinkFactory =
        AndroidProviderLinkFactory(context, provider.component, provider.displayName, scope)

    companion object {
        /** The bind permission a Rouse build with [applicationId] defines. */
        fun bindPermissionFor(applicationId: String): String =
            "$applicationId.permission.BIND_MCP_PROVIDER"
    }
}
