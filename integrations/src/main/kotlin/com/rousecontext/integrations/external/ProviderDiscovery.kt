package com.rousecontext.integrations.external

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.os.Bundle
import com.rousecontext.provider.McpProviderContract

/** A provider service found on the device, with its declared meta-data. */
data class DiscoveredProvider(
    val packageName: String,
    val serviceClassName: String,
    val displayName: String,
    val description: String,
    /** From meta-data; null when missing or malformed. `protocolVersion()` is authoritative. */
    val declaredProtocolVersion: Int?,
    val toolLimits: ToolLimits,
    val capabilities: Set<String>,
    val settingsActivity: String?
) {
    val component: ComponentName get() = ComponentName(packageName, serviceClassName)
    val integrationId: String get() = ExternalIntegrationIds.forPackage(packageName)

    /** Whether the declared version is one this Rouse speaks (greyed out otherwise). */
    val isDeclaredVersionSupported: Boolean
        get() = declaredProtocolVersion in ExternalProviderPolicy.SUPPORTED_PROTOCOL_VERSIONS
}

/**
 * Finds provider services: exported services with an intent filter for
 * [McpProviderContract.ACTION_MCP_PROVIDER] that require [requiredPermission]
 * (the bind permission THIS Rouse build defines). A service that does not
 * require it is skipped, the way Android ignores a notification listener that
 * does not require BIND_NOTIFICATION_LISTENER_SERVICE: it would be bindable by
 * any app. The app's `<queries>` entry for the action makes them visible on
 * Android 11+.
 */
class ProviderDiscovery(
    private val packageManager: PackageManager,
    private val requiredPermission: String,
    private val ownPackageName: String
) {
    fun discover(): List<DiscoveredProvider> = query(packageName = null)

    fun find(packageName: String): DiscoveredProvider? = query(packageName).firstOrNull()

    private fun query(packageName: String?): List<DiscoveredProvider> {
        val intent = Intent(McpProviderContract.ACTION_MCP_PROVIDER)
        if (packageName != null) intent.setPackage(packageName)
        @Suppress("DEPRECATION") // the flags overload needs API 33
        val services = packageManager.queryIntentServices(intent, PackageManager.GET_META_DATA)
        return services.mapNotNull { it.serviceInfo?.let(::toProvider) }
    }

    private fun toProvider(info: ServiceInfo): DiscoveredProvider? {
        if (info.packageName == ownPackageName) return null
        if (!info.exported || info.permission != requiredPermission) return null
        val meta = info.metaData ?: Bundle.EMPTY
        val resources = try {
            packageManager.getResourcesForApplication(info.applicationInfo)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        val appLabel = info.applicationInfo.loadLabel(packageManager).toString()
        return DiscoveredProvider(
            packageName = info.packageName,
            serviceClassName = info.name,
            displayName = meta.text(McpProviderContract.META_NAME, resources)
                ?.takeIf { it.isNotBlank() } ?: appLabel,
            description = meta.text(McpProviderContract.META_DESCRIPTION, resources).orEmpty(),
            declaredProtocolVersion = meta.intOrNull(McpProviderContract.META_PROTOCOL_VERSION),
            toolLimits = ToolLimits.parse(
                meta.stringArray(McpProviderContract.META_TOOL_LIMITS, resources)
            ),
            capabilities = meta.text(McpProviderContract.META_CAPABILITIES, resources)
                ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
                ?: setOf(McpProviderContract.CAPABILITY_TOOLS),
            settingsActivity = meta.text(McpProviderContract.META_SETTINGS_ACTIVITY, resources)
        )
    }

    /** `android:value` as text: a literal string, or a `@string` reference resolved in the provider's resources. */
    private fun Bundle.text(key: String, resources: Resources): String? {
        @Suppress("DEPRECATION")
        return when (val value = get(key)) {
            is String -> value
            is CharSequence -> value.toString()
            is Int -> try {
                resources.getString(value)
            } catch (_: Resources.NotFoundException) {
                null
            }
            else -> null
        }
    }

    private fun Bundle.intOrNull(key: String): Int? {
        @Suppress("DEPRECATION")
        return when (val value = get(key)) {
            is Int -> value
            is String -> value.trim().toIntOrNull()
            else -> null
        }
    }

    private fun Bundle.stringArray(key: String, resources: Resources): List<String> {
        val id = getInt(key, 0)
        if (id == 0) return emptyList()
        return try {
            resources.getStringArray(id).toList()
        } catch (_: Resources.NotFoundException) {
            emptyList()
        }
    }
}
