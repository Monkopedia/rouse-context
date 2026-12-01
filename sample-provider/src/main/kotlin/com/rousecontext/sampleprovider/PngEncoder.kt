package com.rousecontext.sampleprovider

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/**
 * Minimal PNG encoder (8-bit truecolour, no alpha). Pure JVM so the bitmap the
 * `get_image` tool generates is identical on device and in unit tests.
 */
internal object PngEncoder {
    private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    private const val BIT_DEPTH = 8
    private const val COLOR_TYPE_RGB = 2
    private const val BYTES_PER_PIXEL = 3

    /** [pixel] returns 0xRRGGBB for (x, y). */
    fun encodeRgb(width: Int, height: Int, pixel: (Int, Int) -> Int): ByteArray {
        val raw = ByteArrayOutputStream(height * (1 + width * BYTES_PER_PIXEL))
        for (y in 0 until height) {
            raw.write(0) // filter: none
            for (x in 0 until width) {
                val rgb = pixel(x, y)
                raw.write(rgb shr 16 and 0xFF)
                raw.write(rgb shr 8 and 0xFF)
                raw.write(rgb and 0xFF)
            }
        }
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { it.write(raw.toByteArray()) }

        val out = ByteArrayOutputStream()
        out.write(SIGNATURE)
        val header = ByteArrayOutputStream()
        DataOutputStream(header).apply {
            writeInt(width)
            writeInt(height)
            writeByte(BIT_DEPTH)
            writeByte(COLOR_TYPE_RGB)
            writeByte(0) // compression
            writeByte(0) // filter
            writeByte(0) // interlace
        }
        chunk(out, "IHDR", header.toByteArray())
        chunk(out, "IDAT", compressed.toByteArray())
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }
        DataOutputStream(out).apply {
            writeInt(data.size)
            write(typeBytes)
            write(data)
            writeInt(crc.value.toInt())
        }
    }
}
