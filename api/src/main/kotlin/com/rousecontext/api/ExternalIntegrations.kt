package com.rousecontext.api

import com.rousecontext.mcp.core.McpServerProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Integrations that come and go at runtime: third-party MCP providers in other
 * apps (#850), as opposed to the fixed built-in [McpIntegration] list.
 *
 * Each enabled external integration has an id `ext-<hash>`, which is also its
 * URL path, and is treated like a built-in wherever ids are listed: it gets its
 * own relay secret (so it must be included in every `/rotate-secret` push), its
 * own sessions and its own audit stream.
 */
interface ExternalIntegrations {

    /**
     * Ids of the external integrations that are enabled and should hold a relay
     * secret right now. An id leaves this set when the user disables it, its
     * app is uninstalled, or its signing certificate changes (paused).
     */
    val enabledIds: StateFlow<Set<String>>

    /** The MCP provider serving [path] (no leading slash), or null. */
    fun providerForPath(path: String): McpServerProvider?

    /** Suspends until [enabledIds] reflects persisted state. */
    suspend fun awaitReady()

    /** No external integrations: the default where nothing is wired. */
    object None : ExternalIntegrations {
        override val enabledIds: StateFlow<Set<String>> =
            MutableStateFlow<Set<String>>(emptySet()).asStateFlow()

        override fun providerForPath(path: String): McpServerProvider? = null

        override suspend fun awaitReady() = Unit
    }
}
