package com.artflow.studio.presentation.ui.components.export

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.export.ExportResult
import com.artflow.studio.presentation.ui.viewmodel.CanvasViewModel
import com.artflow.studio.presentation.ui.viewmodel.ExportPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.IOException

/** Platform actions are lifecycle-aware and never assume an external viewer is installed. */
data class ExportActions(
    val share: (ExportResult) -> Unit,
    val open: (ExportResult) -> Unit,
    val saveFile: (ExportResult) -> Unit,
    val gallery: (ExportResult) -> Unit,
    val exportTimelapse: (() -> Unit)? = null,
    val clearTimelapse: (() -> Unit)? = null,
    val export: (ExportOptions) -> Unit = {},
    val dismissResult: () -> Unit = {},
)

@Composable
fun rememberExportActions(viewModel: CanvasViewModel): ExportActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prompt by viewModel.exportPrompt.collectAsState()
    prompt?.let { request -> key(request.id) { ExportLauncher(request) } }
    return ExportActions(
        export = { viewModel.export(it) },
        dismissResult = viewModel::resetExportState,
        exportTimelapse = viewModel::exportTimelapse,
        clearTimelapse = viewModel::clearTimelapse,
        share = { result ->
            scope.launch { openSafely(viewModel::notify) { viewModel.launchExport(result, open = false, context::startActivity) } }
        },
        open = { result ->
            scope.launch { openSafely(viewModel::notify) { viewModel.launchExport(result, open = true, context::startActivity) } }
        },
        saveFile = viewModel::saveExportToDocument,
        gallery = { result ->
            val needsPermission =
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                    PackageManager.PERMISSION_GRANTED
            viewModel.exportToGallery(result, needsPermission)
        },
    )
}

/** Each platform callback closes over a single request. Recreated activities only reattach the launcher. */
@Composable
private fun ExportLauncher(request: ExportPrompt<*>) {
    when (request) {
        is ExportPrompt.Document -> {
            val picker =
                rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { response ->
                    request.respond {
                        if (response.resultCode == Activity.RESULT_OK) requireNotNull(response.data?.data) else null
                    }
                }
            LaunchedEffect(request) {
                request.launchOnce {
                    picker.launch(
                        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = request.result.format.mimeType
                            putExtra(Intent.EXTRA_TITLE, request.result.fileName)
                        },
                    )
                }
            }
        }
        is ExportPrompt.Gallery -> {
            val permission =
                rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                    request.respond { granted }
                }
            LaunchedEffect(request) {
                request.launchOnce { permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
            }
        }
    }
}

private inline fun openSafely(
    notify: (String) -> Unit,
    launch: () -> Unit,
) {
    try {
        launch()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (missing: ActivityNotFoundException) {
        notify("No app can open this file here. Use Save file or install a compatible viewer.")
    } catch (denied: SecurityException) {
        notify("Android did not allow this file to be opened. Try Save file instead.")
    } catch (invalid: IllegalArgumentException) {
        notify(invalid.message ?: "This export is no longer available. Export it again.")
    } catch (failed: IOException) {
        notify("Could not prepare this export. Free some storage and try again.")
    } catch (failed: IllegalStateException) {
        notify(failed.message ?: "Could not prepare this export. Export it again.")
    } catch (failed: UnsupportedOperationException) {
        notify("Could not prepare this export on this device. Try Save file instead.")
    }
}
