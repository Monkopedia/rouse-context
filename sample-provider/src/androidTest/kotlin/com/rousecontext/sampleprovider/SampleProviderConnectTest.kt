package com.rousecontext.sampleprovider

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.ServiceTestRule
import com.rousecontext.provider.IMcpProvider
import com.rousecontext.provider.McpProviderContract
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device: bind the real service, hand it one end of a real
 * `ParcelFileDescriptor.createSocketPair()` through `connect()`, and talk MCP
 * over the other end — the exact path Rouse's host takes. The instrumentation
 * runs in the sample's own uid, which [com.rousecontext.provider.CallerPolicy]
 * trusts, so this does not need Rouse installed.
 */
@RunWith(AndroidJUnit4::class)
class SampleProviderConnectTest {

    @get:Rule
    val serviceRule = ServiceTestRule()

    @Test
    fun connectThenCallToolsOverTheSocketPair() = runBlocking {
        val intent = Intent(
            ApplicationProvider.getApplicationContext(),
            SampleProviderService::class.java
        ).setAction(McpProviderContract.ACTION_MCP_PROVIDER)
        val provider = IMcpProvider.Stub.asInterface(serviceRule.bindService(intent))
        assertEquals(McpProviderContract.PROTOCOL_VERSION, provider.protocolVersion())

        val (rouseEnd, providerEnd) = ParcelFileDescriptor.createSocketPair()
        provider.connect(providerEnd)
        providerEnd.close() // the provider holds its own copy now

        val client = Client(Implementation("instrumented-rouse", "1.0"))
        withTimeout(30_000) {
            client.connect(
                StdioClientTransport(
                    input = ParcelFileDescriptor.AutoCloseInputStream(rouseEnd)
                        .asSource().buffered(),
                    output = ParcelFileDescriptor.AutoCloseOutputStream(rouseEnd.dup())
                        .asSink().buffered()
                )
            )
            assertEquals(8, client.listTools().tools.size)
            val echo = client.callTool("echo", mapOf("text" to "over a socketpair"))
            assertEquals("over a socketpair", (echo.content.single() as TextContent).text)
            val big = client.callTool("oversize", emptyMap())
            assertTrue((big.content.single() as TextContent).text!!.length > 4 * 1024 * 1024)
        }
        // Shut the socket down before closing the client: the SDK client's
        // reader is parked in a blocking read() that closing the descriptor
        // does not wake. Rouse's host (#850) must do the same.
        Os.shutdown(rouseEnd.fileDescriptor, OsConstants.SHUT_RDWR)
        client.close()
    }
}
