package com.artflow.studio.presentation.ui.viewmodel

import com.artflow.studio.core.export.ExportArea
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.export.ExportResult
import com.artflow.studio.data.export.ArtworkExporter
import com.artflow.studio.data.export.TimelapseRecorder
import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.domain.repository.canvas.SavedCanvas
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException

/** Owns export execution and terminal states while the ViewModel retains document navigation. */
internal class CanvasExportController(
    private val repository: CanvasRepository,
    private val exporter: ArtworkExporter,
    private val recorder: TimelapseRecorder,
    private val state: MutableStateFlow<ExportUiState>,
    private val scope: CoroutineScope,
    private val currentProject: () -> Pair<Long, String>,
    private val onDocumentSaved: suspend (SavedCanvas) -> Unit,
    private val onSaveFinished: suspend (SavedCanvas) -> Unit = {},
) {
    private var generation = 0L
    private var activeExport: Job? = null
    private var activeSave: ExportPrompt<*>? = null
    private val pendingPrompt = MutableStateFlow<ExportPrompt<*>?>(null)
    val prompt = pendingPrompt.asStateFlow()

    /** A result and any suspended work belong to the document that started them. */
    fun reset() {
        generation++
        activeExport?.cancel()
        activeExport = null
        state.value = ExportUiState.Idle
        clearSave()
    }

    /** A picker answer may arrive long after another export has replaced the same pathname. */
    fun save(
        request: ExportPrompt<*>,
        notify: (String) -> Unit,
    ) {
        val owner = state.value as? ExportUiState.Done ?: return
        if (request.result !== owner.result || activeSave != null) return
        val (projectId, name) = currentProject()
        activeSave = request
        scope.launch {
            try {
                if (activeSave !== request || state.value !== owner || currentProject().first != projectId) return@launch
                val message =
                    runCatching {
                        when (request) {
                            is ExportPrompt.Document -> saveDocument(request, owner)
                            is ExportPrompt.Gallery -> saveGallery(request, owner, name)
                        }
                    }.getOrElse { failure ->
                        if (failure is CancellationException || failure !is Exception) throw failure
                        Timber.w(failure, "Could not save the export")
                        "Could not save the export. Check the location and available storage, then try again."
                    }
                ensureActive()
                if (message != null && state.value === owner && currentProject().first == projectId) notify(message)
            } finally {
                if (activeSave === request) clearSave()
            }
        }
    }

    private suspend fun saveDocument(
        request: ExportPrompt.Document,
        owner: ExportUiState.Done,
    ): String? {
        val saved =
            exporter.writeToDocument(owner.result) {
                ask(request)?.takeIf { state.value === owner }
            }
        return if (saved) "Saved the exported file to the chosen location" else null
    }

    private suspend fun saveGallery(
        request: ExportPrompt.Gallery,
        owner: ExportUiState.Done,
        name: String,
    ): String {
        var denied = false
        val path =
            exporter.publishToGallery(owner.result, name) {
                denied = request.needsPermission && !ask(request)
                !denied && state.value === owner
            }
        return when {
            denied -> "Storage permission was not granted. Use Save file instead."
            path != null -> "Saved to the device gallery"
            else -> "Could not write to the gallery. Try Save file instead."
        }
    }

    private suspend fun <T> ask(request: ExportPrompt<T>): T =
        withContext(Dispatchers.Main.immediate) {
            if (activeSave !== request) throw CancellationException("Export was replaced")
            val projectId = currentProject().first
            pendingPrompt.value = request
            try {
                val answer = request.await()
                if (currentProject().first != projectId) throw CancellationException("Artwork was replaced")
                answer
            } finally {
                pendingPrompt.compareAndSet(request, null)
            }
        }

    private fun clearSave() {
        // Cancel unanswered prompts. A provider already writing owns its open source until it closes.
        activeSave?.cancel()
        activeSave = null
        pendingPrompt.value = null
    }

    fun availableFormats(
        uiState: CanvasUiState,
        hasModel: Boolean,
    ): List<ExportFormat> =
        if ((uiState as? CanvasUiState.Ready)?.frameCount ?: 1 > 1) {
            ExportFormat.stillFormats() + ExportFormat.animationFormats()
        } else {
            ExportFormat.stillFormats()
        } + if (hasModel) listOf(ExportFormat.MODEL_OBJ, ExportFormat.MODEL_GLB) else emptyList()

    fun export(options: ExportOptions) {
        val (projectId, name) = currentProject()
        run(projectId, "Export failed") {
            check(!repository.hasUnresolvedRecovery(projectId)) {
                "Resolve recovery before exporting artwork"
            }
            check(!repository.isRecoveryPlaceholder) { "The saved artwork could not be opened. Retry opening it before exporting." }
            val format =
                if (options.area == ExportArea.ALL_FRAMES && options.format == ExportFormat.PNG) {
                    ExportFormat.FRAME_SEQUENCE
                } else {
                    options.format
                }
            val resolved = options.copy(format = format, colorProfile = repository.getColorProfile())
            if (resolved.format == ExportFormat.ARTFLOW) {
                exportSavedPackage(projectId, name, resolved)
            } else {
                renderedExport(repository, exporter, projectId, name, resolved)
            }
        }
    }

    /** Pin the committed files before another save can run, then release save admission before ZIP compression. */
    private suspend fun exportSavedPackage(
        projectId: Long,
        name: String,
        options: ExportOptions,
    ): Result<ExportResult> =
        coroutineScope {
            val pinned = CompletableDeferred<Unit>()
            val refreshed = CompletableDeferred<Unit>()
            var archive: Deferred<Result<ExportResult>>? = null
            val saved =
                repository.saveCanvasSnapshot(projectId) { commit ->
                    onDocumentSaved(commit)
                    val writer =
                        async {
                            exporter.exportPackage(projectId, name, options) {
                                pinned.complete(Unit)
                                refreshed.await()
                            }
                        }
                    archive = writer
                    // Acquisition can fail before the snapshot callback. Never strand the save lock.
                    writer.invokeOnCompletion { pinned.complete(Unit) }
                    pinned.await()
                }
            onSaveFinished(checkNotNull(saved) { "The artwork could not be saved" })
            refreshed.complete(Unit)
            checkNotNull(archive) { "The saved artwork could not be prepared" }.await()
        }

    fun exportTimelapse(fullLength: Boolean) {
        val (projectId, name) = currentProject()
        run(projectId, "Time-lapse export failed") {
            check(!repository.hasUnresolvedRecovery(projectId)) {
                "Resolve recovery before exporting time-lapse"
            }
            recorder.export(projectId, name, fullLength)
        }
    }

    // The editor must leave Running even when a database, codec or provider raises an unchecked exception.
    @Suppress("TooGenericExceptionCaught")
    private fun run(
        projectId: Long,
        failureMessage: String,
        operation: suspend () -> Result<ExportResult>,
    ) {
        if (projectId == 0L || state.value is ExportUiState.Running) return
        val request = ++generation
        state.value = ExportUiState.Running
        clearSave()
        activeExport =
            scope.launch {
                try {
                    if (!ownsResult(projectId, request)) return@launch
                    val result =
                        operation().fold(
                            onSuccess = { ExportUiState.Done(it, request) },
                            onFailure = { ExportUiState.Failed(it.message ?: failureMessage) },
                        )
                    publish(projectId, request, result)
                } catch (cancelled: CancellationException) {
                    publish(projectId, request, ExportUiState.Idle)
                    throw cancelled
                } catch (error: Exception) {
                    fail(projectId, request, error, failureMessage)
                }
            }
    }

    private fun ownsResult(
        projectId: Long,
        request: Long,
    ): Boolean = generation == request && currentProject().first == projectId

    private fun publish(
        projectId: Long,
        request: Long,
        result: ExportUiState,
    ) {
        if (ownsResult(projectId, request)) state.value = result
    }

    private fun fail(
        projectId: Long,
        request: Long,
        error: Exception,
        message: String,
    ) {
        Timber.e(error, message)
        val detail =
            when (error) {
                is IOException, is IllegalArgumentException, is IllegalStateException, is SecurityException -> error.message ?: message
                else -> "$message. Check available storage and try again."
            }
        publish(projectId, request, ExportUiState.Failed(detail))
    }
}
