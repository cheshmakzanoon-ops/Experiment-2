package com.artflow.studio.presentation.ui.screens.canvas

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.artflow.studio.R
import com.artflow.studio.presentation.ui.viewmodel.RecoveryFailure

private enum class RecoveryChoice { REVIEW, REPLACE, DELETE }

/**
 * The warning must have a real viewport, even in split screen. Scroll the title with it and keep
 * the safe actions pinned only if there is room for two rows of buttons and the start of the notice.
 * Destructive choices always follow the warning in the same scrollable content.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RecoveryPrompt(
    title: String,
    modifier: Modifier,
    scroll: ScrollState,
    onDismissRequest: () -> Unit,
    actions: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    BasicAlertDialog(onDismissRequest = onDismissRequest, modifier = modifier) {
        Surface(
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            contentColor = AlertDialogDefaults.textContentColor,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                val typography = MaterialTheme.typography
                val line = with(LocalDensity.current) { typography.labelLarge.lineHeight.toDp() }
                val pinActions = maxHeight >= (line + 16.dp).coerceAtLeast(48.dp) * 2 + 64.dp
                val titleStyle = if (maxHeight < 240.dp) typography.titleMedium else typography.headlineSmall
                val footer: @Composable () -> Unit = {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions() }
                }
                Column {
                    val body = if (pinActions) Modifier.weight(1f, fill = false) else Modifier
                    Column(
                        body.fillMaxWidth().verticalScroll(scroll),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            title,
                            style = titleStyle,
                            color = AlertDialogDefaults.titleContentColor,
                            modifier = Modifier.semantics { heading() },
                        )
                        ProvideTextStyle(typography.bodyMedium) { content() }
                        if (!pinActions) footer()
                    }
                    if (pinActions) footer()
                }
            }
        }
    }
}

/** A separate copy preserves both versions. Replacing live edits or deleting recovery needs a second tap. */
@Composable
internal fun RecoveryDialog(
    dirty: Boolean,
    busy: Boolean,
    failure: RecoveryFailure?,
    onDismiss: () -> Unit,
    onRecover: () -> Unit,
    onCopy: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var choice by remember { mutableStateOf(RecoveryChoice.REVIEW) }
    val back = {
        if (choice == RecoveryChoice.REVIEW) onDismiss() else choice = RecoveryChoice.REVIEW
    }
    RecoveryPrompt(
        title = stringResource(R.string.canvasscreen_autosave_found),
        // A warning replaces a button near the bottom of the choices. Start at the top again.
        scroll = key(choice, busy, failure) { rememberScrollState() },
        onDismissRequest = { if (!busy) back() },
        modifier = modifier,
        actions = {
            if (!busy) {
                TextButton(onClick = back) {
                    Text(stringResource(if (choice == RecoveryChoice.REVIEW) R.string.recovery_later else R.string.recovery_back))
                }
            }
        },
    ) {
        val announcement = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        when {
            busy -> {
                Text(stringResource(R.string.recovery_busy), announcement)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            choice != RecoveryChoice.REVIEW -> {
                val deleting = choice == RecoveryChoice.DELETE
                val warning = if (deleting) R.string.recovery_delete_warning else R.string.recovery_replace_warning
                Text(stringResource(warning), announcement)
                TextButton(onClick = {
                    // A failed attempt returns to the options and needs a fresh confirmation.
                    choice = RecoveryChoice.REVIEW
                    if (deleting) onDiscard() else onRecover()
                }) {
                    Text(
                        stringResource(if (deleting) R.string.recovery_confirm_delete else R.string.recovery_confirm_replace),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            else -> {
                if (failure != null) {
                    val message =
                        when (failure) {
                            RecoveryFailure.INCOMPLETE -> R.string.recovery_incomplete
                            RecoveryFailure.UNAVAILABLE -> R.string.recovery_unavailable
                            RecoveryFailure.COPY_SAVED -> R.string.recovery_copy_pending
                        }
                    Text(stringResource(message), announcement, color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(R.string.recovery_options))
                Button(onClick = onCopy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.recovery_copy))
                }
                OutlinedButton(
                    onClick = { if (dirty) choice = RecoveryChoice.REPLACE else onRecover() },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.canvasscreen_recover)) }
                TextButton(onClick = { choice = RecoveryChoice.DELETE }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.recovery_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
internal fun CanvasExitDialog(
    protected: Boolean,
    saving: Boolean,
    onDismiss: () -> Unit,
    onReview: () -> Unit,
    onSave: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    RecoveryPrompt(
        onDismissRequest = { if (!saving) onDismiss() },
        modifier = modifier,
        title = stringResource(R.string.canvasscreen_save_changes),
        scroll = rememberScrollState(),
        actions = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.canvasscreen_stay)) }
            TextButton(enabled = !saving, onClick = if (protected) onReview else onSave) {
                val label =
                    when {
                        saving -> R.string.canvas_finishing
                        protected -> R.string.recovery_review
                        else -> R.string.canvas_save_and_leave
                    }
                Text(stringResource(label))
            }
        },
    ) {
        val message = if (protected) R.string.recovery_exit_notice else R.string.canvasscreen_this_project_has_unsaved_changes
        Text(stringResource(message))
        TextButton(enabled = !saving, onClick = onDiscard) {
            Text(stringResource(R.string.canvasscreen_discard_and_leave))
        }
    }
}
