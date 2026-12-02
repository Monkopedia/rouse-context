package com.rousecontext.provider

import android.content.Intent
import android.os.Binder
import android.os.ParcelFileDescriptor
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class McpProviderServiceTest {

    class TestProviderService : McpProviderService() {
        var serversCreated = 0
        override fun createServer(): Server {
            serversCreated++
            return Server(
                Implementation("test", "1.0"),
                ServerOptions(capabilities = ServerCapabilities())
            )
        }
    }

    private val controller = Robolectric.buildService(TestProviderService::class.java).create()
    private val service = controller.get()

    private fun bind(action: String?) = service.onBind(Intent(action))

    @Test
    fun `binding with the provider action returns an IMcpProvider`() {
        val provider = IMcpProvider.Stub.asInterface(bind(McpProviderContract.ACTION_MCP_PROVIDER))
        assertEquals(McpProviderContract.PROTOCOL_VERSION, provider.protocolVersion())
    }

    @Test
    fun `the protocol version is 1`() {
        assertEquals(1, McpProviderContract.PROTOCOL_VERSION)
    }

    @Test
    fun `binding with any other action returns null`() {
        assertNull(bind("com.example.SOMETHING_ELSE"))
    }

    @Test
    fun `connect from an untrusted uid throws SecurityException and starts no session`() {
        val provider = IMcpProvider.Stub.asInterface(bind(McpProviderContract.ACTION_MCP_PROVIDER))
        val file = File.createTempFile("socket", null)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
        ShadowBinder.setCallingUid(android.os.Process.myUid() + 1)
        try {
            provider.connect(pfd)
            fail("connect should reject an untrusted caller")
        } catch (expected: SecurityException) {
            // Nothing defines BIND_MCP_PROVIDER here, so no foreign caller is Rouse.
        } finally {
            ShadowBinder.reset()
            Binder.clearCallingIdentity()
        }
        assertEquals(0, service.serversCreated)
    }

    @Test
    fun `connect after the service is destroyed releases the socket and throws`() {
        // Rouse can hold its binder proxy past an idle unbind, so connect() may
        // land after onDestroy. The handed-over descriptor must be closed (so
        // Rouse sees EOF) and the caller told, not silently leaked.
        val provider = IMcpProvider.Stub.asInterface(bind(McpProviderContract.ACTION_MCP_PROVIDER))
        val file = File.createTempFile("socket", null)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
        controller.destroy()

        try {
            provider.connect(pfd)
            fail("connect after destroy should throw")
        } catch (expected: IllegalStateException) {
            // Expected: the service is gone.
        }

        assertFalse("descriptor was released", pfd.fileDescriptor.valid())
        assertEquals(0, service.serversCreated)
    }
}
