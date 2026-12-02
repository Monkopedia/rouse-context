package com.rousecontext.sampleprovider

/**
 * A large text document that is never materialised: every character is a pure
 * function of its offset, so `read_big_text` can serve any range of ~11 MB
 * without holding it in memory. ASCII only, so characters equal bytes.
 *
 * Each line is exactly [LINE_WIDTH] characters including its '\n':
 * `"Line 0000042: the quick brown fox …\n"`.
 */
internal object BigText {
    private const val LINE_WIDTH = 100
    private const val LINE_COUNT = 110_000L
    const val LENGTH: Long = LINE_WIDTH * LINE_COUNT
    const val MAX_READ: Int = 1_000_000

    private const val FILLER =
        "the quick brown fox jumps over the lazy dog while the sample provider streams text "

    fun read(offset: Long, length: Int): String {
        val start = offset.coerceIn(0, LENGTH)
        val end = (start + length.coerceIn(0, MAX_READ)).coerceAtMost(LENGTH)
        val out = StringBuilder((end - start).toInt())
        var position = start
        while (position < end) {
            val lineIndex = position / LINE_WIDTH
            val line = line(lineIndex)
            val from = (position - lineIndex * LINE_WIDTH).toInt()
            val to = minOf(LINE_WIDTH.toLong(), end - lineIndex * LINE_WIDTH).toInt()
            out.append(line, from, to)
            position = lineIndex * LINE_WIDTH + to
        }
        return out.toString()
    }

    private fun line(index: Long): String {
        val prefix = "Line %07d: ".format(index + 1)
        val bodyWidth = LINE_WIDTH - 1 - prefix.length
        val shift = (index % FILLER.length).toInt()
        val rotated = FILLER.substring(shift) + FILLER.substring(0, shift)
        val body = (rotated + rotated).substring(0, bodyWidth)
        return prefix + body + "\n"
    }
}
