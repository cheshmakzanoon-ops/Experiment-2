package com.artflow.studio.data.export

import com.artflow.studio.core.canvas.CanvasOperations
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportNaming
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.export.FitMode
import com.artflow.studio.core.pixels.ImportMemoryBudget
import com.artflow.studio.core.pixels.IntBounds
import com.artflow.studio.core.pixels.PixelBuffer

/** Additional memory for one frame while the editor's source snapshots are already live. */
internal object AnimationExportMemory {
    const val MESSAGE = "This animation needs too much memory for this device. Reduce the output scale."
    private const val MIB = 1024L * 1024

    fun requireFits(
        frames: List<PixelBuffer>,
        width: Int,
        height: Int,
        options: ExportOptions,
        limitBytes: Long,
        crop: IntBounds? = null,
    ) {
        val available = minOf(limitBytes, ImportMemoryBudget.currentBytes())
        val pixels = width.toLong() * height
        val workspace =
            when (options.format) {
                // One byte per index plus bounded median-cut buckets, sort, cache and LZW dictionary.
                ExportFormat.GIF -> pixels + 6 * MIB
                // Row filter, compressed chunks, zlib workspace and retained ZIP entry metadata.
                ExportFormat.APNG -> MIB
                ExportFormat.FRAME_SEQUENCE -> 2 * MIB + frames.size * 1024L
                // Two transferred rows and one padded YUV 4:2:0 input. Device codec pools vary.
                ExportFormat.MP4 -> {
                    val codedWidth = (width + 1) and -2
                    val codedHeight = (height + 1) and -2
                    MIB + codedWidth * 8L + codedWidth.toLong() * codedHeight * 3 / 2
                }
                else -> error("Unsupported animation format")
            }
        val matte = if (options.flattenOntoBackground && options.format != ExportFormat.MP4) pixels * 4 else 0L
        for (frame in frames) {
            if (crop != null) {
                require(!crop.isEmpty && crop.left >= 0 && crop.top >= 0 && crop.right < frame.width && crop.bottom < frame.height) {
                    "Animation crop must fit every source frame"
                }
            }
            val sourceWidth = crop?.width ?: frame.width
            val sourceHeight = crop?.height ?: frame.height
            val sourceBytes = sourceWidth.toLong() * sourceHeight * 4
            // A selection always needs its own pixels, including when the mask spans the full canvas.
            val cropBytes = if (crop == null) 0L else sourceBytes
            val conversion = if (options.colorProfile != options.outputProfile) sourceBytes else 0L
            val resized = sourceWidth != width || sourceHeight != height
            if (resized) {
                val placement = ExportNaming.applyFit(sourceWidth, sourceHeight, width, height, options.fitMode)
                require(CanvasOperations.isSizeSafe(placement.drawWidth, placement.drawHeight)) { MESSAGE }
                val draw = placement.drawWidth.toLong() * placement.drawHeight * 4
                val fit = if (options.fitMode == FitMode.STRETCH) 0L else pixels * 4
                require(cropBytes + conversion + draw + fit <= available) { MESSAGE }
            }
            val prepared = if (resized) pixels * 4 else conversion
            require(cropBytes + prepared + matte + workspace <= available) { MESSAGE }
        }
    }
}
