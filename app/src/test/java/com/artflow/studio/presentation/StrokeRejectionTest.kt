package com.artflow.studio.presentation

import android.content.Context
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.data.repository.canvas.CanvasRasterBudget
import com.artflow.studio.data.repository.canvas.CanvasRepositoryImpl
import com.artflow.studio.domain.model.brush.BrushParams
import com.artflow.studio.domain.model.brush.PhysicalPaintMode
import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.presentation.ui.viewmodel.ModelController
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock

@OptIn(ExperimentalCoroutinesApi::class)
class StrokeRejectionTest {
    private lateinit var canvas: CanvasRepositoryImpl
    private val messages = mutableListOf<String>()
    private val brush = BrushParams(size = 5f, physicalMode = PhysicalPaintMode.GOUACHE)

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        canvas = CanvasRepositoryImpl(ProjectStorage(mock(Context::class.java)))
    }

    @After
    fun cleanup() {
        canvas.dispose()
        Dispatchers.resetMain()
    }

    /** Keep the real previews and undo stack, refusing only the chosen segment at commit. */
    private fun rejectSegment(number: Int) =
        object : CanvasRepository by canvas {
            private var attempts = 0
            override val editRejectionReason get() = CanvasRasterBudget.EDIT_LIMIT_MESSAGE

            override fun endStroke(strokeId: Long) {
                if (++attempts == number) canvas.cancelStroke(strokeId) else canvas.endStroke(strokeId)
            }
        }

    @Test
    fun rejectedModelStrokeReleasesAllPreviewsAndTheNextGestureCanCommit() =
        runTest {
            canvas.createCanvas(64, 64, 72)
            val original = requireNotNull(canvas.compositeBuffer()).pixels.copyOf()
            val preview = requireNotNull(canvas.compositePreview()).pixels.copyOf()
            val history = canvas.historyMark
            val previews = mutableListOf<Boolean>()
            val controller = ModelController(rejectSegment(1), backgroundScope, messages::add)
            val painter = controller.painter({ brush }, canvas::getActiveLayerId, previews::add)
            painter.begin(0.2f, 0.5f, 1f)
            painter.end()
            painter.begin(0.8f, 0.5f, 1f)
            painter.finish()
            assertEquals(listOf(CanvasRasterBudget.EDIT_LIMIT_MESSAGE), messages)
            assertFalse(previews.last())
            assertEquals(history, canvas.historyMark)
            assertNull(canvas.activeStroke(1))
            assertNull(canvas.activeStroke(2))
            assertArrayEquals(preview, requireNotNull(canvas.compositePreview()).pixels)
            assertArrayEquals(original, requireNotNull(canvas.compositeBuffer()).pixels)

            painter.begin(0.5f, 0.5f, 1f)
            painter.finish()
            assertEquals(1, messages.size)
            assertEquals(history + 1, canvas.historyMark)
            assertFalse(original.contentEquals(requireNotNull(canvas.compositeBuffer()).pixels))
        }

    @Test
    fun aRejectedSeamKeepsEarlierCommitsAndCancelsLaterSegments() =
        runTest {
            canvas.createCanvas(64, 64, 72)
            val original = requireNotNull(canvas.compositeBuffer()).pixels.copyOf()
            val preview = requireNotNull(canvas.compositePreview()).pixels.copyOf()
            val depth = canvas.undoDepth
            val controller = ModelController(rejectSegment(2), backgroundScope, messages::add)
            val painter = controller.painter({ brush }, canvas::getActiveLayerId)
            listOf(0.2f, 0.5f, 0.8f).forEach { u ->
                painter.begin(u, 0.5f, 1f)
                painter.end()
            }
            painter.finish()
            assertEquals(listOf(CanvasRasterBudget.EDIT_LIMIT_MESSAGE), messages)
            assertEquals(depth + 1, canvas.undoDepth)
            assertNull(canvas.activeStroke(3))
            assertFalse(original.contentEquals(requireNotNull(canvas.compositeBuffer()).pixels))
            assertTrue(canvas.undo())
            assertArrayEquals(preview, requireNotNull(canvas.compositePreview()).pixels)
            assertArrayEquals(original, requireNotNull(canvas.compositeBuffer()).pixels)
        }
}
