package com.artflow.studio.presentation.ui.screens.gallery

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.artflow.studio.presentation.ui.IncomingFiles
import com.artflow.studio.presentation.ui.viewmodel.GalleryImportQueue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile

@Composable
internal fun GalleryImportNavigation(
    imports: GalleryImports,
    queue: GalleryImportQueue,
    creating: Boolean,
    onOpen: (Long) -> Unit,
) {
    // This is the gallery destination's lifecycle. The activity stays resumed over a canvas.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val open by rememberUpdatedState(onOpen)
    LaunchedEffect(imports, queue, lifecycle) {
        queue.receiveFiles(lifecycle, IncomingFiles.files, imports::open)
    }
    if (!creating) {
        LaunchedEffect(queue, lifecycle) {
            queue.openWhenResumed(lifecycle) { open(it) }
        }
    }
}

/** One editor per visit, even if a picker and a shared file both finish during the exit animation. */
internal suspend fun GalleryImportQueue.openWhenResumed(
    lifecycle: Lifecycle,
    open: (Long) -> Unit,
) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        val id = next()
        ensureActive()
        open(id)
        remove(id)
    }
}

/**
 * Stop taking new files immediately on navigation. A provider already being read belongs to this
 * composition and can finish during a pause. Disposing the gallery still cancels unfinished I/O.
 */
internal suspend fun <T> GalleryImportQueue.receiveFiles(
    lifecycle: Lifecycle,
    files: Flow<T>,
    import: suspend (T) -> Boolean,
) = coroutineScope {
    var reading: Deferred<Boolean>? = null
    try {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            reading?.takeIf { it.isActive }?.await()
            if (hasPending) return@repeatOnLifecycle
            files
                .takeWhile { file ->
                    val job = this@coroutineScope.async { import(file) }
                    reading = job
                    !job.await()
                }.collect()
        }
    } finally {
        reading?.cancel()
    }
}
