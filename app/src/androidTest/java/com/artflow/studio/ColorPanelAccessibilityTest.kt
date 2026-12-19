package com.artflow.studio

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.artflow.studio.presentation.ui.components.color.ColorPanel
import com.artflow.studio.presentation.ui.components.color.PaletteEdits
import com.artflow.studio.presentation.ui.components.color.SecondarySwatch
import com.artflow.studio.presentation.ui.theme.ArtFlowThemeFlags
import com.artflow.studio.presentation.ui.theme.LocalArtFlowFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ColorPanelAccessibilityTest {
    @get:Rule val compose = createComposeRule()

    private val green = 0x7F00FF00
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private var color by mutableIntStateOf(green)

    private fun showPanel() {
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, 2f),
                LocalArtFlowFlags provides ArtFlowThemeFlags(largeTouchTargets = true),
            ) {
                MaterialTheme {
                    ColorPanel(
                        color = color,
                        recentColors = listOf(white, 0),
                        palettes = emptyList(),
                        onColorSelected = { color = it },
                        onClearRecents = {},
                        onSavePalette = { _, _ -> },
                        palettesEdit =
                            PaletteEdits(
                                onCreate = {},
                                onRename = { _, _ -> },
                                onDuplicate = {},
                                onRemove = {},
                                onAddColor = { _, _ -> },
                                onRemoveColor = { _, _ -> },
                                onReplaceColor = { _, _, _ -> },
                            ),
                        secondary = SecondarySwatch(black) { color = black },
                        modifier = Modifier.width(224.dp).height(280.dp),
                    )
                }
            }
        }
    }

    @Test
    fun namedChannelsExposeUnitsAndSupportPreciseEntryAtLargeTextSize() {
        showPanel()
        choose("Value")
        control("Hue", "120°")
        control("Saturation", "100%")
        control("Exact Saturation", "100%")
        val layouts = mutableListOf<TextLayoutResult>()
        compose
            .onNode(hasText("100%") and hasAnyAncestor(hasContentDescription("Exact Saturation")), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val text = layouts.single()
        assertEquals("100%".length, text.getLineEnd(0, visibleEnd = true))
        assertFalse("The percent sign must be visible", text.isLineEllipsized(0))
        assertTrue("The scaled readout must fit", text.getLineRight(0) <= text.size.width)
        choose("RGB")
        control("Red", "0").performSemanticsAction(SemanticsActions.SetProgress) { it(64f) }
        compose.runOnIdle { assertEquals(0x7F40FF00, color) }
        control("Exact Blue", "0").performClick()
        compose.onNodeWithText("Blue").performTextReplacement("256")
        compose.onNodeWithText("OK").assertIsNotEnabled()
        compose.onNodeWithText("Blue").performTextReplacement("128")
        compose.onNodeWithText("OK").performClick()
        compose.runOnIdle { assertEquals(0x7F40FF80, color) }
        choose("CMYK")
        control("Black", "0%")
    }

    @Test
    fun brightnessAndSaturationRestoreTheSelectedHueAfterBlackAndGrey() {
        showPanel()
        choose("Value")
        control("Brightness", "100%").performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        compose.runOnIdle { assertEquals(0x7F000000, color) }
        control("Hue", "120°")
        control("Saturation", "100%")
        control("Brightness", "0%").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.runOnIdle { assertEquals(green, color) }

        control("Saturation", "100%").performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        compose.runOnIdle { assertEquals(0x7FFFFFFF, color) }
        control("Hue", "120°")
        control("Saturation", "0%").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.runOnIdle { assertEquals(green, color) }
    }

    @Test
    fun exactChannelsCanBeSetWhileBlackAndAnExternalColourUpdatesHueAndAlpha() {
        color = 0x7F000000
        showPanel()
        choose("Value")
        control("Exact Hue", "0°").performClick()
        compose.onNodeWithText("Hue").performTextReplacement("120")
        compose.onNodeWithText("OK").performClick()
        control("Exact Saturation", "0%").performClick()
        compose.onNodeWithText("Saturation").performTextReplacement("100")
        compose.onNodeWithText("OK").performClick()
        compose.runOnIdle { assertEquals(0x7F000000, color) }
        control("Hue", "120°")
        control("Saturation", "100%")
        control("Brightness", "0%").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.runOnIdle {
            assertEquals(green, color)
            color = 0x400000FF
        }
        control("Hue", "240°")
        control("Brightness", "100%").performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
        compose.runOnIdle { assertEquals(0x40000080, color) }
    }

    @Test
    fun previousSecondaryAndRecentSwatchesIdentifyTheColourAndAcceptEdgeTaps() {
        showPanel()
        revealRow(hasContentDescription("Previous colour"))
        control("Secondary colour, tap to swap", "#000000").performClick()
        compose.runOnIdle { assertEquals(black, color) }
        control("Previous colour", "#7F00FF00").performClick()
        compose.runOnIdle { assertEquals(green, color) }
        revealRow(hasContentDescription("White swatch"))
        val opaque = control("White swatch", "#FFFFFF")
        val transparent = control("Transparent swatch", "#00000000")
        val first = opaque.fetchSemanticsNode().touchBoundsInRoot
        val second = transparent.fetchSemanticsNode().touchBoundsInRoot
        assertTrue("Large targets must be honoured", first.width >= 56f && first.height >= 56f)
        assertFalse("Adjacent swatches must have independent targets", first.overlaps(second))
        opaque.performTouchInput { click(Offset(4f, centerY)) }
        compose.runOnIdle { assertEquals(white, color) }
        transparent.performTouchInput { click(Offset(4f, centerY)) }
        compose.runOnIdle { assertEquals(0, color) }
    }

    private fun choose(label: String) {
        revealRow(hasText(label))
        compose
            .onNodeWithText(label)
            .performScrollTo()
            .assertIsDisplayed()
            .performTouchInput { click() }
    }

    // Reveal the horizontal strip in its vertical parent before bringing its child across.
    private fun revealRow(child: SemanticsMatcher) {
        val horizontal = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        compose.onNode(horizontal and hasAnyDescendant(child)).performScrollTo()
    }

    private fun control(
        description: String,
        value: String,
    ) = compose
        .onNodeWithContentDescription(description)
        .performScrollTo()
        .assertIsDisplayed()
        .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value))
}
