package com.artflow.studio.data.repository.canvas

import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.render.PhysicalPaintPlane

/**
 * One document load or canvas transform reserves all colour and mask planes up front. Each
 * physical tile then needs three complete float arrays, including padding on partial edge tiles.
 * Round each layer up independently, as subsequent edit admission does. The limit is checked
 * before decoding a plane or allocating the next tile of a resampled one.
 */
internal class PhysicalRasterAdmission(
    budget: CanvasRasterBudget,
    private val width: Int,
    private val height: Int,
    colorPlanes: Int,
    reserveTransformWorkspace: Boolean = false,
) {
    private val planeBytes = width.toLong() * height * Int.SIZE_BYTES
    private var remainingPlanes = budget.heapBytes / 3 / planeBytes - colorPlanes

    init {
        if (reserveTransformWorkspace) {
            // The edit and its six intermediate ARGB surfaces share the 60% working limit.
            val workingPlanes = budget.heapBytes / 5 * 3 / planeBytes
            remainingPlanes = minOf(remainingPlanes, workingPlanes - TRANSFORM_SCRATCH_PLANES - colorPlanes)
            require(remainingPlanes >= 0) { "This transformation needs more memory than this device provides" }
        }
    }

    private fun tileLimit(): Int = (remainingPlanes * planeBytes / TILE_BYTES).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    /** A stroke or re-wet operation gets a private target. Reject additional tiles before allocating them. */
    fun editTarget(original: PhysicalPaintPlane?): PhysicalPaintPlane {
        val limit = tileLimit()
        return original?.copy(limit) ?: PhysicalPaintPlane(width, height, limit)
    }

    fun decode(bytes: ByteArray): PhysicalPaintPlane = PhysicalPaintPlane.decodeBinary(bytes, width, height, tileLimit()).also(::account)

    fun unpack(pixels: PixelBuffer): PhysicalPaintPlane = PhysicalPaintPlane.fromPackedPixels(pixels, tileLimit()).also(::account)

    private fun account(plane: PhysicalPaintPlane) {
        remainingPlanes -= (plane.estimatedBytes() + planeBytes - 1) / planeBytes
    }

    private companion object {
        const val TILE_BYTES = PhysicalPaintPlane.TILE_PIXELS * 3L * Float.SIZE_BYTES
        const val TRANSFORM_SCRATCH_PLANES = 6
    }
}
