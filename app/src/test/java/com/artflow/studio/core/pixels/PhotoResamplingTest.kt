package com.artflow.studio.core.pixels

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CancellationException

class PhotoResamplingTest {
    @Test
    fun nativeSizeAvoidsACopyAndModestReductionsKeepBilinearSampling() {
        val source = PixelBuffer(6, 4, IntArray(24) { (it * 11 shl 24) or (it * 9989) })
        assertSame(source, PhotoResampling.reduce(source, 6, 4) {})
        assertArrayEquals(source.scaled(5, 3).pixels, PhotoResampling.reduce(source, 5, 3) {}.pixels)
        assertArrayEquals(source.scaled(3, 2).pixels, PhotoResampling.reduce(source, 3, 2) {}.pixels)
    }

    @Test
    fun aThinLineAlongEitherEdgeRetainsItsAreaWithoutHiddenBlue() {
        val source = PixelBuffer(8, 4, IntArray(32) { if (it % 8 == 0 || it % 8 == 7) RED else HIDDEN_BLUE })
        val original = source.pixels.copyOf()
        val reduced = PhotoResampling.reduce(source, 2, 1) {}
        assertArrayEquals(intArrayOf(0x40FF0000, 0x40FF0000), reduced.pixels)
        assertArrayEquals(original, source.pixels)
    }

    @Test
    fun fractionalEdgesSplitTheCenterTexelAcrossAllFourDestinations() {
        val source = PixelBuffer.filled(5, 5, HIDDEN_BLUE)
        source.setSafe(2, 2, RED)
        source.setSafe(4, 4, 0xFF00FF00.toInt())
        // Every 2.5 × 2.5 footprint covers one quarter of the red dot. The final footprint
        // also contains one green texel, so it has 20% opacity and a 1:4 red to green ratio.
        val reduced = PhotoResampling.reduce(source, 2, 2) {}
        assertArrayEquals(intArrayOf(0x0AFF0000, 0x0AFF0000, 0x0AFF0000, 0x3333CC00), reduced.pixels)
    }

    @Test
    fun translucentColorsAreWeightedByCoverageAndEmptySamplesAreTransparentBlack() {
        val source =
            PixelBuffer(
                8,
                1,
                intArrayOf(0x80FF0000.toInt(), 0x4000FF00, HIDDEN_BLUE, HIDDEN_BLUE, 0x01FF0000, 0, HIDDEN_BLUE, 0),
            )
        val reduced = PhotoResampling.reduce(source, 2, 1) {}
        assertArrayEquals(intArrayOf(0x30AA5500, 0), reduced.pixels)
        assertEquals(0, PhotoResampling.reduce(PixelBuffer.filled(1, 9, HIDDEN_BLUE), 1, 1) {}.pixels.single())
    }

    @Test
    fun largeFootprintsAccumulateColorProductsBeyondTheIntRange() {
        val source = PixelBuffer.filled(256, 256, -1)
        assertEquals(-1, PhotoResampling.reduce(source, 1, 1) {}.pixels.single())
    }

    @Test
    fun cancellationInsideASingleLargeFootprintLeavesTheSourceUntouched() {
        val source = PixelBuffer.filled(256, 256, RED)
        val original = source.pixels.copyOf()
        val cancelled = CancellationException("Photo import cancelled")
        var calls = 0
        val thrown =
            assertThrows(CancellationException::class.java) {
                PhotoResampling.reduce(source, 1, 1) {
                    if (++calls == 2) throw cancelled
                }
            }
        assertSame(cancelled, thrown)
        assertArrayEquals(original, source.pixels)
    }

    private companion object {
        const val RED = 0xFFFF0000.toInt()
        const val HIDDEN_BLUE = 0x000000FF
    }
}
