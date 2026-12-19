package com.artflow.studio.presentation.ui.screens.gallery

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.artflow.studio.R
import com.artflow.studio.domain.model.Project
import com.artflow.studio.presentation.ui.viewmodel.MAX_STACK_NAME
import com.artflow.studio.presentation.ui.viewmodel.MainUiState
import com.artflow.studio.presentation.ui.viewmodel.MainViewModel

/** What a gallery stack's menu can ask for; renaming and merging need a dialog. */
internal enum class StackCommand { RENAME, MERGE }

internal data class StackAction(
    val name: String,
    val command: StackCommand,
)

/** The gallery's dialogs and preview, and which of them is open. */
@Stable
internal class GalleryDialogs {
    var rename by mutableStateOf<Project?>(null)
    var delete by mutableStateOf<Project?>(null)
    var stack by mutableStateOf<Project?>(null)
    var preview by mutableStateOf<Pair<List<Project>, Int>?>(null)
    var batch by mutableStateOf<GalleryBatch?>(null)
    var stackAction by mutableStateOf<StackAction?>(null)
}

/** Shows whichever of the gallery's dialogs is open; [onBatchDone] runs after a batch action on the selection has been carried out. */
@Composable
internal fun GalleryDialogHost(
    dialogs: GalleryDialogs,
    uiState: MainUiState,
    chosen: List<Project>,
    viewModel: MainViewModel,
    onBatchDone: () -> Unit,
) {
    dialogs.preview?.let { (projects, index) ->
        GalleryPreview(projects, index, viewModel::previewImage) { dialogs.preview = null }
    }
    dialogs.batch?.takeIf { chosen.isNotEmpty() }?.let { action ->
        BatchDialog(action, chosen, existingStacks(uiState), viewModel) { done ->
            dialogs.batch = null
            if (done) onBatchDone()
        }
    }
    dialogs.stack?.let { project ->
        StackDialog("Stack ${project.name}", project.stack, existingStacks(uiState), onDismiss = { dialogs.stack = null }) { stack ->
            viewModel.moveToStack(project.id, stack)
            dialogs.stack = null
        }
    }
    dialogs.rename?.let { project ->
        RenameDialog(project, onDismiss = { dialogs.rename = null }) { name ->
            viewModel.rename(project, name)
            dialogs.rename = null
        }
    }
    dialogs.delete?.let { project ->
        DeleteDialog(project, onDismiss = { dialogs.delete = null }) {
            viewModel.delete(project)
            dialogs.delete = null
        }
    }
    dialogs.stackAction?.let { action -> StackActionDialog(action, existingStacks(uiState), viewModel) { dialogs.stackAction = null } }
}

@Composable
private fun StackActionDialog(
    action: StackAction,
    stacks: List<String>,
    viewModel: MainViewModel,
    onClose: () -> Unit,
) {
    when (action.command) {
        StackCommand.RENAME ->
            RenameStackDialog(action.name, stacks, onDismiss = onClose) { name ->
                viewModel.renameStack(action.name, name)
                onClose()
            }
        StackCommand.MERGE ->
            StackDialog(
                stringResource(R.string.gallery_stack_merge_title, action.name),
                null,
                stacks.filter { it != action.name },
                onDismiss = onClose,
            ) { target ->
                target?.let { viewModel.renameStack(action.name, it) }
                onClose()
            }
    }
}

/** A rename must not silently merge two stacks. Merging has its own explicit command. */
@Composable
private fun RenameStackDialog(
    initial: String,
    stacks: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    val name = text.trim()
    val collision = name != initial && name in stacks
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.gallery_stack_rename)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filterNot(Char::isISOControl).take(MAX_STACK_NAME) },
                label = { Text(stringResource(R.string.galleryscreen_name)) },
                singleLine = true,
                isError = collision,
                supportingText = { if (collision) Text(stringResource(R.string.gallery_stack_name_taken)) },
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = !collision && name.isNotEmpty() && name != initial) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun RenameDialog(
    project: Project,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var text by remember(project.id) { mutableStateOf(project.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.galleryscreen_rename_artwork)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(stringResource(R.string.galleryscreen_name)) },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(onClick = { onRename(text) }, enabled = text.isNotBlank()) { Text(stringResource(R.string.layer_rename)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun DeleteDialog(
    project: Project,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    var truncated by remember(project.name) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(R.string.galleryscreen_delete_project, project.name),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { truncated = it.hasVisualOverflow },
            )
        },
        text = {
            // Keep the full name available for distinguishing artworks with the same prefix.
            val warning = stringResource(R.string.galleryscreen_the_artwork_and_its_layers_are_removed)
            Text(if (truncated) "$warning\n\n${project.name}" else warning, Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            TextButton(
                onClick = onDelete,
            ) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

internal fun existingStacks(state: MainUiState): List<String> = (state as? MainUiState.Success)?.stackNames.orEmpty()
