package com.artflow.studio.core.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Image decoders can stop after the expected pixel count without reading the end-of-information code. */
class GifLzwEndCodeTest {
    // The resets align the shorter, incorrect end code exactly on a byte boundary. Otherwise
    // zero padding can disguise the missing high bit. Check both neighboring lengths as well.
    @Test
    fun endCodeWidensFromNineToTenBits() = checkBoundary(5 * LITERALS_PER_TABLE + 255)

    @Test
    fun endCodeWidensFromTenToElevenBits() = checkBoundary(2 * LITERALS_PER_TABLE + 767)

    @Test
    fun endCodeWidensFromElevenToTwelveBits() = checkBoundary(7 * LITERALS_PER_TABLE + 1791)

    private fun checkBoundary(length: Int) {
        for (size in length - 1..length + 1) {
            // Alternate high and low digits from disjoint alphabets. No adjacent pair repeats,
            // so every data code in the stream must be a single literal.
            val indices =
                ByteArray(size) { index ->
                    val pair = index / 2
                    if (index % 2 == 0) (pair / 128).toByte() else (128 + pair % 128).toByte()
                }
            val bits = BitReader(GifEncoder.LzwCompressor.compress(indices, minCodeSize = 8))
            assertEquals(CLEAR, bits.read(9))
            var literals = 0
            for (index in indices) {
                if (literals == LITERALS_PER_TABLE) {
                    assertEquals(CLEAR, bits.read(12))
                    literals = 0
                }
                assertEquals(index.toInt() and 255, bits.read(widthAfter(literals)))
                literals++
            }
            assertEquals(END, bits.read(widthAfter(literals)))
            assertTrue(bits.remaining in 0..7)
        }
    }

    // With 258 reserved codes the decoder has 257 + n entries after n > 0 literals.
    private fun widthAfter(literals: Int): Int =
        when {
            literals < 255 -> 9
            literals < 767 -> 10
            literals < 1791 -> 11
            else -> 12
        }

    private class BitReader(
        private val bytes: ByteArray,
    ) {
        private var position = 0
        val remaining: Int get() = bytes.size * 8 - position

        fun read(width: Int): Int {
            if (remaining < width) throw AssertionError("At bit $position, expected $width bits but only $remaining remain")
            var value = 0
            repeat(width) { shift ->
                val bit = (bytes[position / 8].toInt() ushr (position % 8)) and 1
                value = value or (bit shl shift)
                position++
            }
            return value
        }
    }

    private companion object {
        const val CLEAR = 256
        const val END = 257
        const val LITERALS_PER_TABLE = 4096 - END
    }
}
