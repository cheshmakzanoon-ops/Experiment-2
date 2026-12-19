package com.artflow.studio.data.repository.canvas

import android.content.Context
import com.artflow.studio.core.canvas.CanvasOperations
import com.artflow.studio.core.pixels.IntBounds
import com.artflow.studio.core.pixels.SelectionMask
import com.artflow.studio.core.pixels.SelectionMaskCodec
import com.artflow.studio.data.local.CanvasDocument
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.domain.model.layer.Layer
import com.artflow.studio.presentation.ui.viewmodel.SavedSelections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

@OptIn(ExperimentalCoroutinesApi::class)
class CanvasSavedSelectionStorageBudgetTest {
    @get:Rule val temporary = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var storage: ProjectStorage
    private lateinit var repository: CanvasRepositoryImpl

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val context = mock(Context::class.java)
        `when`(context.filesDir).thenReturn(temporary.newFolder("files"))
        storage = ProjectStorage(context, dispatcher)
        // One 16x16 slot fits its worst-case encoded allowance; two do not. All fit memory.
        val budget = CanvasRasterBudget(512L * 1024, savedSelectionMetadataBytes = 400)
        repository = CanvasRepositoryImpl(storage, dispatcher, rasterBudget = budget)
    }

    @After
    fun tearDown() {
        repository.dispose()
        Dispatchers.resetMain()
    }

    @Test
    fun rejectedAdditionPreservesSlotsAndRevision() =
        runTest {
            repository.loadOrCreate(PROJECT, SIZE, SIZE, 72)
            repository.setSavedSelections(listOf(mask(1)))
            val revision = repository.contentRevision

            val failure = runCatching { repository.setSavedSelections(listOf(mask(1), mask(2))) }.exceptionOrNull()

            assertEquals(CanvasRasterBudget.SAVED_SELECTION_METADATA_LIMIT_MESSAGE, failure?.message)
            assertEquals(listOf(1), values())
            assertEquals(revision, repository.contentRevision)
        }

    @Test
    fun storedCoverageFollowsCropRotationFlipAndAnchoredResizeThroughSaveAndHistory() =
        runTest {
            repository.loadOrCreate(PROJECT, SIZE, SIZE, 72)
            val original = SelectionMask(SIZE, SIZE).apply { coverage[5 * SIZE + 3] = 91 }
            repository.setSavedSelections(listOf(original))
            val ui = SavedSelections(repository) {}
            val cached = ui.saved.value
            assertNotNull(repository.compositeBuffer())
            ui.refreshIfChanged()
            assertTrue(cached === ui.saved.value)

            // (3,5) becomes (1,2) in the 6x4 crop, then (1,1), (2,1) and (6,2).
            assertTrue(repository.cropCanvas(IntBounds(2, 3, 7, 6)))
            assertTrue(repository.rotateCanvas(90))
            assertTrue(repository.flipCanvas(vertical = false))
            assertTrue(repository.resizeCanvas(8, 7, resample = false, anchor = CanvasOperations.Anchor.BOTTOM_RIGHT))
            val expected = ByteArray(8 * 7).apply { this[2 * 8 + 6] = 91 }
            ui.load(0)
            assertArrayEquals(expected, requireNotNull(repository.selection()).coverage)
            assertArrayEquals(
                expected,
                ui.saved.value
                    .single()
                    .coverage,
            )
            assertTrue(repository.undo())
            ui.refreshIfChanged()
            assertEquals(
                91,
                ui.saved.value
                    .single()
                    .coverageAt(2, 1),
            )
            assertTrue(repository.redo())
            repository.saveCanvas(PROJECT)
            assertNotNull(repository.loadCanvas(PROJECT))
            ui.refreshIfChanged()
            assertArrayEquals(
                expected,
                ui.saved.value
                    .single()
                    .coverage,
            )
            assertEquals(
                8,
                ui.saved.value
                    .single()
                    .width,
            )
            assertEquals(
                7,
                ui.saved.value
                    .single()
                    .height,
            )
        }

    @Test
    fun savedSlotChangesAndResamplingAreUndoableWithoutMutatingOlderSnapshots() =
        runTest {
            repository.loadOrCreate(PROJECT, SIZE, SIZE, 72)
            val original = mask(173)
            repository.setSavedSelections(listOf(original))
            original.clear()
            assertTrue(repository.resizeCanvas(4, 4, resample = true))
            val ui = SavedSelections(repository) {}
            ui.clear()
            assertTrue(ui.saved.value.isEmpty())
            assertTrue(repository.undo())
            ui.load(0)
            assertArrayEquals(ByteArray(16) { 173.toByte() }, requireNotNull(repository.selection()).coverage)
            assertTrue(repository.undo())
            ui.load(0)
            assertArrayEquals(mask(173).coverage, requireNotNull(repository.selection()).coverage)
            assertTrue(repository.undo())
            ui.refreshIfChanged()
            assertTrue(ui.saved.value.isEmpty())
            assertTrue(repository.redo())
            assertEquals(listOf(173), values())
        }

    @Test
    fun overBudgetResizeLeavesDimensionsHistorySlotsAndRevisionUntouched() =
        runTest {
            repository.loadOrCreate(PROJECT, SIZE, SIZE, 72)
            repository.setSavedSelections(listOf(mask(123)))
            val revision = repository.contentRevision
            val slotRevision = repository.savedSelectionRevision
            val depth = repository.undoDepth
            val before = repository.getCanvasSize()
            val failure = runCatching { repository.resizeCanvas(32, 32, resample = true) }.exceptionOrNull()
            assertEquals(CanvasRasterBudget.SAVED_SELECTION_METADATA_LIMIT_MESSAGE, failure?.message)
            assertEquals(revision, repository.contentRevision)
            assertEquals(slotRevision, repository.savedSelectionRevision)
            assertEquals(depth, repository.undoDepth)
            assertEquals(before, repository.getCanvasSize())
            assertEquals(listOf(123), values())
        }

    @Test
    fun readableLegacySlotsCanBeOpenedLeftUnchangedAndRemovedAboveTheNewAllowance() =
        runTest {
            openLegacySlots()
            val revision = repository.contentRevision
            repository.setSavedSelections(listOf(mask(1), mask(2), mask(3)))
            assertEquals(revision, repository.contentRevision)

            repository.setSavedSelections(listOf(mask(1), mask(2)))
            assertEquals(listOf(1, 2), values())
            assertTrue(repository.contentRevision > revision)
            repository.setSavedSelections(listOf(mask(2)))
            assertEquals(listOf(2), values())
            repository.setSavedSelections(emptyList())
            assertTrue(repository.savedSelections().isEmpty())
        }

    @Test
    fun smallerUnrelatedOrDuplicatedReplacementCannotMasqueradeAsLegacyRemoval() =
        runTest {
            openLegacySlots()
            val revision = repository.contentRevision
            for (replacement in listOf(listOf(mask(8), mask(9)), listOf(mask(1), mask(1)), listOf(mask(1), mask(2), mask(8)))) {
                val failure = runCatching { repository.setSavedSelections(replacement) }.exceptionOrNull()
                assertEquals(CanvasRasterBudget.SAVED_SELECTION_METADATA_LIMIT_MESSAGE, failure?.message)
                assertEquals(listOf(1, 2, 3), values())
                assertEquals(revision, repository.contentRevision)
            }
        }

    private suspend fun openLegacySlots() {
        storage.saveDocument(
            PROJECT,
            CanvasDocument(
                width = SIZE,
                height = SIZE,
                dpi = 72,
                backgroundColor = -1,
                activeLayerId = 1L,
                nextLayerId = 2L,
                layers = listOf(Layer(1L, "Legacy", 0)),
                savedSelections = (1..3).map { SelectionMaskCodec.encode(mask(it)) },
            ),
        )
        assertNotNull(repository.loadCanvas(PROJECT))
        assertEquals(listOf(1, 2, 3), values())
    }

    private fun values(): List<Int> = repository.savedSelections().map { it.coverageAt(0, 0) }

    private fun mask(value: Int): SelectionMask = SelectionMask(SIZE, SIZE).apply { coverage.fill(value.toByte()) }

    private companion object {
        const val PROJECT = 72L
        const val SIZE = 16
    }
}
