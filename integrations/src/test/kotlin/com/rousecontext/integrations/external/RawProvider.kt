package com.rousecontext.integrations.external

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A misbehaving provider speaking raw JSON-RPC lines over a loopback socket,
 * for behaviour no well-behaved SDK server produces: endless `tools/list`
 * pages, or a provider that stops reading its socket.
 *
 * [onToolsList] answers each `tools/list` with the `result` object to send.
 * With [stopReadingAfterToolsList], the provider answers the first
 * `tools/list` and then never reads again, so Rouse's writes eventually block.
 */
class RawProvider(
    private val scope: CoroutineScope,
    private val stopReadingAfterToolsList: Boolean = false,
    private val onToolsList: (cursor: String?) -> String = { """{"tools":[]}""" }
) : ProviderLinkFactory {

    val handshakeDone = CompletableDeferred<Unit>()

    override suspend fun open(): ProviderLink {
        val (rouseEnd, providerEnd) = FakeProvider.loopbackPair()
        // Tiny buffers so a stalled reader blocks Rouse's write quickly.
        rouseEnd.sendBufferSize = SMALL_BUFFER
        providerEnd.receiveBufferSize = SMALL_BUFFER
        scope.launch(Dispatchers.IO) { serve(providerEnd) }
        return object : ProviderLink {
            override val input: InputStream = object : InputStream() {
                private val delegate = rouseEnd.getInputStream()
                override fun read(): Int = delegate.read()
                override fun read(b: ByteArray, off: Int, len: Int) = delegate.read(b, off, len)
                override fun close() = rouseEnd.close()
            }
            override val output: OutputStream = object : OutputStream() {
                private val delegate = rouseEnd.getOutputStream()
                override fun write(b: Int) = delegate.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)
                override fun flush() = delegate.flush()

                // Like Os.shutdown on the device: wakes a write blocked in the kernel.
                override fun close() = rouseEnd.close()
            }
            override fun onDeath(block: () -> Unit) = Unit
            override fun close() = rouseEnd.close()
        }
    }

    private fun serve(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val out = socket.getOutputStream()
        try {
            var line = reader.readLine()
            while (line != null && handle(Json.parseToJsonElement(line).jsonObject, out)) {
                line = reader.readLine()
            }
        } catch (_: java.io.IOException) {
            // Rouse closed its end.
        } catch (_: InterruptedException) {
            // Test over.
        } finally {
            socket.close()
        }
    }

    /** Answers one message; false to stop reading. */
    private fun handle(message: JsonObject, out: OutputStream): Boolean {
        val id = message["id"]
        when (message["method"]?.jsonPrimitive?.content) {
            "initialize" -> reply(out, id, INIT_RESULT)
            "notifications/initialized" -> handshakeDone.complete(Unit)
            "tools/list" -> {
                val cursor = (message["params"] as? JsonObject)?.get("cursor")
                    ?.jsonPrimitive?.content
                reply(out, id, onToolsList(cursor))
                if (stopReadingAfterToolsList) {
                    // Stall well past every test deadline, then exit.
                    Thread.sleep(STALL_MS)
                    return false
                }
            }
        }
        return true
    }

    private fun reply(out: OutputStream, id: JsonElement?, result: String) {
        out.write(
            """{"jsonrpc":"2.0","id":$id,"result":$result}""".toByteArray() + '\n'.code.toByte()
        )
        out.flush()
    }

    private companion object {
        const val SMALL_BUFFER = 4096
        const val STALL_MS = 20_000L
        const val INIT_RESULT =
            """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},""" +
                """"serverInfo":{"name":"raw","version":"1"}}"""
    }
}
