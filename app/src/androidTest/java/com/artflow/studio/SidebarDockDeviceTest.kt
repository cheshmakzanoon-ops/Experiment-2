package com.artflow.studio

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.artflow.studio.presentation.ui.components.editor.StudioSidebar
import com.artflow.studio.presentation.ui.components.editor.StudioSidebarActions
import com.artflow.studio.presentation.ui.components.editor.StudioSidebarState
import com.artflow.studio.presentation.ui.theme.ArtFlowThemeFlags
import com.artflow.studio.presentation.ui.theme.LocalArtFlowFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SidebarDockDeviceTest {
    @get:Rule val compose = createComposeRule()

    private var dockRight by mutableStateOf(true)
    private var direction by mutableStateOf(LayoutDirection.Ltr)
    private var state by mutableStateOf(StudioSidebarState(1f, 0.5f, true, true, false, sizeRange = 1f..100f))

    @Test
    fun readoutChangesKeepBothSlidersOnTheChosenPhysicalEdgeDuringADrag() {
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, 2f),
                LocalLayoutDirection provides direction,
                LocalArtFlowFlags provides ArtFlowThemeFlags(largeTouchTargets = true),
            ) {
                MaterialTheme {
                    Box(Modifier.size(216.dp, 400.dp).testTag("workspace")) {
                        StudioSidebar(
                            state,
                            StudioSidebarActions(
                                onSize = { state = state.copy(size = it) },
                                onOpacity = { state = state.copy(opacity = it) },
                                onModify = {},
                                onUndo = {},
                                onRedo = {},
                            ),
                            modifier = Modifier.align(Alignment.Center).padding(horizontal = 8.dp),
                            dockRight = dockRight,
                        )
                    }
                }
            }
        }
        for (layout in LayoutDirection.entries) {
            for (right in listOf(true, false)) {
                compose.runOnIdle {
                    direction = layout
                    dockRight = right
                }
                drag("Brush size ", "100 px", "1 px", right)
                drag("Opacity ", "100%", "1%", right)
            }
        }
    }

    private fun drag(
        label: String,
        maximum: String,
        minimum: String,
        right: Boolean,
    ) {
        val area = compose.onNodeWithTag("workspace").fetchSemanticsNode().boundsInRoot
        val slider = compose.onNode(hasContentDescription(label, substring = true))
        val before = slider.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(if (right) before.left > area.center.x else before.right < area.center.x)
        slider.performTouchInput {
            down(Offset(centerX, height - 2f))
            moveTo(Offset(centerX, 2f))
        }
        val labelNode = compose.onNodeWithText(maximum).assertIsDisplayed()
        val readout = labelNode.fetchSemanticsNode().boundsInRoot
        assertTrue(if (right) readout.right <= before.left else readout.left >= before.right)
        assertEquals(before, slider.fetchSemanticsNode().boundsInRoot)
        slider.performTouchInput { moveTo(Offset(centerX, height - 2f)) }
        compose.onNodeWithText(minimum).assertIsDisplayed()
        assertEquals(before, slider.fetchSemanticsNode().boundsInRoot)
        slider.performTouchInput { up() }
        compose.onNodeWithText(minimum).assertDoesNotExist()
        assertEquals(before, slider.fetchSemanticsNode().boundsInRoot)
    }
}
