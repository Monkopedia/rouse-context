package com.rousecontext.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Debug builds of the library additionally trust debug-signed Rouse. */
class DebugVariantPinsTest {

    private val debugKey = "66b58631fcbbe06258e4caafca7b5251ea04eb7126901618ba586c9277dc4eb5"

    @Test
    fun `the debug library pins release, Play and the Rouse debug key`() {
        val pinned = McpProviderContract.ROUSE_SIGNING_CERT_SHA256
        assertTrue(debugKey in pinned)
        assertEquals(3, pinned.size)
    }

    @Test
    fun `debug-signed Rouse is trusted by the debug library`() {
        assertTrue(
            CallerPolicy.isTrusted(
                callingUid = 10_200,
                myUid = 10_100,
                callerHoldsPermission = true,
                definition = PermissionDefinition("com.rousecontext.debug", true),
                callerPackages = listOf("com.rousecontext.debug"),
                definerSigning = SigningCerts(listOf(debugKey), hasMultipleSigners = false)
            )
        )
    }

    @Test
    fun `the debug library also accepts the debug Rouse bind permission`() {
        assertEquals(
            setOf(
                "com.rousecontext.permission.BIND_MCP_PROVIDER",
                "com.rousecontext.debug.permission.BIND_MCP_PROVIDER"
            ),
            McpProviderContract.BIND_PERMISSIONS
        )
    }
}
