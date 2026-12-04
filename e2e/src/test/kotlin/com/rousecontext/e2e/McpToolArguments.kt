package com.rousecontext.e2e

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Builds `tools/call` arguments from a tool's advertised `inputSchema` (#876).
 * The built-in test integration's `echo` takes `message`; `:sample-provider`'s
 * takes `text`. The harness must not hard-code either.
 */
object McpToolArguments {

    /** The `inputSchema` of [name] in a `tools/list` result's `tools` array. */
    fun inputSchema(tools: JsonArray, name: String): JsonObject {
        val tool = tools.map { it.jsonObject }
            .firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == name }
        requireNotNull(tool) { "No '$name' tool in tools/list" }
        return tool["inputSchema"]?.jsonObject ?: JsonObject(emptyMap())
    }

    /**
     * Arguments that put [value] in every required property of [inputSchema],
     * or in its first string property when none is required. Every target
     * must be a string property.
     */
    fun stringArguments(inputSchema: JsonObject, value: String): JsonObject {
        val properties = inputSchema["properties"]?.jsonObject ?: JsonObject(emptyMap())
        val stringProperties = properties.filterValues { schema ->
            (schema as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "string"
        }.keys
        val required = inputSchema["required"]?.jsonArray
            ?.map { it.jsonPrimitive.content }
            .orEmpty()
        val targets = required.ifEmpty { stringProperties.take(1) }
        require(targets.isNotEmpty() && targets.all { it in stringProperties }) {
            "Can't fill $inputSchema with a string: needs string properties, got $targets"
        }
        return buildJsonObject { targets.forEach { put(it, value) } }
    }
}
