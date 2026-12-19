package com.artflow.studio.presentation.ui.screens.canvas

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.artflow.studio.R
import com.artflow.studio.presentation.ui.viewmodel.RecoveryFailure

private enum class RecoveryChoice { REVIEW, REPLACE, DELETE }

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
    AlertDialog(
        onDismissRequest = { if (!busy) back() },
        modifier = modifier,
        title = { Text(stringResource(R.string.canvasscreen_autosave_found)) },
        text = {
            // A warning replaces a button near the bottom of the choices. Always show its first line.
            val scroll = key(choice, busy, failure) { rememberScrollState() }
            val announcement = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    busy -> {
                        Text(stringResource(R.string.recovery_busy), announcement)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    choice == RecoveryChoice.DELETE -> Text(stringResource(R.string.recovery_delete_warning), announcement)
                    choice == RecoveryChoice.REPLACE -> Text(stringResource(R.string.recovery_replace_warning), announcement)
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
        },
        confirmButton = {
            if (!busy && choice != RecoveryChoice.REVIEW) {
                val deleting = choice == RecoveryChoice.DELETE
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
        },
        dismissButton = {
            if (!busy) {
                TextButton(onClick = back) {
                    Text(stringResource(if (choice == RecoveryChoice.REVIEW) R.string.recovery_later else R.string.recovery_back))
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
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
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        modifier = modifier,
        title = { Text(stringResource(R.string.canvasscreen_save_changes)) },
        text = {
            val message = if (protected) R.string.recovery_exit_notice else R.string.canvasscreen_this_project_has_unsaved_changes
            Text(stringResource(message), Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = {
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
        dismissButton = {
            FlowRow {
                TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.canvasscreen_stay)) }
                TextButton(enabled = !saving, onClick = onDiscard) { Text(stringResource(R.string.canvasscreen_discard_and_leave)) }
            }
        },
    )
}
