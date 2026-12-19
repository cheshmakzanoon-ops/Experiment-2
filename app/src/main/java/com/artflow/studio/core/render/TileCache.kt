package com.artflow.studio.core.render

import com.artflow.studio.core.pixels.IntBounds
import com.artflow.studio.core.pixels.PixelBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * A sparse tile cache filled in tile by tile as areas are asked for, and reused while its key
 * stays the same. The live preview keeps the layers below the one being painted here, so each
 * frame of a stroke composites only that layer and those above it instead of the whole stack.
 *
 * Retained tile pixels never exceed [maxBytes]. Requests too large to retain are assembled
 * directly from bounded batches, leaving the hot tiles available for the next small edit.
 * The caller owns the result. Its pixels and the renderer's scratch buffers are separate.
 */
class TileCache(
    private val tileSize: Int = DEFAULT_TILE,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    init {
        require(tileSize in 1..8192 && maxBytes >= 0L) { "Invalid tile size or cache budget" }
    }

    private var key: Any? = null
    private var canvasWidth = 0
    private var canvasHeight = 0

    /** Access-ordered LRU map from packed `(row, column)` to tile pixels sized to that tile's bounds. */
    private val tiles = LinkedHashMap<Long, IntArray>(INITIAL_MAP_CAPACITY, 0.75f, true)

    /** Total pixel-array bytes currently retained by cached tiles. */
    var allocatedBytes: Long = 0L
        private set

    /** Number of tiles currently retained in the cache. */
    val cachedTileCount: Int
        @Synchronized get() = tiles.size

    /** Tiles rendered since the cache was created; lets tests see what was reused. */
    var renderedTiles = 0
        private set

    @Synchronized
    fun reset() {
        key = null
        tiles.clear()
        allocatedBytes = 0L
    }

    /** Drops all cached tiles immediately, freeing their memory. */
    @Synchronized
    fun release() {
        reset()
        canvasWidth = 0
        canvasHeight = 0
    }

    /**
     * The cached pixels of [area] (in canvas coordinates) for a [width] × [height] canvas. Tiles
     * of [area] not yet filled for [key] are rendered first: [render] gets a tile-aligned area and
     * returns its pixels at that area's size.
     */
    @Synchronized
    fun read(
        key: Any,
        width: Int,
        height: Int,
        area: IntBounds,
        render: (IntBounds) -> PixelBuffer,
    ): PixelBuffer {
        prepare(key, width, height)
        val clipped = IntBounds(max(0, area.left), max(0, area.top), min(width - 1, area.right), min(height - 1, area.bottom))
        require(!clipped.isEmpty) { "The area is outside the canvas" }
        val range = IntBounds(clipped.left / tileSize, clipped.top / tileSize, clipped.right / tileSize, clipped.bottom / tileSize)
        val bounds = pixelBounds(range)
        val bytes = bounds.width.toLong() * bounds.height * Int.SIZE_BYTES
        if (bytes > maxBytes) return renderBatches(range, clipped, render)

        fillMissing(range, render)
        val result = PixelBuffer(clipped.width, clipped.height)
        for (row in range.top..range.bottom) {
            for (column in range.left..range.right) {
                val tile = checkNotNull(tiles[tileKey(column, row)]) { "Missing cached tile ($column, $row)" }
                copyOverlap(tile, tileBounds(column, row), result, clipped)
            }
        }
        return result
    }

    /** Keep calls tile-aligned even when the cache cannot hold a single complete tile. */
    private fun renderBatches(
        range: IntBounds,
        clipped: IntBounds,
        render: (IntBounds) -> PixelBuffer,
    ): PixelBuffer {
        val result = PixelBuffer(clipped.width, clipped.height)
        val capacity = (maxBytes / (tileSize.toLong() * tileSize * Int.SIZE_BYTES)).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val columns = min(range.width, capacity)
        val rows = min(range.height, capacity / columns)
        for (row in range.top..range.bottom step rows) {
            for (column in range.left..range.right step columns) {
                val block = IntBounds(column, row, min(range.right, column + columns - 1), min(range.bottom, row + rows - 1))
                val bounds = pixelBounds(block)
                val pixels = renderChecked(bounds, render)
                copyOverlap(pixels.pixels, bounds, result, clipped)
                renderedTiles += block.width * block.height
            }
        }
        return result
    }

    private fun renderChecked(
        area: IntBounds,
        render: (IntBounds) -> PixelBuffer,
    ): PixelBuffer =
        render(area).also {
            require(it.width == area.width && it.height == area.height) { "Rendered tiles must match the requested area" }
        }

    private fun prepare(
        key: Any,
        width: Int,
        height: Int,
    ) {
        if (canvasWidth != width || canvasHeight != height || this.key != key) {
            tiles.clear()
            allocatedBytes = 0L
            canvasWidth = width
            canvasHeight = height
            this.key = key
        }
    }

    /** Renders the smallest tile-aligned rectangle holding every unfilled tile of the requested range, once. */
    private fun fillMissing(
        range: IntBounds,
        render: (IntBounds) -> PixelBuffer,
    ) {
        var missing: IntBounds? = null
        var additionalBytes = 0L
        for (row in range.top..range.bottom) {
            for (column in range.left..range.right) {
                if (tiles.containsKey(tileKey(column, row))) continue
                val tile = tileBounds(column, row)
                additionalBytes += tile.width.toLong() * tile.height * Int.SIZE_BYTES
                missing =
                    missing?.let {
                        IntBounds(min(it.left, tile.left), min(it.top, tile.top), max(it.right, tile.right), max(it.bottom, tile.bottom))
                    } ?: tile
            }
        }
        val todo = missing ?: return
        reserve(range, additionalBytes)
        val pixels = renderChecked(todo, render)
        for (row in todo.top / tileSize..todo.bottom / tileSize) {
            for (column in todo.left / tileSize..todo.right / tileSize) {
                val tileKey = tileKey(column, row)
                if (tiles.containsKey(tileKey)) continue
                val bounds = tileBounds(column, row)
                val tileData = IntArray(bounds.width * bounds.height)
                for (y in 0 until bounds.height) {
                    val offset = (bounds.top - todo.top + y) * todo.width + bounds.left - todo.left
                    System.arraycopy(pixels.pixels, offset, tileData, y * bounds.width, bounds.width)
                }
                tiles[tileKey] = tileData
                allocatedBytes += tileData.size.toLong() * Int.SIZE_BYTES
                renderedTiles++
            }
        }
    }

    private fun copyOverlap(
        pixels: IntArray,
        source: IntBounds,
        result: PixelBuffer,
        clipped: IntBounds,
    ) {
        val left = max(clipped.left, source.left)
        val width = min(clipped.right, source.right) - left + 1
        for (y in max(clipped.top, source.top)..min(clipped.bottom, source.bottom)) {
            val from = (y - source.top) * source.width + left - source.left
            val to = (y - clipped.top) * result.width + left - clipped.left
            System.arraycopy(pixels, from, result.pixels, to, width)
        }
    }

    /** Evict before allocating. The entire requested range is known to fit, including existing hits. */
    private fun reserve(
        range: IntBounds,
        additionalBytes: Long,
    ) {
        val remaining = maxBytes - additionalBytes
        if (allocatedBytes <= remaining) return
        val iterator = tiles.entries.iterator()
        while (allocatedBytes > remaining && iterator.hasNext()) {
            val entry = iterator.next()
            val row = (entry.key ushr 32).toInt()
            val col = entry.key.toInt()
            if (row in range.top..range.bottom && col in range.left..range.right) continue
            allocatedBytes -= entry.value.size.toLong() * Int.SIZE_BYTES
            iterator.remove()
        }
    }

    private fun pixelBounds(tiles: IntBounds): IntBounds =
        IntBounds(
            tiles.left * tileSize,
            tiles.top * tileSize,
            min(canvasWidth - 1, (tiles.right + 1) * tileSize - 1),
            min(canvasHeight - 1, (tiles.bottom + 1) * tileSize - 1),
        )

    private fun tileBounds(
        column: Int,
        row: Int,
    ): IntBounds =
        IntBounds(
            column * tileSize,
            row * tileSize,
            min(canvasWidth - 1, (column + 1) * tileSize - 1),
            min(canvasHeight - 1, (row + 1) * tileSize - 1),
        )

    private fun tileKey(
        column: Int,
        row: Int,
    ): Long = (row.toLong() shl 32) or (column.toLong() and 0xFFFFFFFFL)

    companion object {
        const val DEFAULT_TILE = 128

        /** 16 MiB limit for retained tile pixels. */
        const val DEFAULT_MAX_BYTES = 16L * 1024L * 1024L

        private const val INITIAL_MAP_CAPACITY = 64
    }
}
