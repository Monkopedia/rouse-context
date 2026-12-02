package com.rousecontext.sampleprovider

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The sample provider's tools: one per awkward behaviour Rouse's host side has
 * to survive (#849). [tick] is the length of one slow_count "second", [crash]
 * kills the process, and [onHangCancelled] observes hang's cancellation; all
 * three are injectable so tests can run fast and without dying.
 */
class SampleTools(
    private val tick: Duration = 1.seconds,
    private val crash: () -> Unit,
    private val onHangCancelled: () -> Unit = {}
) {
    fun register(server: Server) {
        registerEcho(server)
        registerSlowCount(server)
        registerGetImage(server)
        registerReadBigText(server)
        registerFail(server)
        registerHang(server)
        registerOversize(server)
        registerCrash(server)
    }

    private fun registerEcho(server: Server) {
        server.addTool(
            name = "echo",
            description = "Returns the given text unchanged. Fast and plain.",
            inputSchema = schema("text" to stringProp("Text to echo back"), required = "text")
        ) { request ->
            text(request.arguments.string("text").orEmpty())
        }
    }

    private fun registerSlowCount(server: Server) {
        server.addTool(
            name = "slow_count",
            description = "Counts for N seconds (1-$MAX_SLOW_SECONDS), sending an MCP progress " +
                "notification each second.",
            inputSchema = schema("seconds" to intProp("How many seconds to count"))
        ) { request ->
            val seconds = (request.arguments.int("seconds") ?: DEFAULT_SLOW_SECONDS)
                .coerceIn(1, MAX_SLOW_SECONDS)
            val token = request.meta?.progressToken
            for (i in 1..seconds) {
                delay(tick)
                if (token != null) {
                    notification(
                        ProgressNotification(
                            ProgressNotificationParams(
                                progressToken = token,
                                progress = i.toDouble(),
                                total = seconds.toDouble(),
                                message = "$i of $seconds"
                            )
                        )
                    )
                }
            }
            text("Counted to $seconds.")
        }
    }

    private fun registerGetImage(server: Server) {
        server.addTool(
            name = "get_image",
            description = "Generates a square gradient bitmap and returns it as a PNG image.",
            inputSchema = schema("size" to intProp("Edge length in pixels (8-$MAX_IMAGE_SIZE)"))
        ) { request ->
            val size = (request.arguments.int("size") ?: DEFAULT_IMAGE_SIZE)
                .coerceIn(MIN_IMAGE_SIZE, MAX_IMAGE_SIZE)
            val png = PngEncoder.encodeRgb(size, size) { x, y ->
                val r = x * 255 / (size - 1)
                val g = y * 255 / (size - 1)
                val b = if ((x / 8 + y / 8) % 2 == 0) 200 else 60
                (r shl 16) or (g shl 8) or b
            }
            CallToolResult(
                content = listOf(
                    ImageContent(
                        data = Base64.getEncoder().encodeToString(png),
                        mimeType = "image/png"
                    )
                )
            )
        }
    }

    private fun registerReadBigText(server: Server) {
        server.addTool(
            name = "read_big_text",
            description = "Reads a range of a large (~11 MB) generated text document. " +
                "Returns JSON with text, total_length and next_offset; at most " +
                "${BigText.MAX_READ} characters per call.",
            inputSchema = schema(
                "offset" to intProp("Start offset in characters"),
                "length" to intProp("Number of characters to read")
            )
        ) { request ->
            val offset = request.arguments.long("offset") ?: 0L
            val length = request.arguments.int("length") ?: BigText.MAX_READ
            if (offset < 0 || length < 0) {
                error("offset and length must be non-negative")
            } else {
                val slice = BigText.read(offset, length)
                text(
                    Json.encodeToString(
                        BigTextRange.serializer(),
                        BigTextRange(
                            text = slice,
                            offset = offset,
                            totalLength = BigText.LENGTH,
                            nextOffset = offset + slice.length
                        )
                    )
                )
            }
        }
    }

    private fun registerFail(server: Server) {
        server.addTool(
            name = "fail",
            description = "Always returns an MCP tool error.",
            inputSchema = ToolSchema()
        ) { _ ->
            error("The sample provider failed on purpose.")
        }
    }

    private fun registerHang(server: Server) {
        server.addTool(
            name = "hang",
            description = "Never returns. Ends only when the call is cancelled.",
            inputSchema = ToolSchema()
        ) { _ ->
            try {
                awaitCancellation()
            } finally {
                onHangCancelled()
            }
        }
    }

    private fun registerOversize(server: Server) {
        server.addTool(
            name = "oversize",
            description = "Returns a ${OVERSIZE_BYTES / MIB} MB text response, " +
                "over Rouse's 4 MB cap.",
            inputSchema = ToolSchema()
        ) { _ ->
            text("x".repeat(OVERSIZE_BYTES))
        }
    }

    private fun registerCrash(server: Server) {
        server.addTool(
            name = "crash",
            description = "Kills the sample provider's process in the middle of the call.",
            inputSchema = ToolSchema()
        ) { _ ->
            delay(tick / 2)
            crash()
            // Only reached when the crash hook is a test stand-in.
            error("crash() returned without killing the process")
        }
    }

    @Serializable
    private data class BigTextRange(
        val text: String,
        val offset: Long,
        @kotlinx.serialization.SerialName("total_length") val totalLength: Long,
        @kotlinx.serialization.SerialName("next_offset") val nextOffset: Long
    )

    private companion object {
        const val DEFAULT_SLOW_SECONDS = 5
        const val MAX_SLOW_SECONDS = 60
        const val MIN_IMAGE_SIZE = 8
        const val DEFAULT_IMAGE_SIZE = 256
        const val MAX_IMAGE_SIZE = 1024
        const val MIB = 1024 * 1024
        const val OVERSIZE_BYTES = 5 * MIB

        fun text(value: String) = CallToolResult(content = listOf(TextContent(value)))

        fun error(message: String) =
            CallToolResult(content = listOf(TextContent(message)), isError = true)

        fun JsonObject?.string(key: String): String? = this?.get(key)?.jsonPrimitive?.content

        fun JsonObject?.int(key: String): Int? = this?.get(key)?.jsonPrimitive?.intOrNull

        fun JsonObject?.long(key: String): Long? = this?.get(key)?.jsonPrimitive?.longOrNull

        fun stringProp(description: String) = buildJsonObject {
            put("type", "string")
            put("description", description)
        }

        fun intProp(description: String) = buildJsonObject {
            put("type", "integer")
            put("description", description)
        }

        fun schema(vararg props: Pair<String, JsonObject>, required: String? = null) = ToolSchema(
            properties = buildJsonObject { props.forEach { (k, v) -> put(k, v) } },
            required = listOfNotNull(required)
        )
    }
}
