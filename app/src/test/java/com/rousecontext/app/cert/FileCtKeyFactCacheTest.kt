package com.rousecontext.app.cert

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.tunnel.CtKeyFact
import com.rousecontext.tunnel.CtKeyFactCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Issue #754: crt.sh certificate downloads are cached durably by crt.sh id, so each
 * certificate is fetched at most once for the life of the install, across the fresh
 * processes WorkManager usually runs the check in.
 */
@RunWith(RobolectricTestRunner::class)
class FileCtKeyFactCacheTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.filesDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    @Test
    fun `facts survive a new instance (a new process)`() = runBlocking {
        val withTime = CtKeyFact("ab".repeat(32), 1_789_646_935_519L)
        val precert = CtKeyFact("cd".repeat(32), null)
        FileCtKeyFactCache(context).apply {
            put(41, withTime)
            put(42, precert)
        }

        val reopened = FileCtKeyFactCache(context)

        assertEquals(withTime, reopened.get(41))
        assertEquals(precert, reopened.get(42))
        assertNull(reopened.get(43))
    }

    @Test
    fun `cache is bounded, oldest evicted first`() = runBlocking {
        val cache = FileCtKeyFactCache(context)
        repeat(CtKeyFactCache.MAX_ENTRIES + 4) { i ->
            cache.put(i.toLong() + 1, CtKeyFact("%064x".format(i), null))
        }

        val reopened = FileCtKeyFactCache(context)
        assertNull(reopened.get(1))
        assertEquals(
            CtKeyFact("%064x".format(CtKeyFactCache.MAX_ENTRIES + 3), null),
            reopened.get(CtKeyFactCache.MAX_ENTRIES + 4L)
        )
    }

    @Test
    fun `unreadable cache file is treated as empty`() = runBlocking {
        java.io.File(
            context.filesDir,
            "rouse_ct_key_facts.txt"
        ).writeText("garbage\nmore garbage\n")

        assertNull(FileCtKeyFactCache(context).get(1))
    }
}
