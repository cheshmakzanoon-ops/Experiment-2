package com.artflow.studio

import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.artflow.studio.data.repository.canvas.CanvasRasterBudget
import com.artflow.studio.domain.model.brush.BrushParams
import com.artflow.studio.domain.model.brush.PhysicalPaintMode
import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.presentation.ui.components.canvas.ArtFlowCanvasView
import com.artflow.studio.presentation.ui.components.canvas.EditorInput
import com.artflow.studio.presentation.ui.components.canvas.GestureControls
import com.artflow.studio.presentation.ui.components.canvas.ShapeEditState
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import javax.inject.Inject

@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class StrokeRejectionDeviceTest {
    @get:Rule val hilt = HiltAndroidRule(this)

    @Inject lateinit var document: CanvasRepository

    private lateinit var canvas: ArtFlowCanvasView
    private var eventTime = 0L
    private var downTime = 0L
    private var reject = false
    private var offer: ShapeEditState? = null
    private val messages = mutableListOf<String>()
    private val reason = CanvasRasterBudget.EDIT_LIMIT_MESSAGE

    @Test
    fun rejectedLiftReportsTheLimitAndRejectedNodeDragRestoresTheOriginalShape() {
        hilt.inject()
        val scenario = ActivityScenario.launch(SelectionCanvasTestActivity::class.java)
        try {
            runBlocking(Dispatchers.Main) { document.createCanvas(64, 64, 72) }
            scenario.onActivity { activity ->
                canvas = ArtFlowCanvasView(activity)
                // Inject a deterministic failure only at lift. The actual view, GL surface,
                // preview, shape recognition and undo/redo use their normal implementations.
                canvas.canvasRepository =
                    object : CanvasRepository by document {
                        override val editRejectionReason get() = if (reject) reason else document.editRejectionReason

                        override fun endStroke(strokeId: Long) {
                            if (reject) document.cancelStroke(strokeId) else document.endStroke(strokeId)
                        }
                    }
                canvas.attachToCanvas(64, 64, 72, Color.WHITE)
                canvas.setActiveLayerId(document.getActiveLayerId())
                val brush = BrushParams(size = 6f, smoothing = 0f, pressureToSize = 0f, physicalMode = PhysicalPaintMode.GOUACHE)
                canvas.setEditorInput(EditorInput(brushParams = brush, gestures = GestureControls(quickShapeDelayMs = 50)))
                canvas.onStatusMessage = { messages += it }
                canvas.onShapeEditChanged = { offer = it }
                activity.canvasContainer.addView(canvas)
            }
            runBlocking(Dispatchers.Main) {
                withTimeout(10_000) { while (canvas.width == 0 || canvas.height == 0 || !canvas.isPreviewAvailable) delay(10) }
                canvas.fitToView()
                eventTime = SystemClock.uptimeMillis()
                val blank = pixels()
                val history = document.historyMark
                reject = true
                send(MotionEvent.ACTION_DOWN, 10f, 42f)
                send(MotionEvent.ACTION_MOVE, 50f, 42f)
                send(MotionEvent.ACTION_UP, 50f, 42f)
                assertEquals(1, messages.count { it == reason })
                assertEquals(history, document.historyMark)
                assertArrayEquals(blank, pixels())

                reject = false
                send(MotionEvent.ACTION_DOWN, 10f, 20f)
                for (x in 14..50 step 4) send(MotionEvent.ACTION_MOVE, x.toFloat(), 20f)
                withTimeout(10_000) { while (messages.none { it.startsWith("QuickShape:") }) delay(10) }
                send(MotionEvent.ACTION_UP, 50f, 20f)
                val original = pixels()
                assertFalse(blank.contentEquals(original))
                val depth = document.undoDepth
                canvas.beginShapeEdit()
                val (x, y) = requireNotNull(offer).nodes.first()
                reject = true
                send(MotionEvent.ACTION_DOWN, x, y)
                send(MotionEvent.ACTION_MOVE, x + 10f, y + 15f)
                assertEquals(depth - 1, document.undoDepth)
                send(MotionEvent.ACTION_UP, x + 10f, y + 15f)
                assertEquals(2, messages.count { it == reason })
                assertNull(offer)
                assertEquals(depth, document.undoDepth)
                assertEquals(0, document.redoDepth)
                assertArrayEquals(original, pixels())
            }
        } finally {
            scenario.close()
            runBlocking(Dispatchers.Main) { document.dispose() }
        }
    }

    private suspend fun pixels() = requireNotNull(document.compositeBuffer()).pixels.copyOf()

    private fun send(
        action: Int,
        x: Float,
        y: Float,
    ) {
        eventTime += 20
        if (action == MotionEvent.ACTION_DOWN) downTime = eventTime
        val point = canvas.canvasToView(x, y)
        val pen =
            MotionEvent.PointerProperties().apply {
                id = 1
                toolType = MotionEvent.TOOL_TYPE_STYLUS
            }
        val sample =
            MotionEvent.PointerCoords().apply {
                this.x = point.first
                this.y = point.second
                pressure = 1f
                size = 1f
            }
        val event =
            MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                1,
                arrayOf(pen),
                arrayOf(sample),
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_STYLUS,
                0,
            )
        try {
            canvas.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }
}
