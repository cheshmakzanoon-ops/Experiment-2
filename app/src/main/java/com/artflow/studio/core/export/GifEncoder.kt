package com.artflow.studio.core.export

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Animated GIF encoder (Phase 44).
 *
 * A complete, standards-compliant GIF89a writer: median-cut colour quantisation, per-frame local
 * colour tables, 1-bit transparency, per-frame delays and the Netscape looping extension.
 *
 * Implemented in pure Kotlin over `IntArray` frames (rather than delegating to Android's
 * `Bitmap`/`AnimatedImageDrawable`) for three reasons: the app must support API 26 where animated
 * image encoding is missing, we need per-frame delays and looping that the platform does not
 * expose, and it makes the encoder fully unit-testable on the JVM.
 */
object GifEncoder {
    /** Faster holds are often promoted to 100 ms by decoders. Keep our playback floor explicit. */
    internal const val MIN_DELAY_MS = 20

    /** With transparency kept, alpha from this value up is opaque; below it the pixel is transparent. */
    private const val HARD_EDGE_ALPHA = 128
    private val OPAQUE_ALPHA = 0xFF000000.toInt()
    private const val CHECK_INTERVAL = 16_384

    /** Graphics Control Extension disposal method 2, shifted into bits 2-4 of the packed field. */
    private const val DISPOSE_TO_BACKGROUND = 2 shl 2

    /**
     * Encodes [frames] into an animated GIF.
     *
     * @param frames one ARGB pixel array per frame, each `width * height` long.
     * @param delaysMs per-frame display duration in centiseconds-grained milliseconds.
     * @param loop when true the animation repeats forever.
     * @param matteColor colour composited behind semi-transparent pixels (GIF has no alpha ramp).
     * @param keepTransparency when true, fully transparent pixels become the GIF transparent index.
     */

    fun encode(
        frames: List<IntArray>,
        width: Int,
        height: Int,
        delaysMs: List<Int>,
        loop: Boolean = true,
        matteColor: Int = 0xFFFFFFFF.toInt(),
        keepTransparency: Boolean = false,
        maxColors: Int = 256,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        write(
            out,
            width,
            height,
            List(frames.size) { delaysMs.getOrNull(it) ?: 100 },
            loop,
            matteColor,
            keepTransparency,
            maxColors,
            checkActive = {},
            frameAt = frames::get,
        )
        return out.toByteArray()
    }

    /** Quantize each frame on demand and stream the compressed sub-blocks directly to the file. */
    internal fun write(
        out: OutputStream,
        width: Int,
        height: Int,
        delaysMs: List<Int>,
        loop: Boolean,
        matteColor: Int,
        keepTransparency: Boolean,
        maxColors: Int = 256,
        checkActive: () -> Unit,
        frameAt: (Int) -> IntArray,
    ) {
        require(delaysMs.isNotEmpty()) { "A GIF needs at least one frame" }
        require(width in 1..65535 && height in 1..65535) { "Invalid GIF dimensions" }
        val pixelCount = width.toLong() * height
        writeHeader(out, width, height, loop)

        val transparentIndex = if (keepTransparency) 0 else -1
        // GIF holds are whole centiseconds. Each delay is the gap between rounded cumulative times, so a
        // clip keeps its total length instead of drifting by the truncation of every frame.
        var targetMs = 0L
        var emittedCs = 0
        delaysMs.forEachIndexed { index, delay ->
            checkActive()
            val frame = frameAt(index)
            require(frame.size.toLong() == pixelCount) { "Frame $index has ${frame.size} pixels, expected $pixelCount" }
            targetMs += delay.coerceIn(MIN_DELAY_MS, 100_000)
            val delayCs = (((targetMs + 5) / 10).toInt() - emittedCs).coerceAtLeast(MIN_DELAY_MS / 10)
            emittedCs += delayCs
            val quantized =
                Quantizer.quantize(
                    frame = frame,
                    maxColors = if (keepTransparency) maxColors - 1 else maxColors,
                    matteColor = matteColor,
                    reserveTransparent = keepTransparency,
                    checkActive = checkActive,
                )
            writeFrame(
                out = out,
                width = width,
                height = height,
                indexed = quantized.indices,
                palette = quantized.palette,
                delayCs = delayCs,
                transparentIndex = transparentIndex,
                checkActive = checkActive,
            )
        }

        out.write(0x3B) // trailer
    }

    private fun writeHeader(
        out: OutputStream,
        width: Int,
        height: Int,
        loop: Boolean,
    ) {
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        writeShort(out, width)
        writeShort(out, height)
        // No global colour table (each frame carries a local one), 8 bits per pixel.
        out.write(0x70)
        out.write(0)
        out.write(0)

        if (loop) {
            // Netscape 2.0 application extension: loop forever.
            out.write(0x21)
            out.write(0xFF)
            out.write(0x0B)
            out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
            out.write(0x03)
            out.write(0x01)
            writeShort(out, 0) // 0 = infinite
            out.write(0x00)
        }
    }

    private fun writeFrame(
        out: OutputStream,
        width: Int,
        height: Int,
        indexed: ByteArray,
        palette: IntArray,
        delayCs: Int,
        transparentIndex: Int,
        checkActive: () -> Unit,
    ) {
        // Graphics control extension: delay + transparency.
        out.write(0x21)
        out.write(0xF9)
        out.write(0x04)
        val transparencyFlag = if (transparentIndex >= 0) 0x01 else 0x00
        // Disposal method 2 (restore to background) keeps transparent areas clean between frames. The method
        // occupies bits 2-4 of the packed field, so it is 2 shl 2 = 0x08; 0x04 would be method 1 (leave in
        // place), which lets a transparent frame show the previous frame's marks through it.
        out.write(DISPOSE_TO_BACKGROUND or transparencyFlag)
        writeShort(out, delayCs)
        out.write(if (transparentIndex >= 0) transparentIndex else 0)
        out.write(0x00)

        // Image descriptor.
        out.write(0x2C)
        writeShort(out, 0)
        writeShort(out, 0)
        writeShort(out, width)
        writeShort(out, height)
        // Local colour table present, 256 entries (7 => 2^(7+1) = 256).
        out.write(0x80 or 0x07)

        // Local colour table, padded to a power of two.
        val tableSize = 256
        for (i in 0 until tableSize) {
            val color = if (i < palette.size) palette[i] else 0
            out.write((color shr 16) and 0xFF)
            out.write((color shr 8) and 0xFF)
            out.write(color and 0xFF)
        }

        // LZW-compressed image data.
        val minCodeSize = 8
        out.write(minCodeSize)
        val blocks = ImageBlocks(out)
        LzwCompressor.write(indexed, minCodeSize, blocks, checkActive)
        blocks.flush()
        out.write(0x00) // block terminator
    }

    private class ImageBlocks(
        private val output: OutputStream,
    ) : OutputStream() {
        private val bytes = ByteArray(255)
        private var count = 0

        override fun write(value: Int) {
            bytes[count++] = value.toByte()
            if (count == bytes.size) flush()
        }

        override fun flush() {
            if (count == 0) return
            output.write(count)
            output.write(bytes, 0, count)
            count = 0
        }
    }

    private fun writeShort(
        out: OutputStream,
        value: Int,
    ) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
    }

    /**
     * Median-cut colour quantisation.
     *
     * Chosen over a fixed web-safe palette because gradients and soft brush edges are exactly where
     * fixed palettes band badly, and over an octree because median cut keeps a bounded memory
     * footprint while still producing good-looking ramps.
     */
    object Quantizer {
        /** Full-colour lookup stays bounded independently of the number of distinct source pixels. */
        private const val COLOR_CACHE_SIZE = 1 shl 15

        /** Named `Quantized` rather than `Result` so it cannot shadow `kotlin.Result`. */
        data class Quantized(
            val indices: ByteArray,
            val palette: IntArray,
        )

        /** A colour with its pixel count inside the current box. */
        private class Bucket(
            val color: Int,
            val count: Int,
        )

        fun quantize(
            frame: IntArray,
            maxColors: Int,
            matteColor: Int,
            reserveTransparent: Boolean,
            checkActive: () -> Unit = {},
        ): Quantized {
            val targetColors = maxColors.coerceIn(1, if (reserveTransparent) 255 else 256)
            val indices = ByteArray(frame.size)

            // Flat artwork often fits GIF's palette exactly. Check only up to the available slots,
            // before the bounded histogram would discard low channel bits (255 becoming 248).
            exactPalette(frame, indices, targetColors, matteColor, reserveTransparent, checkActive)?.let { return it }

            val boxes = mutableListOf(histogram(frame, matteColor, reserveTransparent, checkActive))
            while (boxes.size < targetColors) {
                checkActive()
                val splittable =
                    boxes
                        .withIndex()
                        .filter { it.value.size > 1 }
                        .maxByOrNull { (_, box) -> channelRange(box) * box.size }
                        ?: break
                val (index, box) = splittable
                val (first, second) = split(box)
                boxes[index] = first
                boxes.add(second)
            }

            val palette = boxes.map { averageColor(it) }.toMutableList()
            if (reserveTransparent) palette.add(0, 0) // index 0 is the transparent entry
            val paletteArray = palette.toIntArray()

            // Keep exact full-colour matches, but bound the cache even for high-entropy artwork.
            // A collision replaces an entry; it must never reuse another colour's palette index.
            val cacheColors = IntArray(COLOR_CACHE_SIZE)
            val cacheIndices = IntArray(COLOR_CACHE_SIZE) { -1 }
            for (i in frame.indices) {
                if (i % CHECK_INTERVAL == 0) checkActive()
                val color = gifColor(frame[i], matteColor, reserveTransparent)
                if (color == 0) continue
                val cacheSlot = (color xor (color ushr 15)) and (COLOR_CACHE_SIZE - 1)
                val cached = cacheIndices[cacheSlot]
                if (cached >= 0 && cacheColors[cacheSlot] == color) {
                    indices[i] = cached.toByte()
                    continue
                }
                val nearest = nearestIndex(paletteArray, color, if (reserveTransparent) 1 else 0)
                cacheColors[cacheSlot] = color
                cacheIndices[cacheSlot] = nearest
                indices[i] = nearest.toByte()
            }

            return Quantized(indices, paletteArray)
        }

        /** Resolve each sample on demand, so only one byte per pixel is retained alongside the source. */
        private fun gifColor(
            pixel: Int,
            matteColor: Int,
            reserveTransparent: Boolean,
        ): Int {
            val alpha = pixel ushr 24
            return when {
                alpha == 255 -> pixel
                reserveTransparent -> if (alpha < HARD_EDGE_ALPHA) 0 else pixel or OPAQUE_ALPHA
                alpha == 0 -> matteColor or OPAQUE_ALPHA
                else -> blend(matteColor, pixel, alpha / 255f)
            }
        }

        private fun histogram(
            frame: IntArray,
            matteColor: Int,
            reserveTransparent: Boolean,
            checkActive: () -> Unit,
        ): List<Bucket> {
            val counts = IntArray(1 shl 15) // Five bits per channel.
            for (index in frame.indices) {
                if (index % CHECK_INTERVAL == 0) checkActive()
                val color = gifColor(frame[index], matteColor, reserveTransparent)
                // Transparent pixels have a reserved slot. Counting a matte here lets an invisible
                // background consume a visible colour or dominate the average of a painted region.
                if (color == 0) continue
                val key = ((color shr 19) and 0x1F shl 10) or ((color shr 11) and 0x1F shl 5) or ((color shr 3) and 0x1F)
                counts[key]++
            }
            val buckets = mutableListOf<Bucket>()
            for (key in counts.indices) {
                if (counts[key] == 0) continue
                val r = ((key shr 10) and 0x1F) shl 3
                val g = ((key shr 5) and 0x1F) shl 3
                val b = (key and 0x1F) shl 3
                buckets += Bucket(OPAQUE_ALPHA or (r shl 16) or (g shl 8) or b, counts[key])
            }
            return buckets
        }

        /** Retains exact colours when they fit, using at most 256 entries while checking. */
        private fun exactPalette(
            frame: IntArray,
            indices: ByteArray,
            maxColors: Int,
            matteColor: Int,
            reserveTransparent: Boolean,
            checkActive: () -> Unit,
        ): Quantized? {
            val offset = if (reserveTransparent) 1 else 0
            val colors = linkedMapOf<Int, Int>()
            for (index in frame.indices) {
                if (index % CHECK_INTERVAL == 0) checkActive()
                val color = gifColor(frame[index], matteColor, reserveTransparent)
                if (color == 0) continue
                val slot =
                    colors.getOrPut(color) {
                        if (colors.size == maxColors) return null
                        colors.size + offset
                    }
                indices[index] = slot.toByte()
            }
            val palette = IntArray(colors.size + offset)
            colors.forEach { (color, index) -> palette[index] = color }
            return Quantized(indices, palette)
        }

        private fun blend(
            backdrop: Int,
            source: Int,
            alpha: Float,
        ): Int {
            val inv = 1f - alpha
            val r = (((source shr 16) and 0xFF) * alpha + ((backdrop shr 16) and 0xFF) * inv).toInt()
            val g = (((source shr 8) and 0xFF) * alpha + ((backdrop shr 8) and 0xFF) * inv).toInt()
            val b = ((source and 0xFF) * alpha + (backdrop and 0xFF) * inv).toInt()
            return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or
                (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
        }

        /** Largest single-channel spread in a box; the axis median cut should split on. */
        private fun channelRange(box: List<Bucket>): Int {
            var minR = 255
            var maxR = 0
            var minG = 255
            var maxG = 0
            var minB = 255
            var maxB = 0
            box.forEach { bucket ->
                val r = (bucket.color shr 16) and 0xFF
                val g = (bucket.color shr 8) and 0xFF
                val b = bucket.color and 0xFF
                minR = min(minR, r)
                maxR = max(maxR, r)
                minG = min(minG, g)
                maxG = max(maxG, g)
                minB = min(minB, b)
                maxB = max(maxB, b)
            }
            return max(maxR - minR, max(maxG - minG, maxB - minB))
        }

        private fun split(box: List<Bucket>): Pair<List<Bucket>, List<Bucket>> {
            var minR = 255
            var maxR = 0
            var minG = 255
            var maxG = 0
            var minB = 255
            var maxB = 0
            box.forEach { bucket ->
                val r = (bucket.color shr 16) and 0xFF
                val g = (bucket.color shr 8) and 0xFF
                val b = bucket.color and 0xFF
                minR = min(minR, r)
                maxR = max(maxR, r)
                minG = min(minG, g)
                maxG = max(maxG, g)
                minB = min(minB, b)
                maxB = max(maxB, b)
            }
            val rRange = maxR - minR
            val gRange = maxG - minG
            val bRange = maxB - minB
            val comparator =
                when {
                    rRange >= gRange && rRange >= bRange -> compareBy<Bucket> { (it.color shr 16) and 0xFF }
                    gRange >= bRange -> compareBy { (it.color shr 8) and 0xFF }
                    else -> compareBy { it.color and 0xFF }
                }
            val sorted = box.sortedWith(comparator)
            // Split at the weighted median so both halves carry roughly equal pixel counts.
            val total = sorted.sumOf { it.count }
            var running = 0
            var splitIndex = 1
            for (index in sorted.indices) {
                running += sorted[index].count
                if (running * 2 >= total) {
                    splitIndex = (index + 1).coerceIn(1, sorted.size - 1)
                    break
                }
            }
            // Keep only the two partitions. A subList view would retain its entire sorted parent
            // through subsequent splits, particularly when a small area contains most colours.
            return sorted.take(splitIndex) to sorted.drop(splitIndex)
        }

        private fun averageColor(box: List<Bucket>): Int {
            var r = 0L
            var g = 0L
            var b = 0L
            var count = 0L
            box.forEach { bucket ->
                r += ((bucket.color shr 16) and 0xFF) * bucket.count.toLong()
                g += ((bucket.color shr 8) and 0xFF) * bucket.count.toLong()
                b += (bucket.color and 0xFF) * bucket.count.toLong()
                count += bucket.count
            }
            if (count == 0L) return 0
            return (0xFF shl 24) or
                ((r / count).toInt().coerceIn(0, 255) shl 16) or
                ((g / count).toInt().coerceIn(0, 255) shl 8) or
                (b / count).toInt().coerceIn(0, 255)
        }

        private fun nearestIndex(
            palette: IntArray,
            color: Int,
            from: Int,
        ): Int {
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            var bestIndex = from
            var bestDistance = Int.MAX_VALUE
            for (i in from until palette.size) {
                val candidate = palette[i]
                val dr = r - ((candidate shr 16) and 0xFF)
                val dg = g - ((candidate shr 8) and 0xFF)
                val db = b - (candidate and 0xFF)
                // Weighted to approximate perceptual distance.
                val distance = dr * dr * 30 + dg * dg * 59 + db * db * 11
                if (distance < bestDistance) {
                    bestDistance = distance
                    bestIndex = i
                    if (distance == 0) break
                }
            }
            return bestIndex
        }
    }

    /**
     * GIF LZW compressor.
     *
     * Variable-width codes starting at `minCodeSize + 1` bits, a clear code emitted whenever the
     * dictionary fills, and the standard 255-byte sub-block packing handled by the caller.
     */
    object LzwCompressor {
        /** Codes are 12 bits wide at most, so the dictionary cannot exceed 4096 entries. */
        private const val MAX_CODE_SIZE = 12
        private const val MAX_CODE = 1 shl MAX_CODE_SIZE

        fun compress(
            indices: ByteArray,
            minCodeSize: Int,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            write(indices, minCodeSize, out) {}
            return out.toByteArray()
        }

        internal fun write(
            indices: ByteArray,
            minCodeSize: Int,
            out: OutputStream,
            checkActive: () -> Unit,
        ) {
            val clearCode = 1 shl minCodeSize
            val endCode = clearCode + 1
            var codeSize = minCodeSize + 1
            var nextCode = endCode + 1

            var bitBuffer = 0
            var bitCount = 0

            fun writeCode(code: Int) {
                bitBuffer = bitBuffer or (code shl bitCount)
                bitCount += codeSize
                while (bitCount >= 8) {
                    out.write(bitBuffer and 0xFF)
                    bitBuffer = bitBuffer ushr 8
                    bitCount -= 8
                }
            }

            // Dictionary keyed by (prefix << 8) | nextByte.
            val dictionary = HashMap<Int, Int>(1 shl 13)

            writeCode(clearCode)

            var prefix = if (indices.isEmpty()) -1 else indices[0].toInt() and 0xFF
            for (index in 1 until indices.size) {
                if (index % CHECK_INTERVAL == 0) checkActive()
                val current = indices[index].toInt() and 0xFF
                val key = (prefix shl 8) or current
                val existing = dictionary[key]
                if (existing != null) {
                    prefix = existing
                    continue
                }
                writeCode(prefix)
                if (nextCode < MAX_CODE) {
                    dictionary[key] = nextCode++
                    // The decoder adds its entry one code later than the encoder, so it widens
                    // once the code after next would not fit; widen at that same point.
                    if (nextCode > (1 shl codeSize) && codeSize < MAX_CODE_SIZE) codeSize++
                } else {
                    writeCode(clearCode)
                    dictionary.clear()
                    nextCode = endCode + 1
                    codeSize = minCodeSize + 1
                }
                prefix = current
            }

            if (prefix != -1) {
                writeCode(prefix)
                // Reading the last prefix lets the decoder add its pending dictionary entry.
                // Even the end marker must use the wider code when that entry fills the table.
                if (nextCode == (1 shl codeSize) && codeSize < MAX_CODE_SIZE) codeSize++
            }
            writeCode(endCode)

            // Flush remaining bits.
            if (bitCount > 0) out.write(bitBuffer and 0xFF)
        }
    }
}
