package com.rousecontext.tunnel.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Self-tests for the admin-port probe in [TestRelayFixture.start] (#838).
 *
 * The relay port is probed and released by the caller before `start` probes
 * the admin port, so an ephemeral-port probe can hand back the relay port a
 * second time. The relay then fails to bind its admin server with "Address
 * already in use". [findFreePortExcluding] must re-pick in that case.
 */
class FindFreePortTest {

    @Test
    fun `re-picks when the probe returns an excluded port`() {
        val probes = ArrayDeque(listOf(40659, 40659, 41000))

        val port = findFreePortExcluding(40659) { probes.removeFirst() }

        assertEquals(41000, port)
        assertEquals(0, probes.size, "should have probed until the port differed")
    }

    @Test
    fun `returns the first probe when it is not excluded`() {
        val port = findFreePortExcluding(40659) { 41000 }

        assertEquals(41000, port)
    }

    @Test
    fun `fails loudly instead of looping forever`() {
        assertThrows<IllegalStateException> {
            findFreePortExcluding(40659) { 40659 }
        }
    }

    @Test
    fun `real probe never returns the excluded port`() {
        val relayPort = findFreePort()

        repeat(50) {
            assertNotEquals(relayPort, findFreePortExcluding(relayPort))
        }
    }
}
