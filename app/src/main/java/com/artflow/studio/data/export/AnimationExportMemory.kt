package com.artflow.studio.data.export

import com.artflow.studio.core.canvas.CanvasOperations
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportNaming
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.export.FitMode
import com.artflow.studio.core.pixels.ImportMemoryBudget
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
            val conversion = if (options.colorProfile != options.outputProfile) frame.size * 4L else 0L
            val resized = frame.width != width || frame.height != height
            if (resized) {
                val placement = ExportNaming.applyFit(frame.width, frame.height, width, height, options.fitMode)
                require(CanvasOperations.isSizeSafe(placement.drawWidth, placement.drawHeight)) { MESSAGE }
                val draw = placement.drawWidth.toLong() * placement.drawHeight * 4
                val fit = if (options.fitMode == FitMode.STRETCH) 0L else pixels * 4
                require(conversion + draw + fit <= available) { MESSAGE }
            }
            val prepared = if (resized) pixels * 4 else conversion
            require(prepared + matte + workspace <= available) { MESSAGE }
        }
    }
}
