package com.artflow.studio.core.export

import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.pixels.PixelBuffer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream

/**
 * Animated PNG from full-canvas frames. The first frame doubles as the default PNG image,
 * later frames become fdAT chunks, and each frame keeps its own delay.
 */
object ApngEncoder {
    private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    private class Chunk(
        val type: String,
        val data: ByteArray,
    )

    /** Stream one rendered frame at a time. All frames share the document profile and resolution. */
    internal fun write(
        destination: OutputStream,
        width: Int,
        height: Int,
        delaysMs: List<Int>,
        loops: Int,
        dpi: Int,
        profile: ColorProfile,
        checkActive: () -> Unit,
        frameAt: (Int) -> PixelBuffer,
    ) {
        require(delaysMs.isNotEmpty() && loops >= 0) { "Invalid animation timing" }
        val output = DataOutputStream(destination)
        PngCodec.writeHeader(output, width, height, dpi, profile, animated = true)
        writeFrames(output, ints(width, height), delaysMs, loops) { index, emit ->
            checkActive()
            val frame = frameAt(index)
            require(frame.width == width && frame.height == height) { "Animated PNG frames must share one size" }
            PngCodec.writeImage(frame, checkActive, emit)
        }
    }

    /** [frames] are complete PNG files; [delaysMs] holds one delay per frame; [loops] 0 repeats forever. */
    fun encode(
        frames: List<ByteArray>,
        delaysMs: List<Int>,
        loops: Int = 0,
    ): ByteArray {
        require(frames.isNotEmpty() && frames.size == delaysMs.size) { "Each frame needs a delay" }
        require(loops >= 0) { "Loop count must not be negative" }
        val first = chunks(frames.first())
        val header = requireNotNull(first.firstOrNull { it.type == "IHDR" }) { "PNG frame is missing IHDR" }
        val size = sizeOf(first)
        val out = ByteArrayOutputStream()
        out.write(SIGNATURE)
        val data = DataOutputStream(out)
        PngCodec.chunk(data, "IHDR", header.data)
        // PngCodec's profile and density describe every frame, so retain them once before image
        // data. Animation chunks are rebuilt below; no frame-local control chunks are copied.
        first
            .takeWhile { it.type != "IDAT" }
            .filter { it.type == "iCCP" || it.type == "pHYs" }
            .distinctBy { it.type }
            .forEach { PngCodec.chunk(data, it.type, it.data) }
        writeFrames(data, size, delaysMs, loops) { index, emit ->
            val frame = if (index == 0) first else chunks(frames[index])
            require(sizeOf(frame).contentEquals(size)) { "Animated PNG frames must share one size" }
            frame.filter { it.type == "IDAT" }.forEach { emit(it.data, it.data.size) }
        }
        return out.toByteArray()
    }

    private fun writeFrames(
        data: DataOutputStream,
        size: ByteArray,
        delaysMs: List<Int>,
        loops: Int,
        writeImage: (Int, (ByteArray, Int) -> Unit) -> Unit,
    ) {
        PngCodec.chunk(data, "acTL", ints(delaysMs.size, loops))
        var sequence = 0
        delaysMs.forEachIndexed { index, delay ->
            PngCodec.chunk(data, "fcTL", frameControl(sequence++, size, delay))
            writeImage(index) { bytes, length ->
                if (index == 0) {
                    PngCodec.chunk(data, "IDAT", bytes, length)
                } else {
                    PngCodec.chunk(data, "fdAT", bytes, length, prefix = ints(sequence++))
                }
            }
        }
        PngCodec.chunk(data, "IEND", ByteArray(0))
    }

    private fun sizeOf(frame: List<Chunk>): ByteArray {
        val header = requireNotNull(frame.firstOrNull { it.type == "IHDR" }) { "PNG frame is missing IHDR" }
        require(header.data.size >= 8) { "Invalid PNG IHDR chunk" }
        return header.data.copyOfRange(0, 8)
    }

    private fun chunks(png: ByteArray): List<Chunk> {
        require(png.size > SIGNATURE.size && png.copyOfRange(0, SIGNATURE.size).contentEquals(SIGNATURE)) { "Not a PNG frame" }
        val result = mutableListOf<Chunk>()
        var offset = SIGNATURE.size
        while (offset + CHUNK_OVERHEAD <= png.size) {
            val length =
                ((png[offset].toInt() and 0xFF) shl 24) or
                    ((png[offset + 1].toInt() and 0xFF) shl 16) or
                    ((png[offset + 2].toInt() and 0xFF) shl 8) or
                    (png[offset + 3].toInt() and 0xFF)
            val remainingBody = png.size - offset - CHUNK_OVERHEAD
            require(length >= 0 && length <= remainingBody) { "Truncated or malformed PNG chunk length" }
            val type = String(png, offset + 4, 4, Charsets.US_ASCII)
            val body = png.copyOfRange(offset + 8, offset + 8 + length)
            offset += CHUNK_OVERHEAD + length
            result += Chunk(type, body)
            if (type == "IEND") break
        }
        require(result.any { it.type == "IHDR" }) { "PNG frame is missing IHDR" }
        return result
    }

    /** Full-canvas frame control: replaces the previous frame, shown for [delayMs]. */
    private fun frameControl(
        sequence: Int,
        header: ByteArray,
        delayMs: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        data.writeInt(sequence)
        data.write(header, 0, 8) // width and height
        data.writeInt(0) // x offset
        data.writeInt(0) // y offset
        data.writeShort(delayMs.coerceIn(1, Short.MAX_VALUE.toInt()))
        data.writeShort(MILLISECONDS)
        data.writeByte(0) // dispose: none
        data.writeByte(0) // blend: source replaces the frame
        return out.toByteArray()
    }

    private fun ints(vararg values: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        values.forEach(data::writeInt)
        return out.toByteArray()
    }

    private const val CHUNK_OVERHEAD = 12
    private const val MILLISECONDS = 1000
}
