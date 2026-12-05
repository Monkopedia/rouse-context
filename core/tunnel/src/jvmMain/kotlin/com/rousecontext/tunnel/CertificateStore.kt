package com.rousecontext.tunnel

/**
 * Platform-agnostic interface for certificate storage.
 *
 * On Android, backed by Android Keystore (hardware-backed HSM).
 * On JVM tests, backed by in-memory stores.
 *
 * Combines identity storage (onboarding/renewal), binary cert access
 * (security monitoring), and fingerprint tracking.
 */
interface CertificateStore {

    // --- Binary cert access (security monitoring) ---

    /** Returns the certificate chain as DER-encoded byte arrays, leaf first. */
    suspend fun getCertChain(): List<ByteArray>?

    /** Returns the private key DER bytes (or a reference handle on Android). */
    suspend fun getPrivateKeyBytes(): ByteArray?

    /** Stores a certificate chain (DER-encoded, leaf first). */
    suspend fun storeCertChain(chain: List<ByteArray>)

    /** Returns the certificate expiry as epoch milliseconds, or null if no cert. */
    suspend fun getCertExpiry(): Long?

    /** Returns SHA-256 fingerprints of known/provisioned certificates. */
    suspend fun getKnownFingerprints(): Set<String>

    /** Stores a certificate fingerprint as known/trusted. */
    suspend fun storeFingerprint(fingerprint: String)

    /**
     * Returns whether the one-shot trust-on-first-sight bootstrap has already
     * fired for this install. Used by [SelfCertVerifier] to distinguish a
     * legitimate pre-#111 migration (marker absent, fingerprints empty) from
     * post-bootstrap corruption (marker present, fingerprints empty), which
     * MUST Alert instead of silently re-trusting whatever cert is presented.
     * See issue #210.
     */
    suspend fun hasFingerprintBootstrapMarker(): Boolean

    /**
     * Record that the one-shot fingerprint bootstrap has completed for this
     * install. Once written, the marker must persist for the lifetime of the
     * install and survive cert renewals; it is only cleared by
     * [clearCertificates] / [clear], which are invoked on a full provisioning
     * rollback where the known-fingerprint set is also dropped. See issue #210.
     */
    suspend fun writeFingerprintBootstrapMarker()

    // --- PEM cert access (onboarding/renewal) ---

    /** Store a PEM-encoded server certificate (ACME, serverAuth - for inner TLS). */
    suspend fun storeCertificate(pemChain: String)

    /** Retrieve the stored PEM-encoded server certificate, or null if none. */
    suspend fun getCertificate(): String?

    /** Store a PEM-encoded client certificate (relay CA, clientAuth - for outer mTLS). */
    suspend fun storeClientCertificate(pemChain: String)

    /** Retrieve the stored PEM-encoded client certificate, or null if none. */
    suspend fun getClientCertificate(): String?

    /** Store the relay CA certificate PEM (issuer of the client cert, for mTLS chain). */
    suspend fun storeRelayCaCert(pem: String)

    /** Retrieve the stored relay CA certificate PEM, or null if none. */
    suspend fun getRelayCaCert(): String?

    /** Store the device subdomain (e.g. "abc123.rousecontext.com"). */
    suspend fun storeSubdomain(subdomain: String)

    /** Retrieve the stored subdomain, or null if not onboarded. */
    suspend fun getSubdomain(): String?

    /**
     * Mark first-run onboarding as finished even when the device is not yet
     * registered (no subdomain). Used by the `foss` flavor's deferred-activation
     * flow (issue #463): a user who skips picking a UnifiedPush distributor
     * completes onboarding and lands on a degraded Home, with registration
     * deferred until a delivery app is chosen. The `google` flavor never sets
     * this — it always registers at the end of onboarding, so [getSubdomain] is
     * the authoritative "onboarded" signal there.
     */
    suspend fun markOnboardingComplete() = Unit

    /**
     * Whether [markOnboardingComplete] has been recorded. Default `false` for
     * implementations that don't persist the flag (e.g. in-memory test fakes).
     */
    suspend fun isOnboardingComplete(): Boolean = false

    /** Store per-integration secrets (e.g. {"health": "brave-health"}). */
    suspend fun storeIntegrationSecrets(secrets: Map<String, String>)

    /** Retrieve the stored integration secrets, or null if not yet assigned. */
    suspend fun getIntegrationSecrets(): Map<String, String>?

    /**
     * A value that changes whenever the stored integration secrets may have
     * changed ([storeIntegrationSecrets], [clear]), so a reader can cache what
     * [getIntegrationSecrets] returned and re-read only when this moves. Read
     * it BEFORE reading the secrets: a write that lands in between then shows
     * up as a newer revision on the next call.
     *
     * `null` (the default) means the implementation cannot tell, and callers
     * must not cache. See #895.
     */
    fun integrationSecretsRevision(): Long? = null

    /** Convenience: look up the secret for a single integration. */
    suspend fun getSecretForIntegration(integration: String): String? =
        getIntegrationSecrets()?.get(integration)

    /**
     * Historical PEM-key storage hook, retained only for the migration window.
     *
     * Issue #200: the device identity key is owned by `DeviceKeyManager` and lives in the
     * hardware-backed Android Keystore; it is never serialised to PEM. Implementations
     * should silently drop whatever PEM is handed in. Callers MUST NOT rely on read-back.
     */
    @Deprecated(
        "Device private key is owned by DeviceKeyManager (Android Keystore, issue #200). " +
            "Use DeviceKeyManager.getOrCreateKeyPair() to obtain the signing key.",
        level = DeprecationLevel.WARNING
    )
    suspend fun storePrivateKey(pemKey: String) = Unit

    /**
     * Historical PEM-key read hook, retained only for the migration window.
     *
     * Issue #200: returns null — the device identity key lives in the Android Keystore
     * and cannot be exported. Callers should use [DeviceKeyManager.getOrCreateKeyPair].
     */
    @Deprecated(
        "Device private key is owned by DeviceKeyManager (Android Keystore, issue #200). " +
            "Use DeviceKeyManager.getOrCreateKeyPair() to obtain the signing key.",
        level = DeprecationLevel.WARNING
    )
    suspend fun getPrivateKey(): String? = null

    /** Remove all stored identity state (for rollback on partial failure). */
    suspend fun clear()

    /**
     * Remove only cert-related state (server cert, client cert, relay CA cert,
     * private key, fingerprints). Leaves the onboarding state (subdomain,
     * integration secrets) intact so a failed cert provisioning does not
     * roll back the user to the Welcome screen.
     *
     * Used by [CertProvisioningFlow] for narrow rollback on storage failures.
     */
    suspend fun clearCertificates()
}
