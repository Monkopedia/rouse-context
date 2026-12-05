package com.rousecontext.app.session

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.app.cert.FileCertificateStore
import com.rousecontext.app.cert.TestAndroidKeyStoreProvider
import com.rousecontext.tunnel.CertificateStore
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #895: the SNI policy runs on every request, so it caches the parsed
 * integration-secrets file instead of reading it each time. Secret rotation
 * must still take effect on the very next request, so the cache is dropped
 * whenever the store reports a change.
 */
@RunWith(RobolectricTestRunner::class)
class CachingSniPolicyTest {

    private lateinit var context: Context
    private lateinit var fileStore: FileCertificateStore

    /** Counts reads of the secrets file through the real store. */
    private class CountingStore(private val inner: CertificateStore) : CertificateStore by inner {
        val reads = AtomicInteger()
        override suspend fun getIntegrationSecrets(): Map<String, String>? {
            reads.incrementAndGet()
            return inner.getIntegrationSecrets()
        }
    }

    /** A store that cannot tell when its secrets change. */
    private class UnversionedStore(private val inner: CertificateStore) :
        CertificateStore by inner {
        val reads = AtomicInteger()
        override fun integrationSecretsRevision(): Long? = null
        override suspend fun getIntegrationSecrets(): Map<String, String>? {
            reads.incrementAndGet()
            return inner.getIntegrationSecrets()
        }
    }

    /** A store whose first secrets read throws, as a transient I/O error would. */
    private class FlakyStore(private val inner: CertificateStore) : CertificateStore by inner {
        private val failuresLeft = AtomicInteger(1)
        override suspend fun getIntegrationSecrets(): Map<String, String>? {
            if (failuresLeft.getAndDecrement() > 0) throw java.io.IOException("transient")
            return inner.getIntegrationSecrets()
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.filesDir.listFiles()?.forEach { it.delete() }
        fileStore = FileCertificateStore(context)
    }

    @Test
    fun `repeated lookups read the secrets file once`() = runBlocking {
        fileStore.storeIntegrationSecrets(mapOf("health" to "brave-health"))
        val store = CountingStore(fileStore)
        val policy = CachingSniPolicy(store)

        repeat(LOOKUPS) {
            assertEquals("brave-health", policy.secretForIntegration("health"))
            assertNull(policy.secretForIntegration("notifications"))
        }

        assertEquals(1, store.reads.get())
    }

    @Test
    fun `a rotated secret takes effect on the next lookup`() = runBlocking {
        fileStore.storeIntegrationSecrets(mapOf("health" to "brave-health"))
        val store = CountingStore(fileStore)
        val policy = CachingSniPolicy(store)
        assertEquals("brave-health", policy.secretForIntegration("health"))

        fileStore.storeIntegrationSecrets(
            mapOf("health" to "calm-health", "notifications" to "quiet-notifications")
        )

        assertEquals("calm-health", policy.secretForIntegration("health"))
        assertEquals("quiet-notifications", policy.secretForIntegration("notifications"))
        assertEquals(2, store.reads.get())
    }

    @Test
    fun `secrets stored after a miss are picked up`() = runBlocking {
        val policy = CachingSniPolicy(fileStore)
        assertNull(policy.secretForIntegration("health"))

        fileStore.storeIntegrationSecrets(mapOf("health" to "brave-health"))

        assertEquals("brave-health", policy.secretForIntegration("health"))
    }

    @Test
    fun `clearing the store takes effect on the next lookup`() = runBlocking {
        TestAndroidKeyStoreProvider.install()
        try {
            fileStore.storeIntegrationSecrets(mapOf("health" to "brave-health"))
            val policy = CachingSniPolicy(fileStore)
            assertEquals("brave-health", policy.secretForIntegration("health"))

            fileStore.clear()

            assertNull(policy.secretForIntegration("health"))
        } finally {
            TestAndroidKeyStoreProvider.uninstall()
        }
    }

    @Test
    fun `a store with no revision is read on every lookup`() = runBlocking {
        fileStore.storeIntegrationSecrets(mapOf("health" to "brave-health"))
        val store = UnversionedStore(fileStore)
        val policy = CachingSniPolicy(store)

        repeat(LOOKUPS) { policy.secretForIntegration("health") }

        assertEquals(LOOKUPS, store.reads.get())
    }

    @Test
    fun `a failed secrets read is not cached`() = runBlocking {
        // FileCertificateStore reports a read or parse failure as null. That
        // must not stick until the next rotation: the next request re-reads.
        val secretsFile = File(context.filesDir, SECRETS_FILE)
        secretsFile.writeText("{not json")
        val policy = CachingSniPolicy(fileStore)
        assertNull(policy.secretForIntegration("health"))

        // The file heals without a store write (no revision bump).
        secretsFile.writeText("{\"health\":\"brave-health\"}")

        assertEquals("brave-health", policy.secretForIntegration("health"))
    }

    @Test
    fun `a thrown secrets read is not cached`() = runBlocking {
        fileStore.storeIntegrationSecrets(mapOf("health" to "brave-health"))
        val policy = CachingSniPolicy(FlakyStore(fileStore))

        val first = runCatching { policy.secretForIntegration("health") }
        assertTrue(first.isFailure)

        assertEquals("brave-health", policy.secretForIntegration("health"))
    }

    private companion object {
        const val LOOKUPS = 5
        const val SECRETS_FILE = "rouse_integration_secrets.json"
    }
}
