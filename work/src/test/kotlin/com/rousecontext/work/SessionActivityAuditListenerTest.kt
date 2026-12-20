package com.rousecontext.work

import com.rousecontext.mcp.core.AuditListener
import com.rousecontext.mcp.core.McpRequestEvent
import com.rousecontext.mcp.core.ToolCallEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SessionActivityAuditListenerTest {

    private val delegate = object : AuditListener {
        override suspend fun onToolCall(event: ToolCallEvent) = Unit
    }

    @Test
    fun `completed MCP request counts as activity but not as substantive`() = runBlocking {
        val tracker = SessionActivityTracker()
        val listener = SessionActivityAuditListener(delegate, tracker)
        val before = tracker.activity.value

        listener.onRequest(
            McpRequestEvent(
                sessionId = "health",
                providerId = "health",
                timestamp = 0L,
                method = "tools/list",
                params = null,
                resultBytes = 10,
                durationMs = 1L
            )
        )

        assertEquals(before + 1, tracker.activity.value)
        assertFalse("discovery alone is not substantive (#921)", tracker.isSubstantive())
    }
}
