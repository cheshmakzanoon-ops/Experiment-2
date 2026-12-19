package com.artflow.studio.presentation.ui.screens.canvas

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.artflow.studio.R

private enum class RecoveryChoice { REVIEW, REPLACE, DELETE }

/** A separate copy preserves both versions. Replacing live edits or deleting recovery needs a second tap. */
@Composable
internal fun RecoveryDialog(
    dirty: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onRecover: () -> Unit,
    onCopy: () -> Unit,
    onDiscard: () -> Unit,
) {
    var choice by remember { mutableStateOf(RecoveryChoice.REVIEW) }
    val back = {
        if (choice == RecoveryChoice.REVIEW) onDismiss() else choice = RecoveryChoice.REVIEW
    }
    AlertDialog(
        onDismissRequest = { if (!busy) back() },
        title = { Text(stringResource(R.string.canvasscreen_autosave_found)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    busy -> {
                        Text(stringResource(R.string.recovery_busy))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    choice == RecoveryChoice.DELETE -> Text(stringResource(R.string.recovery_delete_warning))
                    choice == RecoveryChoice.REPLACE -> Text(stringResource(R.string.recovery_replace_warning))
                    else -> {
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
                TextButton(onClick = if (deleting) onDiscard else onRecover) {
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
