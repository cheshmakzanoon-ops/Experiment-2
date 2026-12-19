package com.artflow.studio.data.export

import android.content.Context
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.export.ExportArea
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.export.FitMode
import com.artflow.studio.core.pixels.IntBounds
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.pixels.SelectionMask
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.domain.repository.canvas.CanvasExportSnapshot
import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.presentation.ui.viewmodel.renderedExport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.spy
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.io.File
import java.util.zip.ZipFile

class AnimationExportMemoryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun allAnimatedFormatsRefuseBeforeAllocatingOrPublishingWhenTheFrameDoesNotFit() =
        runBlocking {
            val context = mock(Context::class.java)
            `when`(context.filesDir).thenReturn(temporary.root)
            val storage = ProjectStorage(context)
            val exporter = ArtworkExporter(context, storage, memoryLimitBytes = 512 * 1024)
            val source = PixelBuffer.filled(128, 128, -1)
            val original = source.pixels.copyOf()
            val frames = listOf(source, source)
            val prior = byteArrayOf(1, 2, 3)
            for (format in ExportFormat.animationFormats()) {
                val target = storage.saveExport(1, "Previous.${format.extension}", prior)
                val options = ExportOptions(format, scale = 4f, colorProfile = ColorProfile.DISPLAY_P3, fileName = target.name)
                val failure = exporter.exportAnimation(1, "Clip", frames, listOf(16, 200), options).exceptionOrNull()
                assertTrue("Expected a memory refusal for $format", failure?.message?.contains(AnimationExportMemory.MESSAGE) == true)
                assertArrayEquals(prior, target.readBytes())
                assertArrayEquals(original, source.pixels)
            }
            assertEquals(4, storage.listExports(1).size)
        }

    @Test
    fun editorChecksTheCropBeforeCopyingSelectionOrTrimmedFrames() =
        runBlocking {
            val source = spy(PixelBuffer.filled(128, 96, -1))
            val caller = Thread.currentThread()
            doAnswer {
                assertNotSame(caller, Thread.currentThread())
                it.callRealMethod()
            }.`when`(source).contentBounds()
            val selection = SelectionMask(128, 96, ByteArray(128 * 96) { 128.toByte() })
            val frames = listOf(source, PixelBuffer.filled(128, 96, 0xFF223344.toInt()))
            val snapshot = CanvasExportSnapshot(frames, listOf(100, 200), emptyList(), selection, false)
            val repository = mock(CanvasRepository::class.java)
            `when`(repository.exportSnapshot(true, false, false, false, true, false, true)).thenReturn(snapshot)
            val storage = mock(ProjectStorage::class.java)
            // The APNG codec fits this budget. Even one 48 KiB crop would put it over.
            val exporter = ArtworkExporter(mock(Context::class.java), storage, memoryLimitBytes = 1024 * 1024)
            for (area in listOf(ExportArea.SELECTION, ExportArea.CONTENT_BOUNDS)) {
                val options = ExportOptions(ExportFormat.APNG, area = area)
                val failure = renderedExport(repository, exporter, 1, "Large", options).exceptionOrNull()
                assertTrue("Expected a crop refusal for $area", failure?.message?.contains(AnimationExportMemory.MESSAGE) == true)
            }
            verify(source, never()).crop(IntBounds(0, 0, 127, 95))
            verifyNoInteractions(storage)
        }

    @Test
    fun eightDistinctCropsNeedOnlyOneFrameOfTemporaryPixels() =
        runBlocking {
            val context = mock(Context::class.java)
            `when`(context.filesDir).thenReturn(temporary.root)
            val exporter = ArtworkExporter(context, ProjectStorage(context), memoryLimitBytes = 1024 * 1024 + 64 * 1024)
            val frames = List(8) { index -> PixelBuffer.filled(128, 96, 0xFF220000.toInt() + index) }
            val coverage = ByteArray(128 * 96) { 128.toByte() }
            val options = ExportOptions(ExportFormat.APNG, area = ExportArea.SELECTION)
            val result =
                exporter
                    .exportAnimation(1, "Clip", frames, List(8) { 100 }, options, SelectionMask(128, 96, coverage))
                    .getOrThrow()
            assertEquals(8, result.frameCount)
            assertEquals(128, result.width)
            assertEquals(96, result.height)
            frames.forEachIndexed { index, frame -> assertTrue(frame.pixels.all { it == 0xFF220000.toInt() + index }) }
            assertTrue(coverage.all { it == 128.toByte() })
        }

    @Test
    fun scaledSequenceReusesFrameWorkspaceAndHonoursTheFlatteningBudget() =
        runBlocking {
            val context = mock(Context::class.java)
            `when`(context.filesDir).thenReturn(temporary.root)
            val storage = ProjectStorage(context)
            val exporter = ArtworkExporter(context, storage, memoryLimitBytes = 3L * 1024 * 1024)
            val source = PixelBuffer.filled(128, 96, 0x8099BBEE.toInt())
            val frames = List(8) { source }
            val delays = List(frames.size) { 100 }
            // Each prepared frame costs 768 KiB. Eight at once exceed 3 MiB, one plus ZIP workspace fits.
            val options = ExportOptions(ExportFormat.FRAME_SEQUENCE, scale = 4f, fileName = "Sequence.zip")
            val result = exporter.exportAnimation(1, "Clip", frames, delays, options).getOrThrow()
            assertEquals(512, result.width)
            assertEquals(384, result.height)
            ZipFile(result.filePath).use { assertEquals(8, it.size()) }
            val original = File(result.filePath).readBytes()
            val flattened = exporter.exportAnimation(1, "Clip", frames, delays, options.copy(flattenOntoBackground = true))
            assertTrue(flattened.exceptionOrNull()?.message?.contains(AnimationExportMemory.MESSAGE) == true)
            assertArrayEquals(original, File(result.filePath).readBytes())
        }

    @Test
    fun profileConversionAndLargeFillIntermediatesCountBeforeScaling() {
        val source = PixelBuffer(1024, 1024)
        val gif = ExportOptions(ExportFormat.GIF, colorProfile = ColorProfile.DISPLAY_P3)
        val limit = 8L * 1024 * 1024
        AnimationExportMemory.requireFits(listOf(source), 1024, 1024, gif.copy(colorProfile = ColorProfile.SRGB), limit)
        val overBudget = runCatching { AnimationExportMemory.requireFits(listOf(source), 1024, 1024, gif, limit) }
        assertTrue(overBudget.isFailure)
        val fill = ExportOptions(ExportFormat.APNG, fitMode = FitMode.FILL)
        val narrow = listOf(PixelBuffer(1, 2048))
        val oversized = runCatching { AnimationExportMemory.requireFits(narrow, 32, 32, fill, Long.MAX_VALUE) }
        assertTrue(oversized.isFailure)
    }
}
