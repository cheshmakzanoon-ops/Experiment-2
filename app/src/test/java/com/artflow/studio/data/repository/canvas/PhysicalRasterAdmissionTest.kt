package com.artflow.studio.data.repository.canvas

import android.content.Context
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.render.PhysicalPaintPlane
import com.artflow.studio.data.local.CanvasDocument
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.domain.model.layer.Layer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.GZIPOutputStream

class PhysicalRasterAdmissionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun loadingAndResamplingUseTheSameBudgetIncludingPaddedEdgeTiles() {
        val plane = PhysicalPaintPlane(65, 64)
        plane.setCell(64, 0, 0.5f, 1f, 0.25f)
        val bytes = plane.encodeBinary()
        // One 49,152-byte edge tile costs three 16,640-byte plane equivalents.
        val budget = CanvasRasterBudget(65L * 64 * 4 * 4 * 3)
        val admission = PhysicalRasterAdmission(budget, 65, 64, colorPlanes = 1)
        assertEquals(1, admission.decode(bytes).allocatedTileCount())
        assertTrue(runCatching { admission.decode(bytes) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { admission.unpack(plane.toPackedPixels()) }.exceptionOrNull() is IllegalArgumentException)
        val resize = PhysicalRasterAdmission(budget, 65, 64, colorPlanes = 1)
        assertEquals(1, resize.unpack(plane.toPackedPixels()).allocatedTileCount())
        assertTrue(runCatching { resize.decode(bytes) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun resamplingReservesScratchSpaceAlongsideAllThreePhysicalChannels() {
        val budget = CanvasRasterBudget(3_276_800L)
        val pixels = PixelBuffer.filled(256, 256, -1)
        val load = PhysicalRasterAdmission(budget, 256, 256, colorPlanes = 1)
        assertEquals(16, load.unpack(pixels).allocatedTileCount())
        val transform = PhysicalRasterAdmission(budget, 256, 256, colorPlanes = 1, reserveTransformWorkspace = true)
        assertTrue(runCatching { transform.unpack(pixels) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun malformedSparsePlanesAreRejectedIncludingTheirCompressedTrailer() {
        val duplicate =
            ByteArrayOutputStream()
                .also { bytes ->
                    DataOutputStream(GZIPOutputStream(bytes)).use { data ->
                        listOf(0x41465050, 1, 128, 64, 2).forEach(data::writeInt)
                        repeat(2) {
                            data.writeInt(0)
                            data.writeInt(0)
                            data.write(ByteArray(PhysicalPaintPlane.TILE_PIXELS * 3))
                        }
                    }
                }.toByteArray()
        assertTrue(runCatching { PhysicalPaintPlane.decodeBinary(duplicate) }.exceptionOrNull() is IllegalArgumentException)
        val encoded = PhysicalPaintPlane(64, 64).encodeBinary()
        assertTrue(runCatching { PhysicalPaintPlane.decodeBinary(encoded.copyOf(encoded.size - 2)) }.isFailure)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun incompatibleLoadAndDenseResizeLeaveTheOpenDocumentIntact() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = mock(Context::class.java)
            `when`(context.filesDir).thenReturn(temporary.newFolder("files"))
            val storage = ProjectStorage(context, dispatcher)
            val budget = CanvasRasterBudget(2752L * 1024)
            val repository = CanvasRepositoryImpl(storage, dispatcher, rasterBudget = budget)
            try {
                val physical = PhysicalPaintPlane.fromPackedPixels(PixelBuffer.filled(64, 64, -1))
                val asset = storage.writeAuxiliaryBinary(1L, 1L, "phys", 1, "phys", physical.encodeBinary())
                val document =
                    CanvasDocument(
                        width = 64,
                        height = 64,
                        dpi = 72,
                        backgroundColor = -1,
                        activeLayerId = 1L,
                        nextLayerId = 2L,
                        layers = listOf(Layer(1L, "Wet", 0, physicalPaintFile = asset)),
                    )
                storage.saveDocument(1L, document)
                requireNotNull(repository.loadCanvas(1L))
                assertTrue(repository.setLayerPixels(1L, PixelBuffer.filled(64, 64, -1), "Fill"))
                val revision = repository.contentRevision
                val history = repository.historyMark
                val size = repository.getCanvasSize()
                storage.saveDocument(1L, document.copy(width = 63))
                assertTrue(runCatching { repository.loadCanvas(1L) }.exceptionOrNull() is IllegalArgumentException)
                val resized = runCatching { repository.resizeCanvas(256, 256, resample = true) }
                assertTrue(resized.exceptionOrNull() is IllegalArgumentException)
                assertEquals(revision, repository.contentRevision)
                assertEquals(history, repository.historyMark)
                assertEquals(size, repository.getCanvasSize())
            } finally {
                repository.dispose()
                Dispatchers.resetMain()
            }
        }
}
