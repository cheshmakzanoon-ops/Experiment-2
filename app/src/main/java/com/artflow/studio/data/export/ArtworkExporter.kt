package com.artflow.studio.data.export

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import com.artflow.studio.core.color.ColorProfiles
import com.artflow.studio.core.export.ApngEncoder
import com.artflow.studio.core.export.ExportArea
import com.artflow.studio.core.export.ExportError
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportNaming
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.export.ExportRegion
import com.artflow.studio.core.export.ExportResult
import com.artflow.studio.core.export.FitMode
import com.artflow.studio.core.export.GifEncoder
import com.artflow.studio.core.export.LayerMaskExport
import com.artflow.studio.core.export.PdfPageSize
import com.artflow.studio.core.export.PngCodec
import com.artflow.studio.core.export.ProcreateWriter
import com.artflow.studio.core.export.PsdCodec
import com.artflow.studio.core.export.PsdFolders
import com.artflow.studio.core.export.TiffCodec
import com.artflow.studio.core.export.readAtMost
import com.artflow.studio.core.lifecycle.withCleanup
import com.artflow.studio.core.pixels.BlendModes
import com.artflow.studio.core.pixels.IntBounds
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.pixels.SelectionMask
import com.artflow.studio.core.three.MaterialChannel
import com.artflow.studio.core.three.ObjExport
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.data.local.ShareExportFiles
import com.artflow.studio.data.renderer.BitmapPixelBridge
import com.artflow.studio.domain.model.layer.BlendMode
import com.artflow.studio.domain.model.layer.Layer
import com.artflow.studio.domain.model.layer.LayerBlendContract
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt
import android.graphics.Canvas as AndroidCanvas

/** One layer's pixels plus the compositing properties needed to export it faithfully. */
data class LayerRaster(
    val name: String,
    val buffer: PixelBuffer,
    val layer: Layer,
)

/**
 * Export pipeline (Phases 38-44).
 *
 * Owns format encoding, output sizing/fitting, writing into the project's export folder, optional
 * publishing to the device gallery, and share intents. Each format is implemented from the parts
 * that are actually available on API 26+ — PNG/JPEG/WebP via the platform encoders, PDF via
 * `PdfDocument`, GIF via our own encoder, PSD via our own codec, MP4 via `MediaCodec`.
 */
@Singleton
class ArtworkExporter
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val storage: ProjectStorage,
    ) {
        private var memoryLimitBytes = Long.MAX_VALUE

        /** Deterministic tests may narrow admission; the production heap allowance still applies. */
        internal constructor(
            context: Context,
            storage: ProjectStorage,
            memoryLimitBytes: Long,
        ) : this(context, storage) {
            require(memoryLimitBytes >= 0) { "Invalid export memory limit" }
            this.memoryLimitBytes = memoryLimitBytes
        }

        /** The editor checks the same output plan before it copies a selected or trimmed region. */
        internal fun checkStillMemory(
            composite: PixelBuffer,
            layers: List<LayerRaster>,
            options: ExportOptions,
            hasAdjustmentLayers: Boolean,
            groups: List<Layer>,
            layerMasks: Map<Long, PixelBuffer>,
            materialMaps: Map<MaterialChannel, PixelBuffer>,
            crop: IntBounds? = null,
            renderedSelection: Boolean = false,
        ) {
            StillExportMemory.requireFits(
                StillExportInput(
                    composite,
                    layers,
                    options,
                    hasAdjustmentLayers,
                    groups,
                    layerMasks,
                    materialMaps,
                    crop,
                    renderedSelection,
                ),
                memoryLimitBytes,
            )
        }

        /**
         * Exports a still image.
         *
         * @param composite the flattened artwork (already honouring visibility and blend modes).
         * @param layers layer rasters, used by PSD export.
         */
        suspend fun exportStill(
            projectId: Long,
            projectName: String,
            composite: PixelBuffer,
            layers: List<LayerRaster>,
            options: ExportOptions,
            hasAdjustmentLayers: Boolean = false,
            groups: List<Layer> = emptyList(),
            layerMasks: Map<Long, PixelBuffer> = emptyMap(),
            materialMaps: Map<MaterialChannel, PixelBuffer> = emptyMap(),
            renderedSelection: Boolean = false,
        ): Result<ExportResult> =
            withContext(Dispatchers.Default) {
                try {
                    val (targetWidth, targetHeight) =
                        ExportNaming.resolveSize(
                            composite.width,
                            composite.height,
                            options,
                        )
                    if (!com.artflow.studio.core.canvas.CanvasOperations
                            .isSizeSafe(targetWidth, targetHeight)
                    ) {
                        return@withContext Result.failure(
                            ExportFailure(ExportError.TooLarge(targetWidth, targetHeight).message),
                        )
                    }

                    val memoryInput =
                        StillExportInput(
                            composite,
                            layers,
                            options,
                            hasAdjustmentLayers,
                            groups,
                            layerMasks,
                            materialMaps,
                            renderedSelection = renderedSelection,
                        )
                    StillExportMemory.requireFits(memoryInput, memoryLimitBytes)
                    // Pin and admit model input before any texture/profile/scale allocation too.
                    val model =
                        if (options.format == ExportFormat.MODEL_OBJ || options.format == ExportFormat.MODEL_GLB) {
                            loadExportModel(projectId, memoryInput)
                        } else {
                            null
                        }
                    val prepared = prepare(composite, targetWidth, targetHeight, options)
                    val fileName = ExportNaming.fileName(projectName, options)
                    var resizedPsdMasks = false
                    var renderedNativePsdBlends = false
                    var nativeDocumentWarning: String? = null

                    val bytes: ByteArray =
                        when (options.format) {
                            ExportFormat.PNG -> {
                                BitmapPixelBridge.toPngBytes(flatten(prepared, options), options.dpi, options.outputProfile)
                            }

                            ExportFormat.JPEG -> {
                                BitmapPixelBridge.toJpegBytes(
                                    flatten(prepared, options),
                                    options.quality,
                                    options.outputBackground,
                                    options.dpi,
                                    options.outputProfile,
                                )
                            }

                            ExportFormat.WEBP -> {
                                BitmapPixelBridge.toWebpBytes(
                                    flatten(prepared, options),
                                    lossless = options.quality >= 100,
                                    quality = options.quality,
                                )
                            }

                            ExportFormat.PDF -> {
                                buildPdf(listOf(prepared), options)
                            }

                            ExportFormat.PSD -> {
                                val document =
                                    buildPsd(prepared, layers, options, hasAdjustmentLayers, groups, layerMasks, renderedSelection)
                                resizedPsdMasks = document.resizedMasks
                                renderedNativePsdBlends = document.nativeBlendFallback
                                document.bytes
                            }

                            ExportFormat.TIFF -> {
                                TiffCodec.write(flatten(prepared, options), options.dpi)
                            }

                            ExportFormat.LAYER_PNGS -> {
                                buildLayerZip(prepared, layers, projectName, options)
                            }

                            ExportFormat.PROCREATE -> {
                                val document =
                                    buildProcreate(
                                        prepared,
                                        layers,
                                        projectName,
                                        options,
                                        hasAdjustmentLayers,
                                        groups,
                                        layerMasks,
                                        renderedSelection,
                                    )
                                nativeDocumentWarning = document.warning
                                document.bytes
                            }

                            ExportFormat.MODEL_OBJ -> {
                                buildModelZip(requireNotNull(model), flatten(prepared, options), options, materialMaps)
                            }

                            ExportFormat.MODEL_GLB -> {
                                requireModelTextureAlignment(options)
                                com.artflow.studio.core.three.GltfPbrExport.exportGlb(
                                    name = projectName,
                                    baseColor = flatten(prepared, options),
                                    metallic = materialMaps[com.artflow.studio.core.three.MaterialChannel.METALLIC],
                                    roughness = materialMaps[com.artflow.studio.core.three.MaterialChannel.ROUGHNESS],
                                    // The file carries the model itself, not just a material with nothing to show.
                                    mesh =
                                        com.artflow.studio.core.three.ObjParser
                                            .parse(requireNotNull(model)),
                                )
                            }

                            else -> {
                                return@withContext Result.failure(
                                    ExportFailure(ExportError.UnsupportedFormat(options.format).message),
                                )
                            }
                        }

                    val file = storage.saveExport(projectId, fileName, bytes)
                    val result =
                        ExportResult(
                            format = options.format,
                            filePath = file.absolutePath,
                            fileName = fileName,
                            byteCount = bytes.size.toLong(),
                            width = prepared.width,
                            height = prepared.height,
                            warning =
                                stillWarning(
                                    options.format,
                                    materialMaps.isNotEmpty(),
                                    hasAdjustmentLayers,
                                    resizedPsdMasks,
                                    renderedNativePsdBlends,
                                    nativeDocumentWarning,
                                    renderedSelection,
                                ),
                        )
                    Timber.d("Exported ${options.format} (${result.sizeLabel}) to ${file.name}")
                    Result.success(result)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Timber.e(e, "Still export failed")
                    Result.failure(ExportFailure(ExportError.EncodingFailed(e.message ?: "unknown").message))
                }
            }

        /** Animation encoders request prepared frames on demand. Multipage PDF still needs the complete page list. */
        suspend fun exportAnimation(
            projectId: Long,
            projectName: String,
            frames: List<PixelBuffer>,
            delaysMs: List<Int>,
            options: ExportOptions,
            selection: SelectionMask? = null,
        ): Result<ExportResult> =
            withContext(Dispatchers.Default) {
                try {
                    if (frames.isEmpty()) {
                        return@withContext Result.failure(
                            ExportFailure(ExportError.NoFrames.message),
                        )
                    }
                    // A finite ping-pong clip returns to, and holds, the first frame before stopping.
                    require(frames.size <= ProjectStorage.MAX_FRAMES * 2 - 1) { "Too many frames to export" }
                    require(delaysMs.size == frames.size) { "Every animation frame must have a duration" }
                    val owner = currentCoroutineContext()
                    val region =
                        if (options.format.requiresAnimation) {
                            ExportRegion.resolve(frames.distinct(), selection, options.area, owner::ensureActive)
                        } else {
                            null
                        }
                    owner.ensureActive()
                    val base = frames.first()
                    val (targetWidth, targetHeight) =
                        ExportNaming.resolveSize(region?.width ?: base.width, region?.height ?: base.height, options)
                    if (!com.artflow.studio.core.canvas.CanvasOperations
                            .isSizeSafe(targetWidth, targetHeight)
                    ) {
                        return@withContext Result.failure(
                            ExportFailure(ExportError.TooLarge(targetWidth, targetHeight).message),
                        )
                    }

                    require(targetWidth.toLong() * targetHeight * 4L * frames.size <= Runtime.getRuntime().maxMemory() / 4) {
                        "The animation is too large for this device; reduce the output scale"
                    }
                    if (options.format.requiresAnimation) {
                        AnimationExportMemory.requireFits(frames, targetWidth, targetHeight, options, memoryLimitBytes, region)
                    }
                    val fileName = ExportNaming.fileName(projectName, options)

                    fun prepared(index: Int): PixelBuffer {
                        owner.ensureActive()
                        val cropped =
                            if (region == null) {
                                frames[index]
                            } else {
                                ExportRegion.apply(frames[index], selection, options.area, region, owner::ensureActive)
                            }
                        owner.ensureActive()
                        val frame = prepare(cropped, targetWidth, targetHeight, options)
                        owner.ensureActive()
                        return frame
                    }

                    val file =
                        when (options.format) {
                            ExportFormat.MP4 -> {
                                exportMp4(projectId, fileName, targetWidth, targetHeight, delaysMs, options, ::prepared)
                            }
                            ExportFormat.GIF, ExportFormat.APNG, ExportFormat.FRAME_SEQUENCE -> {
                                storage.writeExport(projectId, fileName) { output ->
                                    writeAnimation(
                                        output,
                                        projectName,
                                        targetWidth,
                                        targetHeight,
                                        delaysMs,
                                        options,
                                        owner::ensureActive,
                                    ) { index -> flatten(prepared(index), options) }
                                }
                            }
                            ExportFormat.PNG -> {
                                val bytes = BitmapPixelBridge.toPngBytes(flatten(prepared(0), options), options.dpi, options.outputProfile)
                                storage.saveExport(projectId, fileName, bytes)
                            }
                            ExportFormat.JPEG -> {
                                val bytes =
                                    BitmapPixelBridge.toJpegBytes(
                                        flatten(prepared(0), options),
                                        options.quality,
                                        options.outputBackground,
                                        options.dpi,
                                        options.outputProfile,
                                    )
                                storage.saveExport(projectId, fileName, bytes)
                            }
                            ExportFormat.PDF -> {
                                storage.saveExport(projectId, fileName, buildPdf(frames.indices.map(::prepared), options))
                            }
                            else -> {
                                return@withContext Result.failure(
                                    ExportFailure(ExportError.UnsupportedFormat(options.format).message),
                                )
                            }
                        }
                    val result =
                        ExportResult(
                            format = options.format,
                            filePath = file.absolutePath,
                            fileName = fileName,
                            byteCount = file.length(),
                            width = if (options.format == ExportFormat.MP4) (targetWidth + 1) and -2 else targetWidth,
                            height = if (options.format == ExportFormat.MP4) (targetHeight + 1) and -2 else targetHeight,
                            frameCount = frames.size,
                            warning =
                                if (options.format == ExportFormat.GIF && delaysMs.any { it < GifEncoder.MIN_DELAY_MS }) {
                                    "This GIF holds each frame for at least ${GifEncoder.MIN_DELAY_MS} ms. " +
                                        "Choose Animated PNG or MP4 to keep shorter holds."
                                } else {
                                    null
                                },
                        )
                    Timber.d("Exported ${options.format} (${result.sizeLabel}, ${frames.size} frames)")
                    Result.success(result)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Timber.e(e, "Animation export failed")
                    Result.failure(ExportFailure(ExportError.EncodingFailed(e.message ?: "unknown").message))
                }
            }

        /** The whole artwork, as last saved, in an `.artflow` package that opens with everything intact. */
        suspend fun exportPackage(
            projectId: Long,
            projectName: String,
            options: ExportOptions,
            onSnapshotReady: suspend () -> Unit = {},
        ): Result<ExportResult> =
            withContext(Dispatchers.IO) {
                try {
                    storage.withPackageSnapshot(projectId) { snapshot ->
                        onSnapshotReady()
                        val fileName = ExportNaming.fileName(projectName, options)
                        val owner = currentCoroutineContext()
                        val file =
                            storage.saveExportFromTempFile(projectId, fileName) { destination ->
                                ArtflowPackage.writeToFile(projectName, destination, snapshot.sources) { owner.ensureActive() }
                            }
                        Result.success(
                            ExportResult(
                                format = ExportFormat.ARTFLOW,
                                filePath = file.absolutePath,
                                fileName = fileName,
                                byteCount = file.length(),
                                width = snapshot.document.width,
                                height = snapshot.document.height,
                            ),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Timber.e(e, "Artwork package export failed")
                    Result.failure(ExportFailure(ExportError.EncodingFailed(e.message ?: "unknown").message))
                }
            }

        private suspend fun loadExportModel(
            projectId: Long,
            memoryInput: StillExportInput,
        ): String =
            withContext(Dispatchers.IO) {
                val file = storage.resolve(projectId, ProjectStorage.MODEL_NAME)
                require(file.isFile) { "This artwork has no 3D model" }
                file.inputStream().use { input ->
                    // The open descriptor identifies the same immutable version that is then read.
                    val size = input.channel.size()
                    require(size in 1..StillExportMemory.MAX_MODEL_BYTES) { "The 3D model is empty or too large" }
                    StillExportMemory.requireFits(memoryInput, memoryLimitBytes, modelBytes = size)
                    val owner = currentCoroutineContext()
                    val bytes = requireNotNull(input.readAtMost(size) { owner.ensureActive() }) { "The 3D model changed while exporting" }
                    bytes.toString(Charsets.UTF_8)
                }
            }

        /** A model's texture must cover the whole canvas, undistorted, or its UV coordinates no longer line up. */
        private fun requireModelTextureAlignment(options: ExportOptions) {
            require(options.area == ExportArea.FULL_CANVAS || options.area == ExportArea.CURRENT_FRAME) {
                "Export the full canvas to keep model texture coordinates aligned"
            }
            require(options.fitMode == FitMode.STRETCH) { "Use Stretch for model textures to preserve UV alignment" }
        }

        /** The painted model: its OBJ with one material, the material, and the artwork as its texture. */
        private fun buildModelZip(
            model: String,
            texture: PixelBuffer,
            options: ExportOptions,
            materialMaps: Map<MaterialChannel, PixelBuffer>,
        ): ByteArray {
            requireModelTextureAlignment(options)
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry(ObjExport.OBJ))
                zip.write(ObjExport.withMaterial(model).toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(ObjExport.MTL))
                zip.write(ObjExport.material(materialMaps.keys).toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(ObjExport.TEXTURE))
                zip.write(BitmapPixelBridge.toPngBytes(texture, options.dpi, options.outputProfile))
                zip.closeEntry()
                materialMaps.forEach { (channel, map) ->
                    require(channel.isScalar) { "The color texture is exported separately" }
                    val resolved = MaterialChannel.resolved(map, channel)
                    val sized =
                        if (resolved.width == texture.width && resolved.height == texture.height) {
                            resolved
                        } else {
                            resolved.scaled(texture.width, texture.height)
                        }
                    zip.putNextEntry(ZipEntry(ObjExport.mapName(channel)))
                    // Data values never go through the artwork's RGB profile conversion.
                    zip.write(BitmapPixelBridge.toPngBytes(sized))
                    zip.closeEntry()
                }
            }
            return out.toByteArray()
        }

        /** Every page and bitmap is released even when rendering or writing fails. */
        private fun buildPdf(
            frames: List<PixelBuffer>,
            options: ExportOptions,
        ): ByteArray {
            StillExportMemory.requirePdfFits(frames, options, memoryLimitBytes)
            val document = PdfDocument()
            try {
                frames.forEachIndexed { index, frame ->
                    val oversample = options.pdfOversample.coerceIn(0.25f, 3f)
                    val imageWidth = max(1, (frame.width * oversample).roundToInt())
                    val imageHeight = max(1, (frame.height * oversample).roundToInt())
                    check(
                        com.artflow.studio.core.canvas.CanvasOperations
                            .isSizeSafe(imageWidth, imageHeight),
                    ) {
                        "The PDF image is too large; reduce its scale"
                    }
                    val rendered =
                        if (imageWidth == frame.width && imageHeight == frame.height) {
                            frame
                        } else {
                            frame.scaled(imageWidth, imageHeight)
                        }
                    val bitmap = BitmapPixelBridge.toBitmap(flatten(rendered, options))
                    try {
                        val dpi = options.dpi.coerceAtLeast(36).toFloat()
                        val pageWidth =
                            if (options.pdfPageSize == PdfPageSize.FIT_CANVAS) {
                                frame.width * 72f / dpi
                            } else {
                                options.pdfPageSize.widthPt
                            }
                        val pageHeight =
                            if (options.pdfPageSize == PdfPageSize.FIT_CANVAS) {
                                frame.height * 72f / dpi
                            } else {
                                options.pdfPageSize.heightPt
                            }
                        val width = pageWidth.roundToInt().coerceAtLeast(1)
                        val height = pageHeight.roundToInt().coerceAtLeast(1)
                        val page = document.startPage(PdfDocument.PageInfo.Builder(width, height, index + 1).create())
                        try {
                            val placement = ExportNaming.applyFit(bitmap.width, bitmap.height, width, height, FitMode.FIT)
                            val target =
                                RectF(
                                    placement.offsetX.toFloat(),
                                    placement.offsetY.toFloat(),
                                    (placement.offsetX + placement.drawWidth).toFloat(),
                                    (placement.offsetY + placement.drawHeight).toFloat(),
                                )
                            page.canvas.drawBitmap(bitmap, null, target, Paint(Paint.FILTER_BITMAP_FLAG))
                        } finally {
                            document.finishPage(page)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                return ByteArrayOutputStream().use { out ->
                    document.writeTo(out)
                    out.toByteArray()
                }
            } finally {
                document.close()
            }
        }

        private data class PsdOutput(
            val bytes: ByteArray,
            val resizedMasks: Boolean,
            val nativeBlendFallback: Boolean,
        )

        private fun buildPsd(
            composite: PixelBuffer,
            layers: List<LayerRaster>,
            options: ExportOptions,
            hasAdjustmentLayers: Boolean,
            groups: List<Layer>,
            layerMasks: Map<Long, PixelBuffer>,
            renderedSelection: Boolean,
        ): PsdOutput {
            var resizedMasks = false
            val nativeBlendFallback = layers.any { it.layer.blendContract == LayerBlendContract.PROCREATE_DARKEN_19 }
            val needsRenderedAppearance = hasAdjustmentLayers || nativeBlendFallback || renderedSelection

            fun shown(layer: Layer) = !needsRenderedAppearance && (options.includeHiddenLayers || layer.isVisible)

            fun opacity(layer: Layer) = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)

            fun mask(layer: Layer): PsdCodec.PsdMask? =
                layerMasks[layer.id]?.let { coverage ->
                    if (layer.maskEnabled &&
                        LayerMaskExport.requiresResampling(coverage, composite.width, composite.height, options.fitMode)
                    ) {
                        resizedMasks = true
                    }
                    LayerMaskExport.psd(
                        LayerMaskExport.resize(coverage, composite.width, composite.height, options.fitMode),
                        layer.maskEnabled,
                    )
                }
            val psdLayers =
                PsdFolders
                    .records(
                        items = layers,
                        layerOf = { it.layer },
                        groups = groups,
                        includeHidden = options.includeHiddenLayers,
                        header = { group ->
                            PsdCodec.PsdLayer
                                .groupHeader(group.name, opacity(group), shown(group), PsdFolders.headerBlend(group))
                                .copy(mask = mask(group))
                        },
                    ) { entry ->
                        PsdCodec.PsdLayer(
                            name = entry.name,
                            pixels = prepare(entry.buffer, composite.width, composite.height, options),
                            opacity = opacity(entry.layer),
                            isVisible = shown(entry.layer),
                            blendMode = entry.layer.blendMode,
                            isClippingMask = entry.layer.isClippingMask,
                            mask = mask(entry.layer),
                        )
                    }.toMutableList()
            if (resizedMasks) {
                // The separately resized paint and mask remain editable, but their interpolation
                // can expose hidden paint. Only the correctly resized composite is shown.
                for (index in psdLayers.indices) psdLayers[index] = psdLayers[index].copy(isVisible = false)
            }
            if (needsRenderedAppearance || resizedMasks) {
                val name =
                    when {
                        renderedSelection -> "Artwork (feathered selection)"
                        nativeBlendFallback -> "Artwork (native layer blending)"
                        resizedMasks -> "Artwork (resized masks)"
                        else -> "Artwork (rendered effects)"
                    }
                psdLayers += PsdCodec.PsdLayer(name, flatten(composite, options))
            } else if (options.flattenOntoBackground) {
                psdLayers.add(
                    0,
                    PsdCodec.PsdLayer(
                        "Export background",
                        PixelBuffer.filled(composite.width, composite.height, options.outputBackground or 0xFF000000.toInt()),
                    ),
                )
            }
            return PsdOutput(
                PsdCodec.write(
                    width = composite.width,
                    height = composite.height,
                    layers = psdLayers,
                    composite = flatten(composite, options),
                    dpi = options.dpi,
                    useRle = options.psdUseRle,
                ),
                resizedMasks,
                nativeBlendFallback,
            )
        }

        private fun stillWarning(
            format: ExportFormat,
            hasMaterialMaps: Boolean,
            hasAdjustmentLayers: Boolean,
            resizedPsdMasks: Boolean,
            renderedNativePsdBlends: Boolean,
            nativeDocumentWarning: String?,
            renderedSelection: Boolean,
        ): String? =
            when {
                format == ExportFormat.MODEL_OBJ && hasMaterialMaps ->
                    "Metallic and roughness use PBR material-map extensions; the receiving 3D app must support them."
                format == ExportFormat.PSD && renderedSelection ->
                    "Feathered selection coverage and the final appearance are rendered into Artwork; " +
                        "selected source layers and masks are included hidden."
                renderedNativePsdBlends ->
                    "Native Darken is rendered into Artwork to preserve appearance; " +
                        "editable source layers and masks are included hidden."
                resizedPsdMasks && hasAdjustmentLayers ->
                    "Resized masks and adjustment/filter effects are rendered into Artwork; " +
                        "editable layers and masks are included hidden."
                resizedPsdMasks ->
                    "Resized masks are rendered into Artwork to preserve appearance; " +
                        "editable layers and masks are included hidden."
                nativeDocumentWarning != null -> nativeDocumentWarning
                layeredDocument(format) && hasAdjustmentLayers ->
                    "Adjustment/filter effects are baked into Artwork; original pixel layers are included hidden."
                else -> null
            }

        /** Formats that store each layer as a layer of the file. */
        private fun layeredDocument(format: ExportFormat): Boolean = format == ExportFormat.PSD || format == ExportFormat.PROCREATE

        private data class ProcreateOutput(
            val bytes: ByteArray,
            val warning: String?,
        )

        /**
         * The layers as a Procreate document, nested as the groups are. Like PSD, a stack with adjustment
         * effects keeps its pixel layers hidden and adds the rendered artwork on top. Group blend modes
         * and group masks have no verified archive representation, so they use the same appearance fallback.
         * A flattened export shows the background colour.
         */
        private fun buildProcreate(
            composite: PixelBuffer,
            layers: List<LayerRaster>,
            projectName: String,
            options: ExportOptions,
            hasAdjustmentLayers: Boolean,
            groups: List<Layer>,
            layerMasks: Map<Long, PixelBuffer>,
            renderedSelection: Boolean,
        ): ProcreateOutput {
            val unsupportedGroups = groups.any { it.blendMode != BlendMode.PASS_THROUGH || it.hasActiveMask() }
            val resizedMasks =
                layers.any { entry ->
                    entry.layer.maskEnabled &&
                        layerMasks[entry.layer.id]?.let {
                            LayerMaskExport.requiresResampling(it, composite.width, composite.height, options.fitMode)
                        } == true
                }
            val needsRenderedAppearance = hasAdjustmentLayers || unsupportedGroups || resizedMasks || renderedSelection

            fun mask(layer: Layer): SelectionMask? =
                layerMasks[layer.id]?.let { coverage ->
                    val resized = LayerMaskExport.resize(coverage, composite.width, composite.height, options.fitMode)
                    SelectionMask(resized.width, resized.height, ByteArray(resized.size) { (resized.pixels[it] ushr 24).toByte() })
                }

            fun shown(layer: Layer) = !needsRenderedAppearance && (options.includeHiddenLayers || layer.isVisible)
            val rendered: List<ProcreateWriter.Node> =
                if (needsRenderedAppearance) {
                    val name =
                        when {
                            renderedSelection -> "Artwork (feathered selection)"
                            resizedMasks -> "Artwork (resized masks)"
                            else -> "Artwork (rendered effects)"
                        }
                    listOf(ProcreateWriter.Layer(name, composite))
                } else {
                    emptyList()
                }
            val tree: List<ProcreateWriter.Node> =
                ProcreateWriter.nest(
                    items = layers,
                    layerOf = { it.layer },
                    groups = groups,
                    group = { group, children ->
                        ProcreateWriter.Group(group.name, group.opacity, shown(group), children)
                    },
                    leaf = { entry ->
                        ProcreateWriter.Layer(
                            name = entry.name,
                            pixels = prepare(entry.buffer, composite.width, composite.height, options),
                            opacity = entry.layer.opacity,
                            visible = shown(entry.layer),
                            blendMode = entry.layer.blendMode,
                            clipped = entry.layer.isClippingMask,
                            alphaLocked = entry.layer.isAlphaLocked,
                            mask = mask(entry.layer),
                            blendContract = entry.layer.blendContract,
                            maskEnabled = entry.layer.maskEnabled,
                        )
                    },
                )
            val reasons =
                listOfNotNull(
                    "feathered selection coverage".takeIf { renderedSelection },
                    "resized masks".takeIf { resizedMasks },
                    "group blending or group masks".takeIf { unsupportedGroups },
                    "adjustment/filter effects".takeIf { hasAdjustmentLayers },
                )
            val warnings =
                listOfNotNull(
                    reasons.takeIf { it.isNotEmpty() }?.joinToString(
                        prefix = "Rendered appearance preserves ",
                        postfix = "; source layers and supported masks are included hidden.",
                    ),
                    "Layer effects are rendered into pixels; masks on those layers are not separately editable in this file."
                        .takeIf { layers.any { it.layer.hasMask() && it.layer.effects != null } },
                    "Group masks are omitted from the editable hierarchy."
                        .takeIf { groups.any { it.hasMask() } },
                )
            return ProcreateOutput(
                ProcreateWriter.write(
                    width = composite.width,
                    height = composite.height,
                    nodes = rendered + tree,
                    composite = composite,
                    background = if (options.flattenOntoBackground) options.outputBackground else null,
                    dpi = options.dpi,
                    name = projectName,
                    colorProfile = options.outputProfile,
                ),
                warnings.takeIf { it.isNotEmpty() }?.joinToString(" "),
            )
        }

        private fun writeAnimation(
            output: OutputStream,
            projectName: String,
            width: Int,
            height: Int,
            delaysMs: List<Int>,
            options: ExportOptions,
            checkActive: () -> Unit,
            frameAt: (Int) -> PixelBuffer,
        ) {
            when (options.format) {
                ExportFormat.GIF ->
                    GifEncoder.write(
                        output,
                        width,
                        height,
                        delaysMs,
                        loop = options.gifLoop,
                        matteColor = options.outputBackground,
                        keepTransparency = options.keepGifTransparency && !options.flattenOntoBackground,
                        checkActive = checkActive,
                    ) { index -> frameAt(index).pixels }
                ExportFormat.APNG ->
                    ApngEncoder.write(
                        output,
                        width,
                        height,
                        delaysMs,
                        loops = if (options.gifLoop) 0 else 1,
                        dpi = options.dpi,
                        profile = options.outputProfile,
                        checkActive = checkActive,
                        frameAt = frameAt,
                    )
                ExportFormat.FRAME_SEQUENCE ->
                    ZipOutputStream(output).use { zip ->
                        val prefix = ExportNaming.sanitize(projectName).ifEmpty { "ArtFlow" }
                        for (index in delaysMs.indices) {
                            checkActive()
                            val number = (index + 1).toString().padStart(4, '0')
                            zip.putNextEntry(ZipEntry("${prefix}_$number.png"))
                            PngCodec.write(zip, frameAt(index), options.dpi, options.outputProfile, checkActive)
                            zip.closeEntry()
                        }
                    }
                else -> error("Unsupported animated image format")
            }
        }

        /** Procreate's Share Layers > PNG files: every layer as its own PNG, plus the composite. */
        private fun buildLayerZip(
            composite: PixelBuffer,
            layers: List<LayerRaster>,
            projectName: String,
            options: ExportOptions,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                val prefix = ExportNaming.sanitize(projectName).ifEmpty { "ArtFlow" }
                layers.forEachIndexed { index, entry ->
                    val name = ExportNaming.sanitize(entry.name).ifEmpty { "Layer" }
                    zip.putNextEntry(ZipEntry("%s_%02d_%s.png".format(prefix, index + 1, name)))
                    val pixels = prepare(entry.buffer, composite.width, composite.height, options)
                    zip.write(BitmapPixelBridge.toPngBytes(pixels, options.dpi, options.outputProfile))
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("%s_composite.png".format(prefix)))
                zip.write(BitmapPixelBridge.toPngBytes(flatten(composite, options), options.dpi, options.outputProfile))
                zip.closeEntry()
            }
            return out.toByteArray()
        }

        /** The encoder preserves every source pixel and pads odd dimensions instead of shrinking. */
        private suspend fun exportMp4(
            projectId: Long,
            fileName: String,
            width: Int,
            height: Int,
            delaysMs: List<Int>,
            options: ExportOptions,
            frameAt: (Int) -> PixelBuffer,
        ): File =
            withContext(Dispatchers.IO) {
                // Keep ownership inside this dispatcher: cancellation of a handoff must not lose
                // the temporary path before its cleanup block has been entered.
                val tempFile = File.createTempFile("artflow-video", ".mp4", context.cacheDir)
                try {
                    withContext(Dispatchers.Default) {
                        Mp4Encoder.encode(
                            tempFile,
                            (width + 1) and -2,
                            (height + 1) and -2,
                            delaysMs.size,
                            delaysMs,
                            options,
                        ) { frameAt(it) }
                    }
                    storage.saveExportFromFile(projectId, fileName, tempFile)
                } finally {
                    tempFile.delete()
                }
            }

        /** Converts to the output profile and applies the output scale and fit mode. */
        private fun prepare(
            artwork: PixelBuffer,
            targetWidth: Int,
            targetHeight: Int,
            options: ExportOptions,
        ): PixelBuffer {
            val source = ColorProfiles.convert(artwork, options.colorProfile, options.outputProfile)
            if (source.width == targetWidth && source.height == targetHeight) return source
            return if (options.fitMode == FitMode.STRETCH) {
                source.scaled(targetWidth, targetHeight)
            } else {
                val placement =
                    ExportNaming.applyFit(
                        source.width,
                        source.height,
                        targetWidth,
                        targetHeight,
                        options.fitMode,
                    )
                val resized = source.scaled(placement.drawWidth, placement.drawHeight)
                val canvas = PixelBuffer(placement.outputWidth, placement.outputHeight)
                if (options.flattenOntoBackground) canvas.fill(options.outputBackground)
                canvas.drawInto(resized, placement.offsetX, placement.offsetY)
                canvas
            }
        }

        /** Composites the artwork onto the background colour, removing transparency. */
        private fun flatten(
            source: PixelBuffer,
            options: ExportOptions,
        ): PixelBuffer {
            if (!options.flattenOntoBackground) return source
            val out = PixelBuffer(source.width, source.height)
            for (i in out.pixels.indices) {
                out.pixels[i] = BlendModes.sourceOver(options.outputBackground or 0xFF000000.toInt(), source.pixels[i])
            }
            return out
        }

        // -----------------------------------------------------------------------------------------
        // Gallery publishing and sharing
        // -----------------------------------------------------------------------------------------

        /** Hold one descriptor across permission prompts, provider calls and atomic replacements of the export. */
        suspend fun publishToGallery(
            result: ExportResult,
            displayName: String,
            allow: suspend () -> Boolean = { true },
        ): String? =
            withContext(Dispatchers.IO) {
                if (!result.format.supportsGallery) return@withContext null
                val resolver = context.contentResolver
                var inserted: Uri? = null
                var complete = false
                try {
                    val uri =
                        openExport(result).use { input ->
                            input.requireAvailable(result)
                            if (!allow()) return@withContext null
                            input.requireAvailable(result)
                            val video = result.format == ExportFormat.MP4
                            val collection =
                                if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                            val target =
                                requireNotNull(resolver.insert(collection, galleryValues(result))) { "Cannot create a gallery item" }
                            inserted = target
                            currentCoroutineContext().ensureActive()
                            requireNotNull(resolver.openOutputStream(target, "w")) { "Cannot open the gallery item" }.use { output ->
                                input.copyToCancellable(output, result.byteCount)
                            }
                            target
                        }
                    currentCoroutineContext().ensureActive()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                        check(resolver.update(uri, values, null, null) == 1) { "Cannot finish the gallery item" }
                    }
                    complete = true
                    Timber.d("Published $displayName to the gallery")
                    uri.toString()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: java.io.IOException) {
                    galleryFailure(error)
                } catch (error: SecurityException) {
                    galleryFailure(error)
                } catch (error: IllegalArgumentException) {
                    galleryFailure(error)
                } catch (error: IllegalStateException) {
                    galleryFailure(error)
                } catch (error: UnsupportedOperationException) {
                    galleryFailure(error)
                } finally {
                    if (!complete) {
                        inserted?.let { uri ->
                            runCatching { resolver.delete(uri, null, null) }
                                .onFailure { Timber.w(it, "Could not remove an incomplete gallery item") }
                        }
                    }
                }
            }

        private fun galleryValues(result: ExportResult): ContentValues =
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, result.fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, result.format.mimeType)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val folder = if (result.format == ExportFormat.MP4) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/ArtFlow")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }

        private fun openExport(result: ExportResult): FileInputStream {
            val file = storage.exportedFile(result.filePath)
            require(file.name == result.fileName && result.byteCount > 0) { "The exported file is no longer available" }
            return file.inputStream()
        }

        private suspend fun FileInputStream.requireAvailable(result: ExportResult) {
            currentCoroutineContext().ensureActive()
            require(channel.size() == result.byteCount) { "The exported file changed. Export it again." }
        }

        /** A truncated source must never be reported as saved or published as a complete MediaStore row. */
        private suspend fun FileInputStream.copyToCancellable(
            output: OutputStream,
            expected: Long,
        ) {
            val buffer = ByteArray(COPY_CHUNK_BYTES)
            var copied = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = read(buffer)
                if (read < 0) break
                copied += read
                check(copied <= expected) { "The exported file changed during the copy" }
                output.write(buffer, 0, read)
            }
            check(copied == expected) { "The exported file changed during the copy" }
            output.flush()
        }

        private fun galleryFailure(error: Exception): String? {
            Timber.w(error, "Could not publish the export to the gallery")
            return null
        }

        /** Ask for a destination only once the selected export is open. A cancelled picker writes nothing. */
        suspend fun writeToDocument(
            result: ExportResult,
            chooseDestination: suspend () -> Uri?,
        ): Boolean =
            withContext(Dispatchers.IO) {
                openExport(result).use { input ->
                    input.requireAvailable(result)
                    val destination = chooseDestination() ?: return@withContext false
                    require(destination.scheme == "content") { "Choose a document destination" }
                    if (destination.authority?.substringAfterLast('@') == "${context.packageName}.fileprovider") {
                        // A provider must not truncate the very file we have open for reading.
                        val target = File(context.filesDir, requireNotNull(destination.path)).canonicalFile
                        require(target != File(result.filePath).canonicalFile) { "Choose a different destination" }
                    }
                    input.requireAvailable(result)
                    requireNotNull(context.contentResolver.openOutputStream(destination, "wt")) { "Cannot open the chosen file" }.use {
                        input.copyToCancellable(it, result.byteCount)
                    }
                    true
                }
            }

        /**
         * Shares or opens a copy owned by this request, without blocking the UI while copying videos.
         * Launched copies remain in the project's export storage until explicit deletion; a later
         * export may replace the original filename, but never a URI already given to another app.
         */
        suspend fun launchExport(
            result: ExportResult,
            open: Boolean,
            isCurrent: () -> Boolean,
            launch: (Intent) -> Unit,
        ) {
            var file: File? = null
            withCleanup({ file?.let { ShareExportFiles.finish(it) } }) {
                withContext(Dispatchers.Main.immediate) {
                    if (!isCurrent()) return@withContext
                    val source = withContext(Dispatchers.IO) { storage.exportedFile(result.filePath) }
                    val prepared = ShareExportFiles.copy(requireNotNull(source.parentFile), result.fileName, source)
                    file = prepared
                    currentCoroutineContext().ensureActive()
                    if (!isCurrent()) return@withContext
                    launch(if (open) viewIntent(result, prepared) else shareIntent(result, prepared))
                    // Mark this before any suspension: the receiver now owns its URI grant.
                    ShareExportFiles.markPublished(prepared)
                }
            }
        }

        /** The caller retains the exact copied file only after the system chooser launches. */
        private fun shareIntent(
            result: ExportResult,
            file: File,
        ): Intent {
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file)
            val send =
                Intent(Intent.ACTION_SEND).apply {
                    type = result.format.mimeType
                    clipData = ClipData.newRawUri(result.fileName, uri)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, result.fileName)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            return Intent.createChooser(send, "Share artwork")
        }

        /** A viewer gets its own immutable copy too, with a read grant for just that URI. */
        private fun viewIntent(
            result: ExportResult,
            file: File,
        ): Intent {
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file)
            return Intent(Intent.ACTION_VIEW).apply {
                clipData = ClipData.newRawUri(result.fileName, uri)
                setDataAndType(uri, result.format.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        /** Renders a bitmap for quick previews (used by the export sheet). */
        fun previewBitmap(
            buffer: PixelBuffer,
            maxSize: Int = 512,
        ): Bitmap {
            val scale =
                minOf(
                    maxSize.toFloat() / buffer.width.coerceAtLeast(1),
                    maxSize.toFloat() / buffer.height.coerceAtLeast(1),
                ).coerceAtMost(1f)
            val scaled =
                if (scale >= 1f) {
                    buffer
                } else {
                    buffer.scaled(
                        (buffer.width * scale).roundToInt().coerceAtLeast(1),
                        (buffer.height * scale).roundToInt().coerceAtLeast(1),
                    )
                }
            return BitmapPixelBridge.toBitmap(scaled)
        }

        /** Draws a checkerboard behind transparency, matching the canvas view. */
        fun withCheckerboard(
            buffer: PixelBuffer,
            cellSize: Int = 16,
        ): Bitmap {
            val bitmap = createBitmap(buffer.width, buffer.height)
            val canvas = AndroidCanvas(bitmap)
            val light = Paint().apply { color = 0xFFFFFFFF.toInt() }
            val dark = Paint().apply { color = 0xFFCCCCCC.toInt() }
            for (y in 0 until buffer.height step cellSize) {
                for (x in 0 until buffer.width step cellSize) {
                    val paint = if (((x / cellSize) + (y / cellSize)) % 2 == 0) light else dark
                    canvas.drawRect(
                        x.toFloat(),
                        y.toFloat(),
                        (x + cellSize).toFloat(),
                        (y + cellSize).toFloat(),
                        paint,
                    )
                }
            }
            val overlay = BitmapPixelBridge.toBitmap(buffer)
            canvas.drawBitmap(overlay, 0f, 0f, Paint())
            overlay.recycle()
            return bitmap
        }
    }

private const val COPY_CHUNK_BYTES = 64 * 1024

/**
 * Carries an [ExportError] message through the standard `Result` type.
 *
 * Export failures are all recoverable (bad size, unsupported format, encoder error), so the
 * pipeline reports them as values rather than throwing across coroutine boundaries.
 */
class ExportFailure(
    message: String,
) : Exception(message)
