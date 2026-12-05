package com.rousecontext.app.cert

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.tunnel.CertKeyHistory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Issue #754: [FileCertificateStore] is the durable [CertKeyHistory]. It records the
 * SPKI fingerprint of every certificate it stores (issuance and renewal), keeps them
 * across cert rollback and full resets, and stores fingerprints only.
 */
@RunWith(RobolectricTestRunner::class)
class FileCertificateStoreKeyHistoryTest {

    private lateinit var context: Context
    private lateinit var store: FileCertificateStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.filesDir.listFiles()?.forEach { it.deleteRecursively() }
        store = FileCertificateStore(context)
    }

    @Test
    fun `issuance and renewal both record the leaf SPKI`() = runBlocking {
        val issued = CertTestUtil.generateSelfSignedCert("issued.rousecontext.com")
        val renewed = CertTestUtil.generateSelfSignedCert("renewed.rousecontext.com")

        store.storeCertificate(CertTestUtil.derToPem(issued.encoded))
        store.storeCertificate(CertTestUtil.derToPem(renewed.encoded))

        val keys = (store as CertKeyHistory).entries()
        assertEquals(
            listOf(CertKeyHistory.spkiSha256(issued), CertKeyHistory.spkiSha256(renewed)).toSet(),
            keys.map { it.spkiSha256 }.toSet()
        )
        val issuedRecord = keys.first { it.spkiSha256 == CertKeyHistory.spkiSha256(issued) }
        assertTrue(
            "first-seen must not be later than the cert's notBefore",
            issuedRecord.firstSeenEpochMs <= issued.notBefore.time
        )
    }

    @Test
    fun `history persists across instances and survives rollback`() = runBlocking {
        val cert = CertTestUtil.generateSelfSignedCert("persist.rousecontext.com")
        store.storeCertificate(CertTestUtil.derToPem(cert.encoded))

        store.clearCertificates()
        val reopened = FileCertificateStore(context)

        assertEquals(
            listOf(CertKeyHistory.spkiSha256(cert)),
            reopened.entries().map { it.spkiSha256 }
        )
    }

    @Test
    fun `history file holds fingerprints only, no key or certificate material`() = runBlocking {
        val cert = CertTestUtil.generateSelfSignedCert("material.rousecontext.com")
        store.storeCertificate(CertTestUtil.derToPem(cert.encoded))

        val historyFiles = context.filesDir.listFiles()!!.filter { it.name.contains("key_history") }
        assertEquals(1, historyFiles.size)
        val text = historyFiles.single().readText()
        assertFalse(text.contains("BEGIN"))
        assertTrue(
            "every line is '<64 hex> <epoch ms>': $text",
            text.lines().filter { it.isNotBlank() }.all { Regex("[0-9a-f]{64} \\d+").matches(it) }
        )
    }

    @Test
    fun `record is idempotent and bounded`() = runBlocking {
        repeat(CertKeyHistory.MAX_ENTRIES + 3) { i ->
            store.record("%064x".format(i), 1_000L + i)
            store.record("%064x".format(i), 2_000L + i)
        }

        val entries = store.entries()
        assertEquals(CertKeyHistory.MAX_ENTRIES, entries.size)
        assertEquals(1_003L, entries.first().firstSeenEpochMs)
    }
}
