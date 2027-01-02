package com.rousecontext.app.support

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** The only parts of a tombstone that are ever read out of it. */
data class NativeCrash(val signal: Int, val frames: List<NativeFrame>)

/** A backtrace frame of the crashing thread, still holding device-side strings. */
data class NativeFrame(val relPc: Long, val function: String, val file: String)

/**
 * Reads the signal and the crashing thread's backtrace from a native-crash
 * trace, which since API 31 is a protobuf following AOSP's
 * `system/core/debuggerd/proto/tombstone.proto`.
 *
 * A tombstone also holds registers, memory contents, every thread's name, the
 * command line, open files and logs. Those fields are skipped by length and
 * never decoded (issue #516).
 *
 * This reads a handful of fields rather than adding a protobuf dependency. The
 * input is untrusted: everything is bounds-checked, nesting is fixed at the few
 * levels below, and anything malformed or oversized gives null.
 */
object NativeTombstone {

    /** Real tombstones are well under 1 MB. */
    private const val MAX_BYTES = 4 * 1024 * 1024

    /** The platform unwinds at most 256 frames; the report uses far fewer. */
    private const val MAX_FRAMES = 64

    private const val TOMBSTONE_TID = 6
    private const val TOMBSTONE_SIGNAL = 10
    private const val TOMBSTONE_THREADS = 16
    private const val SIGNAL_NUMBER = 1
    private const val MAP_KEY = 1
    private const val MAP_VALUE = 2
    private const val THREAD_BACKTRACE = 4
    private const val FRAME_REL_PC = 1
    private const val FRAME_FUNCTION = 4
    private const val FRAME_FILE = 6

    fun parse(input: InputStream): NativeCrash? = try {
        readBounded(input)?.let { parseTombstone(ProtoReader(it)) }
    } catch (_: IOException) {
        null
    }

    private fun parseTombstone(tombstone: ProtoReader): NativeCrash {
        var tid = 0L
        var signal = 0L
        val threads = mutableListOf<ProtoReader>()
        tombstone.forEachField { field, varint, message ->
            when {
                field == TOMBSTONE_TID -> tid = varint
                field == TOMBSTONE_SIGNAL && message != null ->
                    message.forEachField { f, v, _ -> if (f == SIGNAL_NUMBER) signal = v }
                field == TOMBSTONE_THREADS && message != null -> threads += message
            }
        }
        return NativeCrash(
            signal.toInt(),
            threads.firstNotNullOfOrNull {
                backtrace(it, tid)
            }.orEmpty()
        )
    }

    /** The backtrace in this `map<uint32, Thread>` entry, or null if it is not [tid]'s. */
    private fun backtrace(mapEntry: ProtoReader, tid: Long): List<NativeFrame>? {
        var key = 0L
        var thread: ProtoReader? = null
        mapEntry.forEachField { field, varint, message ->
            when (field) {
                MAP_KEY -> key = varint
                MAP_VALUE -> thread = message
            }
        }
        if (key != tid) return null
        val frames = mutableListOf<NativeFrame>()
        thread?.forEachField { field, _, message ->
            if (field == THREAD_BACKTRACE && message != null && frames.size < MAX_FRAMES) {
                frames += frame(message)
            }
        }
        return frames
    }

    private fun frame(reader: ProtoReader): NativeFrame {
        var relPc = 0L
        var function = ""
        var file = ""
        reader.forEachField { field, varint, message ->
            when (field) {
                FRAME_REL_PC -> relPc = varint
                FRAME_FUNCTION -> function = message?.text().orEmpty()
                FRAME_FILE -> file = message?.text().orEmpty()
            }
        }
        return NativeFrame(relPc, function, file)
    }

    private fun readBounded(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return out.toByteArray()
            out.write(buffer, 0, count)
            if (out.size() > MAX_BYTES) return null
        }
    }
}

/** Walks protobuf fields in `bytes[position, end)`. Throws [IOException] if malformed. */
private class ProtoReader(
    private val bytes: ByteArray,
    private val start: Int = 0,
    private val end: Int = bytes.size
) {
    /**
     * Calls [visit] with each field's number, its value if it is a varint (else
     * 0), and its contents if it is length-delimited (else null).
     */
    fun forEachField(visit: (field: Int, varint: Long, message: ProtoReader?) -> Unit) {
        val cursor = Cursor(start)
        while (cursor.position < end) {
            val tag = cursor.varint()
            val field = (tag ushr WIRE_TYPE_BITS).toInt()
            when ((tag and WIRE_TYPE_MASK).toInt()) {
                WIRE_VARINT -> visit(field, cursor.varint(), null)
                WIRE_LENGTH_DELIMITED -> {
                    val length = cursor.varint()
                    val from = cursor.position
                    cursor.skip(length)
                    visit(field, 0, ProtoReader(bytes, from, cursor.position))
                }
                WIRE_FIXED64 -> cursor.skip(Long.SIZE_BYTES.toLong())
                WIRE_FIXED32 -> cursor.skip(Int.SIZE_BYTES.toLong())
                else -> throw IOException("unsupported wire type")
            }
        }
    }

    fun text(): String = String(bytes, start, minOf(end - start, MAX_TEXT_BYTES), Charsets.UTF_8)

    private inner class Cursor(var position: Int) {
        fun varint(): Long {
            var result = 0L
            for (shift in 0 until Long.SIZE_BITS step VARINT_BITS) {
                if (position >= end) throw IOException("truncated varint")
                val byte = bytes[position++].toLong()
                result = result or ((byte and VARINT_MASK) shl shift)
                if (byte >= 0) return result
            }
            throw IOException("varint too long")
        }

        fun skip(length: Long) {
            if (length < 0 || length > end - position) throw IOException("length out of range")
            position += length.toInt()
        }
    }

    private companion object {
        const val WIRE_TYPE_BITS = 3
        const val WIRE_TYPE_MASK = 7L
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LENGTH_DELIMITED = 2
        const val WIRE_FIXED32 = 5
        const val VARINT_BITS = 7
        const val VARINT_MASK = 0x7fL
        const val MAX_TEXT_BYTES = 4096
    }
}
