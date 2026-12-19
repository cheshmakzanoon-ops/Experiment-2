package com.artflow.studio

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.artflow.studio.presentation.ui.components.editor.ColorChip
import com.artflow.studio.presentation.ui.components.editor.HistoryScrubber
import com.artflow.studio.presentation.ui.components.editor.StudioButton
import com.artflow.studio.presentation.ui.components.editor.StudioSidebar
import com.artflow.studio.presentation.ui.components.editor.StudioSidebarActions
import com.artflow.studio.presentation.ui.components.editor.StudioSidebarState
import com.artflow.studio.presentation.ui.components.editor.StudioTopBar
import com.artflow.studio.presentation.ui.theme.ArtFlowThemeFlags
import com.artflow.studio.presentation.ui.theme.LocalArtFlowFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StudioChromeAccessibilityTest {
    @get:Rule val compose = createComposeRule()

    private val size get() = compose.onNode(hasContentDescription("Brush size ", substring = true))
    private val opacity get() = compose.onNode(hasContentDescription("Opacity ", substring = true))
    private val modify get() = compose.onNodeWithContentDescription("Modify: pick a colour from the canvas")
    private val undo get() = compose.onNodeWithContentDescription("Undo")
    private val redo get() = compose.onNodeWithContentDescription("Redo")

    private var state by mutableStateOf(
        StudioSidebarState(
            size = 1f,
            opacity = 0.2f,
            canUndo = true,
            canRedo = true,
            eyedropperActive = false,
            sizeRange = 1f..65f,
            opacityRange = 0.2f..0.6f,
        ),
    )
    private val actions = mutableListOf<String>()
    private var quickMenu by mutableStateOf<(() -> Unit)?>({ actions += "quick" })

    private fun showSidebar(
        height: Int,
        largeTargets: Boolean,
        width: Int = 400,
    ) {
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, 2f),
                LocalArtFlowFlags provides ArtFlowThemeFlags(largeTouchTargets = largeTargets),
            ) {
                MaterialTheme {
                    Box(Modifier.width(width.dp).height(height.dp)) {
                        StudioSidebar(
                            state,
                            StudioSidebarActions(
                                onSize = { state = state.copy(size = it) },
                                onOpacity = { state = state.copy(opacity = it) },
                                onModify = { state = state.copy(eyedropperActive = true) },
                                onUndo = { actions += "undo" },
                                onRedo = { actions += "redo" },
                                onQuickMenu = quickMenu,
                                onHistory = { actions += "history" },
                            ),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun shortSidebarKeepsIndependentLargeTouchTargetsAndLongPressActions() {
        showSidebar(height = 204, largeTargets = true)
        val targets = listOf(size, modify, opacity, undo, redo).map { it.assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot }
        targets.forEachIndexed { index, bounds ->
            assertTrue("Small target $bounds", bounds.width >= 56f && bounds.height >= 56f)
            assertTrue("Clipped target $bounds", bounds.top >= 0f && bounds.bottom <= 204f)
            targets.take(index).forEach { other -> assertFalse("Overlapping targets $bounds and $other", bounds.overlaps(other)) }
        }
        // Touch well outside the narrow painted tracks. Both sliders must take the tap,
        // and the half-way position maps to one quarter of the brush's size range.
        size.performTouchInput { click(Offset(4f, centerY)) }
        opacity.performTouchInput { click(Offset(right - 4f, centerY)) }
        modify.performTouchInput { click(Offset(4f, centerY)) }
        modify.assertIsSelected().performSemanticsAction(SemanticsActions.OnLongClick)
        undo.performTouchInput { click() }
        redo.performTouchInput { click() }
        redo.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.runOnIdle {
            assertEquals(17f, state.size, 0.001f)
            assertEquals(0.4f, state.opacity, 0.001f)
            assertEquals(listOf("quick", "undo", "redo", "history"), actions)
            state = state.copy(canRedo = false)
            quickMenu = null
        }
        redo.assertIsNotEnabled()
        modify.assertHasClickAction().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
    }

    @Test
    fun tinyWindowKeepsTheCanvasCentreFreeAndHistoryReachable() {
        showSidebar(height = 136, largeTargets = true, width = 216)
        val bounds = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("Sidebar covers the canvas centre: $bounds", bounds.width <= 72f)
        redo.performScrollTo().assertIsDisplayed().performTouchInput { click() }
        size.performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals(listOf("redo"), actions)
            assertEquals(17f, state.size, 0.001f)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun focusedSlidersRespectBrushRangesForKeyboardAndAccessibilityActions() {
        showSidebar(height = 400, largeTargets = false)
        size.performSemanticsAction(SemanticsActions.RequestFocus)
        size.assertIsFocused().performKeyInput { pressKey(Key.MoveEnd) }
        compose.onNodeWithContentDescription("Brush size 65 px").assertIsFocused()
        size.performKeyInput { pressKey(Key.PageDown) }
        compose.runOnIdle { assertEquals(1f + 64f * 0.9f * 0.9f, state.size, 0.001f) }
        size.performKeyInput { pressKey(Key.MoveHome) }
        compose.runOnIdle { assertEquals(1f, state.size, 0f) }
        opacity.performSemanticsAction(SemanticsActions.RequestFocus)
        opacity.assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        compose.runOnIdle { assertEquals(0.204f, state.opacity, 0.001f) }
        opacity.performSemanticsAction(SemanticsActions.SetProgress) { it(0.25f) }
        compose
            .onNodeWithContentDescription("Opacity 30%")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "30%"))
        opacity.performSemanticsAction(SemanticsActions.SetProgress) { it(2f) }
        compose.runOnIdle { assertEquals(0.6f, state.opacity, 0.001f) }
    }

    @Test
    fun historyCanScrubAndCloseWithLargeTextOnANarrowScreen() {
        var step by mutableStateOf(15)
        var closed = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                MaterialTheme {
                    HistoryScrubber(step, 30 - step, { step = it }, { closed = true }, Modifier.width(216.dp))
                }
            }
        }
        val history = compose.onNodeWithContentDescription("History").assertIsDisplayed()
        assertTrue("History needs a usable track", history.fetchSemanticsNode().boundsInRoot.width >= 120f)
        history.performSemanticsAction(SemanticsActions.SetProgress) { it(24f) }
        compose.onNodeWithText("History 24 / 30").assertIsDisplayed()
        compose.onNodeWithText("Done").assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test
    fun compactBarScrollsBothToolGroupsWithoutMovingTheColourDropTarget() {
        val taps = mutableListOf<StudioButton>()
        var dropped = false
        var color by mutableStateOf(0xFFFFFFFF.toInt())
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, 2f),
                LocalArtFlowFlags provides ArtFlowThemeFlags(largeTouchTargets = true),
            ) {
                MaterialTheme {
                    StudioTopBar(
                        highlighted = setOf(StudioButton.PAINT),
                        openMenu = null,
                        onButton = { taps += it },
                        onDismissMenu = {},
                        menuFor = {},
                        colorSwatch = {
                            ColorChip(
                                color = color,
                                onClick = { color = 0 },
                                modifier =
                                    Modifier.pointerInput(Unit) {
                                        detectDragGestures(onDragEnd = { dropped = true }) { change, _ -> change.consume() }
                                    },
                            )
                        },
                        modifier = Modifier.width(216.dp),
                    )
                }
            }
        }
        val swatch = compose.onNodeWithContentDescription("Colour")
        val original = swatch.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("A full-sized swatch should be visible", original.width >= 56f && original.height >= 56f)
        swatch.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "White · #FFFFFF"))
        compose.onNodeWithText("Gallery").performTouchInput { click() }
        compose.onNodeWithContentDescription("Transform").performScrollTo().performTouchInput { click() }
        compose.onNodeWithContentDescription("Layers").performScrollTo().performTouchInput { click() }
        assertEquals(original, swatch.fetchSemanticsNode().boundsInRoot)
        swatch.performTouchInput { swipe(center, center - Offset(110f, 0f)) }
        compose.runOnIdle {
            assertEquals(listOf(StudioButton.GALLERY, StudioButton.TRANSFORM, StudioButton.LAYERS), taps)
            assertTrue(dropped)
            assertEquals(0xFFFFFFFF.toInt(), color)
        }
        swatch.performTouchInput { click() }
        swatch.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Transparent"))
    }

    @Test
    fun swatchPreservesTheCallersActionLabel() {
        compose.setContent {
            ColorChip(0, {}, Modifier.semantics { contentDescription = "Use the current colour for the background" })
        }
        compose.onNodeWithContentDescription("Use the current colour for the background").assertIsDisplayed()
    }
}
