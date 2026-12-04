package com.rousecontext.tunnel.integration

import com.rousecontext.tunnel.BlockedProviderCert
import com.rousecontext.tunnel.CsrGenerator
import com.rousecontext.tunnel.FileProviderBlocklistStore
import com.rousecontext.tunnel.MtlsCertSource
import com.rousecontext.tunnel.MtlsIdentity
import com.rousecontext.tunnel.ProviderBlocklist
import com.rousecontext.tunnel.RelayApiClient
import com.rousecontext.tunnel.RelayApiResult
import com.rousecontext.tunnel.TlsStack
import com.rousecontext.tunnel.createMtlsRelayHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import java.io.File
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Dns
import org.conscrypt.Conscrypt
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout

/**
 * End-to-end HTTP wire-contract tests for [RelayApiClient] against the real
 * Rust relay binary. Each test round-trips through the relay's axum router,
 * Firestore (in-memory stub), and device CA so a wire-format change on
 * either side fails loudly here.
 *
 * The relay's Firebase ID token verification is disabled via
 * `[firebase] verify_tokens = false` so tests can use plausible dummy
 * strings instead of minting real tokens. See [TestRelayManager] and the
 * `FirebaseConfig::verify_tokens` field on the Rust side for why that knob
 * is safe.
 *
 * Skipped when the relay binary has not been built. Build with:
 *   cd relay && cargo build
 */
@Tag("integration")
// Ceiling deliberately stays in the default SAME_THREAD mode. Named reason:
// this class's teardown dumps the relay subprocess's captured output to stderr
// (~76 KB measured on a green run, the largest in the tier), which an abandoned
// test thread would write into Gradle's per-test output store after the ceiling
// had moved on -- the #501/#504 race. Blocked reads stay bounded by
// `IntegrationHttpSupport.SOCKET_READ_TIMEOUT_MS`.
// `SEPARATE_THREAD` is not a module-wide hazard; see `IntegrationHttpSupport`
// for the predicate and the per-class measurements (#600).
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class RelayApiClientIntegrationTest {

    companion object {
        // Use a non-literal hostname so the JDK includes it as SNI in the
        // TLS ClientHello. Plain "localhost" triggers SNI suppression on
        // some JDK paths when it resolves directly to 127.0.0.1, and the
        // relay's SNI router rejects connections with no SNI.
        //
        // The relay derives `base_domain` from `relay_hostname` by stripping
        // a leading "relay." prefix. That leaves `test.internal` as the base
        // domain, which means a device cert CN of `test-device.relay.test.
        // internal` would not strip to a bare `test-device`. We instead
        // override `base_domain` explicitly to `relay.test.internal` so the
        // device CN strips cleanly to `test-device`.
        private const val RELAY_HOSTNAME = "relay.test.internal"
        private const val BASE_DOMAIN = "relay.test.internal"
        private const val DEVICE_SUBDOMAIN = "test-device"
        private const val DUMMY_FIREBASE_TOKEN = "test-firebase-token-ABC"
        private const val DUMMY_FCM_TOKEN = "test-fcm-token-XYZ"
    }

    private lateinit var tempDir: File
    private lateinit var ca: TestCertificateAuthority
    private lateinit var relayManager: TestRelayManager
    private lateinit var baseUrl: String
    private lateinit var httpClient: HttpClient
    private lateinit var api: RelayApiClient

    @BeforeTest
    fun setUp() {
        val relayBinary = findRelayBinary()
        assumeTrue(
            relayBinary.exists() && relayBinary.canExecute(),
            "Relay binary not found. Build with: cd relay && cargo build"
        )

        tempDir = File.createTempFile("relay-api-integration-", "")
        tempDir.delete()
        tempDir.mkdirs()

        ca = TestCertificateAuthority(tempDir, RELAY_HOSTNAME, DEVICE_SUBDOMAIN)
        ca.generate()

        // Hand the test CA to the relay as its device CA so it can issue
        // client certs from the same trust root the tests already trust.
        val deviceCaKeyFile = File(tempDir, "device-ca-key.pem")
        ca.writeCaKey(deviceCaKeyFile)
        val deviceCaCertFile = ca.caCertPemFile()

        val port = findFreePort()
        relayManager = TestRelayManager(
            tempDir,
            RELAY_HOSTNAME,
            deviceCaPaths = deviceCaKeyFile to deviceCaCertFile,
            disableFirebaseVerification = true,
            baseDomainOverride = BASE_DOMAIN
        )
        relayManager.start(port)

        // Keep the hostname as `relay.test.internal` so the TLS ClientHello
        // SNI matches `server.relay_hostname` and routes to the relay API
        // handler. A custom OkHttp DNS override below forces the lookup to
        // 127.0.0.1 (where the relay is listening).
        baseUrl = "https://$RELAY_HOSTNAME:$port"

        val (trustingSsl, trustingTm) = buildTrustingSslContext(ca.caCert)
        httpClient = HttpClient(OkHttp) {
            engine {
                config {
                    sslSocketFactory(trustingSsl.socketFactory, trustingTm)
                    hostnameVerifier { _, _ -> true }
                    dns(Ipv4OnlyDns)
                }
            }
            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        encodeDefaults = true
                    }
                )
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 30_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 30_000
            }
        }
        api = RelayApiClient(baseUrl = baseUrl, httpClient = httpClient)
    }

    @AfterTest
    fun tearDown() {
        if (::httpClient.isInitialized) httpClient.close()
        if (::relayManager.isInitialized) {
            // Print the relay's captured output to stderr so test failures
            // have a chance of being diagnosable without rerunning the
            // subprocess manually.
            System.err.println("--- relay stdout/stderr ---")
            System.err.println(relayManager.capturedOutput())
            System.err.println("--- end relay output ---")
            relayManager.stop()
        }
        if (::tempDir.isInitialized && tempDir.exists()) tempDir.deleteRecursively()
    }

    @Test
    fun `fetchProviderBlocklist serves the relay's file and the app blocks from it`(): Unit =
        runBlocking {
            // The fixture seeds an empty file, as deploys do: an empty list.
            val empty = assertSuccess(api.fetchProviderBlocklist())
            assertTrue(empty.entries.isEmpty(), "empty file must serve an empty list")

            val fp = "ab".repeat(32)
            relayManager.providerBlocklistFile().writeText(
                "[[blocked]]\n" +
                    "sha256_cert_fingerprint = \"${fp.uppercase().chunked(
                        2
                    ).joinToString(":")}\"\n" +
                    "reason = \"integration test\"\n"
            )
            val served = assertSuccess(api.fetchProviderBlocklist())
            assertEquals(listOf(BlockedProviderCert(fp, "integration test")), served.entries)
            assertTrue(served.version != empty.version, "version must change with the list")

            val blocklist = ProviderBlocklist(
                fetcher = api,
                store = FileProviderBlocklistStore(File(tempDir, "app-cache.json")),
                clock = { 0L }
            )
            assertIs<ProviderBlocklist.RefreshResult.Updated>(blocklist.refresh())
            assertTrue(blocklist.isBlocked(fp))

            // A missing file is a relay error (#854), and the app keeps its list.
            assertTrue(relayManager.providerBlocklistFile().delete())
            val missing = api.fetchProviderBlocklist()
            assertIs<RelayApiResult.Error>(missing)
            assertEquals(500, missing.statusCode)
            assertIs<ProviderBlocklist.RefreshResult.Failed>(blocklist.refresh())
            assertTrue(blocklist.isBlocked(fp), "fetch error must keep the last good list")
        }

    @Test
    fun `requestSubdomain returns fqdn and reservation ttl`(): Unit = runBlocking {
        val result = api.requestSubdomain(
            firebaseToken = DUMMY_FIREBASE_TOKEN + "-req-sub"
        )

        val body = assertSuccess(result)
        assertTrue(body.subdomain.isNotBlank(), "subdomain must be non-blank")
        assertEquals(
            BASE_DOMAIN,
            body.baseDomain,
            "base_domain must echo server.base_domain"
        )
        assertEquals(
            "${body.subdomain}.${body.baseDomain}",
            body.fqdn,
            "fqdn must be '{subdomain}.{base_domain}'"
        )
        assertTrue(
            body.reservationTtlSeconds in 30L..3600L,
            "reservation TTL must be sensible, got ${body.reservationTtlSeconds}"
        )
    }

    @Test
    fun `register consumes active reservation from requestSubdomain`(): Unit = runBlocking {
        val firebaseToken = DUMMY_FIREBASE_TOKEN + "-reservation-consume"
        val reserved = assertSuccess(api.requestSubdomain(firebaseToken = firebaseToken))

        val reg = assertSuccess(
            api.register(
                firebaseToken = firebaseToken,
                fcmToken = DUMMY_FCM_TOKEN,
                integrationIds = emptyList()
            )
        )

        assertEquals(
            reserved.subdomain,
            reg.subdomain,
            "register must adopt the reserved subdomain instead of generating a new one"
        )
    }

    @Test
    fun `register returns subdomain relay host and per-integration secrets`(): Unit = runBlocking {
        val integrations = listOf("health", "notifications")
        val result = api.register(
            firebaseToken = DUMMY_FIREBASE_TOKEN,
            fcmToken = DUMMY_FCM_TOKEN,
            integrationIds = integrations
        )

        val body = assertSuccess(result)
        assertTrue(
            body.subdomain.isNotBlank(),
            "subdomain must be non-blank, was '${body.subdomain}'"
        )
        assertEquals(
            RELAY_HOSTNAME,
            body.relayHost,
            "relayHost must echo server.relay_hostname"
        )
        assertEquals(
            integrations.toSet(),
            body.secrets.keys,
            "secrets map must be keyed by the requested integration ids"
        )
        for (id in integrations) {
            val secret = body.secrets[id]
            assertNotNull(secret, "secret for '$id' must be present")
            assertTrue(
                secret!!.endsWith("-$id"),
                "secret for '$id' must end with '-$id', was '$secret'"
            )
            assertTrue(
                secret.length > id.length + 1,
                "secret for '$id' must have a non-empty adjective prefix, was '$secret'"
            )
        }
    }

    @Test
    fun `register with empty integrations returns no secrets`(): Unit = runBlocking {
        val result = api.register(
            firebaseToken = DUMMY_FIREBASE_TOKEN + "-alt-1",
            fcmToken = DUMMY_FCM_TOKEN,
            integrationIds = emptyList()
        )

        val body = assertSuccess(result)
        assertTrue(body.subdomain.isNotBlank())
        assertEquals(RELAY_HOSTNAME, body.relayHost)
        assertTrue(
            body.secrets.isEmpty(),
            "no secrets expected when integrations list is empty, got ${body.secrets}"
        )
    }

    @Test
    fun `registerCerts returns fully populated cert bundle`(): Unit = runBlocking {
        // Need to register first so the relay has a device record keyed by
        // the (deterministic test) Firebase UID.
        val firebaseToken = DUMMY_FIREBASE_TOKEN + "-register-certs"
        val reg = assertSuccess(
            api.register(
                firebaseToken = firebaseToken,
                fcmToken = DUMMY_FCM_TOKEN,
                integrationIds = listOf("health")
            )
        )

        val csr = CsrGenerator().generate(
            commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
            keyPair = newKeyPair()
        )
        val result = api.registerCerts(csrPem = csr.csrPem, firebaseToken = firebaseToken)

        val body = assertSuccess(result)
        assertEquals(reg.subdomain, body.subdomain)
        assertEquals(RELAY_HOSTNAME, body.relayHost)
        assertPemOrAcmeStub(body.serverCert, "server_cert")
        assertPem(body.clientCert, "CERTIFICATE", "client_cert")
        assertPem(body.relayCaCert, "CERTIFICATE", "relay_ca_cert")
    }

    /**
     * Proof-of-possession (issue #201): once a device has a public key on
     * file from an earlier successful round-2 call, a re-issuance must be
     * signed with the registered private key. Holding a valid Firebase ID
     * token is no longer enough to mint a fresh cert for an attacker-chosen
     * keypair.
     */
    @Test
    fun `registerCerts rejects re-issuance without signature when key on file`(): Unit =
        runBlocking {
            val firebaseToken = DUMMY_FIREBASE_TOKEN + "-reissue-no-sig"
            val reg = assertSuccess(
                api.register(
                    firebaseToken = firebaseToken,
                    fcmToken = DUMMY_FCM_TOKEN,
                    integrationIds = emptyList()
                )
            )
            val firstCsr = CsrGenerator().generate(
                commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
                keyPair = newKeyPair()
            )
            assertSuccess(
                api.registerCerts(csrPem = firstCsr.csrPem, firebaseToken = firebaseToken)
            )

            // Second call with a fresh attacker-controlled keypair. No
            // signature field: the relay must reject with 403.
            val attackerCsr = CsrGenerator().generate(
                commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
                keyPair = newKeyPair()
            )
            val result = api.registerCerts(
                csrPem = attackerCsr.csrPem,
                firebaseToken = firebaseToken
            )
            val err = result as? RelayApiResult.Error
                ?: fail("Expected Error, was $result")
            assertEquals(403, err.statusCode)
        }

    @Test
    fun `registerCerts accepts re-issuance when signed by registered key`(): Unit = runBlocking {
        val firebaseToken = DUMMY_FIREBASE_TOKEN + "-reissue-signed"
        val reg = assertSuccess(
            api.register(
                firebaseToken = firebaseToken,
                fcmToken = DUMMY_FCM_TOKEN,
                integrationIds = emptyList()
            )
        )
        val regKey = newKeyPair()
        val firstCsr = CsrGenerator().generate(
            commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
            keyPair = regKey
        )
        assertSuccess(
            api.registerCerts(csrPem = firstCsr.csrPem, firebaseToken = firebaseToken)
        )

        // Second round-2 with the same keypair as the first. Sign the new
        // CSR DER with the registered private key so the relay's PoP check
        // passes.
        val reissueCsr = CsrGenerator().generate(
            commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
            keyPair = regKey
        )
        val signature = signCsrDer(regKey, reissueCsr.csrDer)
        val result = api.registerCerts(
            csrPem = reissueCsr.csrPem,
            firebaseToken = firebaseToken,
            signature = signature
        )

        val body = assertSuccess(result)
        assertEquals(reg.subdomain, body.subdomain)
        assertPem(body.clientCert, "CERTIFICATE", "client_cert")
    }

    @Test
    fun `updateSecrets via mTLS returns merged integration secret map`(): Unit = runBlocking {
        // The relay identifies the caller from the mTLS client cert's CN,
        // which must match a subdomain the relay has a device record for.
        // We register first to get a subdomain, then mint a fresh device
        // cert whose CN matches that subdomain so mTLS extraction picks it
        // up when we call /rotate-secret.
        val initialIntegrations = listOf("health")
        val reg = assertSuccess(
            api.register(
                firebaseToken = DUMMY_FIREBASE_TOKEN + "-update-secrets",
                fcmToken = DUMMY_FCM_TOKEN,
                integrationIds = initialIntegrations
            )
        )
        val healthSecret = reg.secrets.getValue("health")
        val subdomain = reg.subdomain

        val keyStoreForSubdomain = ca.createDeviceKeyStore(subdomain)
        val scopedApi = buildMtlsApiClientFor(keyStoreForSubdomain)

        try {
            // Ask for health (already present — must be preserved) +
            // notifications (new — must be freshly minted).
            val requestedIntegrations = listOf("health", "notifications")
            val result = scopedApi.second.updateSecrets(
                subdomain = subdomain,
                integrationIds = requestedIntegrations
            )

            val body = assertSuccess(result)
            assertTrue(body.success, "response.success must be true")
            assertEquals(
                requestedIntegrations.toSet(),
                body.secrets.keys,
                "secrets map must mirror requested integrations after merge-missing"
            )
            assertEquals(
                healthSecret,
                body.secrets["health"],
                "existing 'health' secret must be preserved on merge-missing rotation"
            )
            val notificationsSecret = body.secrets["notifications"]
            assertNotNull(notificationsSecret, "newly-requested 'notifications' must get a secret")
            assertTrue(
                notificationsSecret!!.endsWith("-notifications"),
                "new secret must be in '{adjective}-notifications' form, was '$notificationsSecret'"
            )
            assertTrue(
                notificationsSecret.length > "-notifications".length,
                "new secret must have a non-empty adjective prefix"
            )
        } finally {
            scopedApi.first.close()
        }
    }

    @Test
    fun `updateSecrets with rotateAll replaces every existing secret`(): Unit = runBlocking {
        val reg = assertSuccess(
            api.register(
                firebaseToken = DUMMY_FIREBASE_TOKEN + "-rotate-all",
                fcmToken = DUMMY_FCM_TOKEN,
                integrationIds = listOf("health", "notifications")
            )
        )
        val subdomain = reg.subdomain
        val scopedApi = buildMtlsApiClientFor(ca.createDeviceKeyStore(subdomain))

        try {
            val body = assertSuccess(
                scopedApi.second.updateSecrets(
                    subdomain = subdomain,
                    integrationIds = listOf("health", "notifications"),
                    rotateAll = true
                )
            )
            assertEquals(setOf("health", "notifications"), body.secrets.keys)
            for (id in listOf("health", "notifications")) {
                val fresh = body.secrets.getValue(id)
                assertTrue(fresh.endsWith("-$id"), "new secret '$fresh' must end with -$id")
                assertTrue(
                    fresh != reg.secrets.getValue(id),
                    "rotateAll must replace the existing '$id' secret"
                )
            }
        } finally {
            scopedApi.first.close()
        }
    }

    /**
     * Regression test for issue #237. The app wires [RelayApiClient] through
     * [createMtlsRelayHttpClient] with a lazy [MtlsCertSource] so a single
     * long-lived client can issue both the unauthenticated onboarding calls
     * (`/register`, `/register/certs`) and the mTLS-required follow-up calls
     * (`/rotate-secret`). This test asserts that specific wiring works
     * end-to-end against the real relay — not a hand-rolled mTLS Ktor client
     * sitting alongside the production factory.
     *
     * Pre-bug reproduction: [RelayApiClient.createDefaultClient] had no
     * KeyManager, so the TLS handshake for `/rotate-secret` presented no
     * client cert and the relay returned 401 "Valid client certificate
     * required". The flow here uses the production factory exclusively; a
     * regression on that wiring (e.g. someone reverting AppModule to the
     * default client or removing the lazy KM) fails this test deterministically
     * on the `updateSecrets` call.
     */
    @Test
    fun `createMtlsRelayHttpClient succeeds on register then updateSecrets`(): Unit = runBlocking {
        // Lazy cert holder. Starts empty: the first /register call must still
        // succeed because the relay runs its API TLS in allow_unauthenticated
        // mode, accepting handshakes with no client cert. Onboarding writes
        // into this holder between /register and /rotate-secret.
        val identityHolder = AtomicMtlsIdentityHolder()
        val (trustingSsl, _) = buildTrustingSslContext(ca.caCert)
        val httpClient = createMtlsRelayHttpClient(
            certSource = identityHolder,
            // The same provider the app bundles (#865), OpenJDK build.
            tlsStack = TlsStack { Conscrypt.newProvider() },
            // Conscrypt's own trust manager, as on Android (where the platform
            // one is Conscrypt too). The desktop JDK's SunJSSE trust manager
            // rejects the TLS 1.3 authType "GENERIC" that Conscrypt passes.
            trustManagers = arrayOf(conscryptTrustManager(ca.caCert)),
            configureOkHttp = {
                hostnameVerifier { _, _ -> true }
                dns(Ipv4OnlyDns)
            }
        )

        // Discard the SSLContext we built only for the trust manager — the
        // factory constructs its own from the cert source.
        @Suppress("UNUSED_VARIABLE")
        val unusedSsl = trustingSsl
        val scopedApi = RelayApiClient(baseUrl = baseUrl, httpClient = httpClient)

        try {
            // Phase 1: unauthenticated /register must work with no cert in
            // the source (simulating fresh onboarding).
            val firebaseToken = DUMMY_FIREBASE_TOKEN + "-lazy-wiring"
            val initialIntegrations = listOf("health")
            val reg = assertSuccess(
                scopedApi.register(
                    firebaseToken = firebaseToken,
                    fcmToken = DUMMY_FCM_TOKEN,
                    integrationIds = initialIntegrations
                )
            )
            val healthSecret = reg.secrets.getValue("health")
            val subdomain = reg.subdomain
            assertTrue(
                identityHolder.current() == null,
                "Phase 1 must run with no client cert present in the source"
            )

            // Phase 2: mint a cert via the test CA and install it in the
            // cert source. No HttpClient rebuild. Connection pooling is
            // disabled by the factory so the next request forces a fresh
            // TLS handshake.
            val keyStoreForSubdomain = ca.createDeviceKeyStore(subdomain)
            identityHolder.set(mtlsIdentityFrom(keyStoreForSubdomain))

            // Phase 3: /rotate-secret must succeed — the LazyMtlsKeyManager
            // now hands the cert to the TLS engine on the next handshake.
            val requestedIntegrations = listOf("health", "notifications")
            val result = scopedApi.updateSecrets(
                subdomain = subdomain,
                integrationIds = requestedIntegrations
            )

            val body = assertSuccess(result)
            assertTrue(body.success, "response.success must be true")
            assertEquals(
                requestedIntegrations.toSet(),
                body.secrets.keys,
                "secrets map must mirror requested integrations after merge-missing"
            )
            assertEquals(
                healthSecret,
                body.secrets["health"],
                "existing 'health' secret must be preserved on merge-missing rotation"
            )
        } finally {
            httpClient.close()
        }
    }

    /**
     * Full success-shape /renew over the mTLS-equivalent (signature-only) path.
     *
     * Holds onto the private key generated for the registration CSR so it can sign the
     * renewal CSR DER bytes with SHA256withECDSA -- which is what the relay verifies
     * against the public key stored at registration time. Both CSR generations go through
     * the production [CsrGenerator], so any drift on key type / signature algorithm
     * (issue #173) would surface here as a 403 rather than a success.
     */
    @Test
    fun `renewWithMtls returns full cert bundle on success`(): Unit = runBlocking {
        val firebaseToken = DUMMY_FIREBASE_TOKEN + "-renew-mtls"
        val reg = assertSuccess(
            api.register(
                firebaseToken = firebaseToken,
                fcmToken = DUMMY_FCM_TOKEN,
                integrationIds = emptyList()
            )
        )
        // Round 2: registerCerts populates `public_key` on the device
        // record. We must keep the matching private key so we can produce
        // a signature the relay will accept at renewal time.
        val regKey = newKeyPair()
        val regCsr = CsrGenerator().generate(
            commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
            keyPair = regKey
        )
        assertSuccess(
            api.registerCerts(csrPem = regCsr.csrPem, firebaseToken = firebaseToken)
        )
        val renewCsr = CsrGenerator().generate(
            commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
            keyPair = regKey
        )
        val signature = signCsrDer(regKey, renewCsr.csrDer)

        val result = api.renewWithMtls(
            csrPem = renewCsr.csrPem,
            subdomain = reg.subdomain,
            signature = signature
        )

        val body = assertSuccess(result)
        assertPemOrAcmeStub(body.serverCert, "server_cert")
        assertPem(body.clientCert, "CERTIFICATE", "client_cert")
        assertPem(body.relayCaCert, "CERTIFICATE", "relay_ca_cert")
    }

    /**
     * Full success-shape /renew over the Firebase (expired-cert) path. Same end-to-end
     * crypto story as the mTLS variant: the renewal signature must verify against the
     * public key the relay stored when the registration CSR came in.
     */
    @Test
    fun `renewWithFirebase returns full cert bundle on success`(): Unit = runBlocking {
        val firebaseToken = DUMMY_FIREBASE_TOKEN + "-renew-firebase"
        val reg = assertSuccess(
            api.register(
                firebaseToken = firebaseToken,
                fcmToken = DUMMY_FCM_TOKEN,
                integrationIds = emptyList()
            )
        )
        val regKey = newKeyPair()
        val regCsr = CsrGenerator().generate(
            commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
            keyPair = regKey
        )
        assertSuccess(
            api.registerCerts(csrPem = regCsr.csrPem, firebaseToken = firebaseToken)
        )
        val renewCsr = CsrGenerator().generate(
            commonName = "${reg.subdomain}.$RELAY_HOSTNAME",
            keyPair = regKey
        )
        val signature = signCsrDer(regKey, renewCsr.csrDer)

        val result = api.renewWithFirebase(
            csrPem = renewCsr.csrPem,
            subdomain = reg.subdomain,
            firebaseToken = firebaseToken,
            signature = signature
        )

        val body = assertSuccess(result)
        assertPemOrAcmeStub(body.serverCert, "server_cert")
        assertPem(body.clientCert, "CERTIFICATE", "client_cert")
        assertPem(body.relayCaCert, "CERTIFICATE", "relay_ca_cert")
    }

    // --- helpers ---

    /**
     * Sign [renewCsrDer] under SHA256withECDSA using [registrationKey]. That matches what
     * the relay verifies on /renew: it pulled the public key out of the registration CSR
     * at /register/certs time and expects a signature from the corresponding private half.
     */
    private fun signCsrDer(registrationKey: KeyPair, renewCsrDer: ByteArray): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(registrationKey.private)
        signer.update(renewCsrDer)
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    /** Fresh P-256 keypair for test-owned registration/renewal flows. */
    private fun newKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    private fun <T> assertSuccess(result: RelayApiResult<T>): T {
        when (result) {
            is RelayApiResult.Success -> return result.data
            is RelayApiResult.Error -> fail(
                "Relay returned error: status=${result.statusCode} message=${result.message}"
            )
            is RelayApiResult.RateLimited -> fail(
                "Relay rate-limited: retryAfter=${result.retryAfterSeconds}"
            )
            is RelayApiResult.NetworkError -> fail("Network error: ${result.cause}")
        }
    }

    private fun assertPem(pem: String, label: String, fieldName: String) {
        assertTrue(pem.isNotBlank(), "$fieldName must be non-blank")
        val header = "-----BEGIN $label-----"
        val footer = "-----END $label-----"
        assertTrue(pem.contains(header), "$fieldName must contain '$header', was:\n$pem")
        assertTrue(pem.contains(footer), "$fieldName must contain '$footer', was:\n$pem")
    }

    /**
     * The relay's ACME issuer is stubbed in test mode and returns the literal
     * string "stub-cert" instead of a real Let's Encrypt cert. Accept that
     * exact stub OR a real PEM, but fail loudly on anything else — in
     * particular on an empty string, which would indicate a schema drift
     * that silently serialized the field away.
     */
    private fun assertPemOrAcmeStub(pem: String, fieldName: String) {
        assertTrue(pem.isNotBlank(), "$fieldName must be non-blank")
        if (pem == "stub-cert") return
        assertPem(pem, "CERTIFICATE", fieldName)
    }

    private fun buildMtlsApiClientFor(keyStore: KeyStore): Pair<HttpClient, RelayApiClient> {
        val (ssl, tm) = buildMtlsSslContext(keyStore, ca.caCert)
        val client = HttpClient(OkHttp) {
            engine {
                config {
                    sslSocketFactory(ssl.socketFactory, tm)
                    hostnameVerifier { _, _ -> true }
                    dns(Ipv4OnlyDns)
                }
            }
            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        encodeDefaults = true
                    }
                )
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 30_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 30_000
            }
        }
        return client to RelayApiClient(baseUrl = baseUrl, httpClient = client)
    }

    private fun buildTrustingSslContext(
        caCert: X509Certificate
    ): Pair<SSLContext, X509TrustManager> {
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType())
        trustStore.load(null, null)
        trustStore.setCertificateEntry("ca", caCert)
        val tmf = javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
        )
        tmf.init(trustStore)
        val tm = tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), null)
        return ctx to tm
    }

    private fun conscryptTrustManager(caCert: X509Certificate): X509TrustManager {
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType())
        trustStore.load(null, null)
        trustStore.setCertificateEntry("ca", caCert)
        val provider = Conscrypt.newProviderBuilder().provideTrustManager(true).build()
        val tmf = javax.net.ssl.TrustManagerFactory.getInstance("PKIX", provider)
        tmf.init(trustStore)
        return tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
    }

    private fun buildMtlsSslContext(
        deviceKeyStore: KeyStore,
        caCert: X509Certificate
    ): Pair<SSLContext, X509TrustManager> {
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(
            javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()
        )
        kmf.init(deviceKeyStore, TestCertificateAuthority.STORE_PASS.toCharArray())

        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType())
        trustStore.load(null, null)
        trustStore.setCertificateEntry("ca", caCert)
        val tmf = javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
        )
        tmf.init(trustStore)
        val tm = tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, arrayOf(tm), null)
        return ctx to tm
    }

    /**
     * Force every hostname to resolve to 127.0.0.1. The relay only binds
     * IPv4 loopback, so if we let JDK pick ::1 for "localhost" (default on
     * dual-stack hosts) the connect blows up before we ever hit the relay.
     */
    private object Ipv4OnlyDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("127.0.0.1"))
    }

    /**
     * Thread-safe mutable [MtlsCertSource] for driving the #237 regression
     * test through the "no cert → cert present" transition inside a single
     * HttpClient. Writes from the test coroutine are picked up on the next
     * TLS handshake since the OkHttp factory is configured with no idle
     * connection pool.
     */
    private class AtomicMtlsIdentityHolder : MtlsCertSource {
        @Volatile
        private var identity: MtlsIdentity? = null

        override fun current(): MtlsIdentity? = identity

        fun set(value: MtlsIdentity) {
            identity = value
        }
    }

    /**
     * Convert a PKCS12 [KeyStore] (as produced by
     * [TestCertificateAuthority.createDeviceKeyStore]) into an
     * [MtlsIdentity] suitable for the [MtlsCertSource]. Mirrors what
     * `FileMtlsCertSource` does at runtime: extract the private key + cert
     * chain and hand them to the KeyManager verbatim.
     */
    private fun mtlsIdentityFrom(keyStore: KeyStore): MtlsIdentity {
        val alias = keyStore.aliases().toList()
            .firstOrNull { keyStore.isKeyEntry(it) }
            ?: fail("Key store has no key entry: ${keyStore.aliases().toList()}")
        val privateKey = keyStore.getKey(alias, TestCertificateAuthority.STORE_PASS.toCharArray())
            as? java.security.PrivateKey
            ?: fail("Expected private key entry at alias '$alias'")
        val chain = keyStore.getCertificateChain(alias)?.map { it as X509Certificate }
            ?: fail("No certificate chain for alias '$alias'")
        return MtlsIdentity(privateKey = privateKey, certChain = chain)
    }
}
