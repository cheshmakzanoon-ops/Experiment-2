package com.artflow.studio.core.render

import com.artflow.studio.core.pixels.PixelBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SparseRakingLightTest {
    @Test
    fun aRidgeAcrossAnEmptyTileBoundaryMatchesTheSameRebasedPreview() {
        val plane = PhysicalPaintPlane(128, 32)
        plane.setCell(63, 10, 0f, 1f, 0f)
        val full = lit(plane)
        val crop = lit(plane.cropped(50, 5, 40, 16))
        assertNotEquals(BASE, crop.getSafe(14, 5))
        assertEquals(crop.getSafe(14, 5), full.getSafe(64, 10))
        assertEquals(1, plane.allocatedTileCount())

        // Allocating the neighboring tile with unrelated wetness cannot affect its lighting.
        plane.setCell(95, 10, 1f, 0f, 0f)
        assertArrayEquals(full.pixels, lit(plane).pixels)
    }

    @Test
    fun ridgesAroundAllFourSidesShadeEachCornerExactlyOnce() {
        val plane = PhysicalPaintPlane(192, 192)
        for (i in 64 until 128) {
            plane.setCell(63, i, 0f, 0.8f, 0f)
            plane.setCell(128, i, 0f, 0.6f, 0f)
            plane.setCell(i, 63, 0f, 0.4f, 0f)
            plane.setCell(i, 128, 0f, -0.5f, 0f)
        }
        val sparse = lit(plane)
        assertEquals(4, plane.allocatedTileCount())
        assertNotEquals(BASE, sparse.getSafe(64, 64))
        assertArrayEquals(lit(withAllTiles(plane)).pixels, sparse.pixels)
    }

    @Test
    fun partialFinalTilesKeepThePhysicalDocumentEdgeUnlit() {
        val plane = PhysicalPaintPlane(66, 66)
        plane.setCell(63, 64, 0f, 1f, 0f)
        plane.setCell(64, 63, 0f, 0.25f, 0f)
        val sparse = lit(plane)
        assertEquals(BASE, sparse.getSafe(65, 64))
        assertEquals(BASE, sparse.getSafe(64, 65))
        assertNotEquals(BASE, sparse.getSafe(64, 64))
        assertArrayEquals(lit(withAllTiles(plane)).pixels, sparse.pixels)
    }

    @Test
    fun cropPreservesAllChannelsAcrossTilesAndClipsAtDocumentEdges() {
        val plane = PhysicalPaintPlane(135, 71)
        plane.setCell(0, 0, 0.1f, -0.2f, 0.3f)
        plane.setCell(63, 63, 0.4f, 0.5f, 0.6f)
        plane.setCell(64, 64, 0.7f, -0.8f, 0.9f)
        plane.setCell(134, 70, 0.8f, 0.7f, 0.6f)
        for ((left, top) in listOf(-1 to -2, 62 to 61, 134 to 70)) {
            val crop = plane.cropped(left, top, 75, 68)
            for (y in 0 until crop.height) {
                for (x in 0 until crop.width) {
                    assertEquals(plane.wetnessAt(x + left, y + top), crop.wetnessAt(x, y), 0f)
                    assertEquals(plane.impastoAt(x + left, y + top), crop.impastoAt(x, y), 0f)
                    assertEquals(plane.pigmentAt(x + left, y + top), crop.pigmentAt(x, y), 0f)
                }
            }
        }
        assertTrue(plane.cropped(135, 0, 1, 1).isEmpty())
        assertTrue(plane.cropped(128, 0, 4, 64).isEmpty())
    }

    private fun lit(plane: PhysicalPaintPlane): PixelBuffer =
        PixelBuffer.filled(plane.width, plane.height, BASE).also { PhysicalPaintEngine.applyRakingLight(it, plane) }

    /** Dense reference with exactly the same heights, including the neighboring zero-height cells. */
    private fun withAllTiles(plane: PhysicalPaintPlane): PhysicalPaintPlane =
        plane.copy().apply {
            for (y in 0 until height step PhysicalPaintPlane.TILE_SIZE) {
                for (x in 0 until width step PhysicalPaintPlane.TILE_SIZE) {
                    setCell(x, y, 1f, impastoAt(x, y), 0f)
                }
            }
        }

    private companion object {
        const val BASE = 0xFF4660A0.toInt()
    }
}
