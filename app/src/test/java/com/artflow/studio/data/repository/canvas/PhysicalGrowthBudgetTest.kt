package com.artflow.studio.data.repository.canvas

import android.content.Context
import com.artflow.studio.core.canvas.LayerTransform
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.domain.model.brush.BrushParams
import com.artflow.studio.domain.model.brush.PhysicalPaintMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** Physical edits must leave a document that the same device can still save and reopen. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhysicalGrowthBudgetTest {
    @get:Rule val temporary = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var storage: ProjectStorage
    private lateinit var budget: CanvasRasterBudget
    private lateinit var repository: CanvasRepositoryImpl

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val context = mock(Context::class.java)
        `when`(context.filesDir).thenReturn(temporary.newFolder("files"))
        storage = ProjectStorage(context, dispatcher)
    }

    @After
    fun tearDown() {
        if (::repository.isInitialized) repository.dispose()
        Dispatchers.resetMain()
    }

    @Test
    fun rewettingAFilledCanvasCannotMakeTheNextSaveUnreadable() =
        runTest {
            // A 40 MiB heap admits this canvas and three ARGB planes. Re-wetting every
            // pixel would retain three more planes of water, pigment and relief alongside the color.
            openPainted(PixelBuffer.filled(1024, 1024, RED))
            assertRefusalPreservesArtwork { layer ->
                expectMemoryLimit { repository.rewetPhysicalLayer(layer) }
            }
        }

    @Test
    fun translatingOneWetTileAcrossFourTilesMustFitBeforePublishing() =
        runTest {
            val quadrant = PixelBuffer(128, 128)
            for (y in 0 until 64) quadrant.pixels.fill(RED, y * 128, y * 128 + 64)
            openPainted(quadrant)
            val layer = repository.getActiveLayerId()
            assertTrue(repository.rewetPhysicalLayer(layer))
            assertEquals(1, repository.physicalPaintSource(layer).plane!!.allocatedTileCount())
            // The same 64×64 patch spans four padded tiles after this translation.
            val move = LayerTransform.Parameters(translationX = 32f, translationY = 32f)
            assertRefusalPreservesArtwork { target ->
                expectMemoryLimit { repository.transformLayer(target, move, repository.contentRevision) }
            }
        }

    @Test
    fun temporaryShapeUndoRequiresEnoughHistoryForTheOriginalWetStroke() =
        runTest {
            openPainted(PixelBuffer.filled(128, 128, RED))
            repository.addFrame(duplicateCurrent = false)
            val layer = repository.getActiveLayerId()
            val patch = PixelBuffer(128, 128).apply { pixels[0] = RED }
            assertTrue(repository.setLayerPixels(layer, patch, "Paint"))
            // Two distinct planes fit the 160 KiB history cap. One 48 KiB wet tile takes
            // the current state over that limit while still fitting the open document budget.
            assertTrue(repository.undoForShapeEdit())
            assertTrue(repository.redo())
            assertTrue(repository.rewetPhysicalLayer(layer))
            val history = repository.historyMark
            val original = physicalPixels(layer)
            assertNotNull(original)
            assertFalse(repository.undoForShapeEdit())
            assertEquals(history, repository.historyMark)
            assertArrayEquals(original, physicalPixels(layer))
            assertTrue(repository.undo())
            assertFalse(repository.redo())
        }

    @Test
    fun aPhysicalStrokeAtThePlaneLimitCannotPublishColorOrRelief() =
        runTest {
            openPainted(PixelBuffer.filled(128, 128, RED))
            repeat(2) { repository.addFrame(duplicateCurrent = true) }
            repository.setStrokeColor(0xFF2060CC.toInt())
            val brush = BrushParams(size = 12f, physicalMode = PhysicalPaintMode.IMPASTO_OIL, impastoThickness = 0.9f)
            assertRefusalPreservesArtwork { layer ->
                val stroke = repository.beginStroke(12f, 20f, 1f, brush, layer, timestamp = 0L)
                assertTrue(stroke > 0L)
                repository.continueStroke(stroke, 28f, 20f, 1f, timestamp = 16L)
                repository.endStroke(stroke)
                assertEquals(CanvasRasterBudget.EDIT_LIMIT_MESSAGE, repository.editRejectionReason)
                assertEquals(null, repository.activeStroke(stroke))
            }
        }

    private fun newRepository() = CanvasRepositoryImpl(storage, dispatcher, rasterBudget = budget)

    private suspend fun openPainted(pixels: PixelBuffer) {
        budget = CanvasRasterBudget(40L * pixels.size)
        repository = newRepository()
        repository.loadOrCreate(PROJECT, pixels.width, pixels.height, 72)
        assertTrue(repository.setLayerPixels(repository.getActiveLayerId(), pixels, "Fill"))
    }

    private suspend fun expectMemoryLimit(edit: suspend () -> Unit) {
        val failure = runCatching { edit() }.exceptionOrNull()
        assertTrue("Expected a memory refusal, got $failure", failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("memory", ignoreCase = true))
    }

    private suspend fun assertRefusalPreservesArtwork(edit: suspend (Long) -> Unit) {
        assertNotNull(repository.saveCanvas(PROJECT))
        val manifest = storage.documentFile(PROJECT).readBytes()
        val layer = repository.getActiveLayerId()
        val pixels = requireNotNull(repository.layerPixels(layer)).pixels
        val physical = physicalPixels(layer)
        val revision = repository.contentRevision
        val history = repository.historyMark
        val depth = repository.undoDepth

        suspend fun assertPaint() {
            assertFalse(repository.hasUnsavedChanges())
            assertEquals(layer, repository.getActiveLayerId())
            assertArrayEquals(pixels, requireNotNull(repository.layerPixels(layer)).pixels)
            assertArrayEquals(physical, physicalPixels(layer))
        }

        edit(layer)
        assertEquals(revision, repository.contentRevision)
        assertEquals(history, repository.historyMark)
        assertEquals(depth, repository.undoDepth)
        assertArrayEquals(manifest, storage.documentFile(PROJECT).readBytes())
        assertPaint()

        // A subsequent save must not replace the original with an over-budget document.
        assertNotNull(repository.saveCanvas(PROJECT))
        repository.dispose()
        repository = newRepository()
        assertNotNull(repository.loadCanvas(PROJECT))
        assertPaint()
    }

    private suspend fun physicalPixels(layer: Long): IntArray? {
        val plane = repository.physicalPaintSource(layer).plane ?: return null
        return plane.toPackedPixels().pixels
    }

    private companion object {
        const val PROJECT = 93L
        const val RED = -65536
    }
}
