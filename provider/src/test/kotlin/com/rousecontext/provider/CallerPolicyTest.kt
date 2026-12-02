package com.rousecontext.provider

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerPolicyTest {

    private val myUid = 10_100
    private val rouseUid = 10_200
    private val rouseDefinition = PermissionDefinition(
        packageName = "com.rousecontext",
        isSignatureLevel = true
    )
    private val releaseKey = McpProviderContract.ROUSE_RELEASE_CERT_SHA256
    private val playKey = McpProviderContract.ROUSE_PLAY_APP_SIGNING_CERT_SHA256
    private val strangerKey = "00".repeat(32)

    private fun trusted(
        callingUid: Int = rouseUid,
        holdsPermission: Boolean = true,
        definition: PermissionDefinition? = rouseDefinition,
        callerPackages: List<String> = listOf("com.rousecontext"),
        signing: SigningCerts? = SigningCerts(listOf(releaseKey), hasMultipleSigners = false)
    ) = CallerPolicy.isTrusted(
        callingUid = callingUid,
        myUid = myUid,
        callerHoldsPermission = holdsPermission,
        definition = definition,
        callerPackages = callerPackages,
        definerSigning = signing
    )

    @Test
    fun `Rouse signed with the pinned release key is trusted`() {
        assertTrue(trusted())
    }

    @Test
    fun `Rouse installed from Play, signed with the pinned app-signing key, is trusted`() {
        assertTrue(trusted(signing = SigningCerts(listOf(playKey), hasMultipleSigners = false)))
    }

    @Test
    fun `the debug package signed with a key pinned in this build is trusted`() {
        // Variant-agnostic: whichever keys this build pins, a pinned one works
        // for the debug package name too. Debug-key specifics are in testDebug.
        assertTrue(
            trusted(
                definition = PermissionDefinition("com.rousecontext.debug", true),
                callerPackages = listOf("com.rousecontext.debug")
            )
        )
    }

    @Test
    fun `the provider's own uid is trusted`() {
        assertTrue(
            trusted(
                callingUid = myUid,
                holdsPermission = false,
                definition = null,
                callerPackages = emptyList(),
                signing = null
            )
        )
    }

    @Test
    fun `a Rouse package name signed with an unpinned key is rejected`() {
        // An impostor published as com.rousecontext(.debug) under its own key,
        // on a device without the real Rouse, passes every check but this one.
        assertFalse(trusted(signing = SigningCerts(listOf(strangerKey), false)))
        assertFalse(
            trusted(
                definition = PermissionDefinition("com.rousecontext.debug", true),
                callerPackages = listOf("com.rousecontext.debug"),
                signing = SigningCerts(listOf(strangerKey), false)
            )
        )
    }

    @Test
    fun `rejected when the signing certificates cannot be read`() {
        assertFalse(trusted(signing = null))
        assertFalse(trusted(signing = SigningCerts(emptyList(), false)))
    }

    @Test
    fun `a rotated key whose lineage includes a pinned key is trusted`() {
        // Single signer, v3 rotation: history is oldest-first, current last.
        assertTrue(trusted(signing = SigningCerts(listOf(releaseKey, strangerKey), false)))
    }

    @Test
    fun `multiple signers are trusted only if every signer is pinned`() {
        assertFalse(trusted(signing = SigningCerts(listOf(releaseKey, strangerKey), true)))
        assertTrue(trusted(signing = SigningCerts(listOf(releaseKey, playKey), true)))
    }

    @Test
    fun `fingerprints compare case-insensitively and ignore colons`() {
        val colonUpper = releaseKey.uppercase().chunked(2).joinToString(":")
        assertTrue(trusted(signing = SigningCerts(listOf(colonUpper), false)))
    }

    @Test
    fun `a caller without the permission is rejected`() {
        assertFalse(trusted(holdsPermission = false))
    }

    @Test
    fun `rejected when the permission is not defined at all (Rouse not installed)`() {
        assertFalse(trusted(definition = null))
    }

    @Test
    fun `rejected when another app squatted the permission name before Rouse was installed`() {
        assertFalse(
            trusted(
                definition = PermissionDefinition("com.evil.squatter", isSignatureLevel = false),
                callerPackages = listOf("com.evil.squatter")
            )
        )
        assertFalse(
            trusted(
                definition = PermissionDefinition("com.evil.squatter", isSignatureLevel = true),
                callerPackages = listOf("com.evil.squatter")
            )
        )
    }

    @Test
    fun `rejected when Rouse defines the permission at a weaker protection level`() {
        assertFalse(trusted(definition = PermissionDefinition("com.rousecontext", false)))
    }

    @Test
    fun `rejected when the caller is a different app that shares Rouse's signing key`() {
        assertFalse(trusted(callerPackages = listOf("com.example.samesigner")))
    }
}
