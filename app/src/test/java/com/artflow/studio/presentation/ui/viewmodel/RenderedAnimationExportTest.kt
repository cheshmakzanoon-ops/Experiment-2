package com.artflow.studio.presentation.ui.viewmodel

import android.content.Context
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.export.ExportArea
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.pixels.SelectionMask
import com.artflow.studio.data.export.ArtworkExporter
import com.artflow.studio.data.export.TimelapseRecorder
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.data.repository.canvas.CanvasRepositoryImpl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.awt.color.ICC_Profile
import java.awt.color.ICC_ProfileRGB
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.InflaterInputStream
import java.util.zip.ZipFile
import javax.imageio.ImageIO

/** The production editor export route, including a real atomic file write and independent GIF decoding. */
@OptIn(ExperimentalCoroutinesApi::class)
class RenderedAnimationExportTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private lateinit var repository: CanvasRepositoryImpl
    private lateinit var exporter: ArtworkExporter

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val context = mock(Context::class.java)
        `when`(context.filesDir).thenReturn(temporary.root)
        val storage = ProjectStorage(context)
        repository = CanvasRepositoryImpl(storage)
        exporter = ArtworkExporter(context, storage)
    }

    @After
    fun tearDown() {
        repository.dispose()
        Dispatchers.resetMain()
    }

    private suspend fun frame(
        color: Int,
        position: Int,
        first: Boolean = false,
    ) {
        if (first) repository.createCanvas(8, 6, 72) else repository.addFrame(false)
        val pixels = PixelBuffer(8, 6)
        pixels.pixels[position] = color
        assertTrue(repository.setLayerPixels(repository.getActiveLayerId(), pixels, "Draw animation fixture"))
        repository.setFrameDuration(repository.activeFrameIndex(), (repository.activeFrameIndex() + 1) * 100)
    }

    @Test
    fun editorPreservesDisplayP3ChannelsAndDpiInAnimatedPngAndAllFramesPng() =
        runTest {
            val id = repository.createCanvas(16, 8, 300)
            assertTrue(repository.setColorProfile(ColorProfile.DISPLAY_P3, undoable = false))
            val colours = listOf(0xFFFF7030.toInt(), 0xFF43C070.toInt(), 0xFF4067CD.toInt())
            val holds = listOf(16, 217, 10_000)
            colours.forEachIndexed { index, colour ->
                if (index > 0) repository.addFrame(false)
                val pixels = PixelBuffer.filled(16, 8, colour).also { it.pixels[index] = 0 }
                assertTrue(repository.setLayerPixels(repository.getActiveLayerId(), pixels, "Paint wide gamut frame"))
                repository.setFrameDuration(index, holds[index])
            }
            val before = repository.timeline.value
            val state = MutableStateFlow<ExportUiState>(ExportUiState.Idle)
            val controller =
                CanvasExportController(repository, exporter, mock(TimelapseRecorder::class.java), state, this, { id to "Wide" }, {})

            suspend fun exported(format: ExportFormat): File {
                controller.export(ExportOptions(format = format, area = ExportArea.ALL_FRAMES, dpi = 300, gifLoop = false))
                val outcome = state.first { it !is ExportUiState.Running }
                check(outcome is ExportUiState.Done) { "Could not export $format: $outcome" }
                assertEquals(colours.size, outcome.result.frameCount)
                return File(outcome.result.filePath)
            }

            val images =
                ZipFile(exported(ExportFormat.PNG)).use { zip ->
                    val entries = zip.entries().toList()
                    assertEquals(listOf("Wide_0001.png", "Wide_0002.png", "Wide_0003.png"), entries.map { it.name })
                    entries.mapIndexed { index, entry ->
                        val png = zip.getInputStream(entry).use { it.readBytes() }
                        val image = ImageIO.read(png.inputStream())
                        val colour = colours[index]
                        val rgba = intArrayOf(colour shr 16 and 255, colour shr 8 and 255, colour and 255, 255)
                        assertArrayEquals(rgba, image.raster.getPixel(15, 7, IntArray(4)))
                        assertEquals(0, image.raster.getSample(index, 0, 3))
                        checkedP3Chunks(png).single { it.first == "IDAT" }.second
                    }
                }
            val animation = checkedP3Chunks(exported(ExportFormat.APNG).readBytes())
            val control = ByteBuffer.wrap(animation.single { it.first == "acTL" }.second)
            assertEquals(3, control.int)
            assertEquals(1, control.int)
            val controls = animation.filter { it.first == "fcTL" }
            assertEquals(holds.size, controls.size)
            controls.forEachIndexed { index, (_, bytes) ->
                val frame = ByteBuffer.wrap(bytes)
                assertEquals(holds[index], frame.getShort(20).toInt())
                assertEquals(1000, frame.getShort(22).toInt())
                assertEquals(0, frame.get(25).toInt()) // Source replacement clears the moving transparent pixel.
            }
            val data = animation.filter { it.first == "IDAT" || it.first == "fdAT" }
            assertEquals(listOf("IDAT", "fdAT", "fdAT"), data.map { it.first })
            data.forEachIndexed { index, (_, bytes) ->
                assertArrayEquals(images[index], if (index == 0) bytes else bytes.copyOfRange(4, bytes.size))
            }
            assertEquals(before, repository.timeline.value)
            assertEquals(ColorProfile.DISPLAY_P3, repository.getColorProfile())
        }

    private fun pngChunks(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val input = ByteBuffer.wrap(bytes, 8, bytes.size - 8)
        val chunks = mutableListOf<Pair<String, ByteArray>>()
        while (input.hasRemaining()) {
            val size = input.int
            val type = ByteArray(4).also { input.get(it) }.decodeToString()
            require(size in 0..input.remaining() - 4)
            chunks += type to ByteArray(size).also { input.get(it) }
            input.int // CRC is independently checked in ApngMetadataRegressionTest.
        }
        return chunks
    }

    /** The JDK parses the actual compressed ICC payload. Check its D50-adapted Display P3 primaries. */
    private fun checkedP3Chunks(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val chunks = pngChunks(bytes)
        val density = ByteBuffer.wrap(chunks.single { it.first == "pHYs" }.second)
        assertEquals(11811, density.int)
        assertEquals(11811, density.int)
        val icc = chunks.single { it.first == "iCCP" }.second
        val offset = icc.indexOf(0) + 2
        val profile = InflaterInputStream(icc.inputStream(offset, icc.size - offset)).use { ICC_Profile.getInstance(it) }
        val matrix = (profile as ICC_ProfileRGB).matrix
        assertEquals(0.5151f, matrix[0][0], 0.0001f)
        assertEquals(0.6922f, matrix[1][1], 0.0001f)
        assertEquals(0.7841f, matrix[2][2], 0.0001f)
        return chunks
    }

    @Test
    fun croppedFramesKeepSharedBoundsAndOnlyTheSelectionChangesCoverage() =
        runTest {
            val red = 0xFFFF0000.toInt()
            val blue = 0xFF0000FF.toInt()
            frame(red, 1 * 8 + 2, first = true)
            frame(blue, 4 * 8 + 6)
            val mask = SelectionMask(8, 6)
            mask.coverage[1 * 8 + 2] = 128.toByte()
            mask.coverage[4 * 8 + 6] = 255.toByte()
            repository.setSelection(mask)
            val original = mask.coverage.copyOf()
            for (area in listOf(ExportArea.SELECTION, ExportArea.CONTENT_BOUNDS)) {
                val options = ExportOptions(ExportFormat.FRAME_SEQUENCE, area = area)
                val result = renderedExport(repository, exporter, 1, "Cropped", options).getOrThrow()
                assertEquals(5, result.width)
                assertEquals(4, result.height)
                ZipFile(result.filePath).use { zip ->
                    val images = zip.entries().toList().map { entry -> zip.getInputStream(entry).use { ImageIO.read(it) } }
                    assertEquals(2, images.size)
                    assertEquals(if (area == ExportArea.SELECTION) 0x80FF0000.toInt() else red, images[0].getRGB(0, 0))
                    assertEquals(0, images[0].getRGB(4, 3))
                    assertEquals(0, images[1].getRGB(0, 0))
                    assertEquals(blue, images[1].getRGB(4, 3))
                }
            }
            assertArrayEquals(original, repository.selection()!!.coverage)
        }

    @Test
    fun shortGifHoldsReportThePlaybackLimitAndUseTwoCentiseconds() =
        runTest {
            frame(0xFF3060E0.toInt(), 0, first = true)
            frame(0xFFFF7020.toInt(), 1)
            assertTrue(repository.setFrameDuration(0, 16))
            val result = renderedExport(repository, exporter, 1L, "Fast", ExportOptions(ExportFormat.GIF)).getOrThrow()
            assertTrue(result.warning?.contains("20 ms") == true)
            val reader = ImageIO.getImageReadersByFormatName("gif").next()
            ImageIO.createImageInputStream(File(result.filePath)).use { input ->
                try {
                    reader.input = input
                    val root = reader.getImageMetadata(0).getAsTree("javax_imageio_gif_image_1.0")
                    var node = root.firstChild
                    while (node.nodeName != "GraphicControlExtension") node = node.nextSibling
                    assertEquals("2", node.attributes.getNamedItem("delayTime").nodeValue)
                } finally {
                    reader.dispose()
                }
            }
        }

    @Test
    fun gifMatchesTheVisiblePingPongCycleWithMultiplePinsAndHolds() =
        runTest {
            val red = 0xFFFF0000.toInt()
            val green = 0xFF00FF00.toInt()
            val blue = 0xFF0000FF.toInt()
            val purple = 0xFF800080.toInt()
            val yellow = 0xFFFFFF00.toInt()
            val cyan = 0xFF00FFFF.toInt()
            val white = -1
            frame(red, 0, first = true)
            frame(green, 0)
            frame(blue, 1)
            frame(purple, 1)
            frame(yellow, 1)
            frame(cyan, 1)
            frame(white, 2)
            val ids = repository.frames().map { it.id }
            repository.updateAnimationSettings(
                repository.timeline.value.settings.copy(
                    backgroundFrameIds = setOf(ids[0], ids[1]),
                    foregroundFrameIds = setOf(ids[6]),
                    hiddenFrameIds = setOf(ids[3]),
                    pingPong = true,
                    playbackRangeStart = 2,
                    playbackRangeEnd = 5,
                ),
            )
            val before = repository.timeline.value
            val result =
                renderedExport(
                    repository,
                    exporter,
                    1L,
                    "Pinned bounce",
                    ExportOptions(format = ExportFormat.GIF, area = ExportArea.ALL_FRAMES),
                ).getOrThrow()
            assertEquals(4, result.frameCount)
            assertEquals(null, result.warning)
            assertEquals(before, repository.timeline.value)
            val reader = ImageIO.getImageReadersByFormatName("gif").next()
            ImageIO.createImageInputStream(File(result.filePath)).use { input ->
                try {
                    reader.input = input
                    assertEquals(4, reader.getNumImages(true))
                    val expected = listOf(blue, yellow, cyan, yellow)
                    val delays = listOf(300, 500, 600, 500)
                    expected.forEachIndexed { index, color ->
                        val image = reader.read(index)
                        assertEquals(green, image.getRGB(0, 0))
                        assertEquals(color, image.getRGB(1, 0))
                        assertEquals(white, image.getRGB(2, 0))
                        val root = reader.getImageMetadata(index).getAsTree("javax_imageio_gif_image_1.0")
                        var node = root.firstChild
                        while (node.nodeName != "GraphicControlExtension") node = node.nextSibling
                        assertEquals(
                            delays[index],
                            node.attributes
                                .getNamedItem("delayTime")
                                .nodeValue
                                .toInt() * 10,
                        )
                    }
                } finally {
                    reader.dispose()
                }
            }
        }

    @Test
    fun animationSnapshotsRenderOnlySelectedSourcesWhileDocumentSnapshotsKeepEveryFrame() =
        runTest {
            val green = 0xFF00FF00.toInt()
            val blue = 0xFF0000FF.toInt()
            val yellow = 0xFFFFFF00.toInt()
            val cyan = 0xFF00FFFF.toInt()
            frame(0xFFFF0000.toInt(), 0, first = true)
            frame(green, 0)
            frame(0xFF800080.toInt(), 1)
            frame(0xFF800080.toInt(), 1)
            frame(blue, 1)
            frame(0xFF800080.toInt(), 1)
            frame(yellow, 1)
            frame(cyan, 1)
            frame(0xFF800080.toInt(), 1)
            frame(-1, 2)
            val ids = repository.frames().map { it.id }
            repository.updateAnimationSettings(
                repository.timeline.value.settings.copy(
                    backgroundFrameIds = setOf(ids[0], ids[1]),
                    foregroundFrameIds = setOf(ids[9]),
                    hiddenFrameIds = setOf(ids[5]),
                    playbackRangeStart = 4,
                    playbackRangeEnd = 7,
                    pingPong = true,
                ),
            )
            val animation = repository.exportSnapshot(true, false, false, animationPlayback = true)
            assertEquals("Only three source buffers are budgeted and rendered", 3, animation.frames.size)
            assertEquals(listOf(ids[4], ids[6], ids[7]), animation.frameIds)
            assertEquals(listOf(500, 700, 800), animation.delaysMs)
            assertEquals(listOf(0, 1, 2, 1), animation.frameOrder)
            listOf(blue, yellow, cyan).forEachIndexed { index, color ->
                assertEquals(listOf(green, color, -1), animation.frames[index].pixels.take(3))
            }
            val document = repository.exportSnapshot(true, false, false)
            assertEquals("An all-page document keeps the complete source timeline", 10, document.frames.size)
            assertEquals(ids, document.frameIds)
            assertEquals((0..9).toList(), document.frameOrder)
        }

    @Test
    fun currentFrameExportStillIncludesASelectedHiddenDrawing() =
        runTest {
            frame(0xFF0000FF.toInt(), 0, first = true)
            val id = repository.frames().single().id
            repository.updateAnimationSettings(
                repository.timeline.value.settings
                    .copy(hiddenFrameIds = setOf(id)),
            )
            val result =
                renderedExport(
                    repository,
                    exporter,
                    1L,
                    "Current drawing",
                    ExportOptions(format = ExportFormat.GIF, area = ExportArea.CURRENT_FRAME, gifLoop = false),
                ).getOrThrow()
            assertEquals(1, result.frameCount)
            assertEquals(0xFF0000FF.toInt(), ImageIO.read(File(result.filePath)).getRGB(0, 0))
            assertFalse(File(result.filePath).readBytes().toString(Charsets.ISO_8859_1).contains("NETSCAPE2.0"))
        }

    @Test
    fun anAllHiddenAnimationFailsBeforeWritingAnOutput() =
        runTest {
            frame(0xFFFF0000.toInt(), 0, first = true)
            frame(0xFF00FF00.toInt(), 0)
            repository.updateAnimationSettings(
                repository.timeline.value.settings
                    .copy(hiddenFrameIds = repository.frames().map { it.id }.toSet()),
            )
            val failure =
                runCatching {
                    renderedExport(repository, exporter, 1L, "Hidden", ExportOptions(format = ExportFormat.GIF))
                }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertTrue(failure!!.message!!.contains("No visible animated frames"))
            assertFalse(File(temporary.root, "exports").exists())
        }

    @Test
    fun oneShotExportsForwardOnceAndAllowsAnExplicitFileLoopOverride() =
        runTest {
            frame(0xFFFF0000.toInt(), 0, first = true)
            frame(0xFF00FF00.toInt(), 0)
            frame(0xFF0000FF.toInt(), 0)
            repository.updateAnimationSettings(
                repository.timeline.value.settings
                    .copy(loop = false, pingPong = false),
            )
            for (repeat in listOf(false, true)) {
                val result =
                    renderedExport(
                        repository,
                        exporter,
                        1L,
                        "One shot $repeat",
                        ExportOptions(format = ExportFormat.GIF, gifLoop = repeat),
                    ).getOrThrow()
                assertEquals(3, result.frameCount)
                val bytes = File(result.filePath).readBytes()
                assertEquals(repeat, bytes.toString(Charsets.ISO_8859_1).contains("NETSCAPE2.0"))
            }
        }

    @Test
    fun disablingFileLoopFinishesAPingPongTimelineOnItsFirstDrawing() = runTest { verifyLoopOverride(loop = false) }

    @Test
    fun enablingFileLoopAvoidsADoubleHoldAtThePingPongSeam() = runTest { verifyLoopOverride(loop = true) }

    private suspend fun verifyLoopOverride(loop: Boolean) {
        val colors = listOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt())
        colors.forEachIndexed { index, color -> frame(color, 0, first = index == 0) }
        repository.updateAnimationSettings(
            repository.timeline.value.settings
                .copy(loop = !loop, pingPong = true),
        )
        val before = repository.timeline.value
        val order = if (loop) listOf(0, 1, 2, 1) else listOf(0, 1, 2, 1, 0)
        val holds = order.map { (it + 1) * 100 }

        suspend fun export(format: ExportFormat): File {
            val options = ExportOptions(format = format, gifLoop = loop)
            val result = renderedExport(repository, exporter, 1L, "Override", options).getOrThrow()
            if (format != ExportFormat.FRAME_SEQUENCE) assertEquals(order.size, result.frameCount)
            return File(result.filePath)
        }

        assertGifCycle(export(ExportFormat.GIF), loop, order.map { colors[it] }, holds)
        val png = pngChunks(export(ExportFormat.APNG).readBytes())
        val control = ByteBuffer.wrap(png.single { it.first == "acTL" }.second)
        assertEquals(order.size, control.int)
        assertEquals(if (loop) 0 else 1, control.int)
        val delays = png.filter { it.first == "fcTL" }.map { ByteBuffer.wrap(it.second).getShort(20).toInt() }
        assertEquals(holds, delays)
        val images = png.filter { it.first == "IDAT" || it.first == "fdAT" }
        assertEquals(order.size, images.size)
        images.forEachIndexed { index, (type, data) ->
            val offset = if (type == "fdAT") 4 else 0
            val rows = InflaterInputStream(data.inputStream(offset, data.size - offset)).use { it.readBytes() }
            // The first pixel of the first scanline follows its filter byte in RGBA order.
            assertEquals(colors[order[index]], Integer.rotateRight(ByteBuffer.wrap(rows).getInt(1), 8))
        }
        // A stale switch value after changing format must not override the timeline in a ZIP.
        ZipFile(export(ExportFormat.FRAME_SEQUENCE)).use { zip -> assertEquals(if (loop) 5 else 4, zip.size()) }
        assertEquals(before, repository.timeline.value)
    }

    @Test
    fun aFiniteBounceFileIncludesTheReturnLegAndFinalFirstFrameHold() =
        runTest {
            val red = 0xFFFF0000.toInt()
            val green = 0xFF00FF00.toInt()
            val blue = 0xFF0000FF.toInt()
            frame(red, 0, first = true)
            frame(green, 0)
            frame(blue, 0)
            repository.updateAnimationSettings(
                repository.timeline.value.settings
                    .copy(loop = false, pingPong = true),
            )
            val result =
                renderedExport(
                    repository,
                    exporter,
                    1L,
                    "Finite bounce",
                    ExportOptions(format = ExportFormat.GIF, gifLoop = false),
                ).getOrThrow()
            assertEquals(5, result.frameCount)
            assertGifCycle(File(result.filePath), false, listOf(red, green, blue, green, red), listOf(100, 200, 300, 200, 100))
        }

    private fun assertGifCycle(
        file: File,
        loop: Boolean,
        colors: List<Int>,
        holds: List<Int>,
    ) {
        assertEquals(loop, file.readBytes().toString(Charsets.ISO_8859_1).contains("NETSCAPE2.0"))
        val reader = ImageIO.getImageReadersByFormatName("gif").next()
        ImageIO.createImageInputStream(file).use { input ->
            try {
                reader.input = input
                assertEquals(colors.size, reader.getNumImages(true))
                colors.forEachIndexed { index, color ->
                    assertEquals(color, reader.read(index).getRGB(0, 0))
                    val root = reader.getImageMetadata(index).getAsTree("javax_imageio_gif_image_1.0")
                    var node = root.firstChild
                    while (node.nodeName != "GraphicControlExtension") node = node.nextSibling
                    assertEquals(
                        holds[index],
                        node.attributes
                            .getNamedItem("delayTime")
                            .nodeValue
                            .toInt() * 10,
                    )
                }
            } finally {
                reader.dispose()
            }
        }
    }

    @Test
    fun onionFramesExcludeAllPinsAndHiddenDrawings() =
        runTest {
            frame(0xFFFF0000.toInt(), 0, first = true)
            frame(0xFF00FF00.toInt(), 1)
            frame(0xFF0000FF.toInt(), 2)
            val ids = repository.frames().map { it.id }
            repository.updateAnimationSettings(
                repository.timeline.value.settings
                    .copy(backgroundFrameIds = setOf(ids[0]), foregroundFrameIds = setOf(ids[2])),
            )
            val full = repository.compositeFrame(1, transparentBackground = true)!!
            assertTrue(full.pixels.take(3).all { it != 0 })
            val ghost = repository.compositeOnionFrame(1)!!
            assertEquals(listOf(0, 0xFF00FF00.toInt(), 0), ghost.pixels.take(3))
            repository.updateAnimationSettings(
                repository.timeline.value.settings
                    .copy(hiddenFrameIds = setOf(ids[1])),
            )
            assertEquals(null, repository.compositeOnionFrame(1))
        }
}
