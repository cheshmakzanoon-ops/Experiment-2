package com.artflow.studio.presentation.ui.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.artflow.studio.core.animation.AnimationTimeline
import com.artflow.studio.core.animation.PlaybackStepper
import com.artflow.studio.core.canvas.CanvasInformation
import com.artflow.studio.core.canvas.LayerTransform
import com.artflow.studio.core.canvas.StylusButtons
import com.artflow.studio.core.color.ColorHarmony
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.color.ColorProfiles
import com.artflow.studio.core.color.Palette
import com.artflow.studio.core.color.PaletteLibrary
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.export.ExportResult
import com.artflow.studio.core.perspective.PerspectiveGuide
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.pixels.SelectionCombineMode
import com.artflow.studio.core.pixels.SelectionMask
import com.artflow.studio.core.pixels.TransformQuad
import com.artflow.studio.core.symmetry.SymmetryEngine
import com.artflow.studio.core.text.TextLayout
import com.artflow.studio.core.tool.FillTool
import com.artflow.studio.core.tool.GradientTool
import com.artflow.studio.core.tool.LiquifyTool
import com.artflow.studio.core.tool.PixelBrushes
import com.artflow.studio.core.tool.ToolType
import com.artflow.studio.data.export.ArtworkExporter
import com.artflow.studio.data.export.LayerImports
import com.artflow.studio.data.export.ModelImports
import com.artflow.studio.data.export.PendingImports
import com.artflow.studio.data.export.ProcreateImport
import com.artflow.studio.data.export.TimelapseRecorder
import com.artflow.studio.domain.model.Project
import com.artflow.studio.domain.model.animation.AnimationSettings
import com.artflow.studio.domain.model.brush.StrokeDestination
import com.artflow.studio.domain.model.layer.AdjustmentType
import com.artflow.studio.domain.model.layer.BlendMode
import com.artflow.studio.domain.model.layer.FilterType
import com.artflow.studio.domain.model.layer.Layer
import com.artflow.studio.domain.model.layer.LayerEffects
import com.artflow.studio.domain.model.settings.AppSettings
import com.artflow.studio.domain.model.settings.PressureAndSmoothing
import com.artflow.studio.domain.repository.ProjectRepository
import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.domain.repository.settings.SettingsRepository
import com.artflow.studio.presentation.ui.components.canvas.EditorInput
import com.artflow.studio.presentation.ui.components.canvas.GestureControls
import com.artflow.studio.presentation.ui.components.canvas.ShapeKind
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/** Where the editor is in its lifecycle. */
sealed class CanvasUiState {
    object Loading : CanvasUiState()

    data class Ready(
        val projectId: Long,
        val projectName: String,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val frameCount: Int,
        val recoveryAvailable: Boolean = false,
        val backgroundColor: Int = 0xFFFFFFFF.toInt(),
        val colorProfile: ColorProfile = ColorProfile.SRGB,
    ) : CanvasUiState()

    data class Error(
        val message: String,
    ) : CanvasUiState()
}

/** Undo/redo counters mirrored out of the repository so the toolbar can enable its buttons. */
data class HistoryState(
    val undoDepth: Int = 0,
    val redoDepth: Int = 0,
) {
    val canUndo: Boolean get() = undoDepth > 0
    val canRedo: Boolean get() = redoDepth > 0
}

/** Progress/result of the last export, driven by the export dialog. */
sealed class ExportUiState {
    object Idle : ExportUiState()

    object Running : ExportUiState()

    data class Done(
        val result: ExportResult,
        // Equal metadata from consecutive same-name exports still represents two distinct results.
        val requestId: Long = 0L,
    ) : ExportUiState()

    data class Failed(
        val message: String,
    ) : ExportUiState()
}

/** A text run waiting for the text dialog to be confirmed. */
data class PendingText(
    val x: Float,
    val y: Float,
    val projectId: Long,
    val layerId: Long,
    val revision: Long,
    val id: Long = System.nanoTime(),
)

/**
 * The editor's state holder.
 *
 * The document itself lives in `CanvasRepository`; this ViewModel owns the *editing session* around
 * it: the active tool and its options, the selection and history counters the UI mirrors, the save
 * and autosave lifecycle, and the export pipeline.
 */
@HiltViewModel
class CanvasViewModel
    @Inject
    constructor(
        private val canvasRepository: CanvasRepository,
        private val projectRepository: ProjectRepository,
        private val settingsRepository: SettingsRepository,
        private val exporter: ArtworkExporter,
        private val timelapse: TimelapseRecorder,
    ) : ViewModel() {
        val layerParameters = LayerParameterController(canvasRepository, ::refreshLayers, ::reportLayerFailure)

        private val _uiState = MutableStateFlow<CanvasUiState>(CanvasUiState.Loading)
        val uiState: StateFlow<CanvasUiState> = _uiState.asStateFlow()

        private val _input = MutableStateFlow(EditorInput())
        val input: StateFlow<EditorInput> = _input.asStateFlow()

        private val _layers = MutableStateFlow<List<Layer>>(emptyList())
        val layers: StateFlow<List<Layer>> = _layers.asStateFlow()

        private val _history = MutableStateFlow(HistoryState())
        val history: StateFlow<HistoryState> = _history.asStateFlow()

        private val _contentRevision = MutableStateFlow(0L)
        val contentRevision: StateFlow<Long> = _contentRevision.asStateFlow()

        private val _selection = MutableStateFlow<SelectionMask?>(null)
        val selection: StateFlow<SelectionMask?> = _selection.asStateFlow()

        private val _selectionCount = MutableStateFlow(0)
        val selectionCount: StateFlow<Int> = _selectionCount.asStateFlow()

        private val _timeline = MutableStateFlow(AnimationTimeline.State())
        val timeline: StateFlow<AnimationTimeline.State> = _timeline.asStateFlow()

        private val _settings = MutableStateFlow(AppSettings())
        val settings: StateFlow<AppSettings> = _settings.asStateFlow()

        private val _exportState = MutableStateFlow<ExportUiState>(ExportUiState.Idle)
        val exportState: StateFlow<ExportUiState> = _exportState.asStateFlow()

        private val _pendingText = MutableStateFlow<PendingText?>(null)
        val pendingText: StateFlow<PendingText?> = _pendingText.asStateFlow()

        private val _cloneSource = MutableStateFlow<Pair<Float, Float>?>(null)
        val cloneSource: StateFlow<Pair<Float, Float>?> = _cloneSource.asStateFlow()

        private val _recentColors = MutableStateFlow<List<Int>>(emptyList())
        val recentColors: StateFlow<List<Int>> = _recentColors.asStateFlow()

        private val _palettes = MutableStateFlow<List<Palette>>(emptyList())
        val palettes: StateFlow<List<Palette>> = _palettes.asStateFlow()

        private val _viewScale = MutableStateFlow(1f)
        val viewScale: StateFlow<Float> = _viewScale.asStateFlow()

        private val _viewOffsetX = MutableStateFlow(0f)
        val viewOffsetX: StateFlow<Float> = _viewOffsetX.asStateFlow()

        private val _viewOffsetY = MutableStateFlow(0f)
        val viewOffsetY: StateFlow<Float> = _viewOffsetY.asStateFlow()

        private val _viewRotation = MutableStateFlow(0f)
        val viewRotation: StateFlow<Float> = _viewRotation.asStateFlow()

        private val _activeLayerId = MutableStateFlow(0L)
        val activeLayerId: StateFlow<Long> = _activeLayerId.asStateFlow()

        private val _dirty = MutableStateFlow(false)
        val dirty: StateFlow<Boolean> = _dirty.asStateFlow()
        private val _saving = MutableStateFlow(false)
        val saving: StateFlow<Boolean> = _saving.asStateFlow()

        private val messages = Channel<String>(Channel.BUFFERED)
        val messageFlow: Flow<String> = messages.receiveAsFlow()

        private var project: Project? = null
        private var playbackJob: Job? = null
        private var playbackGeneration = 0L
        private var playbackActive = false
        private var autosaveJob: Job? = null
        private var observationJob: Job? = null
        private val _timelapseRecording = MutableStateFlow(true)
        private var timelapseControlRequest = Any()

        /** Whether the open artwork is being recorded (Actions > Video > Time-lapse recording). */
        val timelapseRecording: StateFlow<Boolean> = _timelapseRecording.asStateFlow()
        private var timelapseJob: Job? = null
        private var timelapseRevision = -1L
        private val timelapseRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        private var currentProjectId: Long = 0L
        private var loadJob: Job? = null
        private var allowAutosave = true
        private val editorErrors =
            CoroutineExceptionHandler { _, error ->
                Timber.e(error, "Editor operation failed")
                _dirty.value = canvasRepository.hasUnsavedChanges()
                notify(error.message ?: "The operation could not be completed")
            }

        private val recoveryController =
            CanvasRecoveryController(
                canvasRepository = canvasRepository,
                scope = viewModelScope + editorErrors,
                notify = ::notify,
                onStateRecovered = { state ->
                    allowAutosave = true
                    _uiState.value =
                        CanvasUiState.Ready(
                            projectId = currentProjectId,
                            projectName = project?.name ?: "Untitled artwork",
                            width = state.width,
                            height = state.height,
                            dpi = state.dpi,
                            frameCount = state.frameCount,
                            backgroundColor = state.backgroundColor,
                        )
                    _dirty.value = true
                    refreshLayers()
                    refreshHistory()
                    refreshSelection()
                    startObserving()
                    startAutosave()
                },
                onDialogDismissed = {
                    if (canvasRepository.isRecoveryPlaceholder) {
                        showPrimaryLoadError(autosavePending = false)
                    } else {
                        (_uiState.value as? CanvasUiState.Ready)?.let {
                            _uiState.value = it.copy(recoveryAvailable = false)
                        }
                    }
                },
            )

        val resolvingRecovery: StateFlow<Boolean> = recoveryController.busy
        internal val recoveryFailure = recoveryController.failure

        /** Creating, renaming, copying, extending and deleting the user's own palettes. */
        val paletteEditor = PaletteEditor(settingsRepository, viewModelScope, editorErrors) { _palettes.value }

        init {
            viewModelScope.launch(editorErrors) {
                settingsRepository.settings.collect { stored ->
                    _settings.value = stored
                    _recentColors.value = stored.recentColors
                    _palettes.value = stored.customPalettes + PaletteLibrary.BUILT_IN
                    _input.value = _input.value.withPreferences(stored)
                }
            }
            viewModelScope.launch(editorErrors) {
                canvasRepository.timeline.collect { _timeline.value = it.copy(isPlaying = playbackActive) }
            }
        }

        // -----------------------------------------------------------------------------------------
        // Opening a document
        // -----------------------------------------------------------------------------------------

        fun open(projectId: Long) {
            if (currentProjectId == projectId && _uiState.value is CanvasUiState.Ready) return
            layerParameters.cancel()
            exportController.reset()
            canvasPreview.reset()
            frameClipboard.reset()
            clipboard.cancelPending()
            recoveryController.onProjectOpening(projectId)
            imports.cancel()
            cancelText()
            loadJob?.cancel()
            autosaveJob?.cancel()
            observationJob?.cancel()
            timelapseJob?.cancel()
            timelapseJob = null
            stopPlayback()
            allowAutosave = true
            currentProjectId = projectId
            loadJob =
                viewModelScope.launch(editorErrors) {
                    _uiState.value = CanvasUiState.Loading
                    // Opening owns the model handoff before project or document I/O can suspend.
                    // Failed or cancelled opens keep the claimed payload for the editor's retry.
                    val pendingModel = PendingImports.claimModelBundle(projectId)
                    try {
                        val existing = projectRepository.getProjectById(projectId)
                        if (existing == null) {
                            pendingModel?.let { PendingImports.completeModelBundle(projectId, it) }
                            error("This artwork no longer exists")
                        }
                        project = existing
                        val state = canvasRepository.loadOrCreate(projectId, existing.width, existing.height, existing.dpi)
                        if (state == null) {
                            _uiState.value = CanvasUiState.Error("This project could not be opened")
                            return@launch
                        }
                        val recoveryAvailable = canvasRepository.hasRecovery(projectId)
                        recoveryController.onProjectOpened(projectId, recoveryAvailable)
                        if (canvasRepository.isRecoveryPlaceholder && !recoveryAvailable) {
                            showPrimaryLoadError(autosavePending = false)
                            return@launch
                        }
                        PendingImports.takeProfile(projectId)?.let { canvasRepository.setColorProfile(it, undoable = false) }
                        model.initialize(projectId) { ModelImports.updateProject(projectRepository, it) }
                        refreshAfterSave(projectId)
                        _uiState.value =
                            CanvasUiState.Ready(
                                projectId = projectId,
                                projectName = existing?.name ?: "Untitled artwork",
                                width = state.width,
                                height = state.height,
                                dpi = state.dpi,
                                frameCount = state.frameCount,
                                recoveryAvailable = recoveryAvailable,
                                backgroundColor = state.backgroundColor,
                            )
                        refreshLayers()
                        refreshHistory()
                        refreshSelection()
                        val recordingRequest = timelapseControlRequest
                        val recording = timelapse.isRecording(projectId)
                        if (recordingRequest === timelapseControlRequest) _timelapseRecording.value = recording
                        if (canvasRepository.isRecoveryPlaceholder) return@launch
                        startObserving()
                        startAutosave()
                        PendingImports.take(projectId)?.let { (img, priv) ->
                            if (priv) insertPrivateImageLayer(img) else insertImageLayer(img)
                        }
                        PendingImports.takePsd(projectId)?.let(::importPsd)
                        PendingImports.takeProcreate(projectId)?.let(::importProcreate)
                        PendingImports.takeNotice(projectId)?.let(::notify)
                        Timber.d("Opened project $projectId (${state.width}x${state.height})")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Timber.e(error, "Failed to open project $projectId")
                        _uiState.value = CanvasUiState.Error(error.message ?: "Failed to open the project")
                    }
                }
        }

        /** Creates a project record and opens it; the gallery calls this for "New artwork". */
        fun createProject(
            name: String,
            width: Int,
            height: Int,
            dpi: Int,
        ) {
            viewModelScope.launch(editorErrors) {
                val now = System.currentTimeMillis()
                val project =
                    Project(
                        name = name.ifBlank { "Untitled artwork" },
                        filePath = "",
                        thumbnailPath = null,
                        width = width,
                        height = height,
                        dpi = dpi,
                        createdAt = now,
                        modifiedAt = now,
                    )
                val id = projectRepository.saveProject(project)
                open(id)
            }
        }

        /** Captures one time-lapse frame per settled edit, [TIMELAPSE_INTERVAL_MS] after it lands. */
        private fun startTimelapse() {
            timelapseJob?.cancel()
            val projectId = currentProjectId
            timelapseRevision = canvasRepository.contentRevision
            timelapseJob =
                viewModelScope.launch {
                    timelapseRequests.collect {
                        if (!timelapse.isEnabled || !_settings.value.recordTimelapse || !_timelapseRecording.value) return@collect
                        // Let the edit settle so a burst of changes yields one frame.
                        delay(TIMELAPSE_INTERVAL_MS)
                        if (projectId == 0L || currentProjectId != projectId) return@collect
                        // The artist may have switched recording off while this capture was waiting.
                        if (!timelapse.isEnabled || !_settings.value.recordTimelapse || !_timelapseRecording.value) return@collect
                        val revision = canvasRepository.contentRevision
                        // Playback only switches frames; it is not an edit worth recording.
                        if (revision == timelapseRevision || playbackActive) return@collect
                        try {
                            // Private layers (Insert a private photo) are left out of the recording.
                            val composite = canvasRepository.compositeWithoutPrivateLayers() ?: return@collect
                            ensureActive()
                            // Stored values are in the document's profile; the recording is sRGB.
                            val recorded = ColorProfiles.convert(composite, canvasRepository.getColorProfile(), ColorProfile.SRGB)
                            timelapse.capture(projectId, recorded, _settings.value.timelapseMaxSide) {
                                (_uiState.value as? CanvasUiState.Ready)?.projectId == projectId &&
                                    _settings.value.recordTimelapse &&
                                    _timelapseRecording.value
                            }
                            timelapseRevision = revision
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Timber.w(error, "Time-lapse capture failed")
                        }
                    }
                }
        }

        private fun startObserving() {
            observationJob?.cancel()
            startTimelapse()
            observationJob =
                viewModelScope.launch(editorErrors) {
                    _contentRevision.value = canvasRepository.contentRevision
                    canvasRepository.observeCanvasInvalidation().collect {
                        _contentRevision.value = canvasRepository.contentRevision
                        refreshLayers()
                        refreshHistory()
                        _dirty.value = canvasRepository.hasUnsavedChanges()
                        if (canvasRepository.contentRevision != timelapseRevision) timelapseRequests.tryEmit(Unit)
                        refreshSelection()
                        refreshUiStateFrames()
                    }
                }
        }

        private fun startAutosave() {
            autosaveJob?.cancel()
            autosaveJob =
                viewModelScope.launch(editorErrors) {
                    launch { TimeTracker.run(canvasRepository) }
                    while (true) {
                        val settings = _settings.value
                        delay(settings.autosaveIntervalMs.coerceAtLeast(5_000L))
                        if (!settings.autosaveEnabled ||
                            !allowAutosave ||
                            recoveryController.hasUnresolvedRecovery
                        ) {
                            continue
                        }
                        if (currentProjectId == 0L) continue
                        if (!canvasRepository.hasUnsavedChanges()) continue
                        try {
                            canvasRepository.autosave(currentProjectId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Timber.e(error, "Autosave failed")
                            notify("Autosave failed; save your artwork manually: ${error.message}")
                        }
                    }
                }
        }

        private fun refreshLayers() {
            val previous = _activeLayerId.value
            _layers.value = canvasRepository.getAllLayers()
            _activeLayerId.value = canvasRepository.getActiveLayerId()
            val layer = canvasRepository.getActiveLayer()
            val hasUsableMask = layer?.let { it.hasMask() && it.maskEnabled } == true
            val destinationChanged = previous != _activeLayerId.value || !hasUsableMask
            if (_input.value.strokeDestination.isMask && destinationChanged) {
                updateInput { it.copy(strokeDestination = StrokeDestination.LAYER) }
            }
        }

        private fun refreshHistory() {
            _history.value = HistoryState(canvasRepository.undoDepth, canvasRepository.redoDepth)
        }

        private var shownSelectionRevision = -1L

        /**
         * Publishes the selection only when it actually changed. Every invalidation (each stroke sample)
         * used to copy the whole mask, recount it and hand the overlay a new object that rebuilt a
         * full-canvas bitmap; at 4096 x 3072 that is over 100 MiB of allocation for an unchanged selection.
         */
        private fun refreshSelection() {
            savedSelections.refreshIfChanged()
            val revision = canvasRepository.selectionRevision
            if (revision >= 0 && revision == shownSelectionRevision) return
            shownSelectionRevision = revision
            val mask = canvasRepository.selection().also { _selection.value = it }
            _selectionCount.value = mask?.selectedPixelCount() ?: 0
        }

        private fun refreshUiStateFrames() {
            val state = _uiState.value
            if (state is CanvasUiState.Ready) {
                val frames = canvasRepository.timeline.value.frames.size
                val size = canvasRepository.getCanvasSize()
                _uiState.value =
                    state.copy(
                        frameCount = frames,
                        width = size.width,
                        height = size.height,
                        dpi = size.dpi,
                        backgroundColor = canvasRepository.displayColor(canvasRepository.getBackgroundColor()),
                        colorProfile = canvasRepository.getColorProfile(),
                    )
            }
        }

        // -----------------------------------------------------------------------------------------
        // Tool state
        // -----------------------------------------------------------------------------------------

        fun setTool(tool: ToolType) {
            if (tool == ToolType.LIQUIFY && _input.value.tool != ToolType.LIQUIFY) liquifyStartPosition = canvasRepository.historyPosition
            updateInput { it.copy(tool = tool, strokeDestination = StrokeDestination.LAYER) }
        }

        /**
         * History position when Liquify was chosen; Reset returns the canvas there. A position, not a depth: at
         * the history cap a new step evicts an old one and leaves the depth unchanged.
         */
        private var liquifyStartPosition = 0L

        /** Liquify's Reset: undoes every change made since Liquify was chosen. */
        fun resetLiquify() {
            var undone = false
            while (canvasRepository.historyPosition > liquifyStartPosition && canvasRepository.undo()) undone = true
            if (!undone) return
            refreshLayers()
            refreshHistory()
            refreshSelection()
        }

        fun paintMask(reveal: Boolean) {
            val layer = canvasRepository.getActiveLayer()
            val hasUsableMask = layer?.let { it.hasMask() && it.maskEnabled } == true
            val canEdit = layer?.let { it.canEdit() && !it.isReference } == true
            if (!hasUsableMask || !canEdit) {
                notify("Select an unlocked, visible layer with an enabled mask")
                return
            }
            updateInput {
                it.copy(
                    tool = ToolType.BRUSH,
                    strokeDestination = if (reveal) StrokeDestination.MASK_REVEAL else StrokeDestination.MASK_HIDE,
                )
            }
        }

        fun createLayerMask(source: com.artflow.studio.core.pixels.LayerMaskSource) =
            layerOp {
                check(canvasRepository.createLayerMask(canvasRepository.getActiveLayerId(), source)) {
                    "The mask could not be created. Check the layer lock, selection, or concurrent edits."
                }
            }

        /** Sets the brush size within the brush's own size limits (Smudge's own brush while smudging with one). */
        fun setBrushSize(size: Float) =
            updateInput { current ->
                val smudge = current.smudgeParams?.takeIf { current.tool == ToolType.SMUDGE }
                if (smudge != null) {
                    current.copy(smudgeParams = smudge.copy(size = size.coerceIn(smudge.sizeLimits)))
                } else {
                    current.copy(brushParams = current.brushParams.copy(size = size.coerceIn(current.brushParams.sizeLimits)))
                }
            }

        /** Gives Smudge its own brush; null smudges with the paint brush. */
        fun setSmudgeParams(params: com.artflow.studio.domain.model.brush.BrushParams?) = updateInput { it.copy(smudgeParams = params) }

        /** Sets the active paint or Smudge brush's opacity within its own limits. */
        fun setBrushOpacity(opacity: Float) =
            updateInput { current ->
                val smudge = current.smudgeParams?.takeIf { current.tool == ToolType.SMUDGE }
                if (smudge != null) {
                    current.copy(smudgeParams = smudge.copy(opacity = opacity.coerceIn(smudge.opacityLimits)))
                } else {
                    current.copy(brushParams = current.brushParams.copy(opacity = opacity.coerceIn(current.brushParams.opacityLimits)))
                }
            }

        fun setBrushParams(params: com.artflow.studio.domain.model.brush.BrushParams) = updateInput { it.copy(brushParams = params) }

        fun setEraserSize(size: Float) = updateInput { it.copy(eraserSize = size.coerceIn(1f, 512f)) }

        /** Gives the eraser its own brush (at that brush's size); null erases with the paint brush. */
        fun setEraserParams(params: com.artflow.studio.domain.model.brush.BrushParams?) =
            updateInput { it.copy(eraserParams = params, eraserSize = params?.size?.coerceIn(1f, 512f) ?: it.eraserSize) }

        /** Swaps the primary and secondary colours, as tapping Procreate's secondary swatch does. */
        fun swapColors() = updateInput { it.copy(brushColor = it.secondaryColor, secondaryColor = it.brushColor) }

        /** Converts an sRGB interface colour into the canvas's stored colour space. */
        fun documentColor(srgb: Int): Int = canvasRepository.documentColor(srgb)

        /** Converts a stored canvas colour back to sRGB for the interface. */
        fun displayColor(stored: Int): Int = canvasRepository.displayColor(stored)

        fun setColor(color: Int) {
            updateInput { it.copy(brushColor = color) }
            viewModelScope.launch(editorErrors) { settingsRepository.pushRecentColor(color) }
        }

        private var toolBeforeEyedropper: ToolType? = null

        /** Procreate-style Adjustments (destructive, previewed live, one undo step on Apply). */
        val adjustments = AdjustmentSessionController(canvasRepository, viewModelScope, ::notify) { refreshLayers() }

        /** The sidebar's modify button: sample one colour, then return to the tool in use. */
        fun startEyedropper() {
            val current = _input.value.tool
            if (current != ToolType.EYEDROPPER) toolBeforeEyedropper = current
            setTool(ToolType.EYEDROPPER)
        }

        fun onColorPicked(color: Int) {
            setColor(color)
            toolBeforeEyedropper?.let {
                toolBeforeEyedropper = null
                setTool(it)
            }
        }

        fun setSymmetry(
            type: SymmetryEngine.SymmetryType,
            radialCount: Int = 6,
        ) = updateInput {
            it.copy(symmetry = SymmetryEngine.sanitize(it.symmetry.copy(type = type, radialCount = radialCount)))
        }

        fun setSymmetrySettings(settings: SymmetryEngine.Settings) = updateInput { it.copy(symmetry = SymmetryEngine.sanitize(settings)) }

        fun setPerspectiveSettings(settings: PerspectiveGuide.Settings) =
            updateInput { it.copy(perspective = PerspectiveGuide.sanitize(settings)) }

        fun setSnapToGuides(enabled: Boolean) {
            updateInput { it.copy(snapToGuides = enabled) }
            viewModelScope.launch(editorErrors) { settingsRepository.setSnapToGuides(enabled) }
        }

        fun setFingerPainting(enabled: Boolean) {
            updateInput { it.copy(fingerPainting = enabled) }
            // Saved as Settings' Stylus only, which every settings update reads back.
            viewModelScope.launch(editorErrors) { settingsRepository.setStylusOnly(!enabled) }
        }

        fun setGradient(
            gradient: GradientTool.Gradient,
            type: GradientTool.GradientType,
        ) = updateInput { it.copy(gradient = gradient, gradientType = type) }

        fun setFillSettings(
            tolerance: Int,
            contiguous: Boolean,
        ) = updateInput { it.copy(fillTolerance = tolerance.coerceIn(0, 255), fillContiguous = contiguous) }

        fun setFillGapClose(pixels: Int) = updateInput { it.copy(fillGapClose = pixels.coerceIn(0, MAX_FILL_GAP)) }

        fun setFillTolerance(tolerance: Int) = updateInput { it.copy(fillTolerance = tolerance.coerceIn(0, 255)) }

        fun setShapeSettings(
            kind: ShapeKind,
            filled: Boolean,
        ) = updateInput { it.copy(shapeKind = kind, shapeFilled = filled) }

        fun setSelectionMode(mode: SelectionCombineMode) = updateInput { it.copy(selectionMode = mode) }

        fun setText(
            text: String,
            style: TextLayout.TextStyle,
        ) = updateInput { it.copy(text = text, textStyle = style) }

        fun setSmudgeSettings(settings: PixelBrushes.SmudgeSettings) = updateInput { it.copy(smudge = settings) }

        fun setCloneSettings(settings: PixelBrushes.CloneSettings) = updateInput { it.copy(clone = settings) }

        fun setHealingSettings(settings: PixelBrushes.HealingSettings) = updateInput { it.copy(healing = settings) }

        fun setLiquifySettings(settings: LiquifyTool.Settings) = updateInput { it.copy(liquify = settings) }

        fun setQuickShape(enabled: Boolean) {
            updateInput { it.copy(quickShape = enabled) }
            viewModelScope.launch(editorErrors) { settingsRepository.update { it.copy(quickShape = enabled) } }
        }

        fun setTouchHoldEyedropper(enabled: Boolean) {
            updateInput { it.copy(touchHoldEyedropper = enabled) }
            viewModelScope.launch(editorErrors) { settingsRepository.update { it.copy(touchHoldEyedropper = enabled) } }
        }

        fun setRightHandedInterface(enabled: Boolean) {
            viewModelScope.launch(editorErrors) { settingsRepository.update { it.copy(rightHandedInterface = enabled) } }
        }

        /** Prefs > Stylus: the buttons and eraser end are saved, and reach the canvas through the settings stream. */
        fun setStylusButtons(buttons: StylusButtons) {
            viewModelScope.launch(editorErrors) {
                settingsRepository.update {
                    it.copy(
                        stylusPrimaryButton = buttons.primary,
                        stylusSecondaryButton = buttons.secondary,
                        stylusEraserEnd = buttons.eraserEnd,
                    )
                }
            }
        }

        fun setGestureControls(controls: GestureControls) {
            viewModelScope.launch(editorErrors) {
                settingsRepository.update {
                    it.copy(
                        scrubToClear = controls.scrubToClear,
                        swipeCopyPaste = controls.swipeCopyPaste,
                        fourFingerFullScreen = controls.fourFingerFullScreen,
                        rapidUndoDelayMs = controls.rapidUndoDelayMs,
                        eyedropperDelayMs = controls.eyedropperDelayMs,
                        quickShapeDelayMs = controls.quickShapeDelayMs,
                        holdSelectsLayer = controls.holdSelectsLayer,
                        eyedropperSample = controls.eyedropperSample,
                        twoFingerTapUndo = controls.twoFingerTapUndo,
                        threeFingerTapRedo = controls.threeFingerTapRedo,
                        holdRapidUndoRedo = controls.holdRapidUndoRedo,
                        pinchNavigation = controls.pinchNavigation,
                        quickPinchFit = controls.quickPinchFit,
                        layerTwoFingerOpacity = controls.layerTwoFingerOpacity,
                        layerTwoFingerAlphaLock = controls.layerTwoFingerAlphaLock,
                        layerTwoFingerSelect = controls.layerTwoFingerSelect,
                        modifyHoldQuickMenu = controls.modifyHoldQuickMenu,
                    )
                }
            }
        }

        fun setPressureAndSmoothing(value: PressureAndSmoothing) {
            viewModelScope.launch(editorErrors) {
                settingsRepository.update {
                    it.copy(
                        pressureCurve = value.pressureCurve.coerceIn(0.3f, 3f),
                        stabilization = value.stabilization.coerceIn(0f, 1f),
                        motionFiltering = value.motionFiltering.coerceIn(0f, 1f),
                        motionExpression = value.motionExpression.coerceIn(0f, 1f),
                        pressureSmoothing = value.pressureSmoothing.coerceIn(0f, 1f),
                        pulledString = value.pulledString.coerceIn(0f, 1f),
                        pressureResponse = value.pressureResponse,
                    )
                }
            }
        }

        fun setTransformMode(mode: TransformQuad.Mode) = updateInput { it.copy(transformMode = mode) }

        fun setAdvancedMesh(enabled: Boolean) = updateInput { it.copy(advancedMesh = enabled) }

        fun updateSettings(change: (AppSettings) -> AppSettings) = viewModelScope.launch(editorErrors) { settingsRepository.update(change) }

        fun setTransformAssist(assist: TransformQuad.Assist) = updateInput { it.copy(transformAssist = assist) }

        fun setTransformInterpolation(interpolation: TransformQuad.Interpolation) =
            updateInput { it.copy(transformInterpolation = interpolation) }

        private fun updateInput(transform: (EditorInput) -> EditorInput) {
            val previous = _input.value
            val next = transform(previous)
            if (next.tool != previous.tool || next.strokeDestination != previous.strokeDestination) layerParameters.cancel()
            _input.value = next
        }

        fun onViewChanged(
            scale: Float,
            offsetX: Float,
            offsetY: Float,
            rotation: Float,
        ) {
            _viewScale.value = scale
            _viewOffsetX.value = offsetX
            _viewOffsetY.value = offsetY
            _viewRotation.value = rotation
        }

        fun onCloneSourceChanged(source: Pair<Float, Float>) {
            _cloneSource.value = source
        }

        /** Exposed only to bind a transform panel to the document revision it was opened against. */
        fun transformRevision(): Long = canvasRepository.contentRevision

        suspend fun transformLayer(
            layerId: Long,
            revision: Long,
            parameters: LayerTransform.Parameters,
        ): Boolean {
            if (canvasRepository.selection() != null) {
                notify("Deselect first: precision transforms currently affect the entire layer")
                return false
            }
            val applied = canvasRepository.transformLayer(layerId, parameters, revision)
            if (applied) {
                refreshLayers()
                refreshHistory()
                _dirty.value = canvasRepository.hasUnsavedChanges()
            } else {
                notify("A layer or its linked peer is locked, hidden, or changed. Reopen Transform on editable layers.")
            }
            return applied
        }

        fun notify(message: String) {
            viewModelScope.launch(editorErrors) { messages.send(message) }
        }

        // -----------------------------------------------------------------------------------------
        // History
        // -----------------------------------------------------------------------------------------

        /** The live document's unsaved state, read at the moment of the call rather than from a collected snapshot. */
        fun hasUnsavedChanges(): Boolean = canvasRepository.hasUnsavedChanges()

        fun undo() {
            layerParameters.cancel()
            if (canvasRepository.undo()) afterHistoryMove() else notify("Nothing to undo")
        }

        fun redo() {
            layerParameters.cancel()
            if (canvasRepository.redo()) afterHistoryMove() else notify("Nothing to redo")
        }

        /** Undoes or redoes until [step] steps of history lie behind the artwork, for the History scrubber. */
        fun jumpToHistory(step: Int) {
            layerParameters.cancel()
            var moved = false
            while (canvasRepository.undoDepth > step && canvasRepository.undo()) moved = true
            while (canvasRepository.undoDepth < step && canvasRepository.redo()) moved = true
            if (moved) afterHistoryMove()
        }

        private fun afterHistoryMove() {
            refreshLayers()
            refreshHistory()
            refreshSelection()
        }

        // -----------------------------------------------------------------------------------------
        // Selection
        // -----------------------------------------------------------------------------------------

        fun selectionChanged(
            mask: SelectionMask?,
            count: Int,
        ) {
            _selection.value = mask
            _selectionCount.value = count
        }

        fun selectAll() {
            val mask = SelectionMask(canvasSize().first, canvasSize().second).apply { selectAll() }
            canvasRepository.setSelection(mask)
            refreshSelection()
        }

        fun clearSelection() {
            canvasRepository.clearSelection()
            refreshSelection()
        }

        fun invertSelection() {
            val mask =
                canvasRepository.selection()
                    ?: SelectionMask(canvasSize().first, canvasSize().second).apply { selectAll() }
            mask.invert()
            canvasRepository.setSelection(mask)
            refreshSelection()
        }

        fun featherSelection(radius: Int) {
            runSelectionEdit { session ->
                val current = session.original ?: return@runSelectionEdit null
                withContext(Dispatchers.Default) { current.feathered(radius) { ensureActive() } }
            }
        }

        fun selectionFromAlphaOfActiveLayer() {
            val layerId = canvasRepository.getActiveLayerId()
            runSelectionEdit {
                val buffer = canvasRepository.layerPixels(layerId)
                if (buffer == null) {
                    notify("This layer has no pixels yet")
                    return@runSelectionEdit null
                }
                withContext(Dispatchers.Default) { SelectionMask.fromAlphaOf(buffer, checkActive = { ensureActive() }) }
            }
        }

        fun selectionFromColorRange(
            color: Int,
            tolerance: Int,
        ) {
            runSelectionEdit {
                val buffer = canvasRepository.compositeBuffer()
                if (buffer == null) {
                    notify("Nothing to sample")
                    return@runSelectionEdit null
                }
                withContext(Dispatchers.Default) {
                    SelectionMask.colorRange(buffer, color, tolerance, checkActive = { ensureActive() })
                }
            }
        }

        private var selectionJob: Job? = null

        private fun runSelectionEdit(compute: suspend (CanvasRepository.SelectionEditSession) -> SelectionMask?) {
            selectionJob?.cancel()
            val session = canvasRepository.beginSelectionEdit()
            selectionJob =
                viewModelScope.launch(editorErrors, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val mask = compute(session) ?: return@launch
                        if (canvasRepository.commitSelectionEdit(session, mask)) refreshSelection()
                    } finally {
                        canvasRepository.cancelSelectionEdit(session)
                    }
                }
        }

        // -----------------------------------------------------------------------------------------
        // Layers
        // -----------------------------------------------------------------------------------------

        fun addLayer() {
            viewModelScope.launch(editorErrors) {
                canvasRepository.addLayer()
                refreshLayers()
            }
        }

        /** Adds [image] as a new layer, centred and scaled down to fit the canvas if needed. */
        fun insertImageLayer(image: PixelBuffer) = imports.insertImage(image)

        /** Procreate's Insert a private photo: a photo layer the time-lapse never shows. */
        fun insertPrivateImageLayer(image: PixelBuffer) = imports.insertImage(image, isPrivate = true)

        fun setLayerPrivate(
            layerId: Long,
            isPrivate: Boolean,
        ) = layerOp { canvasRepository.setLayerPrivate(layerId, isPrivate) }

        fun setLayerEffects(
            layerId: Long,
            effects: LayerEffects?,
        ) = layerOp { canvasRepository.setLayerEffects(layerId, effects) }

        /** Cut, copy, paste, clear and fill (Copy & Paste menu and layer options). */
        val clipboard = ClipboardController(canvasRepository, ::layerOp)
        val imports = CanvasImportController(canvasRepository, viewModelScope + editorErrors, ::notify, ::refreshLayers)
        val savedSelections = SavedSelections(canvasRepository, onFailure = ::notify) { refreshSelection() }
        val textLayers = TextLayerController(canvasRepository, ::layerOp)
        val layerBatch = LayerBatchController(canvasRepository, ::layerOp)
        val canvasOps = CanvasOpsController(canvasRepository, viewModelScope + editorErrors, ::notify, ::refreshUiStateSize)

        /** 3D painting: the open artwork as the texture of a model. */
        val model = ModelController(canvasRepository, viewModelScope + editorErrors, ::notify)
        val canvasPreview = CanvasPreviewController(canvasRepository, viewModelScope)
        val pageThumbnails = PageThumbnailController(canvasRepository, viewModelScope)

        /** Copy and paste of whole animation frames for the Animation panel. */
        val frameClipboard =
            FrameClipboardController(
                canvasRepository,
                viewModelScope + editorErrors,
                ::notify,
                {
                    refreshLayers()
                    refreshUiStateFrames()
                },
                ::stopPlayback,
            )

        val layerThumbnails = LayerThumbnailController(canvasRepository, viewModelScope)

        /** The artwork for an external display, while Project Canvas is showing it. */
        val projection = CanvasProjectionController(canvasRepository, viewModelScope)

        fun duplicateActiveLayer() = duplicateLayer(canvasRepository.getActiveLayerId())

        /** Adds every layer of a Photoshop document as new layers, centred on the canvas. */
        fun importPsd(bytes: ByteArray) = imports.importPsd(bytes)

        /** Rebuilds a Procreate document's layers in this (new) canvas, then lets the file go. */
        private fun importProcreate(document: ProcreateImport) {
            val importJob =
                launchLayerOp {
                    document.use {
                        val result = LayerImports.importProcreate(canvasRepository, it.document, preserveDocumentProfile = true)
                        // The document's background colour is part of the canvas state.
                        refreshUiStateFrames()
                        notify(procreateImportSummary(result))
                    }
                }
            document.closeWhenCompleted(importJob)
        }

        /** Groups [layerId] with the layer directly beneath it (or groups it alone at the bottom). */
        fun groupWithLayerBelow(layerId: Long) =
            layerOp {
                val stack = canvasRepository.getAllLayers().filter { !it.isGroup }.sortedBy { it.index }
                val position = stack.indexOfFirst { it.id == layerId }
                val members = listOfNotNull(stack.getOrNull(position - 1), stack.getOrNull(position)).map { it.id }
                checkNotNull(canvasRepository.groupLayers(members)) { "These layers cannot be grouped" }
            }

        fun setLayerDrawingAssist(
            layerId: Long,
            enabled: Boolean,
        ) = layerOp { canvasRepository.setLayerDrawingAssist(layerId, enabled) }

        fun setLayerFillReference(
            layerId: Long,
            enabled: Boolean,
        ) = layerOp { canvasRepository.setLayerFillReference(layerId, enabled) }

        fun ungroup(groupId: Long) = layerOp { canvasRepository.ungroupLayers(groupId) }

        fun removeLayer(layerId: Long) {
            viewModelScope.launch(editorErrors) {
                if (!canvasRepository.removeLayer(layerId)) notify("The last layer cannot be deleted")
                refreshLayers()
            }
        }

        fun duplicateLayer(layerId: Long) {
            viewModelScope.launch(editorErrors) {
                if (canvasRepository.duplicateLayer(layerId) ==
                    null
                ) {
                    notify("Cannot duplicate: source missing or project layer limit reached")
                }
                refreshLayers()
            }
        }

        fun mergeLayerDown(layerId: Long) {
            viewModelScope.launch(editorErrors) {
                if (!canvasRepository.mergeLayerDown(layerId)) {
                    notify("Merge not applied. Show and unlock both layers; complex blend or clipping groups may need flattening.")
                }
                refreshLayers()
            }
        }

        fun flattenAllLayers() {
            viewModelScope.launch(editorErrors) {
                val result = canvasRepository.flattenAllLayers()
                refreshLayers()
                notify(if (result != null) "Layers flattened" else "Flatten not applied. Unlock layers and finish active edits.")
            }
        }

        fun mergeVisibleLayers() {
            viewModelScope.launch(editorErrors) {
                val result = canvasRepository.mergeVisibleLayers()
                refreshLayers()
                notify(
                    if (result !=
                        null
                    ) {
                        "Visible layers merged"
                    } else {
                        "Merge not applied. Check layer visibility, locks and blend groups."
                    },
                )
            }
        }

        fun setLayerVisibility(
            layerId: Long,
            visible: Boolean,
        ) = layerOp {
            canvasRepository.setLayerVisibility(layerId, visible)
        }

        fun toggleLayerSolo(layerId: Long) = layerOp { canvasRepository.toggleLayerSolo(layerId) }

        fun setLayerOpacity(
            layerId: Long,
            opacity: Float,
        ) = layerOp {
            canvasRepository.setLayerOpacity(layerId, opacity)
        }

        fun setLayerName(
            layerId: Long,
            name: String,
        ) = layerOp {
            canvasRepository.setLayerName(layerId, name)
        }

        fun setLayerLock(
            layerId: Long,
            locked: Boolean,
        ) = layerOp {
            canvasRepository.setLayerLock(layerId, locked)
        }

        fun setLayerAlphaLock(
            layerId: Long,
            locked: Boolean,
        ) = layerOp {
            canvasRepository.setLayerAlphaLock(layerId, locked)
        }

        fun setLayerClippingMask(
            layerId: Long,
            clipping: Boolean,
        ) = layerOp {
            canvasRepository.setLayerClippingMask(layerId, clipping)
        }

        fun setLayerBlendMode(
            layerId: Long,
            mode: BlendMode,
        ) = layerOp {
            canvasRepository.setLayerBlendMode(layerId, mode)
        }

        fun setLayerReference(
            layerId: Long,
            isReference: Boolean,
        ) = layerOp {
            canvasRepository.setLayerReference(layerId, isReference)
        }

        fun setActiveLayer(layerId: Long) {
            layerParameters.cancel()
            updateInput { it.copy(strokeDestination = StrokeDestination.LAYER) }
            canvasRepository.setActiveLayer(layerId)
            refreshLayers()
        }

        fun reorderLayer(
            layerId: Long,
            newIndex: Int,
        ) = layerOp {
            canvasRepository.reorderLayer(layerId, newIndex)
        }

        fun linkLayers(layerIds: List<Long>) = layerOp { canvasRepository.linkLayers(layerIds) }

        fun unlinkLayer(layerId: Long) = layerOp { canvasRepository.unlinkLayer(layerId) }

        fun addLayerMask(fromSelection: Boolean) =
            layerOp {
                val layerId = canvasRepository.getActiveLayerId()
                canvasRepository.addLayerMask(layerId, if (fromSelection) canvasRepository.selection() else null)
            }

        fun removeLayerMask() =
            layerOp {
                canvasRepository.removeLayerMask(canvasRepository.getActiveLayerId())
            }

        fun invertLayerMask() =
            layerOp {
                canvasRepository.invertLayerMask(canvasRepository.getActiveLayerId())
            }

        fun setLayerMaskEnabled(enabled: Boolean) =
            layerOp {
                canvasRepository.setLayerMaskEnabled(canvasRepository.getActiveLayerId(), enabled)
            }

        fun setLayerMaskDensity(density: Float) =
            layerOp {
                canvasRepository.setLayerMaskDensity(canvasRepository.getActiveLayerId(), density)
            }

        fun setLayerMaskFeather(radius: Float) =
            layerOp {
                canvasRepository.setLayerMaskFeather(canvasRepository.getActiveLayerId(), radius)
            }

        private fun layerOp(block: suspend () -> Unit) {
            launchLayerOp(block)
        }

        private fun launchLayerOp(block: suspend () -> Unit): Job =
            viewModelScope.launch(editorErrors) {
                try {
                    block()
                    refreshLayers()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportLayerFailure(error)
                }
            }

        private fun reportLayerFailure(error: Exception) {
            Timber.e(error, "Layer operation failed")
            notify(error.message ?: "The layer operation failed")
        }

        // -----------------------------------------------------------------------------------------
        // Adjustments and filters
        // -----------------------------------------------------------------------------------------

        fun addAdjustmentLayer(type: AdjustmentType) {
            viewModelScope.launch(editorErrors) {
                if (canvasRepository.addAdjustmentLayer(type) == null) notify("Project layer limit reached")
                refreshLayers()
            }
        }

        fun setAdjustmentParameter(
            layerId: Long,
            key: String,
            value: Float,
        ) {
            viewModelScope.launch(editorErrors) {
                canvasRepository.setAdjustmentParameter(layerId, key, value)
                refreshLayers()
            }
        }

        fun resetAdjustment(layerId: Long) {
            viewModelScope.launch(editorErrors) {
                canvasRepository.resetAdjustment(layerId)
                refreshLayers()
            }
        }

        fun addFilterLayer(type: FilterType) {
            viewModelScope.launch(editorErrors) {
                if (canvasRepository.addFilterLayer(type) == null) notify("Project layer limit reached")
                refreshLayers()
            }
        }

        fun setFilterAmount(
            layerId: Long,
            amount: Float,
        ) {
            viewModelScope.launch(editorErrors) {
                canvasRepository.setFilterAmount(layerId, amount)
                refreshLayers()
            }
        }

        fun rasterizeFilterLayer(layerId: Long) {
            viewModelScope.launch(editorErrors) {
                val baked = canvasRepository.rasterizeFilterLayer(layerId)
                refreshLayers()
                notify(
                    if (baked) {
                        "Filter baked into the layer below"
                    } else {
                        "Cannot bake this filter without changing the image. Show/unlock the layers, or flatten the stack."
                    },
                )
            }
        }

        fun applyAdjustmentToCanvas(
            type: AdjustmentType,
            parameters: Map<String, Float>,
            toAllLayers: Boolean,
        ) {
            viewModelScope.launch(editorErrors) {
                val applied = canvasRepository.applyAdjustmentToCanvas(type, parameters, toAllLayers)
                refreshLayers()
                notify(if (applied) "Adjustment applied" else "Adjustment not applied. Select an editable layer and finish active edits.")
            }
        }

        // -----------------------------------------------------------------------------------------
        // Canvas operations
        // -----------------------------------------------------------------------------------------

        fun clearCanvas(color: Int = 0) {
            viewModelScope.launch(editorErrors) {
                canvasRepository.clearCanvas(color)
                notify("Canvas cleared")
            }
        }

        private fun refreshUiStateSize(
            width: Int,
            height: Int,
            dpi: Int,
        ) {
            val state = _uiState.value
            if (state is CanvasUiState.Ready) {
                _uiState.value = state.copy(width = width, height = height, dpi = dpi)
            }
            refreshLayers()
        }

        private fun canvasSize(): Triple<Int, Int, Int> {
            val size = canvasRepository.getCanvasSize()
            return Triple(size.width, size.height, size.dpi)
        }

        // -----------------------------------------------------------------------------------------
        // Animation
        // -----------------------------------------------------------------------------------------

        fun addFrame(duplicateCurrent: Boolean) {
            stopPlayback()
            viewModelScope.launch(editorErrors) {
                canvasRepository.addFrame(duplicateCurrent)
                refreshLayers()
                refreshUiStateFrames()
            }
        }

        fun deleteFrame(index: Int) {
            stopPlayback()
            viewModelScope.launch(editorErrors) {
                if (!canvasRepository.deleteFrame(index)) notify("The last frame cannot be deleted")
                refreshLayers()
                refreshUiStateFrames()
            }
        }

        fun moveFrame(
            from: Int,
            to: Int,
        ) {
            stopPlayback()
            viewModelScope.launch(editorErrors) {
                canvasRepository.moveFrame(from, to)
                refreshUiStateFrames()
            }
        }

        fun selectFrame(index: Int) {
            layerParameters.cancel()
            stopPlayback()
            viewModelScope.launch(editorErrors) { canvasRepository.selectFrame(index) }
        }

        fun setFrameDuration(
            index: Int,
            durationMs: Int,
        ) {
            stopPlayback()
            viewModelScope.launch(editorErrors) { canvasRepository.setFrameDuration(index, durationMs) }
        }

        fun updateAnimationSettings(settings: AnimationSettings) {
            stopPlayback()
            viewModelScope.launch(editorErrors) { canvasRepository.updateAnimationSettings(settings) }
        }

        fun toggleOnionSkin(enabled: Boolean) {
            viewModelScope.launch(editorErrors) { settingsRepository.setOnionSkin(enabled) }
        }

        // -----------------------------------------------------------------------------------------
        // Text placement
        // -----------------------------------------------------------------------------------------

        fun requestTextAt(
            x: Float,
            y: Float,
        ) {
            val size = canvasRepository.getCanvasSize()
            val finite = x.isFinite() && y.isFinite()
            val insideWidth = x >= 0f && x < size.width
            val insideHeight = y >= 0f && y < size.height
            if (!finite || !insideWidth || !insideHeight) {
                notify("Tap inside the artwork to position text")
                return
            }
            stopPlayback()
            _pendingText.value = PendingText(x, y, currentProjectId, canvasRepository.getActiveLayerId(), canvasRepository.contentRevision)
        }

        /** Consume a placement once, and only in the document state in which the artist chose it. */
        fun takePendingText(): PendingText? {
            val pending = _pendingText.value ?: return null
            _pendingText.value = null
            if (pending.projectId != currentProjectId ||
                pending.layerId != canvasRepository.getActiveLayerId() ||
                pending.revision != canvasRepository.contentRevision
            ) {
                notify("The artwork changed. Tap again to choose a fresh text position.")
                return null
            }
            return pending
        }

        fun cancelText() {
            _pendingText.value = null
        }

        // -----------------------------------------------------------------------------------------
        // Saving and exporting
        // -----------------------------------------------------------------------------------------

        fun save(onSaved: (() -> Unit)? = null) {
            val projectId = currentProjectId
            if (projectId == 0L || _saving.value) return
            _saving.value = true
            viewModelScope.launch(editorErrors) {
                try {
                    // An autosave that has not been recovered holds the only copy of that work. A save would replace it.
                    if (recoveryController.hasUnresolvedRecovery || canvasRepository.hasUnresolvedRecovery(projectId)) {
                        notify("Recover or discard the autosaved version before saving")
                        return@launch
                    }
                    requireNotNull(canvasRepository.saveCanvasSnapshot(projectId) { ModelImports.updateProject(projectRepository, it) }) {
                        "No artwork was saved"
                    }
                    refreshAfterSave(projectId)
                    notify(if (_dirty.value) "Saved snapshot; newer edits are still unsaved" else "Saved")
                    // Navigation is a post-commit action. Leaving immediately would cancel this
                    // ViewModel's coroutine, interrupting the document write or gallery update.
                    if (!_dirty.value && currentProjectId == projectId) onSaved?.invoke()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.e(error, "Save failed")
                    notify("Save failed: ${error.message ?: "unknown error"}")
                } finally {
                    _saving.value = false
                }
            }
        }

        private suspend fun refreshAfterSave(projectId: Long) =
            withContext(Dispatchers.Main.immediate) {
                val latest = projectRepository.getProjectById(projectId)
                if (currentProjectId == projectId && latest != null) project = latest
                _dirty.value = canvasRepository.hasUnsavedChanges()
            }

        fun saveRecoveryOnBackground() {
            stopPlayback()
            if (!allowAutosave || !_settings.value.autosaveEnabled) return
            val state = _uiState.value as? CanvasUiState.Ready ?: return
            recoveryController.saveOnBackground(state.projectId)
        }

        fun discardChanges(onDiscarded: () -> Unit) {
            val projectId = currentProjectId
            if (_saving.value || resolvingRecovery.value || projectId == 0L) return
            _saving.value = true
            allowAutosave = false
            recoveryController.cancelPendingBackground()
            val opening = loadJob
            viewModelScope.launch(editorErrors) {
                try {
                    canvasRepository.discardSessionAutosave(projectId)
                    if (opening !== loadJob) return@launch
                    _dirty.value = false
                    onDiscarded()
                } catch (error: Exception) {
                    if (opening === loadJob) allowAutosave = true
                    throw error
                } finally {
                    _saving.value = false
                }
            }
        }

        /** Restores the autosave without clearing it until an explicit save succeeds. */
        fun recoverAutosave() = recoveryController.recover(currentProjectId)

        fun saveRecoveryCopy() = recoveryController.saveCopy(currentProjectId, projectRepository::copyRecovery)

        fun discardRecovery() = recoveryController.discard(currentProjectId)

        fun dismissRecovery() {
            recoveryController.dismiss()
            if (canvasRepository.isRecoveryPlaceholder) showPrimaryLoadError(autosavePending = true)
        }

        private fun showPrimaryLoadError(autosavePending: Boolean) {
            allowAutosave = false
            val next =
                if (autosavePending) {
                    "Your autosave is still available. Retry to review it or return to the gallery."
                } else {
                    "The original file is unchanged. Retry opening it or return to the gallery."
                }
            _uiState.value = CanvasUiState.Error("The saved artwork could not be opened. $next")
        }

        /** Time spent changing this artwork, for Canvas information. */
        fun trackedTimeMs(): Long = canvasRepository.trackedTimeMs()

        /** Layers across every frame, the count the layer limit applies to (Canvas information). */
        fun layerTotal(): Int = CanvasInformation.layerTotal(canvasRepository.frames().map { it.layers.size })

        private val exportController =
            CanvasExportController(
                canvasRepository,
                exporter,
                timelapse,
                _exportState,
                viewModelScope + editorErrors,
                { currentProjectId to (project?.name ?: "Artwork") },
                { ModelImports.updateProject(projectRepository, it) },
                { refreshAfterSave(it.projectId) },
            )

        /** Runs an export through the shared pipeline and keeps the result for the dialog. */
        fun export(options: ExportOptions) = exportController.export(options)

        /** Encodes the recorded time-lapse as an MP4 replay and shows it in the export dialog. */
        fun exportTimelapse(fullLength: Boolean = false) = exportController.exportTimelapse(fullLength)

        fun setTimelapseRecording(recording: Boolean) {
            val projectId = currentProjectId
            if (projectId == 0L || (_uiState.value as? CanvasUiState.Ready)?.projectId != projectId) return
            val opening = loadJob
            val request = Any().also { timelapseControlRequest = it }
            // Stop immediately. Resume is visible only after its durable preference succeeds.
            _timelapseRecording.value = false
            viewModelScope.launch(editorErrors, start = CoroutineStart.UNDISPATCHED) {
                try {
                    timelapse.setRecording(projectId, recording)
                    val stored = timelapse.isRecording(projectId)
                    if (ownsTimelapseControl(projectId, opening) && timelapseControlRequest === request) {
                        _timelapseRecording.value = stored
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w(error, "Could not save time-lapse recording preference")
                    if (ownsTimelapseControl(projectId, opening) && timelapseControlRequest === request) {
                        notify(
                            "Recording is paused for this app session. " +
                                "The preference could not be saved; check it after restarting the app.",
                        )
                    }
                }
            }
        }

        private fun ownsTimelapseControl(
            projectId: Long,
            opening: Job?,
        ): Boolean =
            currentProjectId == projectId &&
                loadJob === opening &&
                (_uiState.value as? CanvasUiState.Ready)?.projectId == projectId

        /** Keeps an owned replay snapshot until its presentation scope is dismissed or cancelled. */
        suspend fun withTimelapseFrames(
            projectId: Long,
            show: suspend (List<java.io.File>) -> Unit,
        ) {
            if (currentProjectId != projectId || (_uiState.value as? CanvasUiState.Ready)?.projectId != projectId) return
            try {
                timelapse.withFrameSnapshot(projectId) { files ->
                    withContext(Dispatchers.Main.immediate) {
                        if (currentProjectId == projectId && (_uiState.value as? CanvasUiState.Ready)?.projectId == projectId) show(files)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w(error, "Could not open time-lapse replay")
                notify(error.message ?: "Could not open time-lapse replay")
            }
        }

        fun clearTimelapse() {
            val projectId = currentProjectId
            if (projectId == 0L || (_uiState.value as? CanvasUiState.Ready)?.projectId != projectId) return
            val opening = loadJob
            viewModelScope.launch(editorErrors) {
                try {
                    timelapse.clear(projectId)
                    if (ownsTimelapseControl(projectId, opening)) notify("Time-lapse recording cleared")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w(error, "Could not finish clearing the time-lapse recording")
                    if (ownsTimelapseControl(projectId, opening)) {
                        notify("Could not finish clearing the recording. Open Replay to check what remains.")
                    }
                }
            }
        }

        internal val exportPrompt = exportController.prompt

        fun exportToGallery(
            result: ExportResult,
            needsPermission: Boolean,
        ) = exportController.save(ExportPrompt.Gallery(result, needsPermission), ::notify)

        fun saveExportToDocument(result: ExportResult) = exportController.save(ExportPrompt.Document(result), ::notify)

        /** A delayed share/open belongs to this exact completed result, not a later same-name export. */
        suspend fun launchExport(
            result: ExportResult,
            open: Boolean,
            launch: (Intent) -> Unit,
        ) = exporter.launchExport(result, open, { (_exportState.value as? ExportUiState.Done)?.result === result }, launch)

        fun resetExportState() = exportController.reset()

        /** Exports offered for the current document. */
        fun availableFormats(): List<ExportFormat> = exportController.availableFormats(_uiState.value, model.mesh.value != null)

        /** The selection, ready to be baked into a new layer or used by a filter. */
        fun activeSelection(): SelectionMask? = canvasRepository.selection()

        /** A bounded current-artwork preview; panel cancellation owns its suspended work. */
        suspend fun exportPreview(
            projectId: Long,
            revision: Long,
        ): ByteArray? =
            try {
                currentArtworkPreview(canvasRepository, projectId, revision, {
                    currentProjectId == projectId && (_uiState.value as? CanvasUiState.Ready)?.projectId == projectId
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalArgumentException) {
                Timber.w(failure, "Artwork preview unavailable")
                null
            } catch (failure: IllegalStateException) {
                Timber.w(failure, "Artwork preview unavailable")
                null
            }

        fun palettesFor(category: String? = null): List<Palette> =
            if (category == null) _palettes.value else _palettes.value.filter { it.category == category }

        val paletteActions by lazy { PaletteActions(settingsRepository, viewModelScope, editorErrors, ::notify) }

        fun harmonyFor(
            baseColor: Int,
            harmony: ColorHarmony.Harmony,
        ): List<Int> = ColorHarmony.harmony(baseColor, harmony)

        fun clearRecentColors() {
            viewModelScope.launch(editorErrors) { settingsRepository.clearRecentColors() }
        }

        fun setSymmetryGuidesVisible(visible: Boolean) {
            viewModelScope.launch(editorErrors) { settingsRepository.setSymmetryGuides(visible) }
        }

        fun setPerspectiveGuidesVisible(visible: Boolean) {
            viewModelScope.launch(editorErrors) { settingsRepository.setPerspectiveGuides(visible) }
        }

        /** Per-frame holds; a busy device can delay presentation, but never bypass cancellation. */
        fun togglePlayback() {
            if (playbackActive) {
                stopPlayback()
                return
            }
            if (_uiState.value !is CanvasUiState.Ready) return
            val initial = PlaybackStepper.start(canvasRepository.timeline.value) ?: return
            val owner = ++playbackGeneration
            val projectId = currentProjectId
            setPlaybackState(true)
            playbackJob =
                viewModelScope.launch(editorErrors) {
                    try {
                        if (projectId != canvasRepository.projectId()) return@launch
                        var cursor = initial
                        canvasRepository.selectFrame(cursor.index)
                        while (true) {
                            if (projectId != canvasRepository.projectId()) break
                            // The timeline snapshot already holds each frame's id and duration.
                            val frame =
                                canvasRepository.timeline.value.frames
                                    .getOrNull(cursor.index) ?: break
                            delay(frame.durationMs.toLong().coerceAtLeast(16L))
                            if (projectId != canvasRepository.projectId()) break
                            val state = canvasRepository.timeline.value
                            if (state.frames.getOrNull(cursor.index)?.id != frame.id) break
                            cursor = PlaybackStepper.next(state, cursor) ?: break
                            canvasRepository.selectFrame(cursor.index)
                        }
                    } finally {
                        // A cancelled old loop must not clear a newer playback session's state.
                        if (owner == playbackGeneration) {
                            playbackJob = null
                            setPlaybackState(false)
                        }
                    }
                }
        }

        private fun stopPlayback() {
            playbackGeneration++
            playbackJob?.cancel()
            playbackJob = null
            setPlaybackState(false)
        }

        private fun setPlaybackState(playing: Boolean) {
            playbackActive = playing
            _timeline.value = _timeline.value.copy(isPlaying = playing)
        }

        fun quickFill(color: Int) {
            val projectId = currentProjectId
            if (projectId == 0L) return
            viewModelScope.launch(editorErrors) {
                canvasRepository.applyRasterEdit(
                    canvasRepository.getActiveLayerId(),
                    "Fill layer",
                ) { buffer ->
                    FillTool.fillAll(buffer, color)
                }
                refreshLayers()
            }
        }

        val physicalStudio = PhysicalStudioController(canvasRepository, viewModelScope, editorErrors, ::refreshLayers)

        override fun onCleared() {
            super.onCleared()
            layerParameters.cancel()
            imports.cancel()
            loadJob?.cancel()
            observationJob?.cancel()
            autosaveJob?.cancel()
            physicalStudio.cancelDiffusion()
            stopPlayback()
            canvasRepository.dispose()
        }

        companion object {
            const val DEFAULT_WIDTH = 1920
            const val DEFAULT_HEIGHT = 1080
            const val DEFAULT_DPI = 72
            private const val TIMELAPSE_INTERVAL_MS = 750L

            /** The fill engine closes gaps up to this many pixels. */
            private const val MAX_FILL_GAP = 16
        }
    }

private fun procreateImportSummary(result: LayerImports.ProcreateResult): String {
    val summary =
        if (result.flattened) {
            "This Procreate document has too many layers for this device's memory, so it came in flattened"
        } else {
            "Imported ${result.layers} layer(s) from Procreate"
        }
    return if (result.hasUnsupportedColorProfile) {
        "$summary. The embedded colour profile is unsupported, so its colours were interpreted as sRGB"
    } else {
        summary
    }
}
