package com.artflow.studio

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.artflow.studio.presentation.ui.screens.canvas.CanvasExitDialog
import com.artflow.studio.presentation.ui.screens.canvas.RecoveryDialog
import com.artflow.studio.presentation.ui.viewmodel.RecoveryFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecoveryDialogTest {
    @get:Rule val compose = createComposeRule()

    private val compact = Modifier.width(312.dp).heightIn(max = 300.dp)

    // A dialog owns a separate Android window. Scale its actual text style instead of the host's density.
    private val largeText = Typography().let { it.copy(bodyMedium = it.bodyMedium.copy(fontSize = 24.sp, lineHeight = 32.sp)) }
    private val announcement = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val scroll get() = compose.onNode(hasScrollAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
    private var busy by mutableStateOf(false)
    private var failure by mutableStateOf<RecoveryFailure?>(null)
    private val actions = mutableListOf<String>()

    private fun showRecovery() {
        compose.setContent {
            MaterialTheme(typography = largeText) {
                RecoveryDialog(
                    dirty = true,
                    busy = busy,
                    failure = failure,
                    onDismiss = { actions += "dismiss" },
                    onCopy = { actions += "copy" },
                    onRecover = { actions += "recover" },
                    onDiscard = {
                        actions += "delete"
                        busy = true
                    },
                    modifier = compact,
                )
            }
        }
    }

    @Test
    fun scrollingToDestructiveChoicesNeverSkipsTheBeginningOfEitherWarning() {
        showRecovery()
        compose.onNodeWithText("Discard autosave").performScrollTo().assertIsDisplayed()
        assertTrue(scroll.value() > 0f)
        compose.onNodeWithText("Discard autosave").performClick()
        compose.onNodeWithText("Permanently delete", substring = true).assertIsDisplayed().assert(announcement)
        assertTrue("The warning must span more than one viewport", scroll.maxValue() > 0f)
        assertEquals(0f, scroll.value(), 0f)
        compose.onNodeWithText("Go back").performClick()
        compose
            .onNodeWithText("Recover")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithText("Recovering will replace", substring = true).assertIsDisplayed().assert(announcement)
        assertEquals(0f, scroll.value(), 0f)
        assertTrue(actions.isEmpty())
        compose.onNodeWithText("Replace edits").assertIsDisplayed().performClick()
        assertEquals(listOf("recover"), actions)
    }

    @Test
    fun failedDeletionReturnsToTheChoicesAndNeedsFreshConfirmation() {
        showRecovery()
        compose.onNodeWithText("Discard autosave").performScrollTo().performClick()
        compose.onNodeWithText("Delete autosave").performClick()
        compose.onNodeWithText("Updating recovery", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Decide later").assertDoesNotExist()
        compose.onNodeWithText("Delete autosave").assertDoesNotExist()
        compose.runOnIdle {
            failure = RecoveryFailure.INCOMPLETE
            busy = false
        }
        compose.onNodeWithText("Saving is still paused", substring = true).assertIsDisplayed().assert(announcement)
        compose.onNodeWithText("Delete autosave").assertDoesNotExist()
        compose
            .onNodeWithText("Save as copy")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { failure = RecoveryFailure.COPY_SAVED }
        compose.onNodeWithText("A copy was saved", substring = true).assertIsDisplayed().assert(announcement)
        assertEquals(0f, scroll.value(), 0f)
        compose.onNodeWithText("Decide later").performClick()
        assertEquals(listOf("delete", "copy", "dismiss"), actions)
    }

    @Test
    fun protectedExitNoticeScrollsAndPreventsCompetingActionsWhileSaving() {
        compose.setContent {
            MaterialTheme(typography = largeText) {
                CanvasExitDialog(
                    protected = true,
                    saving = busy,
                    onDismiss = { actions += "stay" },
                    onReview = { actions += "review" },
                    onSave = { actions += "save" },
                    onDiscard = { actions += "discard" },
                    modifier = compact,
                )
            }
        }
        val end = scroll.maxValue()
        assertTrue("The compact notice must scroll", end > 0f)
        compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, end) }
        assertEquals(end, scroll.value(), 1f)
        compose.onNodeWithText("Review autosave").assertIsDisplayed().performClick()
        assertEquals(listOf("review"), actions)
        compose.runOnIdle { busy = true }
        compose.onNodeWithText("Finishing…").assertIsNotEnabled()
        compose.onNodeWithText("Discard and leave").assertIsNotEnabled()
        compose.onNodeWithText("Stay").assertIsNotEnabled()
    }
}
