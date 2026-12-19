package com.artflow.studio.data

import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.data.export.TimelapseRecorder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

class TimelapseSamplingTest {
    @Test fun thirtySecondExportSpreadsFramesFromFirstToLast() {
        val files = List(10) { File("$it.jpg") }
        val picked = TimelapseRecorder.sampled(files, 4)
        assertEquals(listOf("0.jpg", "3.jpg", "6.jpg", "9.jpg"), picked.map { it.name })
        assertEquals(files, TimelapseRecorder.sampled(files, 20))
    }

    @Test
    fun rotatingToPortraitKeepsSquareMarksSquareAndAddsWhiteSideMargins() =
        runBlocking {
            val black = 0xFF000000.toInt()
            val red = 0xFFFF0000.toInt()
            val portrait = PixelBuffer.filled(64, 128, black)
            portrait.drawInto(PixelBuffer.filled(32, 32, red), 16, 48)

            val frame = TimelapseRecorder.fitVideoFrame(portrait, 128, 64)

            assertEquals(128, frame.width)
            assertEquals(64, frame.height)
            val expected = PixelBuffer.filled(128, 64, 0xFFFFFFFF.toInt())
            expected.drawInto(PixelBuffer.filled(32, 64, black), 48, 0)
            expected.drawInto(PixelBuffer.filled(16, 16, red), 56, 24)
            assertArrayEquals(expected.pixels, frame.pixels)
        }

    @Test
    fun aWideCropKeepsBothEdgesAndCentersBetweenWhiteBars() =
        runBlocking {
            val cropped = PixelBuffer.filled(32, 10, 0xFF0000FF.toInt())
            cropped.pixels[0] = 0xFFFF0000.toInt()
            cropped.pixels[cropped.pixels.lastIndex] = 0xFF00FF00.toInt()

            val frame = TimelapseRecorder.fitVideoFrame(cropped, 48, 32)

            // The 48 x 15 image leaves an odd 17 rows of padding, eight above and nine below.
            val expected = PixelBuffer.filled(48, 32, 0xFFFFFFFF.toInt())
            expected.drawInto(cropped.scaled(48, 15), 0, 8)
            assertArrayEquals(expected.pixels, frame.pixels)
        }

    @Test
    fun unchangedGeometryReusesTheDecodedFrame() =
        runBlocking {
            val frame = PixelBuffer.filled(128, 64, 0xFF556677.toInt())
            assertSame(frame, TimelapseRecorder.fitVideoFrame(frame, 128, 64))
        }
}
