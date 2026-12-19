package com.artflow.studio.core.export

import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.color.IccProfile
import com.artflow.studio.core.pixels.PixelBuffer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** Deterministic RGBA PNG output without a premultiplied Bitmap round-trip. */
object PngCodec {
    fun encode(
        buffer: PixelBuffer,
        dpi: Int? = null,
        profile: ColorProfile = ColorProfile.SRGB,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        write(bytes, buffer, dpi, profile) {}
        return bytes.toByteArray()
    }

    /** Write a complete image without closing the caller's stream, which may hold more ZIP entries. */
    internal fun write(
        destination: OutputStream,
        buffer: PixelBuffer,
        dpi: Int?,
        profile: ColorProfile,
        checkActive: () -> Unit,
    ) {
        val output = DataOutputStream(destination)
        writeHeader(output, buffer.width, buffer.height, dpi, profile)
        writeImage(buffer, checkActive) { data, length -> chunk(output, "IDAT", data, length) }
        chunk(output, "IEND", byteArrayOf())
    }

    internal fun writeHeader(
        output: DataOutputStream,
        width: Int,
        height: Int,
        dpi: Int?,
        profile: ColorProfile,
        animated: Boolean = false,
    ) {
        require(dpi == null || dpi in 1..32_767) { "Invalid PNG resolution" }
        output.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
        val header = ByteArrayOutputStream(13)
        DataOutputStream(header).use {
            it.writeInt(width)
            it.writeInt(height)
            it.write(byteArrayOf(8, 6, 0, 0, 0))
        }
        chunk(output, "IHDR", header.toByteArray())
        IccProfile.forProfile(profile, compact = animated)?.let { icc ->
            // iCCP: profile name, a NUL, compression method 0, then the zlib-compressed profile.
            val data = ByteArrayOutputStream()
            data.write(profile.label.toByteArray(Charsets.ISO_8859_1))
            data.write(byteArrayOf(0, 0))
            DeflaterOutputStream(data).use { it.write(icc) }
            chunk(output, "iCCP", data.toByteArray())
        }
        if (dpi != null) {
            val density = ByteArrayOutputStream(9)
            DataOutputStream(density).use {
                val pixelsPerMetre = kotlin.math.round(dpi / 0.0254).toInt()
                it.writeInt(pixelsPerMetre)
                it.writeInt(pixelsPerMetre)
                it.writeByte(1)
            }
            chunk(output, "pHYs", density.toByteArray())
        }
    }

    /** The receiver writes each compressed chunk before the same buffer is reused for the next one. */
    internal fun writeImage(
        buffer: PixelBuffer,
        checkActive: () -> Unit,
        emit: (ByteArray, Int) -> Unit,
    ) {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        try {
            DeflaterOutputStream(IdatStream(emit), deflater).use { compressed ->
                writeRows(buffer, compressed, checkActive)
            }
        } finally {
            deflater.end()
        }
    }

    private fun writeRows(
        buffer: PixelBuffer,
        compressed: OutputStream,
        checkActive: () -> Unit,
    ) {
        val row = ByteArray(buffer.width * 4 + 1)
        for (y in 0 until buffer.height) {
            checkActive()
            row[0] = 1 // PNG Sub filter; improves flat-color and brush-stroke compression.
            for (x in 0 until buffer.width) {
                val pixel = buffer.pixels[y * buffer.width + x]
                val index = x * 4 + 1
                row[index] = (pixel ushr 16).toByte()
                row[index + 1] = (pixel ushr 8).toByte()
                row[index + 2] = pixel.toByte()
                row[index + 3] = (pixel ushr 24).toByte()
            }
            for (index in row.lastIndex downTo 5) row[index] = (row[index] - row[index - 4]).toByte()
            compressed.write(row)
        }
    }

    internal fun chunk(
        output: DataOutputStream,
        type: String,
        data: ByteArray,
        length: Int = data.size,
        prefix: ByteArray? = null,
    ) {
        val name = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32()
        crc.update(name)
        output.writeInt(length + (prefix?.size ?: 0))
        output.write(name)
        if (prefix != null) {
            output.write(prefix)
            crc.update(prefix)
        }
        crc.update(data, 0, length)
        output.write(data, 0, length)
        output.writeInt(crc.value.toInt())
    }

    /** Bounded IDAT chunks avoid a second full compressed-image allocation. */
    private class IdatStream(
        private val emit: (ByteArray, Int) -> Unit,
    ) : OutputStream() {
        private val buffer = ByteArray(32 * 1024)
        private var count = 0

        override fun write(value: Int) {
            buffer[count++] = value.toByte()
            if (count == buffer.size) flush()
        }

        override fun write(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) {
            var position = offset
            var remaining = length
            while (remaining > 0) {
                val copied = minOf(remaining, buffer.size - count)
                bytes.copyInto(buffer, count, position, position + copied)
                count += copied
                position += copied
                remaining -= copied
                if (count == buffer.size) flush()
            }
        }

        override fun flush() {
            if (count > 0) emit(buffer, count)
            count = 0
        }

        override fun close() = flush()
    }
}
