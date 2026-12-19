package com.artflow.studio.core.pixels

/** Shrinks inserted photos. The caller owns the source, which is returned unchanged at native size. */
internal object PhotoResampling {
    fun reduce(
        source: PixelBuffer,
        width: Int,
        height: Int,
        checkActive: () -> Unit,
    ): PixelBuffer {
        require(width in 1..source.width && height in 1..source.height)
        if (width == source.width && height == source.height) return source
        // Preserve the existing bilinear result for modest reductions. Beyond 2:1, a two-tap
        // filter can skip entire rows or columns of line art between consecutive output pixels.
        if (source.width <= 2 * width && source.height <= 2 * height) return source.scaled(width, height)

        val result = PixelBuffer(width, height)
        for (y in 0 until height) {
            checkActive()
            val top = y * source.height
            for (x in 0 until width) {
                result.pixels[y * width + x] = average(source, x * source.width, top, width, height, checkActive)
            }
        }
        return result
    }

    /**
     * Integrate one output pixel in integer units. Each source texel spans [width] by [height]
     * units, so the output footprint is exactly source.width by source.height, including its
     * fractional edge texels. PixelBuffer bounds keep coordinates in Int and weighted sums in Long.
     */
    private fun average(
        source: PixelBuffer,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        checkActive: () -> Unit,
    ): Int {
        val right = left + source.width
        val bottom = top + source.height
        val firstX = left / width
        val lastX = (right - 1) / width
        val firstY = top / height
        var alpha = 0L
        var red = 0L
        var green = 0L
        var blue = 0L
        for (y in firstY..(bottom - 1) / height) {
            // Even a single output pixel can cover millions of samples.
            if ((y - firstY) % 64 == 63) checkActive()
            val row = y * source.width
            val dy = minOf(bottom, (y + 1) * height) - maxOf(top, y * height)
            for (x in firstX..lastX) {
                val color = source.pixels[row + x]
                val dx = minOf(right, (x + 1) * width) - maxOf(left, x * width)
                val weight = dx.toLong() * dy * (color ushr 24)
                alpha += weight
                red += weight * (color ushr 16 and 255)
                green += weight * (color ushr 8 and 255)
                blue += weight * (color and 255)
            }
        }
        val area = source.size.toLong()
        val opacity = ((alpha + area / 2) / area).toInt()
        if (opacity == 0) return 0
        return Channels.argb(
            opacity,
            ((red + alpha / 2) / alpha).toInt(),
            ((green + alpha / 2) / alpha).toInt(),
            ((blue + alpha / 2) / alpha).toInt(),
        )
    }
}
