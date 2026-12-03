package com.rousecontext.app.provider

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rousecontext.integrations.external.AndroidProviderEnvironment
import com.rousecontext.integrations.external.AndroidProviderLinkFactory
import com.rousecontext.integrations.external.DiscoveredProvider
import com.rousecontext.integrations.external.ExternalProviderConnection
import com.rousecontext.integrations.external.ProviderException
import com.rousecontext.provider.IMcpProvider
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rouse (this debug app, `com.rousecontext.debug`) against the REAL installed
 * `:sample-provider` app, across processes: discovery by package manager,
 * bindService, `protocolVersion()`, `connect()` with a real socketpair, the
 * provider's `CallerPolicy` admitting Rouse, and every sample tool through the
 * host-side caps.
 *
 * Needs `com.rousecontext.sampleprovider` (its DEBUG build, which requires the
 * debug Rouse bind permission) installed on the device; skipped otherwise.
 */
@RunWith(AndroidJUnit4::class)
class SampleProviderDeviceTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val empty = JsonObject(emptyMap())
    private lateinit var provider: DiscoveredProvider

    @Before
    fun setUp() {
        val found = AndroidProviderEnvironment(context, scope).find(SAMPLE)
        assumeTrue("$SAMPLE (debug build) must be installed", found != null)
        provider = found!!
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun connection(callTimeoutMs: Long = 30_000) = ExternalProviderConnection(
        providerName = provider.displayName,
        linkFactory = AndroidProviderLinkFactory(
            context,
            provider.component,
            provider.displayName,
            scope
        ),
        scope = scope,
        clientVersion = "device-test",
        toolLimits = { provider.toolLimits },
        callTimeoutMs = callTimeoutMs
    )

    private fun CallToolResult.text() = (content.single() as TextContent).text

    @Test
    fun discoveryReadsTheSampleMetaData() {
        assertEquals("Sample Provider", provider.displayName)
        assertEquals(1, provider.declaredProtocolVersion)
        assertEquals(1_048_576, provider.toolLimits.defaultLimit)
        assertEquals(2_097_152, provider.toolLimits.limitFor("get_image"))
        assertEquals(setOf("tools"), provider.capabilities)
    }

    @Test
    fun callerPolicyAdmitsRouseAcrossProcesses() = runBlocking {
        // A real cross-app connect(): the provider's CallerPolicy checks that
        // the caller holds the bind permission, that com.rousecontext.debug
        // defines it at signature level, that the caller IS that package, and
        // that it is signed by a pinned Rouse key. Any failure would throw
        // SecurityException out of connect() and fail every call below.
        val connection = connection()
        val tools = connection.listTools().map { it.name }
        assertTrue(
            tools.toString(),
            tools.containsAll(
                listOf(
                    "echo",
                    "slow_count",
                    "get_image",
                    "read_big_text",
                    "fail",
                    "hang",
                    "oversize",
                    "crash"
                )
            )
        )
        assertEquals(
            "hello",
            connection.callTool(
                "echo",
                args {
                    put("text", "hello")
                },
                empty
            ).text()
        )
        connection.disconnect()
    }

    @Test
    fun slowCountReportsProgress() = runBlocking {
        val connection = connection()
        val progress = CopyOnWriteArrayList<ProgressNotificationParams>()
        val result = connection.callTool("slow_count", args { put("seconds", 3) }, empty) {
            progress += it
        }
        assertEquals("Counted to 3.", result.text())
        assertEquals(listOf(1.0, 2.0, 3.0), progress.map { it.progress })
        connection.disconnect()
    }

    @Test
    fun getImageCarriesALargeImageOverTheSocket() = runBlocking {
        val connection = connection()
        val image = connection.callTool("get_image", args { put("size", 1024) }, empty)
            .content.single() as ImageContent
        assertEquals("image/png", image.mimeType)
        assertTrue(image.data.startsWith("iVBORw0KGgo")) // base64 of the PNG signature
        Log.i(TAG, "get_image 1024: ${image.data.length} base64 chars")
        assertTrue("expected a big image, got ${image.data.length}", image.data.length > 100_000)
        connection.disconnect()
    }

    @Test
    fun readBigTextReturnsAMegabyteRange() = runBlocking {
        val connection = connection()
        val text = connection.callTool(
            "read_big_text",
            args {
                put("offset", 5_000_000)
                put("length", 1_000_000)
            },
            empty
        ).text()
        assertTrue(text.contains("\"total_length\":11000000"))
        assertTrue(text.length > 1_000_000)
        connection.disconnect()
    }

    @Test
    fun failIsAToolError() = runBlocking {
        val result = connection().callTool("fail", empty, empty)
        assertEquals(true, result.isError)
    }

    @Test
    fun hangTimesOutAndTheSessionSurvives() = runBlocking {
        val connection = connection(callTimeoutMs = 2_000)
        try {
            connection.callTool("hang", empty, empty)
            throw AssertionError("hang must time out")
        } catch (e: ProviderException.TimedOut) {
            assertTrue(e.message!!.contains("Sample Provider didn't respond within 2 seconds"))
        }
        // The timed-out call was cancelled, not left blocking the session.
        assertEquals(
            "after",
            connection.callTool(
                "echo",
                args {
                    put("text", "after")
                },
                empty
            ).text()
        )
        assertTrue(connection.isConnected)
        connection.disconnect()
    }

    @Test
    fun cancellingTheCallerCancelsHang() = runBlocking {
        val connection = connection()
        val call = async { runCatching { connection.callTool("hang", empty, empty) } }
        delay(500)
        call.cancelAndJoin()
        assertEquals(
            "still",
            connection.callTool(
                "echo",
                args {
                    put("text", "still")
                },
                empty
            ).text()
        )
        connection.disconnect()
    }

    @Test
    fun oversizeIsRefusedByTheCap() = runBlocking {
        val connection = connection()
        try {
            connection.callTool("oversize", empty, empty)
            throw AssertionError("oversize must be refused")
        } catch (e: ProviderException.ResponseTooLarge) {
            assertTrue(e.message!!, e.message!!.contains("4194304-byte limit"))
        }
        assertEquals("ok", connection.callTool("echo", args { put("text", "ok") }, empty).text())
        connection.disconnect()
    }

    @Test
    fun crashIsIsolatedAndTheNextCallRebinds() = runBlocking {
        val connection = connection()
        assertEquals(
            "before",
            connection.callTool(
                "echo",
                args {
                    put("text", "before")
                },
                empty
            ).text()
        )
        try {
            connection.callTool("crash", empty, empty)
            throw AssertionError("crash must fail the call")
        } catch (e: ProviderException.Stopped) {
            assertTrue(e.message!!.contains("Sample Provider stopped"))
        }
        // Rouse (this process) is unaffected, and a new call restarts the provider.
        var result: String? = null
        for (attempt in 1..10) {
            result = try {
                connection.callTool("echo", args { put("text", "again") }, empty).text()
            } catch (e: ProviderException) {
                Log.i(TAG, "rebind attempt $attempt: ${e.message}")
                delay(500)
                null
            }
            if (result != null) break
        }
        assertEquals("again", result)
        connection.disconnect()
    }

    @Test
    fun protocolVersionIsReadBeforeConnect() = runBlocking {
        // Bind directly and read the version over Binder, as the host does first.
        val binder = kotlinx.coroutines.CompletableDeferred<android.os.IBinder>()
        val conn = object : android.content.ServiceConnection {
            override fun onServiceConnected(
                n: android.content.ComponentName?,
                s: android.os.IBinder?
            ) {
                binder.complete(s!!)
            }
            override fun onServiceDisconnected(n: android.content.ComponentName?) = Unit
        }
        val intent = android.content.Intent("com.rousecontext.action.MCP_PROVIDER")
            .setComponent(provider.component)
        assertTrue(context.bindService(intent, conn, Context.BIND_AUTO_CREATE))
        try {
            val version = IMcpProvider.Stub.asInterface(binder.await()).protocolVersion()
            assertEquals(1, version)
        } finally {
            context.unbindService(conn)
        }
        assertNotNull(provider.settingsActivity)
    }

    private fun args(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject(block)

    private companion object {
        const val SAMPLE = "com.rousecontext.sampleprovider"
        const val TAG = "SampleProviderDeviceTest"
    }
}
