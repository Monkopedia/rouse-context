package com.rousecontext.integrations.external

import com.rousecontext.mcp.core.ToolCallCaps
import com.rousecontext.provider.McpProviderContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolLimitsTest {

    private val ceiling = 4 * 1024 * 1024

    @Test
    fun `per-tool and default limits are parsed`() {
        val limits = ToolLimits.parse(listOf("*=1048576", "get_image=2097152"))
        assertEquals(2_097_152, limits.limitFor("get_image"))
        assertEquals(1_048_576, limits.limitFor("echo"))
    }

    @Test
    fun `no declaration means the ceiling`() {
        assertEquals(ceiling, ToolLimits.parse(emptyList()).limitFor("anything"))
    }

    @Test
    fun `declared values above the ceiling are clamped to it`() {
        val limits = ToolLimits.parse(listOf("*=999999999999", "huge=8388608"))
        assertEquals(ceiling, limits.defaultLimit)
        assertEquals(ceiling, limits.limitFor("huge"))
    }

    @Test
    fun `malformed items are ignored`() {
        val limits = ToolLimits.parse(listOf("nonsense", "=5", "x=", "y=-3", "z=abc", "ok = 10 "))
        assertEquals(10, limits.limitFor("ok"))
        assertEquals(ceiling, limits.limitFor("y"))
        assertTrue(limits.declared.keys == setOf("ok"))
    }

    @Test
    fun `integration ids are ext plus a short stable hash`() {
        val id = ExternalIntegrationIds.forPackage("com.rousecontext.sampleprovider")
        assertTrue(id, Regex("ext-[0-9a-f]{12}").matches(id))
        assertEquals(id, ExternalIntegrationIds.forPackage("com.rousecontext.sampleprovider"))
        assertTrue(id != ExternalIntegrationIds.forPackage("com.example.other"))
    }

    @Test
    fun `the provider ceiling and timeout are the same hard caps built-ins run under (#844)`() {
        assertEquals(
            ToolCallCaps.MAX_RESPONSE_BYTES,
            McpProviderContract.MAX_RESPONSE_BYTES_CEILING
        )
        assertEquals(
            ToolCallCaps.TIMEOUT_MS,
            ExternalProviderPolicy.CALL_TIMEOUT_MS
        )
    }
}
