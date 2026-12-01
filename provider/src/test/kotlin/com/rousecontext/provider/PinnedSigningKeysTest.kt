package com.rousecontext.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the pinned Rouse signing certificates baked into the published contract. */
class PinnedSigningKeysTest {

    @Test
    fun `release key is the one that signs the published v1_0_15 APKs`() {
        // apksigner verify --print-certs rouse-context-1.0.15-{foss,google}.apk
        assertEquals(
            "7cc8d2d568eb3d20a5e190e77baa97b3bde80782dd2576f29088a16c4ce47850",
            McpProviderContract.ROUSE_RELEASE_CERT_SHA256
        )
    }

    @Test
    fun `every pinned fingerprint is a lowercase SHA-256 hex digest`() {
        McpProviderContract.ROUSE_SIGNING_CERT_SHA256.forEach {
            assertTrue(it, it.matches(Regex("[0-9a-f]{64}")))
        }
    }

    @Test
    fun `the pinned set contains release, debug and Play app-signing keys`() {
        val pinned = McpProviderContract.ROUSE_SIGNING_CERT_SHA256
        assertTrue(McpProviderContract.ROUSE_RELEASE_CERT_SHA256 in pinned)
        assertTrue(McpProviderContract.ROUSE_DEBUG_CERT_SHA256 in pinned)
        // DELIBERATELY RED until the Play app-signing certificate is pinned
        // (#855). Play-installed Rouse is signed by Google's app-signing key,
        // not the upload key; without it, Play installs cannot bind providers.
        val play = McpProviderContract.ROUSE_PLAY_APP_SIGNING_CERT_SHA256
        assertNotNull(
            "TODO(#855): pin the Play App Signing certificate SHA-256 " +
                "(Play Console > Test and release > App integrity > App signing)",
            play
        )
        assertTrue(play in pinned)
    }
}
