package com.artflow.studio.core.render

import com.artflow.studio.core.pixels.IntBounds
import com.artflow.studio.core.pixels.PixelBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TileCacheTest {
    // Every pixel encodes its own canvas position, so misplaced tiles show up.
    private fun render(area: IntBounds): PixelBuffer =
        PixelBuffer(area.width, area.height).also { buffer ->
            for (y in 0 until area.height) {
                for (x in 0 until area.width) buffer.pixels[y * area.width + x] = (area.top + y) * 1000 + area.left + x
            }
        }

    @Test
    fun largeRequestsUseBoundedAlignedBatchesWithoutEvictingHotTiles() {
        val budget = 16L * 16 * Int.SIZE_BYTES * 2
        val cache = TileCache(tileSize = 16, maxBytes = budget)
        val hot = IntBounds(6, 7, 11, 12)
        cache.read("doc", 83, 65, hot, ::render)
        val requests = mutableListOf<IntBounds>()
        val result =
            cache.read("doc", 83, 65, IntBounds(-12, 7, 89, 77)) { area ->
                requests += area
                assertEquals(0, area.left % 16)
                assertEquals(0, area.top % 16)
                assertTrue(area.width.toLong() * area.height * Int.SIZE_BYTES <= budget)
                assertTrue(cache.allocatedBytes <= budget)
                render(area)
            }
        assertArrayEquals(render(IntBounds(0, 7, 82, 64)).pixels, result.pixels)
        assertEquals(15, requests.size)
        assertEquals(1, cache.cachedTileCount)
        assertEquals(budget / 2, cache.allocatedBytes)
        result.pixels.fill(0)
        assertArrayEquals(render(hot).pixels, cache.read("doc", 83, 65, hot) { error("Evicted hot tile") }.pixels)
    }

    @Test
    fun aFailedBatchNeverPublishesAnIncompleteRegionAndTheNextReadCanRetry() {
        val cache = TileCache(tileSize = 8, maxBytes = 0L)
        val area = IntBounds(1, 2, 34, 25)
        val failed =
            runCatching {
                cache.read("doc", 35, 26, area) {
                    if (it.left == 16) PixelBuffer(1, 1) else render(it)
                }
            }
        assertTrue(failed.exceptionOrNull() is IllegalArgumentException)
        assertEquals(0L, cache.allocatedBytes)
        assertArrayEquals(render(area).pixels, cache.read("doc", 35, 26, area, ::render).pixels)
        assertEquals(0, cache.cachedTileCount)
    }

    @Test
    fun mixedRequestsMatchTheReferenceAcrossExactEdgeAndSubTileBudgets() {
        val random = Random(131)
        for (limit in listOf(0L, 1L, 4L, 255L, 256L, 512L, 1024L, 7000L)) {
            val cache = TileCache(tileSize = 8, maxBytes = limit)
            repeat(120) {
                val x = random.nextInt(35)
                val y = random.nextInt(27)
                val area = IntBounds(x, y, random.nextInt(x, 35), random.nextInt(y, 27))
                val actual = cache.read(it / 40, 35, 27, area, ::render)
                assertArrayEquals(render(area).pixels, actual.pixels)
                assertTrue(cache.allocatedBytes in 0L..limit)
            }
        }
    }

    @Test
    fun areasAreRenderedOnceAndReadBackInPlace() {
        val cache = TileCache(tileSize = 16)
        val requests = mutableListOf<IntBounds>()
        val area = IntBounds(5, 7, 40, 20)
        val first =
            cache.read("k", 100, 50, area) {
                requests += it
                render(it)
            }
        assertArrayEquals(render(area).pixels, first.pixels)
        assertEquals(listOf(IntBounds(0, 0, 47, 31)), requests)
        // Inside tiles already filled: nothing is rendered again.
        cache.read("k", 100, 50, IntBounds(10, 10, 30, 30)) {
            requests += it
            render(it)
        }
        assertEquals(1, requests.size)
        // Moving right only renders the new column of tiles.
        val moved =
            cache.read("k", 100, 50, IntBounds(30, 10, 60, 25)) {
                requests += it
                render(it)
            }
        assertEquals(IntBounds(48, 0, 63, 31), requests.last())
        assertArrayEquals(render(IntBounds(30, 10, 60, 25)).pixels, moved.pixels)
    }

    @Test
    fun aNewKeyOrResetStartsOverAndEdgesAreClipped() {
        val cache = TileCache(tileSize = 16)
        var renders = 0
        cache.read("a", 40, 40, IntBounds(0, 0, 10, 10)) {
            renders++
            render(it)
        }
        cache.read("b", 40, 40, IntBounds(0, 0, 10, 10)) {
            renders++
            render(it)
        }
        cache.reset()
        val edge =
            cache.read("b", 40, 40, IntBounds(30, 30, 60, 60)) {
                renders++
                render(it)
            }
        assertEquals(3, renders)
        assertEquals(10, edge.width)
        assertArrayEquals(render(IntBounds(30, 30, 39, 39)).pixels, edge.pixels)
        cache.release()
        cache.read("b", 40, 40, IntBounds(0, 0, 3, 3)) {
            renders++
            render(it)
        }
        assertEquals(4, renders)
    }
}
