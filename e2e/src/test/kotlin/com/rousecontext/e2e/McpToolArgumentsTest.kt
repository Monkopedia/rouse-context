package com.rousecontext.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Pure unit test of [McpToolArguments] (#876): no device needed. Run with
 * `./gradlew :e2e:e2eTest -Dadb.host=none --tests '*McpToolArgumentsTest'`.
 */
class McpToolArgumentsTest {

    private fun schema(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `fills the sample provider's required text property`() {
        val args = McpToolArguments.stringArguments(
            schema(
                """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}"""
            ),
            "hi"
        )
        assertEquals(setOf("text"), args.keys)
        assertEquals("hi", args.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `fills the built-in test echo's required message property`() {
        val args = McpToolArguments.stringArguments(
            schema(
                """{"type":"object","properties":{"message":{"type":"string"}},""" +
                    """"required":["message"]}"""
            ),
            "hi"
        )
        assertEquals(setOf("message"), args.keys)
    }

    @Test
    fun `without required properties fills the first string property`() {
        val args = McpToolArguments.stringArguments(
            schema(
                """{"type":"object","properties":{"n":{"type":"integer"},""" +
                    """"value":{"type":"string"}}}"""
            ),
            "hi"
        )
        assertEquals(setOf("value"), args.keys)
    }

    @Test
    fun `refuses a schema with a required non-string property`() {
        assertThrows<IllegalArgumentException> {
            McpToolArguments.stringArguments(
                schema(
                    """{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}"""
                ),
                "hi"
            )
        }
    }

    @Test
    fun `finds a tool's input schema in a tools list`() {
        val tools = Json.parseToJsonElement(
            """[{"name":"other","inputSchema":{}},""" +
                """{"name":"echo","inputSchema":{"properties":{"text":{"type":"string"}}}}]"""
        ).jsonArray
        assertEquals(setOf("properties"), McpToolArguments.inputSchema(tools, "echo").keys)
        assertThrows<IllegalArgumentException> { McpToolArguments.inputSchema(tools, "absent") }
    }
}
