package com.rousecontext.app.cert

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * atomicWrite below API 26 (#959): java.nio.file does not exist on API 24/25,
 * so the write must go through File.renameTo there. On the JVM java.nio.file
 * is always present, so this cannot reproduce the device crash (Android lint's
 * NewApi check is that gate); it pins that the legacy branch still writes,
 * overwrites, and cleans up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24])
class FileCertificateStoreLegacyApiTest {

    private lateinit var context: Context
    private lateinit var store: FileCertificateStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.filesDir.listFiles()?.forEach { it.delete() }
        store = FileCertificateStore(context)
    }

    @Test
    fun `storeSubdomain round-trips and overwrites on API 24`() = runBlocking {
        store.storeSubdomain("first")
        assertEquals("first", store.getSubdomain())

        store.storeSubdomain("second")
        assertEquals("second", store.getSubdomain())
        assertEquals("second", FileCertificateStore(context).getSubdomain())
    }

    @Test
    fun `atomicWrite leaves no tmp sibling on API 24`() = runBlocking {
        store.storeSubdomain("first")
        store.storeSubdomain("second")

        val tmps = context.filesDir.listFiles()?.filter { it.name.contains(".tmp") }.orEmpty()
        assertTrue("Expected no tmp siblings, got $tmps", tmps.isEmpty())
    }
}
