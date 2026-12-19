package com.artflow.studio.core.export

import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.color.IccProfile
import com.artflow.studio.core.pixels.PixelBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.zip.DeflaterOutputStream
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
        val wrapped = ApngEncoder.encode(encoded, durations, loops = 1)
        assertArrayEquals(withAnimationProfile(wrapped, profile), output.toByteArray())
    }

    /** The wrapper preserves the still PNG's ICC bytes. Only the streaming path uses the compact table. */
    private fun withAnimationProfile(
        wrapped: ByteArray,
        profile: ColorProfile,
    ): ByteArray {
        val input = ByteBuffer.wrap(wrapped)
        input.position(8) // PNG signature
        assertEquals(13, input.int)
        input.position(input.position() + 4 + 13 + 4) // IHDR type, payload and CRC
        val offset = input.position()
        val length = input.int
        assertEquals("iCCP", ByteArray(4).also { input.get(it) }.decodeToString())
        val tail = input.position() + length + 4
        val payload = ByteArrayOutputStream()
        payload.write(profile.label.toByteArray(Charsets.ISO_8859_1))
        payload.write(byteArrayOf(0, 0))
        DeflaterOutputStream(payload).use { it.write(requireNotNull(IccProfile.forProfile(profile, compact = true))) }
        val expected = ByteArrayOutputStream()
        expected.write(wrapped, 0, offset)
        PngCodec.chunk(DataOutputStream(expected), "iCCP", payload.toByteArray())
        expected.write(wrapped, tail, wrapped.size - tail)
        return expected.toByteArray()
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
