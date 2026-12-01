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

    private fun trusted(
        callingUid: Int = rouseUid,
        holdsPermission: Boolean = true,
        definition: PermissionDefinition? = rouseDefinition,
        callerPackages: List<String> = listOf("com.rousecontext")
    ) = CallerPolicy.isTrusted(
        callingUid = callingUid,
        myUid = myUid,
        callerHoldsPermission = holdsPermission,
        definition = definition,
        callerPackages = callerPackages
    )

    @Test
    fun `Rouse holding its own signature permission is trusted`() {
        assertTrue(trusted())
    }

    @Test
    fun `the debug build of Rouse is trusted`() {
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
                callerPackages = emptyList()
            )
        )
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
        // The squatter defines it (any protection level), grants it to itself,
        // and binds. Android enforced only "caller holds the permission".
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
