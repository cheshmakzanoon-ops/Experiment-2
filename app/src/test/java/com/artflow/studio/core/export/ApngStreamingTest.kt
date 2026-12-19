package com.artflow.studio.core.export

import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.pixels.PixelBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import kotlin.random.Random

class ApngStreamingTest {
    @Test
    fun eachFrameIsWrittenInBoundedChunksBeforeTheNextFrameIsRequested() {
        val random = Random(37)
        val frames = List(3) { PixelBuffer(256, 256, IntArray(256 * 256) { random.nextInt() }) }
        val durations = listOf(16, 315, 10_000)
        val profile = ColorProfile.DISPLAY_P3
        val output =
            object : ByteArrayOutputStream() {
                override fun write(
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                ) {
                    assertTrue("Chunk grew to $length bytes", length <= 32 * 1024)
                    super.write(bytes, offset, length)
                }
            }
        var count = 0
        ApngEncoder.write(output, 256, 256, durations, 1, 300, profile, {}) { index ->
            assertEquals(count++, index)
            assertTrue("Previous compressed frame should already be written", output.size() >= 250_000 * index)
            frames[index]
        }
        assertEquals(frames.size, count)
        val encoded = frames.map { PngCodec.encode(it, dpi = 300, profile = profile) }
        assertArrayEquals(ApngEncoder.encode(encoded, durations, loops = 1), output.toByteArray())
    }

    @Test
    fun cancellationDuringRowCompressionStopsBeforeTheNextFrame() {
        val cancellation = CancellationException("Leave the editor")
        var checks = 0
        var requested = 0
        val failure =
            runCatching {
                ApngEncoder.write(
                    ByteArrayOutputStream(),
                    128,
                    128,
                    listOf(100, 200),
                    0,
                    72,
                    ColorProfile.SRGB,
                    checkActive = { if (++checks == 32) throw cancellation },
                ) {
                    requested++
                    PixelBuffer(128, 128)
                }
            }.exceptionOrNull()
        assertSame(cancellation, failure)
        assertEquals(1, requested)
    }
}
