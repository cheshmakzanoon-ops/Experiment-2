package com.artflow.studio.presentation.ui.screens.gallery

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.core.content.FileProvider
import com.artflow.studio.R
import com.artflow.studio.core.lifecycle.withCleanup
import com.artflow.studio.data.local.ShareExportFiles
import com.artflow.studio.domain.model.Project
import com.artflow.studio.presentation.ui.viewmodel.MainViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

/** Share the last saved images. A partial selection needs explicit approval before any URI is granted. */
internal suspend fun shareProjects(
    viewModel: MainViewModel,
    projects: List<Project>,
    context: Context,
    snackbar: SnackbarHostState,
    launch: (Context, List<File>) -> Unit = ::shareSavedImages,
) {
    viewModel.galleryShares.run(projects.map(Project::id)) {
        val files = mutableListOf<File>()
        val failure =
            try {
                withCleanup({ ShareExportFiles.finishAll(files) }) {
                    projects.forEach { project -> viewModel.shareablePng(project)?.let(files::add) }
                    if (!snackbar.confirmImages(context, files.size, projects.size)) return@run
                    coroutineContext.ensureActive()
                    launch(context, files)
                    files.forEach(ShareExportFiles::markPublished)
                    return@run
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: IOException) {
                failed
            } catch (failed: IllegalArgumentException) {
                failed
            } catch (failed: IllegalStateException) {
                failed
            } catch (failed: ActivityNotFoundException) {
                failed
            } catch (failed: SecurityException) {
                failed
            } catch (failed: UnsupportedOperationException) {
                failed
            }
        Timber.w(failure, "Could not share gallery artwork")
        snackbar.showSnackbar(context.getString(R.string.gallery_share_failed))
    }
}

private suspend fun SnackbarHostState.confirmImages(
    context: Context,
    available: Int,
    selected: Int,
): Boolean =
    when {
        available == 0 -> {
            showSnackbar(context.getString(R.string.galleryscreen_open_artwork_to_share))
            false
        }
        available == selected -> true
        else ->
            showSnackbar(
                message = context.getString(R.string.gallery_share_partial, available, selected),
                actionLabel = context.getString(R.string.gallery_share_saved),
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            ) == SnackbarResult.ActionPerformed
    }

/** Opens the system share sheet for one or more exported PNGs. */
private fun shareSavedImages(
    context: Context,
    files: List<File>,
) {
    if (files.size == 1) return sharePng(context, files.single())
    val uris = files.map { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) }
    val clip = ClipData.newRawUri(files.first().name, uris.first())
    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
    val send =
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/png"
            clipData = clip
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    context.startActivity(Intent.createChooser(send, context.getString(R.string.gallery_share_chooser)))
}
