package com.rousecontext.app.session

import com.rousecontext.mcp.core.SniPolicy
import com.rousecontext.tunnel.CertificateStore

/**
 * The production [SniPolicy] (#812): an integration's secret is the one the
 * [store] holds for it.
 *
 * The guard asks on every request, so the parsed secrets are cached rather
 * than read from disk each time (#895). The cache is keyed on the store's
 * [CertificateStore.integrationSecretsRevision], read before the secrets, so
 * a rotation or wipe takes effect on the very next lookup. A store that
 * reports no revision is read every time.
 *
 * Only a successful read is cached. A `null` from the store means no secrets
 * file, or one it could not read or parse, and a thrown read is a failure
 * too; neither is cached, so a transient failure heals on the next request
 * instead of answering 421 until the next rotation.
 *
 * Lock-free: two callers racing on a stale cache both re-read, which is
 * harmless, and each publishes a consistent (revision, secrets) pair.
 */
class CachingSniPolicy(private val store: CertificateStore) : SniPolicy {

    private class Snapshot(val revision: Long, val secrets: Map<String, String>)

    @Volatile
    private var cached: Snapshot? = null

    override suspend fun secretForIntegration(integration: String): String? =
        currentSecrets()?.get(integration)

    private suspend fun currentSecrets(): Map<String, String>? {
        val revision = store.integrationSecretsRevision()
            ?: return store.getIntegrationSecrets()
        cached?.takeIf { it.revision == revision }?.let { return it.secrets }
        val secrets = store.getIntegrationSecrets() ?: return null
        cached = Snapshot(revision, secrets)
        return secrets
    }
}
