package com.rousecontext.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The published (release) library must trust ONLY the release and Play
 * app-signing keys: the debug keystore is not a production secret.
 */
class ReleaseVariantPinsTest {

    private val debugKey = "66b58631fcbbe06258e4caafca7b5251ea04eb7126901618ba586c9277dc4eb5"

    @Test
    fun `the release library pins exactly release and Play`() {
        assertEquals(
            setOf(
                McpProviderContract.ROUSE_RELEASE_CERT_SHA256,
                McpProviderContract.ROUSE_PLAY_APP_SIGNING_CERT_SHA256
            ),
            McpProviderContract.ROUSE_SIGNING_CERT_SHA256
        )
    }

    @Test
    fun `debug-signed Rouse is refused by the release library`() {
        assertFalse(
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
    fun `the release library accepts only the release bind permission`() {
        assertEquals(
            setOf(McpProviderContract.PERMISSION_BIND_MCP_PROVIDER),
            McpProviderContract.BIND_PERMISSIONS
        )
    }
}
