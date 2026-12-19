package com.artflow.studio.data.repository.canvas

import com.artflow.studio.core.animation.AnimationPlayback
import com.artflow.studio.core.animation.AnimationTimeline
import com.artflow.studio.core.canvas.CanvasOperations
import com.artflow.studio.core.canvas.LayerLinks
import com.artflow.studio.core.canvas.LayerTransform
import com.artflow.studio.core.canvas.SeamlessTileMode
import com.artflow.studio.core.canvas.SeamlessTiling
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.color.ColorProfiles
import com.artflow.studio.core.export.LayerMaskExport
import com.artflow.studio.core.pixels.AdjustmentProcessor
import com.artflow.studio.core.pixels.IntBounds
import com.artflow.studio.core.pixels.LayerMaskFactory
import com.artflow.studio.core.pixels.LayerMaskSource
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.pixels.SelectionClipboard
import com.artflow.studio.core.pixels.SelectionMask
import com.artflow.studio.core.pixels.SelectionMaskCodec
import com.artflow.studio.core.render.Compositor
import com.artflow.studio.core.render.LayerGroups
import com.artflow.studio.core.render.LayerStrokeRenderer
import com.artflow.studio.core.render.PhysicalPaintEngine
import com.artflow.studio.core.render.PhysicalPaintPlane
import com.artflow.studio.core.render.PhysicalPaintSnapshot
import com.artflow.studio.core.render.StrokeRasterizer
import com.artflow.studio.core.render.TileCache
import com.artflow.studio.core.symmetry.SymmetryEngine
import com.artflow.studio.core.text.TextLayerContent
import com.artflow.studio.core.three.MaterialChannel
import com.artflow.studio.core.three.PreparedModelImport
import com.artflow.studio.data.export.ModelImports
import com.artflow.studio.data.export.PendingImports
import com.artflow.studio.data.local.CanvasDocument
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.data.renderer.BitmapPixelBridge
import com.artflow.studio.data.renderer.TextRasterizer
import com.artflow.studio.domain.model.animation.AnimationFrame
import com.artflow.studio.domain.model.animation.AnimationSettings
import com.artflow.studio.domain.model.brush.BrushParams
import com.artflow.studio.domain.model.brush.ColorDynamics
import com.artflow.studio.domain.model.brush.PhysicalPaintMode
import com.artflow.studio.domain.model.brush.Stroke
import com.artflow.studio.domain.model.brush.StrokeDestination
import com.artflow.studio.domain.model.brush.StrokePoint
import com.artflow.studio.domain.model.layer.AdjustmentType
import com.artflow.studio.domain.model.layer.BlendMode
import com.artflow.studio.domain.model.layer.FilterType
import com.artflow.studio.domain.model.layer.Layer
import com.artflow.studio.domain.model.layer.LayerBlendContract
import com.artflow.studio.domain.model.layer.LayerEffects
import com.artflow.studio.domain.repository.canvas.CanvasClipboardSnapshot
import com.artflow.studio.domain.repository.canvas.CanvasExportSnapshot
import com.artflow.studio.domain.repository.canvas.CanvasInvalidationEvent
import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.domain.repository.canvas.CanvasSize
import com.artflow.studio.domain.repository.canvas.CanvasState
import com.artflow.studio.domain.repository.canvas.LayerImportDestination
import com.artflow.studio.domain.repository.canvas.PreparedImportLayer
import com.artflow.studio.domain.repository.canvas.PreparedLayerImport
import com.artflow.studio.domain.repository.canvas.SavedCanvas
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Owns the editable document.
 *
 * Design decisions worth knowing:
 * - **One source of truth per concern.** The layer stack is an ordered list (so a layer's index is
 *   its position and cannot go stale); strokes are immutable; layer pixels live in [PixelBuffer]s
 *   that the pure tools operate on. The compositor, the saved file and every export read from the
 *   same model, which is why the app is WYSIWYG.
 * - **Copy-on-write undo.** A snapshot records the *current* pixel buffers by reference; before a
 *   tool mutates pixels it clones the buffer, so the snapshot stays valid without re-encoding
 *   anything. History is bounded by both step count and estimated pixel memory, because a 4K layer
 *   is 32 MB and an unbounded stack would exhaust the heap.
 * - **Pixel buffers are written to disk on save/autosave**, not on every edit, so painting never
 *   blocks on I/O.
 */
@Singleton
class CanvasRepositoryImpl
    internal constructor(
        private val storage: ProjectStorage,
        private val clipboardDispatcher: CoroutineDispatcher,
        private val publishModel: (ModelImports.StagedModel) -> Unit = { it.commit() },
        private val rasterBudget: CanvasRasterBudget = CanvasRasterBudget(),
    ) : CanvasRepository {
        @Inject
        constructor(storage: ProjectStorage) : this(storage, Dispatchers.Default)

        private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val saveMutex = Mutex()

        // Touch callbacks are synchronous on the UI thread. Confine suspend mutations and snapshot
        // capture to that same thread instead of using a non-reentrant mutex that those callbacks
        // cannot acquire. Heavy tool work, decoding, compositing and storage run on worker threads.
        private suspend fun <T> withState(block: suspend () -> T): T = withContext(Dispatchers.Main.immediate) { block() }

        private val compositor = Compositor(StrokeRasterizer())

        // --- Document state -----------------------------------------------------------------------

        private var currentProjectId: Long = 0
        override var isRecoveryPlaceholder = false
            private set

        private var canvasWidth = 1920
        private var canvasHeight = 1080
        private var canvasDpi = 72
        private var colorProfile = ColorProfile.SRGB

        /** The last eyedropper sample: the profile it was taken in, its opaque sRGB form and its exact stored colour. */
        private var sampled: Triple<ColorProfile, Int, Int>? = null

        override fun sampledColor(stored: Int): Int {
            val display = displayColor(stored)
            sampled = Triple(colorProfile, display or OPAQUE_MASK, stored or OPAQUE_MASK)
            return display
        }

        override fun documentColor(srgb: Int): Int = exactSampleFor(srgb) ?: super.documentColor(srgb)

        /** The stored colour [srgb] was sampled from, while it is still the unchanged sample in the same profile. */
        private fun exactSampleFor(srgb: Int): Int? {
            val sample = sampled ?: return null
            return sample.third.takeIf { sample.first == colorProfile && srgb == sample.second }
        }

        private val trackedMs = AtomicLong()
        private var backgroundColor = 0xFFFFFFFF.toInt()
        private var physicalLightAngle = 45f
        private var physicalLightElevation = 35f
        private var physicalImpastoDepth = 0.5f
        private var seamlessTileMode = SeamlessTileMode.NONE

        private var frameList: MutableList<FrameData> = mutableListOf()

        /** The frame last copied with [copyFrame]; cleared when another artwork is opened. */
        private var frameClipboard: FrameData? = null
        private var activeFrame = 0
        private var animationSettings = AnimationSettings()
        private var nextLayerId = 1L
        private var nextFrameId = 1L
        private var nextStrokeId = 1L

        private val activeStrokes = mutableMapOf<Long, MutableList<StrokePoint>>()
        private val strokeBrushParams = mutableMapOf<Long, BrushParams>()
        private val strokeLayerIds = mutableMapOf<Long, Long>()
        private val strokeErasers = mutableMapOf<Long, Boolean>()
        private val strokeSecondaries = mutableMapOf<Long, Int>()
        private val strokeDestinations = mutableMapOf<Long, StrokeDestination>()

        /** Copies of each stroke's layer, started by [beginStroke] so the commit need not make one on the UI thread. */
        private val strokeCopies = mutableMapOf<Long, StrokeCopy>()

        override var editRejectionReason: String? = null
            private set

        private var strokeColor: Int = 0xFF000000.toInt()
        private var materialPaintValue: Float = 1f
        private var symmetrySettings = SymmetryEngine.Settings()
        private var activeSelection: SelectionMask? = null
            set(value) {
                if (field !== value) selectionRevisionCounter++
                field = value
            }
        private var selectionRevisionCounter = 0L
        override val selectionRevision: Long get() = selectionRevisionCounter

        override var savedSelectionRevision = 0L
            private set

        /** Replace-only, including the masks. History and background saves share their coverage arrays. */
        private var savedSelectionSlots: List<SelectionMask> = emptyList()
            set(value) {
                if (field !== value) savedSelectionRevision++
                field = value
            }

        private data class PendingSelection(
            val session: CanvasRepository.SelectionEditSession,
            val revision: Long,
        )

        private var pendingSelection: PendingSelection? = null

        private val _timeline = MutableStateFlow(AnimationTimeline.State())
        override val timeline: StateFlow<AnimationTimeline.State> = _timeline.asStateFlow()

        private val invalidationFlow = MutableSharedFlow<CanvasInvalidationEvent>(replay = 1, extraBufferCapacity = 63)

        private val undoStack = ArrayDeque<Snapshot>()
        private val redoStack = ArrayDeque<Snapshot>()

        /** Metadata only: the original state belongs to the normal, memory-bounded undo stack. */
        private data class PendingLayerParameterGesture(
            val gesture: CanvasRepository.LayerParameterGesture,
            val projectId: Long,
            val frameId: Long,
            val selectedLayerId: Long,
            var revision: Long,
            var changed: Boolean = false,
        )

        private var layerParameterGesture: PendingLayerParameterGesture? = null

        private var editRevision = 0L
        override val contentRevision: Long get() = editRevision
        private var dirty = false
            set(value) {
                if (value) {
                    editRevision++
                    // Anything may have changed; a stroke commit narrows this right after.
                    previewDamage = null
                }
                field = value
            }

        /** Document edits since the last preview frame; null when the whole canvas must be redrawn. */
        private var previewDamage: PreviewCache.Damage? = null

        /** Layer ids whose pixels changed since the last write to disk. */
        private val dirtyRasters = mutableSetOf<Long>()

        private var rasterEditToken = 0L

        /** A copy of [source], a layer raster, made while its stroke is drawn; [ready] is set once the copy is made. */
        private class StrokeCopy(
            val source: PixelBuffer,
        ) {
            @Volatile var ready: PixelBuffer? = null
            var job: Job? = null
        }

        private data class PendingEdit(
            val projectId: Long,
            val layer: LayerData,
            val original: PixelBuffer?,
            val originalStrokes: List<Stroke>,
            val session: CanvasRepository.RasterEditSession,
        )

        private val pendingEdits = mutableMapOf<Long, PendingEdit>()

        /** Sessions whose every buffer change is reported as preview damage. */
        private val damageTrackedSessions = mutableSetOf<Long>()

        private val unresolvedRecoveryProjects =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<Long>()

        init {
            // A blank frame keeps every accessor total: the repository is usable before a project is
            // created, which removes a whole class of null handling from the ViewModel.
            frameList =
                mutableListOf(
                    FrameData(
                        id = nextFrameId++,
                        name = "Frame 1",
                        durationMs = animationSettings.frameDurationMs,
                        layers = mutableListOf(backgroundLayer()),
                    ),
                )
            syncTimeline()
        }

        // -----------------------------------------------------------------------------------------
        // Canvas lifecycle
        // -----------------------------------------------------------------------------------------

        override suspend fun createCanvas(
            width: Int,
            height: Int,
            dpi: Int,
        ): Long =
            withState {
                createCanvasLocked(width, height, dpi)
            }

        private fun createCanvasLocked(
            width: Int,
            height: Int,
            dpi: Int,
        ): Long {
            require(CanvasOperations.isSizeSafe(width, height)) { CanvasOperations.sizeWarning(width, height) ?: "Invalid canvas size" }
            requireCanvasMemory(width, height)
            layerParameterGesture = null
            opacityRun = null
            canvasWidth = width
            canvasHeight = height
            canvasDpi = dpi.coerceIn(CanvasOperations.MIN_DPI, CanvasOperations.MAX_DPI)
            colorProfile = ColorProfile.SRGB
            sampled = null
            physicalLightAngle = 45f
            physicalLightElevation = 35f
            physicalImpastoDepth = 0.5f
            seamlessTileMode = SeamlessTileMode.NONE
            previewDamage = null
            trackedMs.set(0L)
            backgroundColor = 0xFFFFFFFF.toInt()
            animationSettings = AnimationSettings()
            frameClipboard = null
            pendingEdits.clear()
            damageTrackedSessions.clear()
            nextLayerId = 1
            nextFrameId = 1
            nextStrokeId = 1
            editRevision++

            frameList =
                mutableListOf(
                    FrameData(
                        id = nextFrameId++,
                        name = "Frame 1",
                        durationMs = animationSettings.frameDurationMs,
                        layers = mutableListOf(backgroundLayer()),
                    ),
                )
            activeFrame = 0
            pendingSelection = null
            activeSelection = null
            savedSelectionSlots = emptyList()
            activeStrokes.clear()
            cacheableStrokes.clear()
            synchronized(liveLock) { liveStrokes.clear() }
            strokeBrushParams.clear()
            strokeLayerIds.clear()
            cancelStrokeCopies()
            strokeErasers.clear()
            strokeSecondaries.clear()
            strokeDestinations.clear()
            undoStack.clear()
            historyMark++
            redoStack.clear()
            dirtyRasters.clear()
            dirty = false
            syncTimeline()
            emit(CanvasInvalidationEvent.Full)
            Timber.d("Created canvas ${canvasWidth}x$canvasHeight @${canvasDpi}dpi")
            // A freshly created canvas gets a synthetic id; callers that have a real project id
            // overwrite it via `loadOrCreate`.
            currentProjectId = System.currentTimeMillis()
            isRecoveryPlaceholder = false
            return currentProjectId
        }

        /** A layer filled with the canvas background colour, so artists have something to paint on. */
        private fun backgroundLayer(): LayerData {
            val layer = LayerData(id = nextLayerId++, name = "Background")
            layer.raster = PixelBuffer(canvasWidth, canvasHeight)
            dirtyRasters += layer.id
            return layer
        }

        override suspend fun loadOrCreate(
            projectId: Long,
            width: Int,
            height: Int,
            dpi: Int,
        ): CanvasState? = saveMutex.withLock { loadOrCreateLocked(projectId, width, height, dpi) }

        // A preceding editor can finish an admitted background write after its scope is cancelled.
        // Read the primary and decide whether to protect recovery in the same critical section.
        @Suppress("TooGenericExceptionCaught") // Any failure to open the primary must leave a healthy recovery reachable.
        private suspend fun loadOrCreateLocked(
            projectId: Long,
            width: Int,
            height: Int,
            dpi: Int,
        ): CanvasState? {
            var primaryLoadFailed = false
            val loaded =
                try {
                    loadCanvasLocked(projectId)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (primaryFailure: Exception) {
                    // The saved generation is unreadable. If a recovery generation exists it must stay
                    // reachable: open the same protected placeholder used when no saved document exists, so
                    // the recovery prompt is offered and save/export cannot overwrite the only healthy copy.
                    // Metadata timestamps cannot decide whether recovery is needed after a missing or
                    // undecodable raster has already made the saved generation unusable.
                    if (!storage.hasAutosave(projectId)) throw primaryFailure
                    primaryLoadFailed = true
                    Timber.w(primaryFailure, "Saved generation of project %d is unreadable; offering its recovery", projectId)
                    null
                }
            if (loaded != null) return loaded
            createCanvas(width, height, dpi)
            return withState {
                currentProjectId = projectId
                // Copying or deleting the autosave cannot make a failed primary load successful.
                isRecoveryPlaceholder = primaryLoadFailed
                // A crash can leave the first autosave before any explicit document exists.
                // The blank fallback must not authorize save/export to discard that only copy.
                val recoveryAvailable =
                    if (primaryLoadFailed) storage.hasAutosave(projectId) else storage.hasUnsavedRecovery(projectId)
                if (recoveryAvailable) {
                    unresolvedRecoveryProjects.add(projectId)
                } else {
                    unresolvedRecoveryProjects.remove(projectId)
                }
                stateSnapshot()
            }
        }

        override suspend fun loadCanvas(projectId: Long): CanvasState? = saveMutex.withLock { loadCanvasLocked(projectId) }

        private suspend fun loadCanvasLocked(projectId: Long): CanvasState? =
            withState {
                val document = storage.loadDocument(projectId) ?: return@withState null
                applyDocument(projectId, document)
                dirty = false
                currentProjectId = projectId
                if (storage.hasUnsavedRecovery(projectId)) {
                    unresolvedRecoveryProjects.add(projectId)
                } else {
                    unresolvedRecoveryProjects.remove(projectId)
                }
                Timber.d("Loaded project $projectId (${frameList.size} frames, ${currentLayers().size} layers)")
                stateSnapshot()
            }

        override suspend fun hasRecovery(projectId: Long): Boolean =
            hasUnresolvedRecovery(projectId) || storage.hasUnsavedRecovery(projectId)

        override suspend fun hasUnresolvedRecovery(projectId: Long): Boolean =
            projectId in unresolvedRecoveryProjects && storage.hasAutosave(projectId)

        override suspend fun recoverAutosave(projectId: Long): CanvasState? =
            withState {
                check(currentProjectId == projectId) { "The artwork selected for recovery is no longer open" }
                val revision = editRevision
                val document = storage.loadAutosave(projectId) ?: return@withState null
                applyDocument(projectId, document) {
                    check(currentProjectId == projectId && editRevision == revision && activeStrokes.isEmpty() && pendingEdits.isEmpty()) {
                        "The artwork changed during recovery. Your edits are intact; choose Recover again to replace them."
                    }
                }
                dirty = true
                unresolvedRecoveryProjects.remove(projectId)
                Timber.d("Recovered autosave for project $projectId")
                stateSnapshot()
            }

        private suspend fun applyDocument(
            projectId: Long,
            document: CanvasDocument,
            beforePublication: () -> Unit = {},
        ) {
            val frames = document.resolvedFrames()
            requireCanvasMemory(document.width, document.height)
            val rasterCount =
                frames.sumOf { frame ->
                    frame.layers.sumOf { listOfNotNull(it.rasterFile, it.maskFile).size }
                }
            require(rasterBudget.allows(document.width, document.height, rasterCount)) {
                "This artwork needs more memory than this device provides"
            }
            val physical = PhysicalRasterAdmission(rasterBudget, document.width, document.height, rasterCount)
            rasterBudget.requireSavedSelectionsFit(document.width, document.height, document.savedSelections.size)
            // Decode the complete admitted selection set before publishing any live document state.
            // Invalid legacy slots are ignored as before; their declared count still reserves memory.
            val decodedSelections =
                withContext(Dispatchers.Default) {
                    document.savedSelections.mapNotNull { encoded ->
                        coroutineContext.ensureActive()
                        SelectionMaskCodec.decode(encoded, document.width, document.height)
                    }
                }
            val decodedFrames =
                frames
                    .map { frame ->
                        FrameData(
                            id = frame.id,
                            name = frame.name,
                            durationMs = frame.durationMs,
                            isKeyframe = frame.isKeyframe,
                            layers =
                                frame.layers
                                    .sortedBy { it.index }
                                    .map { layer ->
                                        toLayerData(projectId, layer, physical).also { data ->
                                            listOfNotNull(data.raster, data.mask).forEach { buffer ->
                                                require(
                                                    buffer.width == document.width && buffer.height == document.height,
                                                ) { "Layer dimensions do not match the document" }
                                            }
                                        }
                                    }.toMutableList(),
                        )
                    }.toMutableList()
            coroutineContext.ensureActive()
            beforePublication()
            layerParameterGesture = null
            opacityRun = null
            frameClipboard = null
            editRevision++
            currentProjectId = projectId
            isRecoveryPlaceholder = false
            canvasWidth = document.width
            canvasHeight = document.height
            canvasDpi = document.dpi
            colorProfile = ColorProfile.from(document.colorProfile)
            sampled = null
            previewDamage = null
            trackedMs.set(document.trackedMs)
            backgroundColor = document.backgroundColor
            physicalLightAngle = document.physicalLightAngle
            physicalLightElevation = document.physicalLightElevation
            physicalImpastoDepth = document.physicalImpastoDepth
            seamlessTileMode = document.tileMode
            animationSettings = document.animation
            nextLayerId = max(document.nextLayerId, frames.flatMap { it.layers }.maxOfOrNull { it.id }?.plus(1) ?: 1L)
            nextFrameId = (frames.maxOfOrNull { it.id } ?: 0L) + 1
            nextStrokeId = frames
                .flatMap { it.layers }
                .flatMap { it.strokes }
                .maxOfOrNull { it.id }
                ?.plus(1) ?: 1L
            pendingEdits.clear()
            damageTrackedSessions.clear()
            frameList = decodedFrames

            if (frameList.isEmpty()) {
                frameList =
                    mutableListOf(
                        FrameData(nextFrameId++, "Frame 1", animationSettings.frameDurationMs, mutableListOf(backgroundLayer())),
                    )
            }
            activeFrame = document.resolvedActiveFrameIndex().coerceIn(0, frameList.lastIndex)
            // The document records which layer was selected; apply it to the frame that is active now.
            frameList[activeFrame].activeLayerId = document.activeLayerId.takeIf { id ->
                frameList[activeFrame].layers.any { it.id == id }
            } ?: frameList[activeFrame].layers.firstOrNull()?.id ?: 0L
            pendingSelection = null
            activeSelection = null
            // Save & Load selections travel with the document; unreadable slots are dropped rather
            // than shown as slots that cannot be loaded.
            savedSelectionSlots = decodedSelections
            activeStrokes.clear()
            cacheableStrokes.clear()
            synchronized(liveLock) { liveStrokes.clear() }
            strokeBrushParams.clear()
            strokeLayerIds.clear()
            cancelStrokeCopies()
            strokeErasers.clear()
            strokeSecondaries.clear()
            strokeDestinations.clear()
            undoStack.clear()
            historyMark++
            redoStack.clear()
            dirtyRasters.clear()
            dirty = false
            syncTimeline()
            emit(CanvasInvalidationEvent.Full)
        }

        private suspend fun toLayerData(
            projectId: Long,
            layer: Layer,
            physical: PhysicalRasterAdmission,
        ): LayerData {
            val data =
                LayerData(
                    id = layer.id,
                    name = layer.name,
                    isVisible = layer.isVisible,
                    opacity = layer.opacity,
                    isLocked = layer.isLocked,
                    blendMode = layer.blendMode,
                    strokes = layer.strokes.toMutableList(),
                    isAlphaLocked = layer.isAlphaLocked,
                    isClippingMask = layer.isClippingMask,
                    isReference = layer.isReference,
                    linkGroupId = layer.linkGroupId,
                    maskEnabled = layer.maskEnabled,
                    maskInverted = layer.maskInverted,
                    maskDensity = layer.maskDensity,
                    maskFeather = layer.maskFeather,
                    adjustmentType = layer.adjustmentType,
                    adjustmentParams = layer.adjustmentParameters.toMutableMap(),
                    filterType = layer.filterType,
                    filterAmount = layer.filterAmount,
                    isInternal = layer.isInternal,
                ).apply {
                    blendContract = layer.blendContract
                    materialChannel = layer.materialChannel
                    isGroup = layer.isGroup
                    parentGroupId = layer.parentGroupId
                    isFillReference = layer.isFillReference
                    drawingAssist = layer.drawingAssist
                    isPrivate = layer.isPrivate
                    effects = layer.effects?.takeUnless { it.isEmpty }
                }
            data.raster = loadRaster(projectId, layer.rasterFile)
            data.text = layer.textContent
            data.mask = loadRaster(projectId, layer.maskFile)
            data.physicalPlane = loadPhysicalPlane(projectId, layer.physicalPaintFile, physical)
            data.rasterFile = layer.rasterFile
            data.maskFile = layer.maskFile
            data.physicalPaintFile = layer.physicalPaintFile
            return data
        }

        private suspend fun loadPhysicalPlane(
            projectId: Long,
            path: String?,
            physical: PhysicalRasterAdmission,
        ): PhysicalPaintPlane? {
            val bytes = storage.readRaster(projectId, path) ?: return null
            return withContext(Dispatchers.Default) {
                physical.decode(bytes)
            }
        }

        private suspend fun loadRaster(
            projectId: Long,
            path: String?,
        ): PixelBuffer? {
            val bytes = storage.readRaster(projectId, path) ?: return null
            return withContext(Dispatchers.Default) {
                requireNotNull(BitmapPixelBridge.fromEncodedBytes(bytes)) { "Could not decode layer pixels at $path" }
            }
        }

        private data class SaveSnapshot(
            val projectId: Long,
            val revision: Long,
            val scene: Snapshot,
            val render: RenderSettings,
            val nextLayerId: Long,
            val trackedMs: Long,
            val tileMode: SeamlessTileMode,
            val savedAt: Long = System.currentTimeMillis(),
        )

        private suspend fun captureSave(projectId: Long): SaveSnapshot =
            withState {
                check(projectId == currentProjectId && frameList.isNotEmpty()) { "The requested artwork is no longer open" }
                check(!isRecoveryPlaceholder) { "The saved artwork could not be opened. Retry opening it before saving." }
                // Never publish a primary or recovery manifest beyond this device's reopen budget.
                rasterBudget.requireFits(canvasWidth, canvasHeight, rasterPlanes(allLayers()))
                SaveSnapshot(projectId, editRevision, currentSnapshot(), renderSettings(), nextLayerId, trackedMs.get(), seamlessTileMode)
            }

        /** Writes all frames, including masks and physical paint planes, then builds metadata from the paths actually written. */
        private suspend fun persistRasters(snapshot: SaveSnapshot): CanvasDocument {
            val savedFrames =
                snapshot.scene.frames.map { frame ->
                    val layers =
                        frame.layers.mapIndexed { index, layer ->
                            val rasterFile =
                                layer.raster?.let { buffer ->
                                    val bytes = withContext(Dispatchers.Default) { BitmapPixelBridge.toPngBytes(buffer) }
                                    storage.writeRaster(snapshot.projectId, layer.id, RASTER_VERSION, bytes)
                                }
                            val maskFile =
                                layer.mask?.let { buffer ->
                                    val bytes = withContext(Dispatchers.Default) { BitmapPixelBridge.toPngBytes(buffer) }
                                    storage.writeAuxiliaryImage(snapshot.projectId, layer.id, MASK_PREFIX, RASTER_VERSION, bytes)
                                }
                            val physicalPaintFile =
                                layer.physicalPlane?.takeIf { !it.isEmpty() }?.let { plane ->
                                    val bytes = withContext(Dispatchers.Default) { plane.encodeBinary() }
                                    storage.writeAuxiliaryBinary(
                                        snapshot.projectId,
                                        layer.id,
                                        PHYSICAL_PREFIX,
                                        RASTER_VERSION,
                                        "phys",
                                        bytes,
                                    )
                                }
                            layer.toDomain(index).copy(
                                rasterFile = rasterFile,
                                maskFile = maskFile,
                                physicalPaintFile = physicalPaintFile,
                            )
                        }
                    AnimationFrame(frame.id, frame.name, layers, frame.durationMs, frame.isKeyframe)
                }
            return withContext(Dispatchers.Default) { savedDocument(snapshot, savedFrames) }
        }

        override suspend fun saveCanvas(projectId: Long): String? = saveCanvasSnapshot(projectId)?.thumbnailPath

        override suspend fun saveCanvasSnapshot(
            projectId: Long,
            onSaved: suspend (SavedCanvas) -> Unit,
        ): SavedCanvas =
            saveMutex.withLock {
                check(projectId !in unresolvedRecoveryProjects) {
                    "Cannot save project $projectId: unresolved recovery exists"
                }
                val snapshot = captureSave(projectId)
                val document = persistRasters(snapshot)
                // The manifest is the commit point. A cancelled or failed pre-commit write leaves the
                // old manifest and all of its rasters intact. Never mark newer edits as saved.
                val commit = storage.commitDocument(projectId, document)
                storage.discardAutosave(projectId, through = commit.generation)
                unresolvedRecoveryProjects.remove(projectId)
                val composite =
                    withContext(Dispatchers.Default) {
                        renderFrozen(snapshot.scene.compositeLayers(document.activeFrameIndex), snapshot.render)
                    }
                // Tagged with the document's profile so viewers show Display P3 artwork correctly.
                val profile = snapshot.scene.colorProfile
                val flattened = withContext(Dispatchers.Default) { BitmapPixelBridge.toPngBytes(composite, profile = profile) }
                val thumbnail =
                    withContext(Dispatchers.Default) { BitmapPixelBridge.toPngBytes(scaleDown(composite, 512), profile = profile) }
                val path = storage.publishPreviews(commit, flattened, thumbnail)
                withState {
                    if (currentProjectId == projectId) {
                        val savedLayers = document.frames.flatMap { it.layers }.associateBy { it.id }
                        val frozenLayers =
                            snapshot.scene.frames
                                .flatMap { it.layers }
                                .associateBy { it.id }
                        allLayers().forEach { live ->
                            val saved = savedLayers[live.id]
                            val frozen = frozenLayers[live.id]
                            if (matchesFrozenPlanes(live, frozen)) {
                                live.rasterFile = saved?.rasterFile
                                live.maskFile = saved?.maskFile
                                live.physicalPaintFile = saved?.physicalPaintFile
                                dirtyRasters.remove(live.id)
                            }
                        }
                        if (editRevision == snapshot.revision) dirty = false
                    }
                }
                pruneCommittedRasters(projectId)
                val saved =
                    SavedCanvas(
                        projectId = snapshot.projectId,
                        revision = snapshot.revision,
                        thumbnailPath = path,
                        size = CanvasSize(document.width, document.height, document.dpi),
                        activeFrameIndex = document.activeFrameIndex,
                        layerCount = document.frames[document.activeFrameIndex].layers.size,
                        savedAt = document.savedAt,
                    )
                onSaved(saved)
                saved
            }

        override suspend fun autosave(projectId: Long) =
            saveMutex.withLock {
                if (projectId in unresolvedRecoveryProjects) {
                    Timber.w("Autosave skipped for project $projectId: unresolved recovery exists")
                    return@withLock
                }
                val snapshot = captureSave(projectId)
                storage.saveAutosave(projectId, persistRasters(snapshot))
                pruneCommittedRasters(projectId)
            }

        override suspend fun discardRecovery(projectId: Long) =
            saveMutex.withLock {
                storage.discardAutosave(projectId)
                unresolvedRecoveryProjects.remove(projectId)
                pruneCommittedRasters(projectId)
            }

        override suspend fun finishRecoveryCopy(
            projectId: Long,
            copyId: Long,
        ) = saveMutex.withLock {
            check(currentProjectId == projectId && projectId in unresolvedRecoveryProjects) { "Recovery is no longer pending" }
            storage.retireCopiedAutosave(projectId, copyId)
            unresolvedRecoveryProjects.remove(projectId)
            pruneCommittedRasters(projectId)
        }

        override suspend fun discardSessionAutosave(projectId: Long) =
            saveMutex.withLock {
                check(currentProjectId == projectId) { "The artwork is no longer open" }
                if (projectId in unresolvedRecoveryProjects) return@withLock
                storage.discardAutosave(projectId)
                pruneCommittedRasters(projectId)
            }

        private suspend fun pruneCommittedRasters(projectId: Long) {
            try {
                val activeRasters =
                    withState {
                        if (currentProjectId == projectId) {
                            allLayers().flatMap { listOfNotNull(it.rasterFile, it.maskFile, it.physicalPaintFile) }.toSet()
                        } else {
                            emptySet()
                        }
                    }
                // ProjectStorage independently retains BOTH manifests, active pins, and active rasters.
                storage.pruneRasters(projectId, activeRasters)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                Timber.w(error, "Raster cleanup deferred for project $projectId")
            } catch (error: IllegalArgumentException) {
                Timber.w(error, "Raster cleanup deferred: invalid metadata for project $projectId")
            } catch (error: IllegalStateException) {
                Timber.w(error, "Raster cleanup deferred: project $projectId is not accessible")
            }
        }

        override fun hasUnsavedChanges(): Boolean = dirty

        override val undoDepth: Int get() = undoStack.size

        override var historyMark: Long = 0L
            private set

        override var historyPosition: Long = 0L
            private set

        override val redoDepth: Int get() = redoStack.size

        override fun projectId(): Long = currentProjectId

        // -----------------------------------------------------------------------------------------
        // Strokes
        // -----------------------------------------------------------------------------------------

        override fun beginStroke(
            x: Float,
            y: Float,
            pressure: Float,
            brushParams: BrushParams,
            layerId: Long,
            isEraser: Boolean,
            destination: StrokeDestination,
            timestamp: Long,
        ): Long {
            editRejectionReason = null
            val layer = layerById(layerId)
            if (layer == null || !canReceiveStroke(layer, destination) || !validSample(x, y, pressure)) {
                Timber.w("Stroke rejected on unavailable or non-editable layer $layerId")
                return 0L
            }
            if (!destination.isMask && !canRasterize(listOf(layer))) {
                editRejectionReason = CanvasRasterBudget.EDIT_LIMIT_MESSAGE
                return 0L
            }
            val strokeId = nextStrokeId++
            val paintColor = if (layer.materialChannel.isScalar) MaterialChannel.gray(materialPaintValue) else documentColor(strokeColor)
            activeStrokes[strokeId] =
                mutableListOf(
                    StrokePoint(
                        x = x,
                        y = y,
                        pressure = pressure,
                        timestamp = timestamp,
                        color = destination.color(paintColor, layer.maskInverted),
                    ),
                )
            strokeBrushParams[strokeId] =
                if (destination.isMask || layer.materialChannel.isScalar) {
                    maskBrush(brushParams)
                } else {
                    brushParams
                }
            strokeLayerIds[strokeId] = layerId
            strokeErasers[strokeId] = isEraser && !destination.isMask
            strokeSecondaries[strokeId] =
                if (layer.materialChannel.isScalar) MaterialChannel.gray(materialPaintValue) else secondaryStrokeColor
            strokeDestinations[strokeId] = destination
            cacheableStrokes[strokeId] = activeStrokes.getValue(strokeId).first()
            if (!destination.isMask) prepareStrokeCopy(strokeId, layer)
            return strokeId
        }

        /** Mask strokes paint neutral coverage; neither brush in a pair picks up or tints mask pixels. */
        private fun maskBrush(params: BrushParams): BrushParams =
            params.copy(
                hueJitter = 0f,
                saturationJitter = 0f,
                brightnessJitter = 0f,
                colorPressure = false,
                colorDynamics = ColorDynamics(),
                velocityToHue = 0f,
                wetMix = 0f,
                dilution = 0f,
                pull = 0f,
                wetDilution = 0f,
                wetCharge = 1f,
                bleed = 0f,
                secondaryPressure = 0f,
                secondaryJitter = 0f,
                dual = params.dual?.let { it.copy(params = maskBrush(it.params)) },
            )

        override fun continueStroke(
            strokeId: Long,
            x: Float,
            y: Float,
            pressure: Float,
            tiltX: Float,
            tiltY: Float,
            timestamp: Long,
        ) {
            if (!validSample(x, y, pressure) || !tiltX.isFinite() || !tiltY.isFinite()) return
            val points = activeStrokes[strokeId] ?: return
            points.add(
                StrokePoint(
                    x = x,
                    y = y,
                    pressure = pressure,
                    tiltX = tiltX,
                    tiltY = tiltY,
                    timestamp = timestamp,
                    color = points.first().color,
                ),
            )
        }

        override fun endStroke(strokeId: Long) {
            cacheableStrokes.remove(strokeId)
            val prepared = strokeCopies.remove(strokeId)
            try {
                editRejectionReason = null
                commitStroke(strokeId, prepared)
            } catch (_: PhysicalPaintPlane.TileLimitException) {
                // Only the provisional colour and physical copies have been painted.
                editRejectionReason = CanvasRasterBudget.EDIT_LIMIT_MESSAGE
                emitAsync(CanvasInvalidationEvent.Full)
            } finally {
                // A copy the commit used has already finished, so cancelling it changes nothing.
                prepared?.job?.cancel()
                synchronized(liveLock) { liveStrokes.remove(strokeId) }
            }
        }

        private fun commitStroke(
            strokeId: Long,
            prepared: StrokeCopy?,
        ) {
            val points = activeStrokes.remove(strokeId) ?: return
            val brushParams = strokeBrushParams.remove(strokeId) ?: return
            val layerId = strokeLayerIds.remove(strokeId) ?: return
            val isEraser = strokeErasers.remove(strokeId) ?: false
            val secondary = strokeSecondaries.remove(strokeId)
            val destination = strokeDestinations.remove(strokeId) ?: StrokeDestination.LAYER

            val layer =
                layerById(layerId) ?: run {
                    Timber.w("Dropping stroke for unknown layer $layerId")
                    return
                }
            if (!canReceiveStroke(layer, destination)) {
                Timber.w("Dropping stroke on non-paintable layer ${layer.name}")
                return
            }

            val stroke =
                Stroke(
                    id = strokeId,
                    points = points.toList(),
                    brushParams = brushParams,
                    layerId = layerId,
                    color = points.firstOrNull()?.color ?: strokeColor,
                    isEraser = isEraser,
                    secondaryColor = secondary,
                )
            if (!destination.isMask && !canRasterize(listOf(layer))) {
                editRejectionReason = CanvasRasterBudget.EDIT_LIMIT_MESSAGE
                return
            }
            // Preview and commit share this exact raw-pixel operation. Compute first so a failed
            // allocation or render cannot add an undo entry or modify the committed document.
            val incoming = expandIncomingStrokes(stroke, layer)
            val reach = incoming.map { PreviewCache.boundsOf(it, 0) }.reduce { a, b -> PreviewCache.union(a, b) }
            val area =
                IntBounds(max(0, reach.left), max(0, reach.top), min(canvasWidth - 1, reach.right), min(canvasHeight - 1, reach.bottom))
            val isPhysicalStroke = !destination.isMask && !isEraser && brushParams.physicalMode != PhysicalPaintMode.NONE
            val targetPhysicalPlane = if (isPhysicalStroke) physicalEditTarget(layer) else null
            // A live stroke already holds its dabs: the commit lays them down instead of redrawing.
            val lives = synchronized(liveLock) { liveStrokes.remove(strokeId) }
            val live =
                lives?.takeIf {
                    !isPhysicalStroke &&
                        seamlessTileMode == SeamlessTileMode.NONE &&
                        destination == StrokeDestination.LAYER &&
                        it.size == incoming.size &&
                        layer.strokes.isEmpty()
                }
            // The copy made while the stroke was drawn, when it is ready and still the layer's raster.
            val owned = if (destination.isMask) null else readyCopy(prepared, layer)
            val base = renderCommittedStroke(layer, destination, incoming, area, live, owned, targetPhysicalPlane)
            val damageBefore = previewDamage
            pushUndo()
            if (destination.isMask) {
                layer.mask = base
                layer.maskFile = null
                layer.maskOwned = true
            } else {
                layer.raster = base
                layer.strokes.clear()
                layer.rasterFile = null
                if (targetPhysicalPlane != null) {
                    layer.physicalPlane = targetPhysicalPlane
                    layer.physicalPaintFile = null
                    layer.physicalPlaneOwned = true
                } else if (isEraser) {
                    reconcilePhysicalPlane(layer)
                }
            }
            dirtyRasters += layer.id
            dirty = true
            // The commit only changed this layer, inside the stroke's reach.
            previewDamage = damageBefore?.plus(area, layer.id)
            emitAsync(CanvasInvalidationEvent.Full)
        }

        private fun expandIncomingStrokes(
            stroke: Stroke,
            layer: LayerData,
        ): List<Stroke> {
            val mirrored = SymmetryEngine.mirrorStroke(stroke, canvasWidth, canvasHeight, symmetryFor(layer, symmetrySettings))
            return if (seamlessTileMode == SeamlessTileMode.NONE) {
                mirrored
            } else {
                mirrored.flatMap { SeamlessTiling.wrappedStrokes(it, canvasWidth, canvasHeight, seamlessTileMode) }
            }
        }

        private fun renderCommittedStroke(
            layer: LayerData,
            destination: StrokeDestination,
            incoming: List<Stroke>,
            area: IntBounds,
            live: List<StrokeRasterizer.LiveStroke>?,
            owned: PixelBuffer?,
            targetPhysicalPlane: PhysicalPaintPlane?,
        ): PixelBuffer =
            when {
                live != null -> commitLive(layer, incoming, live, owned)
                targetPhysicalPlane != null ->
                    LayerStrokeRenderer.renderWithPhysical(
                        owned ?: layer.raster,
                        layer.strokes.toList(),
                        incoming,
                        canvasWidth,
                        canvasHeight,
                        layer.isAlphaLocked,
                        activeSelection,
                        physicalPlane = targetPhysicalPlane,
                        ownedBase = owned != null,
                    )
                else ->
                    LayerStrokeRenderer.render(
                        if (destination.isMask) layer.mask else owned ?: layer.raster,
                        if (destination.isMask) emptyList() else layer.strokes.toList(),
                        incoming,
                        canvasWidth,
                        canvasHeight,
                        !destination.isMask && layer.isAlphaLocked,
                        activeSelection,
                        region = area,
                        ownedBase = owned != null,
                    )
            }

        /**
         * Starts copying [layer]'s raster now, while the stroke is still being drawn, so the commit can take the
         * copy instead of making one on the UI thread. Painting leaves the layer's raster alone until the commit
         * (live strokes are drawn into their own buffers, and raster edits clone first), so the copy matches the
         * raster unless a later edit replaces it, which [readyCopy] checks.
         */
        private fun prepareStrokeCopy(
            strokeId: Long,
            layer: LayerData,
        ) {
            val raster = layer.raster ?: return
            if (raster.pixels.size.toLong() * BYTES_PER_PIXEL > Runtime.getRuntime().maxMemory() / LIVE_HEAP_SHARE) return
            val prepared = StrokeCopy(raster)
            // A failed copy (out of memory, say) must not reach the thread's uncaught handler. The commit then copies as before.
            prepared.job = coroutineScope.launch { prepared.ready = runCatching { raster.copy() }.getOrNull() }
            strokeCopies[strokeId] = prepared
        }

        /** The copy [prepared] made of [layer]'s raster, once it is ready and the raster is still the same buffer; else null. */
        private fun readyCopy(
            prepared: StrokeCopy?,
            layer: LayerData,
        ): PixelBuffer? {
            if (prepared == null || prepared.source !== layer.raster) return null
            return prepared.ready
        }

        private fun cancelStrokeCopies() {
            strokeCopies.values.forEach { it.job?.cancel() }
            strokeCopies.clear()
        }

        /** [layer]'s pixels with the live [strokes] laid down, as a full redraw would paint them. */
        private fun commitLive(
            layer: LayerData,
            strokes: List<Stroke>,
            lives: List<StrokeRasterizer.LiveStroke>,
            owned: PixelBuffer?,
        ): PixelBuffer {
            val result = owned ?: layer.raster?.copy() ?: PixelBuffer(canvasWidth, canvasHeight)
            val rasterizer = StrokeRasterizer()
            try {
                synchronized(liveLock) {
                    strokes.zip(lives).forEach { (stroke, live) ->
                        rasterizer.drawLive(result, live, stroke, layer.raster, layer.isAlphaLocked, activeSelection)
                    }
                }
            } finally {
                rasterizer.release()
            }
            return result
        }

        private fun validSample(
            x: Float,
            y: Float,
            pressure: Float,
        ): Boolean = x.isFinite() && y.isFinite() && pressure.isFinite()

        private fun canReceiveStroke(
            layer: LayerData,
            destination: StrokeDestination,
        ): Boolean =
            if (destination.isMask) {
                layer.isVisible && !layer.isLocked && !layer.isReference && layer.mask != null && layer.maskEnabled
            } else {
                layer.canPaint()
            }

        override fun cancelStroke(strokeId: Long) {
            cacheableStrokes.remove(strokeId)
            synchronized(liveLock) { liveStrokes.remove(strokeId) }
            strokeCopies.remove(strokeId)?.job?.cancel()
            activeStrokes.remove(strokeId)
            strokeBrushParams.remove(strokeId)
            strokeLayerIds.remove(strokeId)
            strokeErasers.remove(strokeId)
            strokeSecondaries.remove(strokeId)
            strokeDestinations.remove(strokeId)
            emitAsync(CanvasInvalidationEvent.Full)
        }

        override fun sealStrokeSegment(strokeId: Long) {
            if (strokeId !in activeStrokes) return
            cacheableStrokes.remove(strokeId)
            strokeCopies.remove(strokeId)?.job?.cancel()
            synchronized(liveLock) { liveStrokes.remove(strokeId) }
            // The uncached renderer completes this segment's endpoint. Redraw even if its points
            // did not change since the last live preview, without committing any pixels or history.
            previewDamage = null
            emitAsync(CanvasInvalidationEvent.Full)
        }

        override fun setSymmetry(settings: SymmetryEngine.Settings) {
            symmetrySettings = SymmetryEngine.sanitize(settings)
        }

        override fun requestPreviewRefresh() {
            emitAsync(CanvasInvalidationEvent.Full)
        }

        override fun activeStroke(strokeId: Long): Stroke? {
            val points = activeStrokes[strokeId] ?: return null
            val params = strokeBrushParams[strokeId] ?: return null
            val layerId = strokeLayerIds[strokeId] ?: return null
            return Stroke(
                id = strokeId,
                points = points.toList(),
                brushParams = params,
                layerId = layerId,
                color = points.firstOrNull()?.color ?: strokeColor,
                isEraser = strokeErasers[strokeId] ?: false,
                secondaryColor = strokeSecondaries[strokeId],
            )
        }

        override suspend fun replaceLayerStrokes(
            layerId: Long,
            strokes: List<Stroke>,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (!layer.canPaint()) return@withState false
                val owned = strokes.map { it.copy(layerId = layerId, points = it.points.toList()) }
                pushUndo()
                layer.strokes.clear()
                layer.strokes.addAll(owned)
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        // -----------------------------------------------------------------------------------------
        // Pixel editing
        // -----------------------------------------------------------------------------------------

        override suspend fun layerPixels(layerId: Long): PixelBuffer? =
            withState { layerById(layerId)?.let { rawLayerPixels(it, canvasWidth, canvasHeight)?.copy() } }

        override suspend fun physicalPaintSource(layerId: Long): PhysicalPaintSnapshot =
            withState { layerById(layerId)?.let(::retainPhysicalSource) ?: PhysicalPaintSnapshot.EMPTY }

        private fun retainPhysicalSource(layer: LayerData): PhysicalPaintSnapshot {
            layer.physicalPlaneOwned = false
            return PhysicalPaintSnapshot(layer.physicalPlane, rasterBudget.heapBytes / 3)
        }

        override suspend fun layerAt(
            x: Int,
            y: Int,
        ): Long? =
            withState {
                if (x !in 0 until canvasWidth || y !in 0 until canvasHeight) return@withState null
                val layers = currentLayers()
                val byId = layers.associateBy { it.id }

                fun shown(layer: LayerData): Boolean =
                    generateSequence(layer) { it.parentGroupId?.let(byId::get) }.take(layers.size + 1).all { it.isVisible }
                layers
                    .asReversed()
                    .firstOrNull { layer ->
                        !layer.isGroup &&
                            !layer.isInternal &&
                            layer.adjustmentType == null &&
                            layer.filterType == null &&
                            shown(layer) &&
                            rawLayerPixels(layer, canvasWidth, canvasHeight)?.let { (it.getSafe(x, y) ushr 24) != 0 } == true
                    }?.id
            }

        override suspend fun beginRasterEdit(layerId: Long): CanvasRepository.RasterEditSession? =
            withState {
                editRejectionReason = null
                val layer = layerById(layerId) ?: return@withState null
                if (!layer.canPaint() || pendingEdits.values.any { it.layer.id == layerId }) return@withState null
                if (!canRasterize(listOf(layer))) {
                    editRejectionReason = CanvasRasterBudget.EDIT_LIMIT_MESSAGE
                    return@withState null
                }
                val buffer = rawLayerPixels(layer, canvasWidth, canvasHeight)?.copy() ?: PixelBuffer(canvasWidth, canvasHeight)
                val session =
                    CanvasRepository.RasterEditSession(
                        layerId,
                        buffer,
                        ++rasterEditToken,
                        editRevision,
                        layer.isAlphaLocked,
                        retainPhysicalSource(layer),
                    )
                pendingEdits[session.snapshotToken] = PendingEdit(currentProjectId, layer, layer.raster, layer.strokes.toList(), session)
                session
            }

        override suspend fun commitRasterEdit(
            session: CanvasRepository.RasterEditSession,
            description: String,
        ): Boolean = commitRasterEdits(listOf(session), description)

        override suspend fun commitRasterEdits(
            sessions: List<CanvasRepository.RasterEditSession>,
            description: String,
        ): Boolean =
            withState {
                // Every session is consumed; one stale session discards the whole group.
                val unchanged = sessions.size <= 1 || sessions.all { it.contentRevision == editRevision }
                val layers = sessions.map { takeCommittable(it) }
                if (!unchanged || sessions.isEmpty() || layers.any { it == null }) return@withState false
                if (!canRasterize(layers.filterNotNull())) return@withState false
                val physicalDelta =
                    sessions.zip(layers.filterNotNull()).sumOf { (session, layer) ->
                        val changed = session.transformedPhysical ?: return@sumOf 0
                        physicalPlaneEquivalents(changed.plane) - physicalPlaneEquivalents(layer)
                    }
                val prospective = retainedRasterPlanes() + newRasterPlanes(layers.filterNotNull()) + physicalDelta
                if (!rasterBudget.allows(canvasWidth, canvasHeight, prospective)) return@withState false
                // A session is provisional until here: cancellation cannot remove someone else's undo
                // entry, and autosave/export can never publish half a drag or a failed tool operation.
                pushUndo()
                sessions.zip(layers.filterNotNull()).forEach { (session, layer) ->
                    layer.raster = session.buffer.copy()
                    layer.strokes.clear()
                    layer.rasterFile = null
                    session.transformedPhysical?.let {
                        layer.physicalPlane = it.plane
                        layer.physicalPaintFile = null
                        // The transform retains this immutable source for Reset and later placement.
                        layer.physicalPlaneOwned = false
                    }
                    reconcilePhysicalPlane(layer)
                    dirtyRasters += layer.id
                }
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                Timber.d("Committed pixel edit ($description) on ${sessions.size} layer(s)")
                true
            }

        /** Removes [session]'s pending edit and returns its layer when the edit may still be committed. */
        private fun takeCommittable(session: CanvasRepository.RasterEditSession): LayerData? {
            val pending = pendingEdits.remove(session.snapshotToken) ?: return null
            damageTrackedSessions -= session.snapshotToken
            previewDamage = null
            val layer = layerById(session.layerId) ?: return null
            val valid =
                pending.session === session &&
                    pending.projectId == currentProjectId &&
                    layer === pending.layer &&
                    layer.raster === pending.original &&
                    layer.canPaint() &&
                    layer.strokes == pending.originalStrokes &&
                    (session.transformedPhysical == null || layer.physicalPlane === session.physicalSource.plane) &&
                    layer.isAlphaLocked == session.alphaLocked &&
                    session.buffer.width == canvasWidth &&
                    session.buffer.height == canvasHeight
            return layer.takeIf { valid }
        }

        override suspend fun cancelRasterEdit(session: CanvasRepository.RasterEditSession) =
            withState {
                if (pendingEdits[session.snapshotToken]?.session === session) pendingEdits.remove(session.snapshotToken)
                damageTrackedSessions -= session.snapshotToken
                // Everything the session showed must be redrawn from the layer again.
                previewDamage = null
                emit(CanvasInvalidationEvent.Full)
            }

        override suspend fun applyRasterEdit(
            layerId: Long,
            description: String,
            edit: (PixelBuffer) -> Unit,
        ): Boolean {
            val session = beginRasterEdit(layerId) ?: return false
            return try {
                withContext(Dispatchers.Default) { edit(session.buffer) }
                commitRasterEdit(session, description)
            } finally {
                withContext(NonCancellable) { cancelRasterEdit(session) }
            }
        }

        override suspend fun pasteLayer(
            pixels: PixelBuffer,
            materialChannel: MaterialChannel,
            isPrivate: Boolean,
        ): Long =
            withState {
                requireClipboardReady(paste = true)
                val layers = currentLayers()
                val active = activeLayerId()
                val revision = editRevision
                val width = canvasWidth
                val height = canvasHeight
                val prepared =
                    withContext(clipboardDispatcher) {
                        PixelBuffer(width, height).apply { drawInto(pixels, 0, 0) }
                    }
                coroutineContext.ensureActive()
                requireClipboardTarget(layers, active, revision, paste = true)
                insertPastedLayer(prepared, materialChannel = materialChannel, isPrivate = isPrivate)
            }

        override suspend fun copySelectionToLayer(cut: Boolean): PixelBuffer = prepareClipboardSelection(cut, paste = true)

        override suspend fun cutSelection(): PixelBuffer = prepareClipboardSelection(cut = true, paste = false)

        private suspend fun prepareClipboardSelection(
            cut: Boolean,
            paste: Boolean,
        ): PixelBuffer =
            withState {
                val selected = activeSelection
                require(selected == null || selected.isActive()) { "Nothing is selected" }
                requireClipboardReady(paste)
                val layer = checkNotNull(activeLayerData()) { "This layer has no pixels to copy" }
                check(!cut || layer.canPaint()) { "This layer cannot be cut" }
                requireRasterCapacity((if (paste) 1 else 0) + if (cut) newRasterPlanes(listOf(layer)) else 0)
                val layers = currentLayers()
                val revision = editRevision
                val width = canvasWidth
                val height = canvasHeight
                val frozen = layer.snapshotCopy()
                val selection = selected?.copy()
                val prepared =
                    withContext(clipboardDispatcher) {
                        val source = checkNotNull(rawLayerPixels(frozen, width, height)) { "This layer has no pixels to copy" }
                        val copied = SelectionClipboard.extract(source, selection)
                        val remainder = if (cut) source.copy().also { SelectionClipboard.erase(it, selection) } else null
                        val pasted = if (paste) PixelBuffer(width, height).apply { drawInto(copied, 0, 0) } else null
                        Triple(copied, remainder, pasted)
                    }
                coroutineContext.ensureActive()
                requireClipboardTarget(layers, layer.id, revision, paste)
                check(activeSelection === selected) { "The selection changed; copy it again" }
                if (paste) {
                    insertPastedLayer(
                        checkNotNull(prepared.third),
                        layer.takeIf { cut },
                        prepared.second,
                        isPrivate = layer.isPrivate,
                    )
                } else {
                    pushUndo()
                    replaceClipboardSource(layer, checkNotNull(prepared.second))
                    dirty = true
                    emit(CanvasInvalidationEvent.Full)
                }
                prepared.first
            }

        private fun requireClipboardReady(paste: Boolean) {
            if (paste) require(hasLayerCapacity(1)) { "Maximum project layer count reached" }
            check(activeStrokes.isEmpty() && pendingEdits.isEmpty() && pendingSelection == null) {
                "Finish the current edit before using the clipboard"
            }
            requireCanvasMemory(canvasWidth, canvasHeight)
            if (paste) requireRasterCapacity(1)
        }

        private fun requireClipboardTarget(
            layers: MutableList<LayerData>,
            active: Long,
            revision: Long,
            paste: Boolean,
        ) {
            check(currentLayers() === layers && activeLayerId() == active && editRevision == revision) {
                "The artwork changed; try the command again"
            }
            requireClipboardReady(paste)
        }

        /** All buffers are prepared before this non-suspending commit changes pixels or history. */
        private fun insertPastedLayer(
            pixels: PixelBuffer,
            source: LayerData? = null,
            remainder: PixelBuffer? = null,
            materialChannel: MaterialChannel = activeLayerData()?.materialChannel ?: MaterialChannel.COLOR,
            isPrivate: Boolean = source?.isPrivate ?: false,
        ): Long {
            requireRasterCapacity(1 + newRasterPlanes(listOfNotNull(source)))
            val layers = currentLayers()
            val pasted =
                LayerData(id = nextLayerId, name = "Pasted").also {
                    it.raster = pixels
                    it.materialChannel = materialChannel
                    it.isPrivate = isPrivate
                }
            val insertAt = (layers.indexOfFirst { it.id == activeLayerId() } + 1).coerceIn(0, layers.size)
            pushUndo()
            if (source != null) {
                replaceClipboardSource(source, checkNotNull(remainder))
            }
            nextLayerId++
            layers.add(insertAt, pasted)
            setActiveLayerId(pasted.id)
            dirtyRasters += pasted.id
            dirty = true
            emit(CanvasInvalidationEvent.LayersChanged)
            return pasted.id
        }

        private fun replaceClipboardSource(
            source: LayerData,
            pixels: PixelBuffer,
        ) {
            source.raster = pixels
            source.strokes.clear()
            source.rasterFile = null
            reconcilePhysicalPlane(source)
            dirtyRasters += source.id
        }

        /**
         * Physical paint (wetness, relief, pigment) must not outlive the colour it belongs to. After any
         * edit that can remove paint (erase, cut, clear), drop the state beneath transparent pixels.
         * Call after [pushUndo]: the plane is shared with that snapshot, so the pruned result is a copy.
         */
        private fun reconcilePhysicalPlane(layer: LayerData) {
            val plane = layer.physicalPlane ?: return
            val raster = layer.raster
            if (raster == null) {
                layer.physicalPlane = null
            } else {
                if (!plane.hasStateBeneathTransparent(raster)) return
                val pruned = plane.copy().also { it.pruneTransparent(raster) }
                layer.physicalPlane = pruned.takeIf { !it.isEmpty() }
            }
            layer.physicalPaintFile = null
            layer.physicalPlaneOwned = true
        }

        override suspend fun setLayerPixels(
            layerId: Long,
            buffer: PixelBuffer,
            description: String,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (!layer.canPaint() || buffer.width != canvasWidth || buffer.height != canvasHeight) return@withState false
                requireRasterTargets(listOf(layer))
                pushUndo()
                layer.raster = buffer.copy()
                layer.strokes.clear()
                layer.rasterFile = null
                reconcilePhysicalPlane(layer)
                dirtyRasters += layer.id
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                Timber.d("Set pixels for layer ${layer.name} ($description)")
                true
            }

        private class TransformResult(
            val pixels: PixelBuffer,
            val mask: PixelBuffer?,
            val physicalPlane: PhysicalPaintPlane?,
            val unchanged: Boolean,
        )

        override suspend fun transformLayer(
            layerId: Long,
            parameters: LayerTransform.Parameters,
            expectedRevision: Long,
        ): Boolean =
            withState {
                val layer = activeLayerData() ?: return@withState false
                if (layer.id != layerId) return@withState false
                val domains = getAllLayers()
                val members = LayerLinks.expand(domains, setOf(layerId)) ?: return@withState false
                if (!LayerLinks.editable(domains, members)) return@withState false
                if (editRevision != expectedRevision || activeSelection != null) return@withState false
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                if (parameters.isIdentity) return@withState true
                requireCanvasMemory(canvasWidth, canvasHeight)
                val project = currentProjectId
                val frame = activeFrame
                val width = canvasWidth
                val height = canvasHeight
                val targets = members.map { checkNotNull(layerById(it.id)) }
                requireRasterTargets(targets)
                val physical = physicalReplacementBudget(targets)
                markRastersShared()
                val frozen = targets.map { it.snapshotCopy() }
                // Prepare every layer and mask before changing live artwork or history.
                val results =
                    withContext(Dispatchers.Default) {
                        frozen.map { sourceLayer ->
                            val source = rawLayerPixels(sourceLayer, width, height) ?: PixelBuffer(width, height)
                            val pixels = LayerTransform.apply(source, parameters, checkActive = { ensureActive() })
                            val sourceMask = sourceLayer.mask
                            val mask = sourceMask?.let { LayerTransform.apply(it, parameters, checkActive = { ensureActive() }) }
                            // Wetness, relief and pigment move with the paint they belong to, through the identical mapping.
                            val sourcePlane = sourceLayer.physicalPlane?.takeIf { !it.isEmpty() }
                            val plane =
                                sourcePlane?.let {
                                    val moved =
                                        LayerTransform.apply(it.toPackedPixels(), parameters, checkActive = { ensureActive() })
                                    physical.unpack(moved).takeIf { next -> !next.isEmpty() }
                                }
                            val samePixels = sourceLayer.strokes.isEmpty() && source.pixels.contentEquals(pixels.pixels)
                            val sameMask = if (sourceMask == null) mask == null else sourceMask.pixels.contentEquals(mask?.pixels)
                            val samePlane = sourcePlane == null || sourcePlane.contentEquals(plane)
                            TransformResult(pixels, mask, plane, samePixels && sameMask && samePlane)
                        }
                    }
                coroutineContext.ensureActive()
                if (currentProjectId != project || activeFrame != frame || activeLayerData() !== layer) return@withState false
                if (editRevision != expectedRevision || activeSelection != null) return@withState false
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                if (results.all { it.unchanged }) return@withState true
                pushUndo()
                targets.zip(results).forEach { (target, result) ->
                    target.raster = result.pixels
                    target.strokes.clear()
                    target.rasterFile = null
                    target.mask = result.mask
                    target.maskFile = null
                    target.maskOwned = true
                    if (target.physicalPlane != null) {
                        target.physicalPlane = result.physicalPlane
                        target.physicalPaintFile = null
                        target.physicalPlaneOwned = true
                    }
                    dirtyRasters += target.id
                }
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override fun setStrokeColor(color: Int) {
            strokeColor = color
        }

        private var secondaryStrokeColor: Int = 0xFFFFFFFF.toInt()

        override fun setSecondaryColor(color: Int) {
            secondaryStrokeColor = color
        }

        override fun getStrokeColor(): Int = strokeColor

        // -----------------------------------------------------------------------------------------
        // Selection
        // -----------------------------------------------------------------------------------------

        override fun selection(): SelectionMask? = activeSelection?.copy()

        override fun setSelection(mask: SelectionMask?) {
            require(mask == null || (mask.width == canvasWidth && mask.height == canvasHeight)) {
                "Selection dimensions must match the canvas"
            }
            // Empty coverage means select nothing, not select everything. Only null deselects.
            // Own both sides of the boundary so an asynchronous tool cannot mutate a live mask.
            val owned = mask?.copy()
            layerParameterGesture = null
            pendingSelection = null
            activeSelection = owned
            emitAsync(CanvasInvalidationEvent.Full)
        }

        override fun clearSelection() = setSelection(null)

        override fun savedSelections(): List<SelectionMask> = savedSelectionSlots.map { it.copy() }

        override fun setSavedSelections(masks: List<SelectionMask>) {
            val usable = masks.filter { it.width == canvasWidth && it.height == canvasHeight }
            rasterBudget.requireSavedSelectionsFit(canvasWidth, canvasHeight, usable.size)
            if (usable.size == savedSelectionSlots.size &&
                usable.indices.all { usable[it].coverage.contentEquals(savedSelectionSlots[it].coverage) }
            ) {
                return
            }
            // Readable legacy documents may contain highly compressible slots above the new
            // worst-case storage allowance. Let users remove those slots without permitting a
            // smaller but unrelated, potentially incompressible replacement to bypass admission.
            val unmatched = savedSelectionSlots.toMutableList()
            val removalOnly =
                usable.size < savedSelectionSlots.size &&
                    usable.all { candidate ->
                        val index = unmatched.indexOfFirst { it.coverage.contentEquals(candidate.coverage) }
                        if (index < 0) {
                            false
                        } else {
                            unmatched.removeAt(index)
                            true
                        }
                    }
            if (!removalOnly) rasterBudget.requireSavedSelectionEncodingFits(canvasWidth, canvasHeight, usable.size)
            val owned = usable.map { it.copy() }
            pushUndo()
            savedSelectionSlots = owned
            dirty = true
            emitAsync(CanvasInvalidationEvent.Full)
        }

        override fun beginSelectionEdit(): CanvasRepository.SelectionEditSession {
            val session = CanvasRepository.SelectionEditSession(canvasWidth, canvasHeight, activeSelection?.copy())
            pendingSelection = PendingSelection(session, editRevision)
            return session
        }

        override fun commitSelectionEdit(
            session: CanvasRepository.SelectionEditSession,
            mask: SelectionMask,
        ): Boolean {
            val pending = pendingSelection ?: return false
            if (pending.session !== session) return false
            pendingSelection = null
            if (pending.revision != editRevision || mask.width != canvasWidth || mask.height != canvasHeight) return false
            setSelection(mask)
            return true
        }

        override fun cancelSelectionEdit(session: CanvasRepository.SelectionEditSession) {
            if (pendingSelection?.session === session) pendingSelection = null
        }

        // -----------------------------------------------------------------------------------------
        // Layers
        // -----------------------------------------------------------------------------------------

        override suspend fun addLayer(
            name: String?,
            index: Int?,
            opacity: Float,
            isPrivate: Boolean,
        ): Layer =
            withState {
                require(opacity.isFinite()) { "Layer opacity must be finite" }
                require(hasLayerCapacity(1)) { "Maximum project layer count reached" }
                pushUndo()
                val layerId = nextLayerId++
                val layers = currentLayers()
                val layer =
                    LayerData(
                        id = layerId,
                        name = name ?: "Layer ${layers.size}",
                        opacity = opacity.coerceIn(0f, 1f),
                    ).also {
                        it.isPrivate = isPrivate
                        it.materialChannel = activeLayerData()?.materialChannel ?: MaterialChannel.COLOR
                    }
                val activeIndex = layers.indexOfFirst { it.id == activeLayerId() }
                val insertAt = (index ?: (activeIndex + 1)).coerceIn(0, layers.size)
                layers.add(insertAt, layer)
                setActiveLayerId(layerId)
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                layer.toDomain(insertAt)
            }

        override suspend fun selectMaterialChannel(channel: MaterialChannel): Long? =
            withState {
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState null
                val layers = currentLayers()
                val existing =
                    activeLayerData()?.takeIf { it.materialChannel == channel && it.canPaint() }
                        ?: layers.lastOrNull { it.materialChannel == channel && it.canPaint() }
                if (existing != null) {
                    setActiveLayer(existing.id)
                    return@withState existing.id
                }
                if (!hasLayerCapacity(1)) return@withState null
                pushUndo()
                val layer = LayerData(nextLayerId++, "${channel.displayName} paint").also { it.materialChannel = channel }
                layers.add(layer)
                setActiveLayerId(layer.id)
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                layer.id
            }

        override fun setMaterialPaintValue(value: Float) {
            if (value.isFinite()) materialPaintValue = value.coerceIn(0f, 1f)
        }

        override suspend fun addTextLayer(
            text: TextLayerContent,
            pixels: PixelBuffer,
        ): Long? =
            withState {
                if (!hasLayerCapacity(1) || pixels.width != canvasWidth || pixels.height != canvasHeight) return@withState null
                requireRasterCapacity(1)
                pushUndo()
                val layerId = nextLayerId++
                val layers = currentLayers()
                val layer = LayerData(id = layerId, name = textLayerName(text))
                layer.raster = pixels.copy()
                layer.text = text
                val activeIndex = layers.indexOfFirst { it.id == activeLayerId() }
                layers.add((activeIndex + 1).coerceIn(0, layers.size), layer)
                setActiveLayerId(layerId)
                dirtyRasters += layerId
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                layerId
            }

        override suspend fun setTextLayer(
            layerId: Long,
            text: TextLayerContent,
            pixels: PixelBuffer,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                // A layer that a crop, rotation or resize has rasterised is no longer text, so a stale edit cannot re-attach text.
                if (layer.text == null) return@withState false
                if (!layer.canPaint() || pixels.width != canvasWidth || pixels.height != canvasHeight) return@withState false
                requireRasterTargets(listOf(layer))
                pushUndo()
                layer.raster = pixels.copy()
                layer.text = text
                layer.name = textLayerName(text)
                layer.strokes.clear()
                layer.rasterFile = null
                dirtyRasters += layer.id
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        private fun textLayerName(text: TextLayerContent): String =
            text.text
                .lineSequence()
                .firstOrNull()
                .orEmpty()
                .trim()
                .take(TEXT_LAYER_NAME)
                .ifEmpty { "Text" }

        override suspend fun removeLayer(layerId: Long): Boolean =
            withState {
                val layers = currentLayers()
                val position = layers.indexOfFirst { it.id == layerId }
                if (position == -1) return@withState false
                val removing = layers[position]
                // A group header is removed by ungrouping; the artwork must keep one paintable layer.
                if (!removing.isGroup && layers.count { !it.isGroup } <= 1) return@withState false

                pushUndo()
                layers.removeAt(position)
                if (removing.isGroup) layers.forEach { if (it.parentGroupId == layerId) it.parentGroupId = removing.parentGroupId }
                if (activeLayerId() == layerId) {
                    setActiveLayerId(layers[position.coerceAtMost(layers.lastIndex)].id)
                }
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun reorderLayer(
            layerId: Long,
            newIndex: Int,
        ): Boolean =
            withState {
                val layers = currentLayers()
                val from = layers.indexOfFirst { it.id == layerId }
                if (from == -1) return@withState false
                val to = newIndex.coerceIn(0, layers.lastIndex)
                if (from == to) return@withState true
                pushUndo()
                // A group moves with everything inside it; [newIndex] is where its header lands.
                val moving = layers[from]
                val block = if (moving.isGroup) subtreeIds(layers, layerId) else setOf(layerId)
                val moved = layers.filter { it.id in block }
                layers.removeAll(moved)
                val insertAt = (to - moved.size + 1).coerceIn(0, layers.size)
                layers.addAll(insertAt, moved)
                moving.parentGroupId = groupAtGap(layers.getOrNull(insertAt - 1), layers.getOrNull(insertAt + moved.size), layers)
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun duplicateLayer(layerId: Long): Long? =
            withState {
                val layers = currentLayers()
                val position = layers.indexOfFirst { it.id == layerId }
                if (position == -1) return@withState null
                // A group is duplicated with everything inside it.
                val members = if (layers[position].isGroup) subtreeIds(layers, layerId) else setOf(layerId)
                val block = layers.filter { it.id in members }
                if (!hasLayerCapacity(block.size)) return@withState null
                requireRasterCapacity(rasterPlanes(block))

                pushUndo()
                // Copy-on-write means the duplicate can share pixel buffers with the original until one of
                // them is edited, so duplicating a 4K layer is instant.
                val copies = duplicateBlock(block) { if (it.id == layerId) "${it.name} copy" else it.name }
                val newId = copies[block.indexOfFirst { it.id == layerId }].id
                // Layers sit bottom first; the copy goes just above the original block.
                val above = layers.indexOfLast { it.id in members } + 1
                layers.addAll(above, copies)
                setActiveLayerId(newId)
                markRastersShared()
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                newId
            }

        override suspend fun mergeLayers(
            sourceLayerId: Long,
            targetLayerId: Long,
        ): Boolean =
            withState {
                val layers = currentLayers()
                val source = layers.indexOfFirst { it.id == sourceLayerId }
                val target = layers.indexOfFirst { it.id == targetLayerId }
                // A non-adjacent merge changes intervening compositing order; never silently do so.
                if (source < 0 || target < 0 || kotlin.math.abs(source - target) != 1) return@withState false
                val selected = listOf(layers[source], layers[target])
                if (!selected.all(::mergeable)) return@withState false
                // A merge never moves a layer into or out of a group, so both must share one.
                val group = selected[0].parentGroupId
                if (selected[1].parentGroupId != group) return@withState false
                val lowerIndex = minOf(source, target)
                mergeStack(selected.map { it.id }.toSet(), targetLayerId, layers[target].name, lowerIndex, parentGroupId = group) != null
            }

        private fun mergeable(layer: LayerData): Boolean = layer.isVisible && !layer.isLocked && !layer.isReference && !layer.isGroup

        override suspend fun mergeLayerRange(layerIds: List<Long>): Boolean =
            withState {
                val layers = currentLayers()
                val indices = layerIds.map { id -> layers.indexOfFirst { it.id == id } }.distinct().sorted()
                // Only a run of neighbouring layers merges, so nothing between them changes order.
                if (indices.size < 2 || indices.first() < 0 || indices.last() - indices.first() != indices.size - 1) return@withState false
                val selected = indices.map { layers[it] }
                if (!selected.all(::mergeable)) return@withState false
                val group = selected.first().parentGroupId
                if (selected.any { it.parentGroupId != group }) return@withState false
                val bottom = selected.first()
                mergeStack(selected.map { it.id }.toSet(), bottom.id, bottom.name, indices.first(), parentGroupId = group) != null
            }

        override suspend fun mergeVisibleLayers(keepOriginals: Boolean): Long? =
            withState {
                val layers = currentLayers()
                val selected = layers.filter { it.isVisible && !it.isReference }
                if (selected.size < 2 || selected.any { it.isLocked }) return@withState null
                if (keepOriginals && !hasLayerCapacity(1)) return@withState null
                val merged = mergeStack(selected.map { it.id }.toSet(), nextLayerId, "Merged", layers.size, keepOriginals)
                if (merged != null) nextLayerId++
                merged
            }

        override suspend fun mergeLayerDown(layerId: Long): Boolean =
            withState {
                val layers = currentLayers()
                val index = layers.indexOfFirst { it.id == layerId }
                if (index <= 0) return@withState false
                mergeLayers(layerId, layers[index - 1].id)
            }

        override suspend fun flattenAllLayers(): Long? =
            withState {
                val layers = currentLayers()
                val selected = layers.filter { !it.isReference }
                if (selected.isEmpty() || selected.any { it.isLocked }) return@withState null
                val merged = mergeStack(selected.map { it.id }.toSet(), nextLayerId, "Flattened", layers.size)
                if (merged != null) nextLayerId++
                merged
            }

        /** Prepare off-thread, then atomically publish only if the captured document is still current. */
        private suspend fun mergeStack(
            selectedIds: Set<Long>,
            mergedId: Long,
            name: String,
            insertionIndex: Int,
            keepOriginals: Boolean = false,
            parentGroupId: Long? = null,
        ): Long? {
            if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return null
            val live = currentLayers()
            val removedPlanes = if (keepOriginals) 0 else rasterPlanes(live.filter { it.id in selectedIds })
            requireRasterCapacity(1 - removedPlanes)
            val revision = editRevision
            val project = currentProjectId
            val document = renderSettings()
            val frozen = live.map { it.snapshotCopy() }
            markRastersShared()
            val candidate =
                withContext(Dispatchers.Default) {
                    val selected = frozen.filter { it.id in selectedIds }
                    val channels = selected.filterNot { it.isGroup }.map { it.materialChannel }.distinct()
                    if (channels.size != 1) return@withContext null
                    val channel = channels.single()
                    val baked = LayerData(id = mergedId, name = name)
                    baked.materialChannel = channel
                    // The merged layer stays in the group its sources shared and stays private if any source was,
                    // so a private photo never reaches the time-lapse.
                    baked.parentGroupId = parentGroupId
                    baked.isPrivate = selected.any { it.isPrivate }
                    // Raster content excludes the canvas background. All per-layer effects are already
                    // baked; the replacement must have neutral opacity, blend mode, mask and strokes.
                    baked.raster = renderFrozen(selected, document, transparentBackground = true, materialChannel = channel)
                    val remaining = frozen.filter { keepOriginals || it.id !in selectedIds }.map { it.snapshotCopy() }.toMutableList()
                    if (keepOriginals) remaining.filter { it.id in selectedIds }.forEach { it.isVisible = false }
                    val position = frozen.take(insertionIndex).count { keepOriginals || it.id !in selectedIds }
                    remaining.add(position, baked)
                    // An isolated partial merge cannot always represent backdrop-dependent blend or
                    // clipping groups. Reject instead of changing the artwork or pretending success.
                    if (mergePreservesAppearance(frozen, remaining, document)) remaining else null
                } ?: return null
            if (currentProjectId != project || currentLayers() !== live || editRevision != revision) return null
            if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return null
            pushUndo()
            live.clear()
            live.addAll(candidate)
            setActiveLayerId(mergedId)
            dirtyRasters += mergedId
            dirty = true
            syncTimeline()
            emit(CanvasInvalidationEvent.LayersChanged)
            return mergedId
        }

        private fun mergePreservesAppearance(
            original: List<LayerData>,
            candidate: List<LayerData>,
            document: RenderSettings,
        ): Boolean =
            (original.map { it.materialChannel } + candidate.map { it.materialChannel }).distinct().all { channel ->
                listOf(true, false).all { transparent ->
                    val before = renderFrozen(original, document, transparentBackground = transparent, materialChannel = channel)
                    val after = renderFrozen(candidate, document, transparentBackground = transparent, materialChannel = channel)
                    before.pixels.indices.all { index -> sameVisiblePixel(before.pixels[index], after.pixels[index]) }
                }
            }

        private fun sameVisiblePixel(
            a: Int,
            b: Int,
        ): Boolean {
            // Source-over regrouping may differ by one 8-bit rounding unit. Ignore only RGB
            // under fully transparent pixels; alpha itself must always match within one unit.
            if (kotlin.math.abs((a ushr 24) - (b ushr 24)) > 1) return false
            if (a ushr 24 == 0 && b ushr 24 == 0) return true
            for (shift in 0..16 step 8) {
                if (kotlin.math.abs(((a ushr shift) and 255) - ((b ushr shift) and 255)) > 1) return false
            }
            return true
        }

        override suspend fun setLayerVisibility(
            layerId: Long,
            isVisible: Boolean?,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                val next = isVisible ?: !layer.isVisible
                if (layer.isVisible == next) return@withState true
                pushUndo()
                layer.isVisible = next
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        /** Visibility before the last "show only this layer", restored when it is toggled off. */
        private var soloRestore: Map<Long, Boolean>? = null

        override suspend fun toggleLayerSolo(layerId: Long): Boolean =
            withState {
                val layers = currentLayers().filterNot { it.isInternal }
                val target = layers.firstOrNull { it.id == layerId } ?: return@withState false
                val byId = layers.associateBy { it.id }
                val ancestors = generateSequence(target) { it.parentGroupId?.let(byId::get) }.take(layers.size + 1)
                val shown = subtreeIds(layers, layerId) + ancestors.map { it.id }
                val solo = layers.associate { it.id to (it.id in shown) }
                val current = layers.associate { it.id to it.isVisible }
                val next =
                    if (current == solo) {
                        soloRestore?.takeIf { it.keys == solo.keys } ?: solo.mapValues { true }
                    } else {
                        soloRestore = current
                        solo
                    }
                pushUndo()
                layers.forEach { it.isVisible = next.getValue(it.id) }
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        private data class OpacityRun(
            val layerId: Long,
            val pushes: Long,
            val at: Long,
        )

        private var opacityRun: OpacityRun? = null

        /** A run of timeline edits of one kind (a slider drag), merged into one undo step like [OpacityRun]. */
        private data class EditRun(
            val key: String,
            val pushes: Long,
            val at: Long,
        )

        private var editRun: EditRun? = null

        private fun continuesEditRun(
            key: String,
            now: Long,
        ): Boolean {
            val run = editRun ?: return false
            return run.key == key && run.pushes == undoPushes && now - run.at <= EDIT_MERGE_MS
        }

        /**
         * The onion-skin look (frames, opacity and tints) is a viewing preference, so [source] supplies it
         * instead of this settings object: undo and redo never change it.
         */
        private fun AnimationSettings.withOnionLookOf(source: AnimationSettings): AnimationSettings =
            copy(
                onionSkinEnabled = source.onionSkinEnabled,
                onionSkinFrames = source.onionSkinFrames,
                onionSkinOpacity = source.onionSkinOpacity,
                onionSkinPreviousColor = source.onionSkinPreviousColor,
                onionSkinNextColor = source.onionSkinNextColor,
                onionSkinTinted = source.onionSkinTinted,
                blendPrimaryFrame = source.blendPrimaryFrame,
            )

        /** True when the last undo entry is an opacity change to [layerId] made moments ago. */
        private fun continuesOpacityRun(
            layerId: Long,
            now: Long,
        ): Boolean {
            val run = opacityRun ?: return false
            return run.layerId == layerId && run.pushes == undoPushes && now - run.at <= OPACITY_MERGE_MS
        }

        /** Counts undo entries ever pushed, so an opacity run can tell whether anything came between. */
        private var undoPushes = 0L

        override suspend fun setLayerOpacity(
            layerId: Long,
            opacity: Float,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (!opacity.isFinite()) return@withState false
                val clamped = opacity.coerceIn(0f, 1f)
                if (layer.opacity == clamped) return@withState true
                // Keyboard/accessibility repeats retain their existing coalescing. Pointer sliders
                // use the explicit gesture API below, so separate fast drags cannot join this run.
                val now = System.currentTimeMillis()
                if (!continuesOpacityRun(layerId, now)) pushUndo()
                opacityRun = OpacityRun(layerId, undoPushes, now)
                layer.opacity = clamped
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override fun beginLayerParameterGesture(
            layerId: Long,
            parameter: CanvasRepository.LayerParameter,
        ): CanvasRepository.LayerParameterGesture? {
            layerParameterGesture = null
            opacityRun = null
            val frame = frameList.getOrNull(activeFrame) ?: return null
            val layer = frame.layers.firstOrNull { it.id == layerId } ?: return null
            if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty() || pendingSelection != null) return null
            if (parameter != CanvasRepository.LayerParameter.OPACITY && layer.mask == null) return null
            val gesture = CanvasRepository.LayerParameterGesture(layerId, parameter)
            layerParameterGesture = PendingLayerParameterGesture(gesture, currentProjectId, frame.id, activeLayerId(), editRevision)
            return gesture
        }

        override fun updateLayerParameterGesture(
            gesture: CanvasRepository.LayerParameterGesture,
            value: Float,
        ): Boolean {
            val pending = layerParameterGesture?.takeIf { it.gesture === gesture } ?: return false
            if (!ownsLayerParameterGesture(pending)) {
                layerParameterGesture = null
                return false
            }
            if (!value.isFinite()) return false
            val layer = currentLayers().firstOrNull { it.id == gesture.layerId } ?: return false
            val clamped = value.coerceIn(0f, if (gesture.parameter == CanvasRepository.LayerParameter.MASK_FEATHER) 64f else 1f)
            val current =
                when (gesture.parameter) {
                    CanvasRepository.LayerParameter.OPACITY -> layer.opacity
                    CanvasRepository.LayerParameter.MASK_DENSITY -> layer.maskDensity
                    CanvasRepository.LayerParameter.MASK_FEATHER -> layer.maskFeather
                }
            if (current == clamped) return true
            if (!pending.changed) pushUndo()
            when (gesture.parameter) {
                CanvasRepository.LayerParameter.OPACITY -> layer.opacity = clamped
                CanvasRepository.LayerParameter.MASK_DENSITY -> layer.maskDensity = clamped
                CanvasRepository.LayerParameter.MASK_FEATHER -> layer.maskFeather = clamped
            }
            dirty = true
            pending.changed = true
            pending.revision = editRevision
            layerParameterGesture = pending
            emit(
                if (gesture.parameter == CanvasRepository.LayerParameter.OPACITY) {
                    CanvasInvalidationEvent.LayersChanged
                } else {
                    CanvasInvalidationEvent.Full
                },
            )
            return true
        }

        private fun ownsLayerParameterGesture(pending: PendingLayerParameterGesture): Boolean =
            pending.projectId == currentProjectId &&
                pending.frameId == frameList.getOrNull(activeFrame)?.id &&
                pending.selectedLayerId == activeLayerId() &&
                pending.revision == editRevision &&
                activeStrokes.isEmpty() &&
                pendingEdits.isEmpty() &&
                pendingSelection == null

        override fun endLayerParameterGesture(gesture: CanvasRepository.LayerParameterGesture) {
            if (layerParameterGesture?.gesture === gesture) layerParameterGesture = null
        }

        override suspend fun setLayerName(
            layerId: Long,
            newName: String,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                val trimmed = newName.trim()
                if (trimmed.isEmpty() || trimmed == layer.name) return@withState false
                pushUndo()
                layer.name = trimmed
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun setLayerLock(
            layerId: Long,
            isLocked: Boolean,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (layer.isLocked == isLocked) return@withState true
                pushUndo()
                layer.isLocked = isLocked
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun setLayerBlendMode(
            layerId: Long,
            blendMode: BlendMode,
            blendContract: LayerBlendContract,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (blendContract != LayerBlendContract.STANDARD && (blendMode != BlendMode.DARKEN || layer.isGroup)) return@withState false
                if (layer.blendMode == blendMode && layer.blendContract == blendContract) return@withState true
                pushUndo()
                layer.blendMode = blendMode
                layer.blendContract = blendContract
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun setLayerAlphaLock(
            layerId: Long,
            isLocked: Boolean?,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                val next = isLocked ?: !layer.isAlphaLocked
                if (layer.isAlphaLocked == next) return@withState true
                pushUndo()
                layer.isAlphaLocked = next
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun setLayerClippingMask(
            layerId: Long,
            isClipping: Boolean?,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                val next = isClipping ?: !layer.isClippingMask
                if (layer.isClippingMask == next) return@withState true
                pushUndo()
                layer.isClippingMask = next
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        /** Symmetry mirrors strokes only on layers with Drawing Assist, as in Procreate. */
        private fun symmetryFor(
            layer: LayerData?,
            settings: SymmetryEngine.Settings,
        ): SymmetryEngine.Settings = if (layer?.drawingAssist == true) settings else NO_SYMMETRY

        override fun isDrawingAssisted(layerId: Long): Boolean = currentLayers().firstOrNull { it.id == layerId }?.drawingAssist == true

        override suspend fun setLayerDrawingAssist(
            layerId: Long,
            enabled: Boolean,
        ): Boolean =
            withState {
                val layer = layerById(layerId)?.takeIf { !it.isGroup } ?: return@withState false
                if (layer.drawingAssist == enabled) return@withState true
                pushUndo()
                layer.drawingAssist = enabled
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun setLayerPrivate(
            layerId: Long,
            isPrivate: Boolean,
        ): Boolean =
            withState {
                val layer = layerById(layerId)?.takeIf { !it.isGroup } ?: return@withState false
                if (layer.isPrivate == isPrivate) return@withState true
                pushUndo()
                layer.isPrivate = isPrivate
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun setLayerEffects(
            layerId: Long,
            effects: LayerEffects?,
        ): Boolean =
            withState {
                val layer = layerById(layerId)?.takeIf { !it.isGroup } ?: return@withState false
                val normalized = effects?.normalized()?.takeUnless { it.isEmpty }
                if (layer.effects == normalized) return@withState true
                pushUndo()
                layer.effects = normalized
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun setLayerFillReference(
            layerId: Long,
            enabled: Boolean,
        ): Boolean =
            withState {
                val layer = layerById(layerId)?.takeIf { !it.isGroup } ?: return@withState false
                if (layer.isFillReference == enabled) return@withState true
                pushUndo()
                // One reference at a time, as in Procreate.
                if (enabled) currentLayers().forEach { it.isFillReference = false }
                layer.isFillReference = enabled
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun setLayerReference(
            layerId: Long,
            isReference: Boolean,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (layer.isReference == isReference) return@withState true
                pushUndo()
                layer.isReference = isReference
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun linkLayers(layerIds: List<Long>): Boolean =
            withState {
                val chosen = layerIds.toSet()
                val layers = getAllLayers()
                if (!LayerLinks.canLink(layers, chosen)) return@withState false
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                val members = checkNotNull(LayerLinks.expand(layers, chosen))
                val existing = members.mapNotNull { it.linkGroupId }.distinct()
                if (existing.size == 1 && members.all { it.linkGroupId == existing.single() }) return@withState true
                pushUndo()
                val groupId = existing.firstOrNull() ?: newLinkGroupId()
                members.forEach { member -> checkNotNull(layerById(member.id)).linkGroupId = groupId }
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun groupLayers(layerIds: List<Long>): Long? =
            withState {
                val layers = currentLayers()
                // A chosen group comes with everything inside it, so groups nest.
                val ids =
                    layers
                        .filter { it.id in layerIds && !it.isInternal }
                        .flatMap { if (it.isGroup) subtreeIds(layers, it.id) else setOf(it.id) }
                        .toSet()
                val members = layers.filter { it.id in ids }
                val paintable = members.lastOrNull { !it.isGroup }
                if (paintable == null || !hasLayerCapacity(1)) return@withState null
                pushUndo()
                val groupId = nextLayerId++
                val roots = members.filter { it.parentGroupId !in ids }
                val group =
                    LayerData(id = groupId, name = "Group ${layers.count { it.isGroup } + 1}").apply {
                        isGroup = true
                        // Organising layers must not change their blends with the existing backdrop.
                        blendMode = BlendMode.PASS_THROUGH
                        parentGroupId = roots.last().parentGroupId
                    }
                // Keep members contiguous, in stack order, where the topmost member used to be.
                val topIndex = layers.indexOf(members.last())
                layers.removeAll(members)
                val insertAt = (topIndex - members.size + 1).coerceIn(0, layers.size)
                roots.forEach { it.parentGroupId = groupId }
                layers.addAll(insertAt, members)
                layers.add(insertAt + members.size, group)
                setActiveLayerId(paintable.id)
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                groupId
            }

        override suspend fun removeLayers(layerIds: List<Long>): Int =
            withState {
                val layers = currentLayers()
                val paintable = layers.filter { !it.isGroup && !it.isInternal }
                // Bottom first, so keeping one layer keeps the lowest of the chosen ones.
                val chosen = paintable.filter { it.id in layerIds }
                val removing = if (chosen.size >= paintable.size) chosen.drop(1) else chosen
                if (removing.isEmpty()) return@withState 0
                pushUndo()
                val ids = removing.map { it.id }.toSet()
                val position = layers.indexOfFirst { it.id == activeLayerId() }
                layers.removeAll { it.id in ids }
                if (activeLayerId() in ids) {
                    val below = layers.take(position.coerceAtMost(layers.size)).lastOrNull { !it.isGroup && !it.isInternal }
                    setActiveLayerId((below ?: layers.first { !it.isGroup && !it.isInternal }).id)
                }
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                removing.size
            }

        /**
         * Copies [block] with fresh ids, in order. Groups inside the block are remapped to their
         * copies, so the copied children stay in the copied groups rather than the originals.
         */
        private fun duplicateBlock(
            block: List<LayerData>,
            name: (LayerData) -> String,
        ): List<LayerData> {
            val ids = block.associate { it.id to nextLayerId++ }
            val usedLinks = currentLayers().mapNotNull { it.linkGroupId }.toMutableSet()
            val links =
                block
                    .groupBy { it.linkGroupId }
                    .filter { (id, members) -> id != null && members.size > 1 }
                    .mapValues { newLinkGroupId(usedLinks) }
            return block.map { layer ->
                val newId = ids.getValue(layer.id)
                layer.duplicate(newId, name(layer)) { nextStrokeId++ }.also { copy ->
                    copy.parentGroupId = layer.parentGroupId?.let { ids[it] ?: it }
                    copy.linkGroupId = links[layer.linkGroupId]
                    dirtyRasters += newId
                }
            }
        }

        /** [groupId] and every layer inside it, at any depth. */
        private fun subtreeIds(
            layers: List<LayerData>,
            groupId: Long,
        ): Set<Long> {
            val ids = mutableSetOf(groupId)
            do {
                val added = layers.filter { it.parentGroupId in ids && it.id !in ids }.map { it.id }
                ids += added
            } while (added.isNotEmpty())
            return ids
        }

        /**
         * The group holding the gap between [below] and [above]: the innermost group both sides are
         * inside, where the gap just beneath a group's header is inside that group.
         */
        private fun groupAtGap(
            below: LayerData?,
            above: LayerData?,
            layers: List<LayerData>,
        ): Long? {
            val byId = layers.filter { it.isGroup }.associateBy { it.id }

            fun chain(start: Long?): List<Long> = generateSequence(start) { byId[it]?.parentGroupId }.take(byId.size + 1).toList()
            val belowSide = chain(below?.parentGroupId).toSet()
            val aboveSide = chain(if (above?.isGroup == true) above.id else above?.parentGroupId)
            return aboveSide.firstOrNull { it in belowSide }
        }

        override suspend fun ungroupLayers(groupId: Long): Boolean =
            withState {
                val layers = currentLayers()
                val group = layers.firstOrNull { it.id == groupId && it.isGroup } ?: return@withState false
                pushUndo()
                layers.forEach { if (it.parentGroupId == groupId) it.parentGroupId = group.parentGroupId }
                layers.remove(group)
                if (activeLayerId() == groupId) setActiveLayerId(layers.last { !it.isGroup }.id)
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        override suspend fun unlinkLayer(layerId: Long): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                val groupId = layer.linkGroupId ?: return@withState true
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                pushUndo()
                layer.linkGroupId = null
                val remaining = currentLayers().filter { it.linkGroupId == groupId }
                if (remaining.size == 1) remaining.single().linkGroupId = null
                dirty = true
                emit(CanvasInvalidationEvent.LayersChanged)
                true
            }

        private fun newLinkGroupId(used: MutableSet<Long> = currentLayers().mapNotNull { it.linkGroupId }.toMutableSet()): Long {
            // Link identifiers have their own namespace. Reopening must not reuse an existing
            // link ID, and linking must not consume or overflow the document's layer-ID counter.
            var id = 1L
            while (!used.add(id)) id++
            return id
        }

        override fun getAllLayers(): List<Layer> = currentLayers().mapIndexed { index, data -> data.toDomain(index) }

        override fun getActiveLayer(): Layer? {
            val layers = currentLayers()
            val position = layers.indexOfFirst { it.id == activeLayerId() }
            return if (position == -1) null else layers[position].toDomain(position)
        }

        override fun setActiveLayer(layerId: Long): Boolean {
            if (currentLayers().none { it.id == layerId }) return false
            setActiveLayerId(layerId)
            emitAsync(CanvasInvalidationEvent.LayersChanged)
            return true
        }

        override fun getActiveLayerId(): Long = activeLayerId()

        // -----------------------------------------------------------------------------------------
        // Masks
        // -----------------------------------------------------------------------------------------

        override suspend fun addLayerMask(
            layerId: Long,
            fromSelection: SelectionMask?,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (layer.isLocked || layer.isReference || layer.mask != null) return@withState false
                if (fromSelection != null &&
                    (fromSelection.width != canvasWidth || fromSelection.height != canvasHeight)
                ) {
                    return@withState false
                }
                requireRasterCapacity(1)
                val mask = fromSelection?.toMaskBitmap() ?: PixelBuffer.filled(canvasWidth, canvasHeight, 0xFFFFFFFF.toInt())
                pushUndo()
                layer.mask = mask
                layer.maskEnabled = true
                layer.maskInverted = false
                layer.maskFile = null
                dirtyRasters += layer.id
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun createLayerMask(
            layerId: Long,
            source: LayerMaskSource,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (layer.isLocked || layer.isReference || layer.mask != null) return@withState false
                val selection = activeSelection?.copy()
                if (source == LayerMaskSource.SELECTION && selection == null) return@withState false
                requireRasterCapacity(1)
                val revision = editRevision
                val width = canvasWidth
                val height = canvasHeight
                val project = currentProjectId
                markRastersShared()
                val frozen = layer.snapshotCopy()
                val mask =
                    withContext(Dispatchers.Default) {
                        val pixels =
                            if (source == LayerMaskSource.LAYER_ALPHA) {
                                LayerStrokeRenderer.render(
                                    frozen.raster,
                                    frozen.strokes.toList(),
                                    emptyList(),
                                    width,
                                    height,
                                    frozen.isAlphaLocked,
                                    null,
                                )
                            } else {
                                null
                            }
                        LayerMaskFactory.create(source, width, height, pixels, selection)
                    }
                if (project != currentProjectId || revision != editRevision || layerById(layerId) !== layer) return@withState false
                requireRasterCapacity(1)
                pushUndo()
                layer.mask = mask
                layer.maskEnabled = true
                layer.maskInverted = false
                layer.maskDensity = 1f
                layer.maskFeather = 0f
                layer.maskFile = null
                layer.maskOwned = true
                dirtyRasters += layer.id
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun removeLayerMask(layerId: Long): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (layer.mask == null && layer.maskFile == null) return@withState false
                pushUndo()
                layer.mask = null
                layer.maskFile = null
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun invertLayerMask(layerId: Long): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                pushUndo()
                layer.maskInverted = !layer.maskInverted
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun setLayerMaskEnabled(
            layerId: Long,
            enabled: Boolean,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (layer.maskEnabled == enabled) return@withState true
                pushUndo()
                layer.maskEnabled = enabled
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun setLayerMaskDensity(
            layerId: Long,
            density: Float,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (!density.isFinite()) return@withState false
                val clamped = density.coerceIn(0f, 1f)
                if (layer.maskDensity == clamped) return@withState true
                pushUndo()
                layer.maskDensity = clamped
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun setLayerMaskFeather(
            layerId: Long,
            radius: Float,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (!radius.isFinite()) return@withState false
                val clamped = radius.coerceIn(0f, 64f)
                if (layer.maskFeather == clamped) return@withState true
                pushUndo()
                layer.maskFeather = clamped
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun paintLayerMask(
            layerId: Long,
            x: Float,
            y: Float,
            radius: Float,
            reveal: Boolean,
        ): Boolean =
            withState {
                if (!radius.isFinite() || radius <= 0f) return@withState false
                val destination = if (reveal) StrokeDestination.MASK_REVEAL else StrokeDestination.MASK_HIDE
                val params = BrushParams(size = (radius * 2f).coerceAtMost(512f), pressureToSize = 0f, pressureToOpacity = 0f)
                val id = beginStroke(x, y, 1f, params, layerId, false, destination)
                if (id == 0L) return@withState false
                endStroke(id)
                true
            }

        // -----------------------------------------------------------------------------------------
        // Adjustments and filters
        // -----------------------------------------------------------------------------------------

        override suspend fun addAdjustmentLayer(
            type: AdjustmentType,
            index: Int?,
        ): Layer? =
            withState {
                if (!hasLayerCapacity(1)) return@withState null
                pushUndo()
                val layers = currentLayers()
                val layerId = nextLayerId++
                val layer =
                    LayerData(
                        id = layerId,
                        name = type.displayName,
                        adjustmentType = type,
                        adjustmentParams = type.defaultParameters.toMutableMap(),
                    )
                val activeIndex = layers.indexOfFirst { it.id == activeLayerId() }
                val insertAt = (index ?: (activeIndex + 1)).coerceIn(0, layers.size)
                layers.add(insertAt, layer)
                setActiveLayerId(layerId)
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                layer.toDomain(insertAt)
            }

        override suspend fun setAdjustmentParameter(
            layerId: Long,
            key: String,
            value: Float,
        ): Boolean = setAdjustmentParameters(layerId, mapOf(key to value))

        override suspend fun setAdjustmentParameters(
            layerId: Long,
            values: Map<String, Float>,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                val type = layer.adjustmentType ?: return@withState false
                // Validate the entire batch before touching live state or history. Preparing
                // an owned map also prevents a caller's later changes from altering the edit.
                val replacement = layer.adjustmentParams.toMutableMap()
                for ((key, value) in values) {
                    val range = type.parameterRanges[key] ?: return@withState false
                    if (!value.isFinite()) return@withState false
                    replacement[key] = value.coerceIn(range)
                }
                if (replacement == layer.adjustmentParams) return@withState true
                pushUndo()
                layer.adjustmentParams = replacement
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun resetAdjustment(layerId: Long): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                val type = layer.adjustmentType ?: return@withState false
                if (layer.adjustmentParams == type.defaultParameters) return@withState true
                pushUndo()
                layer.adjustmentParams = type.defaultParameters.toMutableMap()
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun addFilterLayer(
            type: FilterType,
            index: Int?,
        ): Layer? =
            withState {
                if (!hasLayerCapacity(1)) return@withState null
                pushUndo()
                val layers = currentLayers()
                val layerId = nextLayerId++
                val layer =
                    LayerData(
                        id = layerId,
                        name = type.displayName,
                        filterType = type,
                        filterAmount = type.defaultAmount,
                    )
                val activeIndex = layers.indexOfFirst { it.id == activeLayerId() }
                val insertAt = (index ?: (activeIndex + 1)).coerceIn(0, layers.size)
                layers.add(insertAt, layer)
                setActiveLayerId(layerId)
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                layer.toDomain(insertAt)
            }

        override suspend fun setFilterAmount(
            layerId: Long,
            amount: Float,
        ): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (layer.filterType == null || !amount.isFinite()) return@withState false
                val clamped = amount.coerceIn(0f, 1f)
                if (layer.filterAmount == clamped) return@withState true
                pushUndo()
                layer.filterAmount = clamped
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun rasterizeFilterLayer(layerId: Long): Boolean =
            withState {
                val layer = layerById(layerId) ?: return@withState false
                if (layer.filterType == null) return@withState false
                // Use the exact preview compositor, including opacity/masks and vector ink. A
                // context-dependent filter that cannot be represented by this pair is not baked.
                mergeLayerDown(layerId)
            }

        // -----------------------------------------------------------------------------------------
        // Canvas operations
        // -----------------------------------------------------------------------------------------

        override suspend fun resizeCanvas(
            width: Int,
            height: Int,
            resample: Boolean,
            anchor: CanvasOperations.Anchor,
        ): Boolean =
            withState {
                if (!CanvasOperations.isSizeSafe(width, height)) return@withState false
                if (width == canvasWidth && height == canvasHeight) return@withState true
                val properties = CanvasOperations.CanvasProperties(canvasWidth, canvasHeight, canvasDpi, backgroundColor)
                transformCanvas(width, height) { buffer, mask ->
                    if (resample) {
                        CanvasOperations.resample(buffer, width, height, properties).buffer
                    } else {
                        val fill = if (mask) 0xFF000000.toInt() else 0
                        CanvasOperations.resizeCanvas(buffer, width, height, anchor, properties, fillColor = fill).buffer
                    }
                }
            }

        override suspend fun cropCanvas(bounds: IntBounds): Boolean =
            withState {
                val clamped = bounds.intersect(IntBounds(0, 0, canvasWidth - 1, canvasHeight - 1))
                if (clamped.isEmpty) return@withState false
                if (clamped.width == canvasWidth && clamped.height == canvasHeight) return@withState true
                transformCanvas(clamped.width, clamped.height) { buffer, _ -> buffer.crop(clamped) }
            }

        override suspend fun rotateCanvas(degrees: Int): Boolean =
            withState {
                val normalized = ((degrees % 360) + 360) % 360
                if (normalized % 90 != 0) return@withState false
                if (normalized == 0) return@withState true
                val swap = normalized == 90 || normalized == 270
                val width = if (swap) canvasHeight else canvasWidth
                val height = if (swap) canvasWidth else canvasHeight
                transformCanvas(width, height) { buffer, _ -> buffer.rotated(normalized) }
            }

        override suspend fun flipCanvas(vertical: Boolean): Boolean =
            withState {
                val properties = CanvasOperations.CanvasProperties(canvasWidth, canvasHeight, canvasDpi, backgroundColor)
                val axis = if (vertical) CanvasOperations.FlipAxis.VERTICAL else CanvasOperations.FlipAxis.HORIZONTAL
                transformCanvas(canvasWidth, canvasHeight) { buffer, _ -> CanvasOperations.flip(buffer, axis, properties).buffer }
            }

        /**
         * Rasterise legacy vectors BEFORE transforming, retaining masks/effects as independent data.
         * Editable text layers are rasterised too: their glyphs stay in the raster, and dropping their
         * TextLayerContent (the raster setter does this) means the layer can no longer be edited as text.
         */
        private suspend fun transformCanvas(
            width: Int,
            height: Int,
            transform: (PixelBuffer, Boolean) -> PixelBuffer,
        ): Boolean {
            if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return false
            requireCanvasMemory(width, height)
            rasterBudget.requireSavedSelectionsFit(width, height, savedSelectionSlots.size)
            rasterBudget.requireSavedSelectionEncodingFits(width, height, savedSelectionSlots.size)
            val liveFrames = frameList
            val revision = editRevision
            val project = currentProjectId
            val snapshot = currentSnapshot()
            val planes =
                snapshot.frames.sumOf { frame ->
                    frame.layers.sumOf { layer ->
                        (if (layer.raster != null || layer.strokes.isNotEmpty() || layer.text != null) 1L else 0L) +
                            (if (layer.mask != null) 1L else 0L)
                    }
                }
            rasterBudget.requireFits(width, height, planes.toInt())
            val physical = PhysicalRasterAdmission(rasterBudget, width, height, planes.toInt(), reserveTransformWorkspace = true)
            // Selections store coverage in alpha. New margins are unselected, unlike layer masks.
            val movedSelections =
                withContext(Dispatchers.Default) {
                    snapshot.savedSelections.map { mask ->
                        coroutineContext.ensureActive()
                        val moved = transform(mask.toMaskBitmap(), false)
                        SelectionMask.fromAlphaOf(moved) { coroutineContext.ensureActive() }
                    }
                }
            val transformed =
                withContext(Dispatchers.Default) {
                    snapshot.frames
                        .map { frame ->
                            val layers =
                                frame.layers
                                    .map { layer ->
                                        coroutineContext.ensureActive()
                                        layer.snapshotCopy().also { result ->
                                            // A text layer whose raster file is missing is drawn from its text before the transform.
                                            val pixels =
                                                rawLayerPixels(layer, snapshot.width, snapshot.height)
                                                    ?: layer.text?.let { TextRasterizer.render(snapshot.width, snapshot.height, it) }
                                            result.raster = pixels?.let { transform(it, false) }
                                            result.strokes.clear()
                                            result.rasterFile = null
                                            result.mask = layer.mask?.let { transform(it, true) }
                                            result.maskFile = null
                                            // Physical state follows the canvas: same crop, rotation, flip or resample.
                                            // A plane left at the old size would constrain later painting and relief.
                                            result.physicalPlane =
                                                layer.physicalPlane?.takeIf { !it.isEmpty() }?.let { plane ->
                                                    val moved = transform(plane.toPackedPixels(), false)
                                                    physical.unpack(moved).takeIf { next -> !next.isEmpty() }
                                                }
                                            result.physicalPaintFile = null
                                            result.physicalPlaneOwned = true
                                        }
                                    }.toMutableList()
                            FrameData(frame.id, frame.name, frame.durationMs, layers, frame.isKeyframe, frame.activeLayerId)
                        }.toMutableList()
                }
            val documentChanged = currentProjectId != project || frameList !== liveFrames || editRevision != revision
            if (documentChanged || activeFrame != snapshot.activeFrame || activeSelection !== snapshot.selection) return false
            if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return false
            pushUndo()
            frameList = transformed
            savedSelectionSlots = movedSelections
            canvasWidth = width
            canvasHeight = height
            pendingSelection = null
            activeSelection = null
            dirtyRasters.addAll(allLayers().map { it.id })
            dirty = true
            syncTimeline()
            emit(CanvasInvalidationEvent.Full)
            return true
        }

        override suspend fun trimTransparent(): Boolean =
            withState {
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                val revision = editRevision
                val liveFrames = frameList
                val snapshot = currentSnapshot()
                val settings = renderSettings()
                val content = withContext(Dispatchers.Default) { contentBounds(snapshot.frames, settings) } ?: return@withState false
                if (frameList !== liveFrames || editRevision != revision) return@withState false
                if (activeFrame != snapshot.activeFrame || activeSelection !== snapshot.selection) return@withState false
                cropCanvas(content)
            }

        /** Keep every frame and material channel, including opaque zero-valued scalar texels. */
        private suspend fun contentBounds(
            frames: List<FrameSnapshot>,
            settings: RenderSettings,
        ): IntBounds? {
            var content: IntBounds? = null
            for (frame in frames) {
                for (channel in frame.layers.map { it.materialChannel }.distinct()) {
                    coroutineContext.ensureActive()
                    val bounds =
                        renderFrozen(
                            frame.layers,
                            settings,
                            transparentBackground = true,
                            materialChannel = channel,
                        ).contentBounds() ?: continue
                    content = content?.union(bounds) ?: bounds
                }
            }
            return content
        }

        override suspend fun setCanvasDpi(dpi: Int): Boolean =
            withState {
                val clamped = dpi.coerceIn(CanvasOperations.MIN_DPI, CanvasOperations.MAX_DPI)
                if (clamped == canvasDpi) return@withState true
                pushUndo()
                canvasDpi = clamped
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override fun getColorProfile(): ColorProfile = colorProfile

        override suspend fun loadModel(): String? = currentProjectId.takeIf { it > 0 }?.let { storage.loadModel(it) }

        override suspend fun saveModel(objText: String): Boolean {
            val projectId = currentProjectId.takeIf { it > 0 } ?: return false
            storage.saveModel(projectId, objText)
            return true
        }

        override suspend fun importLayers(prepare: suspend (LayerImportDestination) -> PreparedLayerImport): List<Layer> =
            withState {
                check(importReady()) { "Finish the current gesture before importing layers" }
                val project = currentProjectId
                val frames = frameList
                val frame = frameList[activeFrame]
                val revision = editRevision
                val active = activeLayerId()
                val selection = activeSelection
                val destination = importDestination()
                // No importer receives the live state. All decoding, mask work and colour conversion
                // finish before any layer or history entry is changed.
                val prepared = withContext(clipboardDispatcher) { prepare(destination).also { it.validate(destination) } }
                coroutineContext.ensureActive()
                check(
                    currentProjectId == project &&
                        frameList === frames &&
                        frameList.getOrNull(activeFrame) === frame &&
                        editRevision == revision &&
                        activeLayerId() == active &&
                        activeSelection === selection &&
                        importReady(),
                ) { "The artwork changed while the file was being imported. Import it again." }
                prepared.validate(importDestination())
                val firstId = nextLayerId
                val ids = prepared.layers.mapIndexed { index, item -> item.layer.id to (firstId + index) }.toMap()
                val additions = prepared.layers.map { importedLayer(it, ids) }
                val retained = if (prepared.replaceBlank) emptyList() else frame.layers.toList()
                val combined = (retained + additions).toMutableList()
                val activeImported = additions.last { !it.isGroup }.id
                val replacement = FrameData(frame.id, frame.name, frame.durationMs, combined, frame.isKeyframe, activeImported)
                val result = additions.mapIndexed { index, layer -> layer.toDomain(retained.size + index) }
                val dirtyIds = additions.map { it.id }
                // Everything that can decode, suspend or validate has completed. Publish the entire
                // stack with one undo boundary; autosave/export sees either the old or new document.
                coroutineContext.ensureActive()
                pushUndo()
                frameList[activeFrame] = replacement
                nextLayerId += additions.size
                prepared.colorProfile?.let { colorProfile = it }
                prepared.backgroundColor?.let { backgroundColor = it }
                dirtyRasters.addAll(dirtyIds)
                dirty = true
                syncTimeline()
                emit(CanvasInvalidationEvent.Full)
                result
            }

        private fun importReady(): Boolean = activeStrokes.isEmpty() && pendingEdits.isEmpty() && pendingSelection == null

        private fun importDestination(): LayerImportDestination {
            val planeBytes = canvasWidth.toLong() * canvasHeight * BYTES_PER_PIXEL
            val availablePlanes = (rasterBudget.heapBytes / 3 / planeBytes - retainedRasterPlanes()).coerceIn(0, Int.MAX_VALUE.toLong())
            val availableSlots =
                minOf(
                    ProjectStorage.MAX_LAYERS - allLayers().size,
                    (Long.MAX_VALUE - nextLayerId).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
                )
            val single = currentLayers().singleOrNull()
            val blank =
                !dirty &&
                    undoStack.isEmpty() &&
                    redoStack.isEmpty() &&
                    frameList.size == 1 &&
                    single != null &&
                    !single.isGroup &&
                    single.name == "Background" &&
                    single.strokes.isEmpty() &&
                    single.mask == null &&
                    single.text == null &&
                    single.raster?.pixels?.all { it == 0 } == true
            return LayerImportDestination(canvasWidth, canvasHeight, colorProfile, availablePlanes.toInt(), availableSlots, blank)
        }

        private fun importedLayer(
            prepared: PreparedImportLayer,
            ids: Map<Long, Long>,
        ): LayerData {
            val source = prepared.layer
            return LayerData(
                id = ids.getValue(source.id),
                name = source.name,
                isVisible = source.isVisible,
                opacity = source.opacity,
                blendMode = source.blendMode,
                isAlphaLocked = source.isAlphaLocked,
                isClippingMask = source.isClippingMask,
                maskEnabled = source.maskEnabled,
            ).apply {
                isGroup = source.isGroup
                parentGroupId = source.parentGroupId?.let(ids::getValue)
                blendContract = source.blendContract
                materialChannel = MaterialChannel.COLOR
                isPrivate = source.isPrivate
                raster = prepared.pixels
                mask = prepared.mask
            }
        }

        override suspend fun importModel(prepared: PreparedModelImport): Boolean =
            withState {
                if (!modelImportReady(prepared)) return@withState false
                ModelImports.requireSupportedSize(prepared)
                requireRasterCapacity(listOfNotNull(prepared.color, prepared.metallic, prepared.roughness).size)
                val layers = currentLayers()
                val projectId = currentProjectId
                val active = activeLayerId()
                val revision = editRevision
                val selection = activeSelection
                val profile = colorProfile
                val existingColor = layers.lastOrNull { it.materialChannel == MaterialChannel.COLOR && it.canPaint() }
                var staged: ModelImports.StagedModel? = null
                try {
                    val (planes, fingerprints) =
                        withContext(clipboardDispatcher) {
                            val owned = ModelImports.ownedPlanes(prepared, profile)
                            val hashes = ModelImports.fingerprints(owned)
                            staged = ModelImports.stage(storage, projectId, prepared.objText)
                            owned to hashes
                        }
                    coroutineContext.ensureActive()
                    if (projectId != currentProjectId || currentLayers() !== layers) return@withState false
                    if (activeLayerId() != active || editRevision != revision || activeSelection !== selection) return@withState false
                    if (!modelImportReady(prepared)) return@withState false
                    val additions =
                        planes.entries
                            .mapIndexed { index, (channel, pixels) ->
                                LayerData(nextLayerId + index, "${channel.displayName} texture").also {
                                    it.materialChannel = channel
                                    it.raster = pixels
                                }
                            }.toMutableList()
                    if (prepared.color == null && existingColor == null) {
                        additions += LayerData(nextLayerId + additions.size, "Color paint")
                    }
                    val colorLayer = additions.firstOrNull { it.materialChannel == MaterialChannel.COLOR } ?: checkNotNull(existingColor)
                    val receipt =
                        ModelImports.Receipt(
                            projectId,
                            canvasWidth,
                            canvasHeight,
                            activeFrame,
                            colorLayer.id,
                            layers.map { it.id }.toSet(),
                            additions.mapIndexed { index, layer -> layer.toDomain(layers.size + index) },
                            additions.associate { it.id to fingerprints[it.materialChannel] },
                        )
                    requireRasterCapacity(rasterPlanes(additions))
                    // Nothing before this publication changes the model, layers, selection or history.
                    publishModel(checkNotNull(staged))
                    if (additions.isNotEmpty()) {
                        pushUndo()
                        layers.addAll(additions)
                        nextLayerId += additions.size
                        dirtyRasters.addAll(additions.map { it.id })
                        dirty = true
                    }
                    setActiveLayerId(colorLayer.id)
                    PendingImports.recordModelReceipt(projectId, prepared, receipt)
                    emit(CanvasInvalidationEvent.LayersChanged)
                    true
                } finally {
                    staged?.close()
                }
            }

        private fun modelImportReady(prepared: PreparedModelImport): Boolean {
            if (prepared.width != canvasWidth || prepared.height != canvasHeight || currentProjectId <= 0) return false
            if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty() || pendingSelection != null) return false
            val provided = listOfNotNull(prepared.color, prepared.metallic, prepared.roughness).size
            val needsColor = prepared.color == null && currentLayers().none { it.materialChannel == MaterialChannel.COLOR && it.canPaint() }
            return hasLayerCapacity(provided + if (needsColor) 1 else 0)
        }

        override fun trackedTimeMs(): Long = trackedMs.get()

        override fun addTrackedTime(ms: Long) {
            trackedMs.addAndGet(ms.coerceAtLeast(0L))
        }

        /**
         * Switches the profile and converts every stored value to it, so colours look the same afterwards.
         * Every layer in every frame, its text colour and the background convert together, as one undo step.
         */
        override suspend fun setColorProfile(
            profile: ColorProfile,
            undoable: Boolean,
        ): Boolean =
            withState {
                val from = colorProfile
                if (profile == from) return@withState true
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                val frames = frameList
                val revision = editRevision
                val project = currentProjectId
                val width = canvasWidth
                val height = canvasHeight
                val targets = allLayers().filter { !it.materialChannel.isScalar }.map { it.snapshotCopy() }
                requireRasterTargets(targets.filter { it.raster != null || it.strokes.isNotEmpty() })
                val required = width.toLong() * height * 4L * (targets.size + 6L)
                require(required <= Runtime.getRuntime().maxMemory() * 3 / 5) {
                    "Changing the colour profile needs more memory than this device provides"
                }
                val background = backgroundColor
                markRastersShared()
                val converted =
                    withContext(Dispatchers.Default) {
                        targets.associate { layer ->
                            coroutineContext.ensureActive()
                            // A new buffer is made, never written in place: buffers are shared with undo snapshots.
                            val raster = rawLayerPixels(layer, width, height)?.let { ColorProfiles.convert(it, from, profile) }
                            val text = layer.text?.let { it.copy(color = ColorProfiles.convert(it.color, from, profile)) }
                            layer.id to (raster to text)
                        } to ColorProfiles.convert(background, from, profile)
                    }
                if (currentProjectId != project || frameList !== frames || editRevision != revision) return@withState false
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                if (undoable) pushUndo()
                colorProfile = profile
                backgroundColor = converted.second
                allLayers().filter { !it.materialChannel.isScalar }.forEach { layer ->
                    val (raster, text) = converted.first.getValue(layer.id)
                    if (raster != null) {
                        layer.raster = raster
                        layer.strokes.clear()
                        layer.rasterFile = null
                        dirtyRasters += layer.id
                    }
                    // Text is set after the raster, because the raster setter drops TextLayerContent.
                    if (text != null) layer.text = text
                }
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun setCanvasBackgroundColor(
            color: Int,
            sourceProfile: ColorProfile,
        ): Boolean =
            withState {
                val stored = ColorProfiles.convert(color, sourceProfile, colorProfile)
                if (stored == backgroundColor) return@withState true
                pushUndo()
                backgroundColor = stored
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun clearCanvas(color: Int) =
            withState {
                requireRasterTargets(currentLayers())
                pushUndo()
                backgroundColor = documentColor(color)
                currentLayers().forEach { layer ->
                    layer.strokes.clear()
                    layer.raster = PixelBuffer.filled(canvasWidth, canvasHeight, 0)
                    dirtyRasters += layer.id
                }
                dirty = true
                emit(CanvasInvalidationEvent.Full)
            }

        override suspend fun applyAdjustmentToCanvas(
            type: AdjustmentType,
            parameters: Map<String, Float>,
            toAllLayers: Boolean,
        ): Boolean =
            withState {
                if (activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                if (parameters.values.any { !it.isFinite() }) return@withState false
                val selection = activeSelection
                if (selection != null && !selection.isActive()) return@withState false
                val live = currentLayers()
                val revision = editRevision
                val project = currentProjectId
                val targets =
                    (if (toAllLayers) live else listOfNotNull(activeLayerData()))
                        .filter { it.canPaint() && (it.raster != null || it.strokes.isNotEmpty()) }
                        .map { it.snapshotCopy() }
                if (targets.isEmpty()) return@withState false
                requireRasterTargets(targets)
                val width = canvasWidth
                val height = canvasHeight
                val required = width.toLong() * height * 4L * (targets.size + 6L)
                require(required <= Runtime.getRuntime().maxMemory() * 3 / 5) {
                    "This adjustment needs more memory than this device provides"
                }
                val values = parameters.mapValues { (key, value) -> type.validateParameter(key, value) }
                markRastersShared()
                val changed =
                    withContext(Dispatchers.Default) {
                        targets.associate { layer ->
                            coroutineContext.ensureActive()
                            val raw = requireNotNull(rawLayerPixels(layer, width, height))
                            layer.id to AdjustmentProcessor.apply(raw, type, values, 1f, selection?.coverage)
                        }
                    }
                if (currentProjectId != project || currentLayers() !== live || editRevision != revision) return@withState false
                if (activeSelection !== selection || activeStrokes.isNotEmpty() || pendingEdits.isNotEmpty()) return@withState false
                pushUndo()
                live.filter { it.id in changed }.forEach { layer ->
                    layer.raster = changed.getValue(layer.id)
                    layer.strokes.clear()
                    layer.rasterFile = null
                    dirtyRasters += layer.id
                }
                dirty = true
                emit(CanvasInvalidationEvent.Full)
                true
            }

        // -----------------------------------------------------------------------------------------
        // Animation
        // -----------------------------------------------------------------------------------------

        override fun frames(): List<AnimationFrame> =
            frameList.map { frame ->
                AnimationFrame(
                    id = frame.id,
                    name = frame.name,
                    layers = frame.layers.mapIndexed { index, data -> data.toDomain(index) },
                    durationMs = frame.durationMs,
                    isKeyframe = frame.isKeyframe,
                )
            }

        override fun activeFrameIndex(): Int = activeFrame

        override suspend fun addFrame(duplicateCurrent: Boolean) =
            withState {
                require(frameList.size < ProjectStorage.MAX_FRAMES) { "Maximum ${ProjectStorage.MAX_FRAMES} frames reached" }
                val source = frameList.getOrNull(activeFrame)
                val addedLayers = if (duplicateCurrent && source != null) source.layers.size else 1
                requireRasterCapacity(if (duplicateCurrent && source != null) rasterPlanes(source.layers) else 1)
                require(hasLayerCapacity(addedLayers)) { "Maximum project layer count reached" }
                require(nextFrameId in 1 until Long.MAX_VALUE) { "Frame identifiers are exhausted" }
                pushUndo()
                animationSettings = AnimationPlayback.materializePins(frameList.map { it.id }, animationSettings)
                val frame =
                    if (duplicateCurrent && source != null) {
                        FrameData(
                            id = nextFrameId++,
                            name = "${source.name} copy",
                            durationMs = source.durationMs,
                            isKeyframe = source.isKeyframe,
                            layers = duplicateBlock(source.layers) { it.name }.toMutableList(),
                        )
                    } else {
                        FrameData(
                            id = nextFrameId++,
                            name = "Frame ${frameList.size + 1}",
                            durationMs = animationSettings.frameDurationMs,
                            layers = mutableListOf(backgroundLayer()),
                        )
                    }
                val insertAt = (activeFrame + 1).coerceIn(0, frameList.size)
                frameList.add(insertAt, frame)
                activeFrame = insertAt
                dirty = true
                syncTimeline()
                emit(CanvasInvalidationEvent.FrameChanged(activeFrame))
            }

        /**
         * Copies the frame at [index] to the frame clipboard. The copy owns its pixels, so later edits
         * to the source frame do not change what Paste inserts.
         */
        override suspend fun copyFrame(index: Int): Boolean =
            withState {
                val source = frameList.getOrNull(index) ?: return@withState false
                var strokeCursor = 0L
                frameClipboard =
                    FrameData(
                        id = source.id,
                        name = source.name,
                        durationMs = source.durationMs,
                        isKeyframe = source.isKeyframe,
                        layers =
                            source.layers
                                .map { layer ->
                                    layer.duplicate(layer.id, layer.name) { ++strokeCursor }.also { fresh ->
                                        fresh.ownPixelBuffers()
                                    }
                                }.toMutableList(),
                    )
                true
            }

        /**
         * Inserts a copy of the clipboard frame at [insertAt] and makes it the active frame. Nothing is
         * pasted when no frame was copied, when the copy was made for a canvas of another size, or when
         * the frame or layer limits are reached.
         */
        override suspend fun pasteFrame(insertAt: Int): Boolean =
            withState {
                val clip = frameClipboard ?: return@withState false
                val fitsCanvas =
                    clip.layers.all { layer ->
                        listOfNotNull(layer.raster, layer.mask).all { it.width == canvasWidth && it.height == canvasHeight }
                    }
                if (!fitsCanvas) return@withState false
                require(frameList.size < ProjectStorage.MAX_FRAMES) { "Maximum ${ProjectStorage.MAX_FRAMES} frames reached" }
                require(hasLayerCapacity(clip.layers.size)) { "Maximum project layer count reached" }
                requireRasterCapacity(rasterPlanes(clip.layers))
                require(nextFrameId in 1 until Long.MAX_VALUE) { "Frame identifiers are exhausted" }
                pushUndo()
                animationSettings = AnimationPlayback.materializePins(frameList.map { it.id }, animationSettings)
                val frame =
                    FrameData(
                        id = nextFrameId++,
                        name = "${clip.name} copy",
                        durationMs = clip.durationMs,
                        isKeyframe = clip.isKeyframe,
                        // New layer ids, with group parents and link groups remapped onto the pasted copies,
                        // exactly as Duplicate Frame does; keeping the clipboard's ids would orphan children.
                        layers =
                            duplicateBlock(clip.layers) { it.name }
                                .onEach { fresh -> fresh.ownPixelBuffers() }
                                .toMutableList(),
                    )
                val target = insertAt.coerceIn(0, frameList.size)
                frameList.add(target, frame)
                activeFrame = target
                dirty = true
                syncTimeline()
                emit(CanvasInvalidationEvent.FrameChanged(activeFrame))
                true
            }

        override suspend fun deleteFrame(index: Int): Boolean =
            withState {
                if (frameList.size <= 1 || index !in frameList.indices) return@withState false
                pushUndo()
                animationSettings = AnimationPlayback.materializePins(frameList.map { it.id }, animationSettings)
                frameList.removeAt(index)
                animationSettings = AnimationPlayback.materializePins(frameList.map { it.id }, animationSettings)
                activeFrame =
                    when {
                        index < activeFrame -> activeFrame - 1
                        index == activeFrame -> index.coerceAtMost(frameList.lastIndex)
                        else -> activeFrame
                    }.coerceIn(0, frameList.lastIndex)
                dirty = true
                syncTimeline()
                emit(CanvasInvalidationEvent.FrameChanged(activeFrame))
                true
            }

        override suspend fun moveFrame(
            from: Int,
            to: Int,
        ): Boolean =
            withState {
                if (from !in frameList.indices) return@withState false
                val target = to.coerceIn(0, frameList.lastIndex)
                if (from == target) return@withState true
                pushUndo()
                animationSettings = AnimationPlayback.materializePins(frameList.map { it.id }, animationSettings)
                val frame = frameList.removeAt(from)
                frameList.add(target, frame)
                activeFrame = target
                dirty = true
                syncTimeline()
                emit(CanvasInvalidationEvent.FrameChanged(activeFrame))
                true
            }

        override suspend fun selectFrame(index: Int) =
            withState {
                val clamped = index.coerceIn(0, frameList.lastIndex.coerceAtLeast(0))
                if (clamped == activeFrame) return@withState
                layerParameterGesture = null
                opacityRun = null
                pendingSelection = null
                editRun = null
                activeFrame = clamped
                syncTimeline()
                emit(CanvasInvalidationEvent.FrameChanged(activeFrame))
            }

        override suspend fun setFrameDuration(
            index: Int,
            durationMs: Int,
        ): Boolean =
            withState {
                val frame = frameList.getOrNull(index) ?: return@withState false
                val clamped = durationMs.coerceIn(AnimationFrame.MIN_DURATION_MS, AnimationFrame.MAX_DURATION_MS)
                if (clamped == frame.durationMs) return@withState true
                // A duration slider drag is one undo step, and it keeps the step from before the drag.
                val now = System.currentTimeMillis()
                val key = "duration:${frame.id}"
                if (!continuesEditRun(key, now)) pushUndo()
                editRun = EditRun(key, undoPushes, now)
                frame.durationMs = clamped
                dirty = true
                syncTimeline()
                emit(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun updateAnimationSettings(settings: AnimationSettings) =
            withState {
                require(settings.onionSkinOpacity.isFinite()) { "Onion-skin opacity must be finite" }
                val resolved = AnimationPlayback.materializePins(frameList.map { it.id }, settings)
                val rangeStart = settings.playbackRangeStart.coerceIn(0, frameList.lastIndex.coerceAtLeast(0))
                val normalized =
                    resolved.copy(
                        fps = settings.fps.coerceIn(AnimationSettings.MIN_FPS, AnimationSettings.MAX_FPS),
                        onionSkinFrames = settings.onionSkinFrames.coerceIn(0, AnimationSettings.MAX_ONION_SKIN_FRAMES),
                        onionSkinOpacity = settings.onionSkinOpacity.coerceIn(0f, 1f),
                        playbackRangeStart = rangeStart,
                        playbackRangeEnd =
                            if (settings.playbackRangeEnd < 0) {
                                -1
                            } else {
                                settings.playbackRangeEnd.coerceIn(rangeStart, frameList.lastIndex.coerceAtLeast(rangeStart))
                            },
                    )
                if (normalized == animationSettings) return@withState
                // Only the onion-skin look changed: a viewing preference, so it is not an undoable edit.
                if (normalized.withOnionLookOf(animationSettings) != animationSettings) {
                    val now = System.currentTimeMillis()
                    if (!continuesEditRun("animation", now)) pushUndo()
                    editRun = EditRun("animation", undoPushes, now)
                }
                val oldDuration = animationSettings.frameDurationMs
                val fpsChanged = normalized.fps != animationSettings.fps
                animationSettings = normalized
                if (fpsChanged) {
                    frameList.filter { it.durationMs == oldDuration }.forEach {
                        it.durationMs =
                            animationSettings.frameDurationMs
                    }
                }
                dirty = true
                syncTimeline()
                emit(CanvasInvalidationEvent.Full)
            }

        override suspend fun compositeAllFrames(maxFrames: Int): List<PixelBuffer> {
            val snapshot = withState { currentSnapshot() to renderSettings() }
            val frames = snapshot.first.frames
            require(frames.size <= maxFrames) { "Export would exceed the $maxFrames frame limit; no frames were exported" }
            val required = snapshot.second.width.toLong() * snapshot.second.height * 4L * frames.size
            require(required <= Runtime.getRuntime().maxMemory() / 4) { "Animation is too large to export at this size on this device" }
            return withContext(Dispatchers.Default) {
                frames.indices.map { index ->
                    coroutineContext.ensureActive()
                    renderFrozen(snapshot.first.compositeLayers(index), snapshot.second)
                }
            }
        }

        /** Gallery images and batch composites use the same persistent frame roles as the editor. */
        private fun Snapshot.compositeLayers(index: Int): List<LayerData> =
            AnimationPlayback.compositeIndices(frames.map { it.id }, animation, index).flatMap { frames[it].layers }

        override suspend fun compositeFrame(
            index: Int,
            transparentBackground: Boolean,
        ): PixelBuffer? {
            val snapshot =
                withState {
                    val frame = frameList.getOrNull(index) ?: return@withState null
                    markRastersShared()
                    withPinnedFrames(index, frame.layers, frameList.map { it.layers }, frameList.map { it.id }, animationSettings)
                        .map { it.snapshotCopy() } to renderSettings()
                } ?: return null
            return withContext(Dispatchers.Default) {
                renderFrozen(snapshot.first, snapshot.second, transparentBackground = transparentBackground)
            }
        }

        override suspend fun compositeOnionFrame(index: Int): PixelBuffer? {
            val snapshot =
                withState {
                    val frame = frameList.getOrNull(index) ?: return@withState null
                    if (frame.id in animationSettings.hiddenFrameIds) return@withState null
                    markRastersShared()
                    frame.layers.map { it.snapshotCopy() } to renderSettings()
                } ?: return null
            return withContext(Dispatchers.Default) {
                renderFrozen(snapshot.first, snapshot.second, transparentBackground = true)
            }
        }

        override suspend fun compositeBuffer(
            includeHidden: Boolean,
            applyAdjustments: Boolean,
        ): PixelBuffer? = composite(includeHidden, applyAdjustments, includePrivate = true)

        override suspend fun compositeWithoutPrivateLayers(): PixelBuffer? =
            composite(includeHidden = false, applyAdjustments = true, includePrivate = false)

        override suspend fun copyMergedSelection(): CanvasClipboardSnapshot {
            val (frozen, selection) =
                withState {
                    val selected = activeSelection
                    require(selected == null || selected.isActive()) { "Nothing is selected" }
                    captureComposite(includePrivate = true) to selected?.copy()
                }
            val (layers, document) = frozen
            return withContext(clipboardDispatcher) {
                val rendered = renderFrozen(layers, document)
                val copied = if (selection == null) rendered else SelectionClipboard.extract(rendered, selection)
                CanvasClipboardSnapshot(copied, layers.any { it.isPrivate && it.isVisible })
            }
        }

        private suspend fun composite(
            includeHidden: Boolean,
            applyAdjustments: Boolean,
            includePrivate: Boolean,
        ): PixelBuffer? {
            val snapshot = withState { captureComposite(includePrivate) }
            return withContext(Dispatchers.Default) { renderFrozen(snapshot.first, snapshot.second, includeHidden, applyAdjustments) }
        }

        private fun captureComposite(includePrivate: Boolean): Pair<List<LayerData>, RenderSettings> {
            markRastersShared()
            return withPinnedFrames(activeFrame, currentLayers(), frameList.map { it.layers }, frameList.map { it.id }, animationSettings)
                .filter { includePrivate || !it.isPrivate }
                .map { it.snapshotCopy() } to renderSettings()
        }

        /** [region] limits rendering to part of the canvas; its layers then hold cropped pixels. */
        private data class PreviewSnapshot(
            val layers: List<LayerData>,
            val document: RenderSettings,
            val strokes: List<Stroke>,
            val destinations: Map<Long, StrokeDestination>,
            val selection: SelectionMask?,
            val symmetry: SymmetryEngine.Settings,
            val region: IntBounds? = null,
            /** Each layer's whole pixels in canvas coordinates, kept when [layers] are cropped. */
            val fullRasters: Map<Long, PixelBuffer?> = emptyMap(),
        )

        private val previewCache = PreviewCache()
        private val previewMutex = Mutex()

        /** Strokes being drawn live (one per mirrored copy), by stroke id; guarded by [liveLock]. */
        private val liveStrokes = HashMap<Long, List<StrokeRasterizer.LiveStroke>>()
        private val liveLock = Any()

        /** First-point identity also excludes old preview snapshots after a document reuses an id. */
        private val cacheableStrokes = ConcurrentHashMap<Long, StrokePoint>()

        /** The layers below the one being painted, composited once per tile while a stroke goes on. */
        private val belowCache =
            TileCache(
                maxBytes =
                    minOf(
                        TileCache.DEFAULT_MAX_BYTES,
                        (Runtime.getRuntime().maxMemory() / BELOW_CACHE_HEAP_SHARE).coerceAtLeast(1L),
                    ),
            )

        private class PreviewRequest(
            val snapshot: PreviewSnapshot,
            val key: PreviewCache.Key?,
            val damage: PreviewCache.Damage?,
            val below: List<Any?>?,
        )

        /** A live stroke can become ineligible after the preview snapshot was taken. */
        private class FullWetPreviewRequired : RuntimeException("Wet pickup requires the complete layer", null, false, false)

        /**
         * Identifies the layers below the one a single stroke in progress paints — or, with no stroke
         * in progress, below [changedLayer], the one layer just edited (a stroke being committed) —
         * or null when the preview cannot keep them aside: several strokes, mask strokes, a layer
         * inside a group or clipping to the layer below, or pinned animation frames. Starts with
         * the painted layer's id.
         */
        private fun belowKey(changedLayer: Long?): List<Any?>? {
            val stroke = activeStrokes.keys.singleOrNull()
            if (stroke == null) return changedLayer?.let { if (activeStrokes.isEmpty()) belowKeyFor(it) else null }
            if ((strokeDestinations[stroke] ?: StrokeDestination.LAYER) != StrokeDestination.LAYER) return null
            return strokeLayerIds[stroke]?.let(::belowKeyFor)
        }

        private fun belowKeyFor(layerId: Long): List<Any?>? {
            val layers = currentLayers()
            val index = layers.indexOfFirst { it.id == layerId }
            val layer = layers.getOrNull(index) ?: return null
            if (layer.parentGroupId != null || layer.isClippingMask) return null
            if (withPinnedFrames(activeFrame, layers, frameList.map { it.layers }, frameList.map { it.id }, animationSettings).size !=
                layers.size
            ) {
                return null
            }

            fun id(value: Any?) = System.identityHashCode(value)
            return listOf(
                layerId,
                canvasWidth,
                canvasHeight,
                id(layers),
                physicalLightAngle,
                physicalLightElevation,
                physicalImpastoDepth,
            ) +
                layers.take(index).map { listOf(id(it), id(it.raster), id(it.mask), id(it.physicalPlane), it.strokes.size) }
        }

        private fun takePreviewSnapshot(provisional: Boolean = true): PreviewSnapshot {
            markRastersShared()
            val current =
                currentLayers().map { layer ->
                    layer.snapshotCopy().also { copy ->
                        pendingEdits.values.firstOrNull { provisional && it.layer === layer }?.let { pending ->
                            copy.raster = pending.session.buffer.copy()
                            if (pending.session.geometricPreview) {
                                // Never light the moved pixels with an unmoved physical plane.
                                copy.physicalPlane = pending.session.transformedPhysical?.plane
                            }
                        }
                    }
                }
            // Only the pinned background and foreground frames need copies of their own.
            val layers =
                withPinnedFrames(
                    activeFrame,
                    current,
                    frameList.map { it.layers },
                    frameList.map { it.id },
                    animationSettings,
                ).map { layer ->
                    if (current.any { it === layer }) layer else layer.snapshotCopy()
                }
            return PreviewSnapshot(
                layers,
                renderSettings(),
                if (provisional) activeStrokes.keys.mapNotNull { activeStroke(it) } else emptyList(),
                strokeDestinations.toMap(),
                activeSelection?.copy(),
                symmetrySettings,
                fullRasters = layers.associate { it.id to it.raster },
            )
        }

        /**
         * Identifies everything a preview shows except strokes in progress, or null when only a full
         * composite is exact: pixel sessions in progress, filter layers, feathered masks and layer
         * effects reach beyond the pixels they cover.
         */
        private fun previewKey(snapshot: PreviewSnapshot): PreviewCache.Key? {
            val layers = currentLayers()
            val selection = activeSelection
            val local =
                pendingEdits.keys.all { it in damageTrackedSessions } &&
                    !requiresFullWetPreview(snapshot) &&
                    (selection == null || (selection.width == canvasWidth && selection.height == canvasHeight)) &&
                    layers.none { it.filterType != null || it.maskFeather > 0f || it.effects != null } &&
                    layers.all { canvasSized(it.raster) && canvasSized(it.mask) }
            if (!local) return null

            fun id(value: Any?) = System.identityHashCode(value)

            // While a tracked session is open the preview shows its buffer, which changes only where reported.
            val sessionBuffers = pendingEdits.values.associate { it.layer.id to it.session.buffer }
            val document = listOf(id(layers), canvasWidth, canvasHeight, id(selection), symmetrySettings)
            return PreviewCache.Key(
                document,
                layers.associate { it.id to listOf(id(it), id(sessionBuffers[it.id] ?: it.raster), id(it.mask)) },
            )
        }

        /**
         * A replayed wet stroke needs every earlier pickup along its path, including samples outside
         * the damage crop. Only a live stroke can retain that history while reading the full source.
         */
        private fun requiresFullWetPreview(snapshot: PreviewSnapshot): Boolean {
            if (snapshot.layers.any { layer -> layer.strokes.any(::samplesCanvas) }) return true
            val paintedLayers = HashSet<Long>()
            for (stroke in snapshot.strokes) {
                val destination = snapshot.destinations[stroke.id] ?: StrokeDestination.LAYER
                val layer = snapshot.layers.firstOrNull { it.id == stroke.layerId }
                if (layer != null && canReceiveStroke(layer, destination)) {
                    val preceded = layer.id in paintedLayers
                    if (destination == StrokeDestination.LAYER) paintedLayers.add(layer.id)
                    val mirrors = symmetryFor(layer, snapshot.symmetry).instanceCount()
                    val live = canUseLive(stroke, mirrors, layer, snapshot.document.width, snapshot.document.height)
                    val replay = preceded || destination.isMask || !live
                    if (samplesCanvas(stroke) && replay) {
                        return true
                    }
                }
            }
            return false
        }

        private fun samplesCanvas(stroke: Stroke): Boolean =
            !stroke.isEraser && (stroke.brushParams.picksUpCanvas || stroke.brushParams.dilution > 0f)

        private fun canvasSized(buffer: PixelBuffer?): Boolean =
            buffer == null || (buffer.width == canvasWidth && buffer.height == canvasHeight)

        override fun trackPreviewDamage(session: CanvasRepository.RasterEditSession) {
            if (pendingEdits[session.snapshotToken]?.session !== session) return
            damageTrackedSessions += session.snapshotToken
            // Show the whole session buffer once; after this only reported areas are redrawn.
            previewDamage = null
        }

        override fun markPreviewDamage(
            session: CanvasRepository.RasterEditSession,
            area: IntBounds,
        ) {
            if (session.snapshotToken !in damageTrackedSessions) return
            previewDamage = previewDamage?.plus(area, session.layerId)
        }

        override suspend fun compositePreview(): PixelBuffer? {
            val snapshot = withState { takePreviewSnapshot() }
            return withContext(Dispatchers.Default) { renderPreview(snapshot) }
        }

        override suspend fun compositeMaterial(
            channel: MaterialChannel,
            provisional: Boolean,
        ): PixelBuffer? {
            require(channel.isScalar) { "Use the artwork composite for color" }
            val snapshot =
                withState {
                    takePreviewSnapshot(provisional).takeIf { preview ->
                        preview.layers.any { it.materialChannel == channel }
                    }
                } ?: return null
            return withContext(Dispatchers.Default) { MaterialChannel.grayscale(renderPreview(snapshot, channel)) }
        }

        override suspend fun compositePreviewFrame(): CanvasRepository.PreviewFrame? =
            previewMutex.withLock {
                var delivered = false
                try {
                    nextPreviewFrame().also { delivered = true }
                } finally {
                    // Cancellation can also land while switching dispatchers after damage was consumed.
                    if (!delivered) {
                        previewCache.invalidate()
                        belowCache.reset()
                    }
                }
            }

        private suspend fun nextPreviewFrame(): CanvasRepository.PreviewFrame {
            val request =
                withState {
                    val damage = previewDamage
                    previewDamage = PreviewCache.Damage.NONE
                    val snapshot = takePreviewSnapshot()
                    PreviewRequest(snapshot, previewKey(snapshot), damage, belowKey(damage?.layers?.singleOrNull()))
                }
            val snapshot = request.snapshot
            val key = request.key
            val damage = request.damage
            return withContext(Dispatchers.Default) {
                val drawn =
                    snapshot.strokes.flatMap { stroke ->
                        val layer = snapshot.layers.firstOrNull { it.id == stroke.layerId }
                        val symmetry = symmetryFor(layer, snapshot.symmetry)
                        SymmetryEngine.mirrorStroke(stroke, snapshot.document.width, snapshot.document.height, symmetry)
                    }
                // A local preview where at most the painted layer changed: the layers below it come from the cache.
                val split = request.below?.first()
                val keepBelow = key != null && damage != null && damage.layers.all { it == split }
                try {
                    previewCache.frame(key, damage, drawn, snapshot.document.width, snapshot.document.height) { region ->
                        val below = request.below
                        if (region == null) {
                            belowCache.reset()
                            renderPreview(snapshot)
                        } else {
                            renderWithLightBorder(snapshot, region) { area ->
                                if (below != null && keepBelow) {
                                    renderOverBelow(snapshot, area, below)
                                } else {
                                    belowCache.reset()
                                    renderPreview(cropPreview(snapshot, area))
                                }
                            }
                        }
                    }
                } catch (_: FullWetPreviewRequired) {
                    // A cancelled or sealed stroke may lose live ownership while rendering.
                    // The cropped attempt has only touched private copies; restart the original
                    // snapshot with full pickup history and replace the whole cached frame.
                    belowCache.reset()
                    previewCache.frame(null, null, drawn, snapshot.document.width, snapshot.document.height) {
                        renderPreview(snapshot)
                    }
                }
            }
        }

        /** Raking light samples adjacent heights. A crop edge is only a true edge at the document boundary. */
        private inline fun renderWithLightBorder(
            snapshot: PreviewSnapshot,
            region: IntBounds,
            render: (IntBounds) -> PixelBuffer,
        ): PixelBuffer {
            val document = snapshot.document
            if (document.physicalImpastoDepth <= 0f || snapshot.layers.none { it.physicalPlane != null }) return render(region)
            val area = region.inflated(1).clamped(document.width, document.height)
            val pixels = render(area)
            if (area == region) return pixels
            return pixels.crop(
                IntBounds(region.left - area.left, region.top - area.top, region.right - area.left, region.bottom - area.top),
            )
        }

        private suspend fun renderPreview(
            snapshot: PreviewSnapshot,
            channel: MaterialChannel = MaterialChannel.COLOR,
        ): PixelBuffer {
            val strokesByLayer = snapshot.strokes.groupBy { it.layerId }
            for (layer in snapshot.layers) {
                coroutineContext.ensureActive()
                val active = strokesByLayer[layer.id] ?: continue
                paintPreviewStrokes(layer, active, snapshot)
            }
            val region =
                snapshot.region ?: return renderFrozen(
                    snapshot.layers,
                    snapshot.document,
                    transparentBackground = true,
                    materialChannel = channel,
                )
            return renderFrozen(
                snapshot.layers,
                snapshot.document.copy(width = region.width, height = region.height),
                transparentBackground = true,
                origin = region,
                materialChannel = channel,
            )
        }

        /**
         * [renderPreview] for [region], starting from the cached composite of the layers below the
         * painted one (first in [below]) and compositing only that layer and those above it.
         */
        private suspend fun renderOverBelow(
            snapshot: PreviewSnapshot,
            region: IntBounds,
            below: List<Any?>,
        ): PixelBuffer {
            val split = snapshot.layers.indexOfFirst { it.id == below.first() }
            if (split < 0) {
                belowCache.reset()
                return renderPreview(cropPreview(snapshot, region))
            }
            val document = snapshot.document
            val lower = snapshot.copy(layers = snapshot.layers.subList(0, split), strokes = emptyList(), selection = null)
            val context = coroutineContext
            val target =
                belowCache.read(below, document.width, document.height, region) { tile ->
                    context.ensureActive()
                    renderWithLightBorder(lower, tile) { area ->
                        renderFrozen(
                            cropPreview(lower, area).layers,
                            document.copy(width = area.width, height = area.height),
                            transparentBackground = true,
                            origin = area,
                        )
                    }
                }
            val upper = cropPreview(snapshot.copy(layers = snapshot.layers.subList(split, snapshot.layers.size)), region)
            val strokesByLayer = upper.strokes.groupBy { it.layerId }
            for (layer in upper.layers) {
                coroutineContext.ensureActive()
                val active = strokesByLayer[layer.id] ?: continue
                paintPreviewStrokes(layer, active, upper)
            }
            val compositor = Compositor(StrokeRasterizer(region.left, region.top))
            try {
                compositor.compositeOnto(
                    target,
                    upper.layers.mapIndexed { index, layer ->
                        Compositor.LayerInput(
                            layer.toDomain(split + index),
                            layer.raster,
                            layer.strokes.toList(),
                            layer.mask,
                            physicalPlane = layer.physicalPlane,
                        )
                    },
                    Compositor.Options(
                        physicalLightAngle = document.physicalLightAngle,
                        physicalLightElevation = document.physicalLightElevation,
                        physicalImpastoDepth = document.physicalImpastoDepth,
                    ),
                )
            } finally {
                compositor.release()
            }
            return target
        }

        /** The same preview limited to [region]: layers hold cropped pixels and shifted strokes. */
        private fun cropPreview(
            snapshot: PreviewSnapshot,
            region: IntBounds,
        ): PreviewSnapshot {
            val dx = -region.left.toFloat()
            val dy = -region.top.toFloat()
            val layers =
                snapshot.layers.map { layer ->
                    layer.snapshotCopy().also { copy ->
                        copy.raster = layer.raster?.crop(region)
                        copy.mask = layer.mask?.crop(region)
                        // Relief and wetness must be those of the same region, in the region's own coordinates.
                        copy.physicalPlane =
                            layer.physicalPlane?.cropped(region.left, region.top, region.width, region.height)?.takeIf { !it.isEmpty() }
                        copy.strokes.clear()
                        layer.strokes.mapTo(copy.strokes) { PreviewCache.translate(it, dx, dy) }
                    }
                }
            val selection =
                snapshot.selection?.let { mask ->
                    SelectionMask(region.width, region.height).also { cropped ->
                        for (y in 0 until region.height) {
                            val from = (region.top + y) * mask.width + region.left
                            System.arraycopy(mask.coverage, from, cropped.coverage, y * region.width, region.width)
                        }
                    }
                }
            return snapshot.copy(layers = layers, selection = selection, region = region)
        }

        /**
         * Paints [stroke] (with its [mirrors]) on [layer]'s preview pixels from its live state: only
         * dabs added since the last frame are stamped. False when the stroke must be redrawn whole.
         */
        private fun paintLive(
            layer: LayerData,
            stroke: Stroke,
            mirrors: List<Stroke>,
            snapshot: PreviewSnapshot,
        ): Boolean {
            val document = snapshot.document
            val region = snapshot.region
            synchronized(liveLock) {
                val lives = liveFor(stroke, mirrors, layer, document.width, document.height) ?: return false
                val base = layer.raster
                // Only cropPreview sets region; its raster is already private to this render.
                // Full snapshots still share repository/history pixels and must copy them.
                // Wet pickup reads snapshot.fullRasters, which retains the unchanged full source.
                val target =
                    when {
                        base == null -> PixelBuffer(region?.width ?: document.width, region?.height ?: document.height)
                        region != null -> base
                        else -> base.copy()
                    }
                val rasterizer = StrokeRasterizer(region?.left ?: 0, region?.top ?: 0)
                try {
                    mirrors.zip(lives).forEach { (mirror, live) ->
                        rasterizer.drawLive(target, live, mirror, snapshot.fullRasters[layer.id], layer.isAlphaLocked, snapshot.selection)
                    }
                } finally {
                    rasterizer.release()
                }
                layer.raster = target
                layer.strokes.clear()
            }
            return true
        }

        /**
         * The live copies of [stroke] (one per mirror) on a [width] × [height] canvas, started on
         * first use; null when it has to be redrawn whole: a brush whose dabs depend on the finished
         * stroke, older vector strokes still on [layer], wet mix across mirrors, or too little memory.
         * Call with [liveLock] held.
         */
        private fun liveFor(
            stroke: Stroke,
            mirrors: List<Stroke>,
            layer: LayerData,
            width: Int,
            height: Int,
        ): List<StrokeRasterizer.LiveStroke>? {
            if (!canUseLive(stroke, mirrors.size, layer, width, height)) return null
            val lives =
                liveStrokes.getOrPut(stroke.id) {
                    val starter = StrokeRasterizer()
                    mirrors.map { starter.startLive(it, width, height) }
                }
            return lives.takeIf { it.size == mirrors.size }
        }

        /** Shared by regional-preview planning and the actual live-buffer allocation. */
        private fun canUseLive(
            stroke: Stroke,
            mirrorCount: Int,
            layer: LayerData,
            width: Int,
            height: Int,
        ): Boolean =
            cacheableStrokes[stroke.id] === stroke.points.firstOrNull() &&
                StrokeRasterizer.canDrawLive(stroke) &&
                layer.strokes.isEmpty() &&
                (mirrorCount == 1 || !samplesCanvas(stroke)) &&
                width.toLong() * height * BYTES_PER_PIXEL * mirrorCount <= Runtime.getRuntime().maxMemory() / LIVE_HEAP_SHARE

        private fun paintPreviewStrokes(
            layer: LayerData,
            active: List<Stroke>,
            snapshot: PreviewSnapshot,
        ) {
            var precedingPaint = false
            for (stroke in active) {
                val destination = snapshot.destinations[stroke.id] ?: StrokeDestination.LAYER
                if (canReceiveStroke(layer, destination)) {
                    val needsPreviousPaint =
                        precedingPaint && (stroke.brushParams.picksUpCanvas || stroke.brushParams.dilution > 0f)
                    precedingPaint = precedingPaint || destination == StrokeDestination.LAYER
                    paintPreviewStroke(layer, stroke, destination, snapshot, needsPreviousPaint)
                }
            }
        }

        private fun paintPreviewStroke(
            layer: LayerData,
            stroke: Stroke,
            destination: StrokeDestination,
            snapshot: PreviewSnapshot,
            needsPreviousPaint: Boolean,
        ) {
            val region = snapshot.region
            val mirrors =
                SymmetryEngine.mirrorStroke(
                    stroke,
                    snapshot.document.width,
                    snapshot.document.height,
                    symmetryFor(layer, snapshot.symmetry),
                )
            if (destination == StrokeDestination.LAYER) {
                // A live buffer samples the committed source, which omits preceding provisional
                // segments. Rebuild this dependent stroke against the pixels just painted above.
                if (needsPreviousPaint) {
                    synchronized(liveLock) {
                        if (cacheableStrokes[stroke.id] === stroke.points.firstOrNull()) liveStrokes.remove(stroke.id)
                    }
                }
                if (!needsPreviousPaint && paintLive(layer, stroke, mirrors, snapshot)) return
            }
            if (region != null && samplesCanvas(stroke)) throw FullWetPreviewRequired()
            // Shift the mirrored strokes into the region being rendered.
            val incoming =
                mirrors.map { if (region == null) it else PreviewCache.translate(it, -region.left.toFloat(), -region.top.toFloat()) }
            val pixels =
                LayerStrokeRenderer.render(
                    if (destination.isMask) layer.mask else layer.raster,
                    if (destination.isMask) emptyList() else layer.strokes.toList(),
                    incoming,
                    region?.width ?: snapshot.document.width,
                    region?.height ?: snapshot.document.height,
                    !destination.isMask && layer.isAlphaLocked,
                    snapshot.selection,
                    originX = region?.left ?: 0,
                    originY = region?.top ?: 0,
                )
            if (destination.isMask) {
                layer.mask = pixels
            } else {
                layer.raster = pixels
                layer.strokes.clear()
            }
        }

        override suspend fun exportSnapshot(
            allFrames: Boolean,
            includeHidden: Boolean,
            includeLayers: Boolean,
            preserveLayerMasks: Boolean,
            animationPlayback: Boolean,
            includeMaterials: Boolean,
            animationLoopOverride: Boolean?,
        ): CanvasExportSnapshot {
            require(!animationPlayback || allFrames) { "Animation playback requires an all-frame snapshot" }
            val frozen = withState { Triple(currentSnapshot(), renderSettings(), activeSelection?.copy()) }
            val snapshot = frozen.first
            val frameLayers = snapshot.frames.map { it.layers }
            val frameIds = snapshot.frames.map { it.id }
            val playback = animationLoopOverride?.let { snapshot.animation.copy(loop = it) } ?: snapshot.animation
            val requested =
                when {
                    animationPlayback -> AnimationPlayback.cycleIndices(frameIds, playback)
                    allFrames -> snapshot.frames.indices.toList()
                    else -> listOf(snapshot.activeFrame)
                }
            require(requested.isNotEmpty()) { "No visible animated frames in the playback range" }
            // Resolve the clip before budgeting or rendering. Pins remain available as sources,
            // while reverse ping-pong samples reuse the forward pass's pixels instead of allocating.
            val sourceIndices = requested.distinct()
            val frames = sourceIndices.map { snapshot.frames[it] }
            val renderedIndex = sourceIndices.withIndex().associate { it.value to it.index }
            // The editable stack must describe the same artwork as the flattened preview, including
            // every visible pinned background and foreground frame, their folders and their masks.
            val sourceLayers =
                withPinnedFrames(
                    sourceIndices.first(),
                    frames.first().layers,
                    frameLayers,
                    frameIds,
                    snapshot.animation,
                )
            val materialChannels = sourceLayers.map { it.materialChannel }.filter { it.isScalar }.distinct()
            val colorIds = LayerGroups.channelIds(sourceLayers.mapIndexed { index, data -> data.toDomain(index) }, MaterialChannel.COLOR)
            val selectedLayers =
                sourceLayers.filter {
                    it.id in colorIds && !it.isReference && (includeHidden || it.isVisible)
                }
            val maskCount = if (includeLayers && preserveLayerMasks) selectedLayers.count { it.mask != null } else 0
            val buffers =
                frames.size + (if (includeLayers) selectedLayers.size else 0) + maskCount +
                    (if (includeMaterials) materialChannels.size * 2 else 0)
            val bytes = snapshot.width.toLong() * snapshot.height * 4L * (buffers + 2)
            require(bytes <= Runtime.getRuntime().maxMemory() / 3) { "This export is too large for the available memory" }
            return withContext(Dispatchers.Default) {
                val renderer = Compositor(StrokeRasterizer())
                try {
                    val layerMasks = mutableMapOf<Long, PixelBuffer>()
                    val layerPixels =
                        if (!includeLayers) {
                            emptyList()
                        } else {
                            selectedLayers.mapIndexedNotNull { index, data ->
                                val layer = data.toDomain(index)
                                // Layer effects render after masking. Keep that appearance baked until
                                // those effects themselves have a native PSD representation.
                                val independentMask = data.mask?.takeIf { preserveLayerMasks && layer.effects == null }
                                if (independentMask != null) {
                                    layerMasks[layer.id] =
                                        LayerMaskExport.capture(renderer, layer, independentMask, snapshot.width, snapshot.height)
                                }
                                val input =
                                    Compositor.LayerInput(
                                        layer,
                                        data.raster,
                                        data.strokes.toList(),
                                        if (independentMask == null) data.mask else null,
                                        physicalPlane = data.physicalPlane,
                                    )
                                val pixels =
                                    renderer.renderLayerContent(
                                        input,
                                        snapshot.width,
                                        snapshot.height,
                                        options =
                                            Compositor.Options(
                                                physicalLightAngle = frozen.second.physicalLightAngle,
                                                physicalLightElevation = frozen.second.physicalLightElevation,
                                                physicalImpastoDepth = frozen.second.physicalImpastoDepth,
                                            ),
                                    )
                                        ?: return@mapIndexedNotNull null
                                layer to pixels
                            }
                        }
                    CanvasExportSnapshot(
                        frames =
                            frames.mapIndexed { position, frame ->
                                coroutineContext.ensureActive()
                                val index = sourceIndices[position]
                                val shown =
                                    withPinnedFrames(
                                        index,
                                        frame.layers,
                                        frameLayers,
                                        frameIds,
                                        snapshot.animation,
                                    )
                                renderFrozen(shown, frozen.second, includeHidden, transparentBackground = true)
                            },
                        delaysMs = frames.map { it.durationMs },
                        layers = layerPixels,
                        selection = frozen.third,
                        hasAdjustmentLayers = selectedLayers.any { it.adjustmentType != null || it.filterType != null },
                        groups =
                            sourceLayers.mapIndexedNotNull { index, data ->
                                data.takeIf { it.isGroup && it.id in colorIds }?.toDomain(index)
                            },
                        frameIds = frames.map { it.id },
                        animation = snapshot.animation,
                        layerMasks = layerMasks,
                        frameOrder = requested.map(renderedIndex::getValue),
                        materialMaps =
                            if (includeMaterials) {
                                materialChannels.associateWith { channel ->
                                    MaterialChannel.grayscale(
                                        renderFrozen(
                                            sourceLayers,
                                            frozen.second,
                                            includeHidden,
                                            transparentBackground = true,
                                            materialChannel = channel,
                                        ),
                                    )
                                }
                            } else {
                                emptyMap()
                            },
                        hasMaterialLayers = snapshot.frames.any { frame -> frame.layers.any { it.materialChannel.isScalar } },
                    )
                } finally {
                    renderer.release()
                }
            }
        }

        override suspend fun layerBuffers(): List<Pair<Layer, PixelBuffer>> =
            withState {
                markRastersShared()
                currentLayers().mapIndexedNotNull { index, data ->
                    if (data.materialChannel.isScalar) return@mapIndexedNotNull null
                    val buffer =
                        data.raster?.copy() ?: run {
                            if (data.strokes.isEmpty()) return@mapIndexedNotNull null
                            strokeRasterizer().rasterize(data.strokes, canvasWidth, canvasHeight)
                        }
                    data.toDomain(index) to buffer
                }
            }

        /**
         * [layers] of frame [index] with Animation Assist's background frame below and foreground
         * frame above, as every other frame shows them during playback and in exports.
         */
        private fun withPinnedFrames(
            index: Int,
            layers: List<LayerData>,
            frames: List<List<LayerData>>,
            frameIds: List<Long>,
            settings: AnimationSettings,
        ): List<LayerData> =
            AnimationPlayback.compositeIndices(frameIds, settings, index).flatMap { source ->
                if (source == index) layers else frames[source]
            }

        private fun renderFrozen(
            layers: List<LayerData>,
            document: RenderSettings,
            includeHidden: Boolean = false,
            applyAdjustments: Boolean = true,
            transparentBackground: Boolean = false,
            origin: IntBounds? = null,
            materialChannel: MaterialChannel = MaterialChannel.COLOR,
        ): PixelBuffer {
            val localCompositor = Compositor(StrokeRasterizer(origin?.left ?: 0, origin?.top ?: 0))
            return try {
                localCompositor.composite(
                    layers.mapIndexed { index, layer ->
                        Compositor.LayerInput(
                            layer.toDomain(index),
                            layer.raster,
                            layer.strokes.toList(),
                            layer.mask,
                            physicalPlane = layer.physicalPlane,
                        )
                    },
                    document.width,
                    document.height,
                    if (transparentBackground) {
                        0
                    } else if (materialChannel.isScalar) {
                        materialChannel.defaultColor()
                    } else {
                        document.backgroundColor
                    },
                    Compositor.Options(
                        includeHiddenLayers = includeHidden,
                        applyAdjustments = applyAdjustments,
                        materialChannel = materialChannel,
                        physicalLightAngle = document.physicalLightAngle,
                        physicalLightElevation = document.physicalLightElevation,
                        physicalImpastoDepth = document.physicalImpastoDepth,
                    ),
                )
            } finally {
                localCompositor.release()
            }
        }

        override suspend fun getCanvasBitmap(): ByteArray? {
            val composite = compositeBuffer() ?: return null
            return withContext(Dispatchers.Default) {
                ByteArrayOutputStream().use { out ->
                    val bitmap = BitmapPixelBridge.toBitmap(composite)
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    bitmap.recycle()
                    out.toByteArray()
                }
            }
        }

        override fun getCanvasSize(): CanvasSize = CanvasSize(canvasWidth, canvasHeight, canvasDpi)

        override fun getBackgroundColor(): Int = backgroundColor

        override fun observeCanvasInvalidation(): Flow<CanvasInvalidationEvent> = invalidationFlow

        // -----------------------------------------------------------------------------------------
        // Undo / redo
        // -----------------------------------------------------------------------------------------

        override fun undo(): Boolean = undo(requireRedo = false)

        override fun undoForShapeEdit(): Boolean = undo(requireRedo = true)

        private fun undo(requireRedo: Boolean): Boolean {
            // An undo request always ends the current slider gesture, even with empty history.
            layerParameterGesture = null
            opacityRun = null
            if (undoStack.isEmpty()) return false
            val current = currentSnapshot()
            // Trimming prefers the newest redo, but a single state larger than the whole
            // allowance would be discarded too. A cancelled shape edit would then lose its stroke.
            if (requireRedo && historyBufferBytes(sequenceOf(current)) > rasterBudget.historyBytes) return false
            val snapshot = undoStack.removeLast()
            historyMark++
            historyPosition--
            redoStack.addLast(current)
            restore(snapshot)
            trimHistory(redoStack)
            dirty = true
            emitAsync(CanvasInvalidationEvent.Full)
            return true
        }

        override fun redo(): Boolean {
            layerParameterGesture = null
            opacityRun = null
            val snapshot = redoStack.removeLastOrNull() ?: return false
            historyMark++
            historyPosition++
            undoStack.addLast(currentSnapshot())
            restore(snapshot)
            trimHistory(undoStack)
            dirty = true
            emitAsync(CanvasInvalidationEvent.Full)
            return true
        }

        private fun pushUndo() {
            layerParameterGesture = null
            undoPushes++
            historyMark++
            historyPosition++
            redoStack.clear()
            undoStack.addLast(currentSnapshot())
            trimHistory(undoStack)
            // Any buffer captured by a snapshot is now shared and must be copied before the next
            // in-place edit (masks are painted in place; layer pixels clone on `beginRasterEdit`;
            // physical planes diffuse in place).
            allLayers().forEach { it.markShared() }
        }

        /** Keeps the nearest states in either direction, preferring the inverse of the last action. */
        private fun trimHistory(preferred: ArrayDeque<Snapshot>) {
            while (undoStack.size + redoStack.size > MAX_HISTORY || historyBufferBytes() > rasterBudget.historyBytes) {
                val discard =
                    when {
                        undoStack.isEmpty() -> redoStack
                        redoStack.isEmpty() -> undoStack
                        undoStack.size > redoStack.size -> undoStack
                        redoStack.size > undoStack.size -> redoStack
                        preferred === undoStack -> redoStack
                        else -> undoStack
                    }
                // A complete snapshot may exceed the allowance by itself. In that case history
                // is unavailable for this edit; keeping one oversized entry would defeat the cap.
                discard.removeFirst()
            }
        }

        private fun historyBufferBytes(snapshots: Sequence<Snapshot> = sequenceOf(undoStack, redoStack).flatten()): Long {
            val accounting = CanvasBufferAccounting()
            snapshots.forEach { snapshot ->
                accounting.includeSelection(snapshot.selection)
                snapshot.savedSelections.forEach(accounting::includeSelection)
                snapshot.frames.forEach { frame ->
                    frame.layers.forEach { layer ->
                        accounting.includeRaster(layer.raster)
                        accounting.includeRaster(layer.mask)
                        accounting.includePhysical(layer.physicalPlane)
                    }
                }
            }
            return accounting.bytes
        }

        private data class FrameSnapshot(
            val id: Long,
            val name: String,
            val durationMs: Int,
            val activeLayerId: Long,
            val layers: List<LayerData>,
            val isKeyframe: Boolean,
        )

        private data class Snapshot(
            val frames: List<FrameSnapshot>,
            val activeFrame: Int,
            val activeLayerId: Long,
            val width: Int,
            val height: Int,
            val dpi: Int,
            val backgroundColor: Int,
            val animation: AnimationSettings,
            val colorProfile: ColorProfile = ColorProfile.SRGB,
            /** Shared, not copied: the selection is replaced on change and never edited in place. */
            val selection: SelectionMask? = null,
            val savedSelections: List<SelectionMask>,
        )

        /**
         * Marks every mask as shared so the next in-place mask paint clones it first. Called after a
         * snapshot (undo entry) or a duplicate, both of which hand out references to the same buffer.
         */
        private fun markRastersShared() {
            allLayers().forEach { it.markShared() }
        }

        /**
         * A snapshot shares pixel buffers with the live document (copy-on-write). Layer *objects* are
         * copied, but their `raster`/`mask` references point at the same buffers until an edit clones
         * them, which is what keeps undo cheap.
         */
        private fun currentSnapshot(): Snapshot =
            Snapshot(
                frames =
                    frameList.map { frame ->
                        FrameSnapshot(
                            id = frame.id,
                            name = frame.name,
                            durationMs = frame.durationMs,
                            activeLayerId = frame.activeLayerId,
                            layers = frame.layers.map { it.snapshotCopy() },
                            isKeyframe = frame.isKeyframe,
                        )
                    },
                activeFrame = activeFrame,
                activeLayerId = activeLayerId(),
                width = canvasWidth,
                height = canvasHeight,
                dpi = canvasDpi,
                backgroundColor = backgroundColor,
                animation = animationSettings,
                colorProfile = colorProfile,
                selection = activeSelection,
                savedSelections = savedSelectionSlots,
            ).also { markRastersShared() }

        private fun restore(snapshot: Snapshot) {
            frameList =
                snapshot.frames
                    .map { frame ->
                        FrameData(
                            id = frame.id,
                            name = frame.name,
                            durationMs = frame.durationMs,
                            layers = frame.layers.map { it.snapshotCopy() }.toMutableList(),
                            activeLayerId = frame.activeLayerId,
                            isKeyframe = frame.isKeyframe,
                        )
                    }.toMutableList()
            activeFrame = snapshot.activeFrame.coerceIn(0, frameList.lastIndex.coerceAtLeast(0))
            setActiveLayerId(snapshot.activeLayerId)
            canvasWidth = snapshot.width
            canvasHeight = snapshot.height
            canvasDpi = snapshot.dpi
            colorProfile = snapshot.colorProfile
            backgroundColor = snapshot.backgroundColor
            animationSettings = snapshot.animation.withOnionLookOf(animationSettings)
            editRun = null
            pendingEdits.clear()
            damageTrackedSessions.clear()
            pendingSelection = null
            // Selection snapshots are immutable internally; public read/write boundaries copy.
            activeSelection = snapshot.selection
            savedSelectionSlots = snapshot.savedSelections
            activeStrokes.clear()
            cacheableStrokes.clear()
            synchronized(liveLock) { liveStrokes.clear() }
            strokeBrushParams.clear()
            strokeLayerIds.clear()
            cancelStrokeCopies()
            strokeErasers.clear()
            strokeSecondaries.clear()
            strokeDestinations.clear()
            dirtyRasters.addAll(allLayers().map { it.id })
            syncTimeline()
        }

        fun hasUnsavedChangesFor(projectId: Long): Boolean = dirty && currentProjectId == projectId

        // -----------------------------------------------------------------------------------------
        // Internals
        // -----------------------------------------------------------------------------------------

        private fun strokeRasterizer(): StrokeRasterizer = StrokeRasterizer()

        private fun rawLayerPixels(
            layer: LayerData,
            width: Int,
            height: Int,
        ): PixelBuffer? =
            if (layer.strokes.isEmpty()) {
                layer.raster
            } else {
                LayerStrokeRenderer.render(layer.raster, layer.strokes, emptyList(), width, height, layer.isAlphaLocked, null)
            }

        private fun hasLayerCapacity(additional: Int): Boolean =
            frameList.sumOf { it.layers.size } <= ProjectStorage.MAX_LAYERS - additional &&
                nextLayerId > 0 &&
                nextLayerId <= Long.MAX_VALUE - additional

        /** Saved duplicates decode independently; count planes, not shared PixelBuffer identities. */
        private fun rasterPlanes(layers: List<LayerData>): Int =
            layers.sumOf { (if (it.raster != null) 1 else 0) + (if (it.mask != null) 1 else 0) + physicalPlaneEquivalents(it) }

        /**
         * A dense physical plane keeps three float arrays per pixel, three times a colour plane. Count the
         * allocated tiles in colour-plane units so watercolor and impasto layers cannot exceed the budget unseen.
         */
        private fun physicalPlaneEquivalents(layer: LayerData): Int = physicalPlaneEquivalents(layer.physicalPlane)

        // Replaced wet paint is credited exactly once. Other layers and frames, pending first
        // strokes, and each output colour raster must still fit when the document is reopened.
        private fun physicalReplacementBudget(targets: List<LayerData>): PhysicalRasterAdmission {
            val retained = retainedRasterPlanes() + newRasterPlanes(targets) - targets.sumOf { physicalPlaneEquivalents(it) }
            return PhysicalRasterAdmission(rasterBudget, canvasWidth, canvasHeight, retained)
        }

        private fun physicalEditTarget(layer: LayerData): PhysicalPaintPlane =
            physicalReplacementBudget(listOf(layer)).editTarget(layer.physicalPlane)

        private fun physicalPlaneEquivalents(plane: PhysicalPaintPlane?): Int {
            val bytes = plane?.estimatedBytes() ?: return 0
            val colourPlane = canvasWidth.toLong() * canvasHeight * Int.SIZE_BYTES
            return ((bytes + colourPlane - 1) / colourPlane).toInt()
        }

        /** Provisional first paint also reserves its eventual persisted plane until cancellation. */
        private fun reservedRasterLayers(): Set<Long> =
            pendingEdits.values.map { it.layer.id }.toSet() +
                activeStrokes.keys.filter { strokeDestinations[it]?.isMask != true }.mapNotNull(strokeLayerIds::get)

        private fun retainedRasterPlanes(): Int {
            val layers = allLayers()
            val reserved = reservedRasterLayers()
            return rasterPlanes(layers) + layers.count { it.raster == null && it.id in reserved }
        }

        private fun newRasterPlanes(layers: List<LayerData>): Int {
            val reserved = reservedRasterLayers()
            return layers.distinctBy { it.id }.count { it.raster == null && it.id !in reserved }
        }

        private fun canRasterize(layers: List<LayerData>): Boolean =
            rasterBudget.allows(canvasWidth, canvasHeight, retainedRasterPlanes() + newRasterPlanes(layers))

        private fun requireRasterTargets(layers: List<LayerData>) = requireRasterCapacity(newRasterPlanes(layers))

        private fun requireRasterCapacity(additional: Int) =
            rasterBudget.requireFits(canvasWidth, canvasHeight, retainedRasterPlanes() + additional)

        override fun canImportLayers(
            rasterPlanes: Int,
            layers: Int,
        ): Boolean {
            val retained = retainedRasterPlanes()
            return layers >= 0 &&
                hasLayerCapacity(layers) &&
                rasterPlanes in 0..(Int.MAX_VALUE - retained) &&
                rasterBudget.allows(canvasWidth, canvasHeight, retained + rasterPlanes)
        }

        private fun requireCanvasMemory(
            width: Int,
            height: Int,
        ) {
            require(rasterBudget.allowsCanvas(width, height)) {
                "This canvas is too large for this device; choose smaller dimensions"
            }
        }

        private fun scaleDown(
            buffer: PixelBuffer,
            maxSize: Int,
        ): PixelBuffer {
            val scale =
                minOf(
                    maxSize.toFloat() / buffer.width.coerceAtLeast(1),
                    maxSize.toFloat() / buffer.height.coerceAtLeast(1),
                ).coerceAtMost(1f)
            if (scale >= 1f) return buffer
            return buffer.scaled(
                (buffer.width * scale).roundToInt().coerceAtLeast(1),
                (buffer.height * scale).roundToInt().coerceAtLeast(1),
            )
        }

        private fun currentLayers(): MutableList<LayerData> = frameList[activeFrame.coerceIn(0, frameList.lastIndex)].layers

        private fun allLayers(): List<LayerData> = frameList.flatMap { it.layers }

        private fun layerById(layerId: Long): LayerData? = allLayers().firstOrNull { it.id == layerId }

        private fun activeLayerData(): LayerData? = currentLayers().firstOrNull { it.id == activeLayerId() }

        private fun activeLayerId(): Long {
            val frame = frameList.getOrNull(activeFrame) ?: return 0
            return frame.activeLayerId.takeIf { id -> frame.layers.any { it.id == id } }
                ?: frame.layers.firstOrNull()?.id
                ?: 0
        }

        private fun setActiveLayerId(layerId: Long) {
            if (activeLayerId() != layerId) {
                pendingSelection = null
                layerParameterGesture = null
                opacityRun = null
            }
            frameList.getOrNull(activeFrame)?.activeLayerId = layerId
        }

        private fun syncTimeline() {
            _timeline.value =
                AnimationTimeline.State(
                    frames = frames(),
                    activeIndex = activeFrame,
                    settings = animationSettings,
                )
        }

        private fun stateSnapshot(): CanvasState {
            val active = currentLayers()
            return CanvasState(
                id = currentProjectId,
                width = canvasWidth,
                height = canvasHeight,
                dpi = canvasDpi,
                backgroundColor = backgroundColor,
                layerIds = active.map { it.id },
                activeLayerId = activeLayerId(),
                zoom = 1f,
                offsetX = 0f,
                offsetY = 0f,
                rotation = 0f,
                frameCount = frameList.size,
                activeFrameIndex = activeFrame,
                hasUnsavedChanges = dirty,
            )
        }

        /** Rendering a preview never builds the timeline or compresses saved selection masks. */
        private data class RenderSettings(
            val width: Int,
            val height: Int,
            val backgroundColor: Int,
            val physicalLightAngle: Float,
            val physicalLightElevation: Float,
            val physicalImpastoDepth: Float,
        )

        private fun renderSettings(): RenderSettings =
            RenderSettings(canvasWidth, canvasHeight, backgroundColor, physicalLightAngle, physicalLightElevation, physicalImpastoDepth)

        private suspend fun savedDocument(
            snapshot: SaveSnapshot,
            frames: List<AnimationFrame>,
        ): CanvasDocument =
            CanvasDocument(
                width = snapshot.scene.width,
                height = snapshot.scene.height,
                dpi = snapshot.scene.dpi,
                colorProfile = snapshot.scene.colorProfile.name,
                trackedMs = snapshot.trackedMs,
                backgroundColor = snapshot.scene.backgroundColor,
                activeLayerId = snapshot.scene.activeLayerId,
                nextLayerId = snapshot.nextLayerId,
                layers = frames.first().layers,
                frames = frames,
                activeFrameIndex = snapshot.scene.activeFrame,
                animation = snapshot.scene.animation,
                savedSelections =
                    snapshot.scene.savedSelections.map {
                        coroutineContext.ensureActive()
                        SelectionMaskCodec.encode(it)
                    },
                savedAt = snapshot.savedAt,
                physicalLightAngle = snapshot.render.physicalLightAngle,
                physicalLightElevation = snapshot.render.physicalLightElevation,
                physicalImpastoDepth = snapshot.render.physicalImpastoDepth,
                tileMode = snapshot.tileMode,
            )

        override fun seamlessTileMode(): SeamlessTileMode = seamlessTileMode

        override fun setSeamlessTileMode(mode: SeamlessTileMode) {
            if (seamlessTileMode == mode) return
            seamlessTileMode = mode
            dirty = true
            emitAsync(CanvasInvalidationEvent.Full)
        }

        override fun physicalLightAngle(): Float = physicalLightAngle

        override fun physicalLightElevation(): Float = physicalLightElevation

        override fun physicalImpastoDepth(): Float = physicalImpastoDepth

        override fun setPhysicalLighting(
            angle: Float,
            elevation: Float,
            impastoDepth: Float,
        ) {
            val normalizedAngle = ((angle % 360f) + 360f) % 360f
            val clampedElevation = elevation.coerceIn(5f, 85f)
            val clampedDepth = impastoDepth.coerceIn(0f, 1f)
            if (physicalLightAngle == normalizedAngle &&
                physicalLightElevation == clampedElevation &&
                physicalImpastoDepth == clampedDepth
            ) {
                return
            }
            physicalLightAngle = normalizedAngle
            physicalLightElevation = clampedElevation
            physicalImpastoDepth = clampedDepth
            dirty = true
            emitAsync(CanvasInvalidationEvent.Full)
        }

        override fun hasActiveWetPaint(): Boolean =
            currentLayers().any { layer ->
                layer.isVisible && layer.physicalPlane?.hasActiveWetness() == true
            }

        private fun matchesFrozenPlanes(
            live: LayerData,
            frozen: LayerData?,
        ): Boolean =
            frozen != null &&
                live.raster === frozen.raster &&
                live.mask === frozen.mask &&
                live.physicalPlane === frozen.physicalPlane

        override suspend fun stepPhysicalDiffusion(
            gravityX: Float,
            gravityY: Float,
            diffusionRate: Float,
            evaporationRate: Float,
        ): Boolean =
            withState {
                var anyChanged = false
                var anyWetRemaining = false
                val wetCandidates =
                    currentLayers().filter { layer ->
                        layer.isVisible &&
                            !layer.isLocked &&
                            !layer.isGroup &&
                            layer.raster != null &&
                            layer.physicalPlane?.hasActiveWetness() == true
                    }
                wetCandidates.forEach { layer ->
                    val plane = checkNotNull(layer.physicalPlane)
                    val raster = checkNotNull(layer.raster)
                    val targetRaster = raster.copy()
                    val targetPlane = if (layer.physicalPlaneOwned) plane else plane.copy()
                    PhysicalPaintEngine.stepWatercolorDiffusion(
                        colorBuffer = targetRaster,
                        plane = targetPlane,
                        gravityX = gravityX,
                        gravityY = gravityY,
                        iterations = 1,
                    )
                    layer.raster = targetRaster
                    layer.rasterFile = null
                    layer.physicalPlane = targetPlane
                    layer.physicalPaintFile = null
                    layer.physicalPlaneOwned = true
                    dirtyRasters += layer.id
                    anyChanged = true
                    if (targetPlane.hasActiveWetness()) anyWetRemaining = true
                }
                if (anyChanged) {
                    dirty = true
                    emitAsync(CanvasInvalidationEvent.Full)
                }
                anyWetRemaining
            }

        override suspend fun dryPhysicalLayer(layerId: Long): Boolean =
            withState {
                val layer = currentLayers().firstOrNull { it.id == layerId } ?: return@withState false
                val plane = layer.physicalPlane ?: return@withState false
                if (!plane.hasActiveWetness()) return@withState false
                pushUndo()
                val dried = plane.copy()
                dried.dryAll()
                layer.physicalPlane = if (dried.isEmpty()) null else dried
                layer.physicalPaintFile = null
                layer.physicalPlaneOwned = true
                dirty = true
                emitAsync(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun dryAllPhysicalLayers(): Boolean =
            withState {
                val wetLayers = currentLayers().filter { it.physicalPlane?.hasActiveWetness() == true }
                if (wetLayers.isEmpty()) return@withState false
                pushUndo()
                wetLayers.forEach { layer ->
                    val dried = layer.physicalPlane?.copy()
                    dried?.dryAll()
                    layer.physicalPlane = if (dried == null || dried.isEmpty()) null else dried
                    layer.physicalPaintFile = null
                    layer.physicalPlaneOwned = true
                }
                dirty = true
                emitAsync(CanvasInvalidationEvent.Full)
                true
            }

        override suspend fun rewetPhysicalLayer(
            layerId: Long,
            amount: Float,
        ): Boolean =
            withState {
                val layer = currentLayers().firstOrNull { it.id == layerId } ?: return@withState false
                if (!layer.canPaint()) return@withState false
                val raster = layer.raster ?: return@withState false
                val nextPlane = physicalEditTarget(layer)
                nextPlane.rewetPaintedPixels(raster, amount)
                pushUndo()
                layer.physicalPlane = nextPlane
                layer.physicalPaintFile = null
                layer.physicalPlaneOwned = true
                dirty = true
                emitAsync(CanvasInvalidationEvent.Full)
                true
            }

        private fun emit(event: CanvasInvalidationEvent) {
            invalidationFlow.tryEmit(event)
        }

        private fun emitAsync(event: CanvasInvalidationEvent) {
            coroutineScope.launch { invalidationFlow.emit(event) }
        }

        override fun trimMemory() {
            belowCache.release()
            compositor.release()
            if (previewMutex.tryLock()) {
                try {
                    previewCache.invalidate()
                } finally {
                    previewMutex.unlock()
                }
            }
        }

        override fun dispose() {
            belowCache.release()
            layerParameterGesture = null
            opacityRun = null
            pendingSelection = null
            editRevision++
            compositor.release()
            pendingEdits.clear()
            damageTrackedSessions.clear()
            activeStrokes.clear()
            cacheableStrokes.clear()
            synchronized(liveLock) { liveStrokes.clear() }
            strokeBrushParams.clear()
            strokeLayerIds.clear()
            cancelStrokeCopies()
            strokeErasers.clear()
            strokeSecondaries.clear()
            strokeDestinations.clear()
            undoStack.clear()
            historyMark++
            redoStack.clear()
        }

        /**
         * In-memory layer. Mutable so property setters stay O(1); every mutation routes through the
         * repository so undo snapshots stay consistent.
         */
        private class LayerData(
            val id: Long,
            var name: String,
            var isVisible: Boolean = true,
            var opacity: Float = 1.0f,
            var isLocked: Boolean = false,
            var blendMode: BlendMode = BlendMode.NORMAL,
            val strokes: MutableList<Stroke> = mutableListOf(),
            var isAlphaLocked: Boolean = false,
            var isClippingMask: Boolean = false,
            var isReference: Boolean = false,
            var linkGroupId: Long? = null,
            var maskEnabled: Boolean = true,
            var maskInverted: Boolean = false,
            var maskDensity: Float = 1.0f,
            var maskFeather: Float = 0f,
            var adjustmentType: AdjustmentType? = null,
            var adjustmentParams: MutableMap<String, Float> = mutableMapOf(),
            var filterType: FilterType? = null,
            var filterAmount: Float = 0f,
            var isInternal: Boolean = false,
        ) {
            var blendContract: LayerBlendContract = LayerBlendContract.STANDARD
            var materialChannel: MaterialChannel = MaterialChannel.COLOR
            var isGroup: Boolean = false
            var isFillReference: Boolean = false
            var drawingAssist: Boolean = false
            var isPrivate: Boolean = false
            var effects: LayerEffects? = null
            var parentGroupId: Long? = null

            /** Editable text; set it after [raster], because any new pixels turn the text into pixels. */
            var text: TextLayerContent? = null
            var raster: PixelBuffer? = null
                set(value) {
                    field = value
                    text = null
                }
            var rasterFile: String? = null
            var mask: PixelBuffer? = null
            var maskFile: String? = null
            var physicalPlane: PhysicalPaintPlane? = null
            var physicalPaintFile: String? = null

            /**
             * True when [mask] is owned exclusively by this layer and may be mutated in place.
             * Cleared whenever a snapshot is taken, so the first paint after that clones instead of
             * corrupting the history entry that shares the buffer.
             */
            var maskOwned: Boolean = true

            /** Same contract as [maskOwned], for the physical-paint plane, whose diffusion mutates in place. */
            var physicalPlaneOwned: Boolean = true

            /**
             * Records that a snapshot, duplicate or save capture now holds this layer's mutable planes.
             * Every capture must call this on the LIVE layer, otherwise a later in-place edit (mask
             * painting, wetness diffusion) rewrites a revision the capture believes is frozen.
             */
            fun markShared() {
                maskOwned = false
                physicalPlaneOwned = false
            }

            /**
             * Gives this layer private copies of its pixel buffers without turning editable text into
             * pixels: assigning [raster] clears [text], so the text is restored afterwards.
             */
            fun ownPixelBuffers() {
                val editableText = text
                raster = raster?.copy()
                text = editableText
                mask = mask?.copy()
            }

            fun canPaint(): Boolean =
                isVisible &&
                    !isLocked &&
                    !isGroup &&
                    !isReference &&
                    adjustmentType == null &&
                    filterType == null

            /** Copy for an undo snapshot: shares pixel buffers (copy-on-write) and copies the list. */
            fun snapshotCopy(): LayerData =
                LayerData(
                    id = id,
                    name = name,
                    isVisible = isVisible,
                    opacity = opacity,
                    isLocked = isLocked,
                    blendMode = blendMode,
                    strokes = strokes.toMutableList(),
                    isAlphaLocked = isAlphaLocked,
                    isClippingMask = isClippingMask,
                    isReference = isReference,
                    linkGroupId = linkGroupId,
                    maskEnabled = maskEnabled,
                    maskInverted = maskInverted,
                    maskDensity = maskDensity,
                    maskFeather = maskFeather,
                    adjustmentType = adjustmentType,
                    adjustmentParams = adjustmentParams.toMutableMap(),
                    filterType = filterType,
                    filterAmount = filterAmount,
                    isInternal = isInternal,
                ).apply {
                    blendContract = this@LayerData.blendContract
                    materialChannel = this@LayerData.materialChannel
                    isGroup = this@LayerData.isGroup
                    parentGroupId = this@LayerData.parentGroupId
                    isFillReference = this@LayerData.isFillReference
                    drawingAssist = this@LayerData.drawingAssist
                    isPrivate = this@LayerData.isPrivate
                    effects = this@LayerData.effects
                }.also {
                    it.raster = raster
                    it.text = text
                    it.rasterFile = rasterFile
                    it.mask = mask
                    it.maskFile = maskFile
                    it.physicalPlane = physicalPlane
                    it.physicalPaintFile = physicalPaintFile
                    // The snapshot now shares the mask and physical buffers, so the LIVE layer (this)
                    // and the copy must both clone before either mutates them again.
                    it.markShared()
                    markShared()
                }

            /**
             * Creates a copy of this layer under [newId].
             *
             * Stroke ids are remapped through [nextStrokeId] so the copy does not share identity with
             * the original, while pixel buffers are shared until either copy is edited
             * (copy-on-write), which keeps duplicating a 4K layer instant. The persisted file
             * references are cleared because the copy has no file of its own yet.
             */
            fun duplicate(
                newId: Long,
                newName: String,
                nextStrokeId: () -> Long,
            ): LayerData =
                LayerData(
                    id = newId,
                    name = newName,
                    isVisible = isVisible,
                    opacity = opacity,
                    isLocked = isLocked,
                    blendMode = blendMode,
                    strokes = strokes.map { it.copy(id = nextStrokeId(), layerId = newId) }.toMutableList(),
                    isAlphaLocked = isAlphaLocked,
                    isClippingMask = isClippingMask,
                    isReference = isReference,
                    linkGroupId = linkGroupId,
                    maskEnabled = maskEnabled,
                    maskInverted = maskInverted,
                    maskDensity = maskDensity,
                    maskFeather = maskFeather,
                    adjustmentType = adjustmentType,
                    adjustmentParams = adjustmentParams.toMutableMap(),
                    filterType = filterType,
                    filterAmount = filterAmount,
                    isInternal = isInternal,
                ).apply {
                    blendContract = this@LayerData.blendContract
                    materialChannel = this@LayerData.materialChannel
                    isGroup = this@LayerData.isGroup
                    parentGroupId = this@LayerData.parentGroupId
                    isFillReference = this@LayerData.isFillReference
                    drawingAssist = this@LayerData.drawingAssist
                    isPrivate = this@LayerData.isPrivate
                    effects = this@LayerData.effects
                }.also { fresh ->
                    fresh.raster = raster
                    fresh.text = text
                    fresh.mask = mask
                    fresh.physicalPlane = physicalPlane
                    fresh.markShared()
                    markShared()
                }

            fun toDomain(index: Int): Layer =
                Layer(
                    id = id,
                    name = name,
                    index = index,
                    isVisible = isVisible,
                    opacity = opacity,
                    isLocked = isLocked,
                    blendMode = blendMode,
                    blendContract = blendContract,
                    materialChannel = materialChannel,
                    strokes = strokes.toList(),
                    isAlphaLocked = isAlphaLocked,
                    isClippingMask = isClippingMask,
                    rasterFile = rasterFile,
                    maskFile = maskFile,
                    physicalPaintFile = physicalPaintFile,
                    maskEnabled = maskEnabled,
                    maskInverted = maskInverted,
                    maskDensity = maskDensity,
                    maskFeather = maskFeather,
                    adjustmentType = adjustmentType,
                    adjustmentParameters = adjustmentParams.toMap(),
                    filterType = filterType,
                    filterAmount = filterAmount,
                    isReference = isReference,
                    linkGroupId = linkGroupId,
                    isGroup = isGroup,
                    isFillReference = isFillReference,
                    drawingAssist = drawingAssist,
                    isPrivate = isPrivate,
                    effects = effects,
                    parentGroupId = parentGroupId,
                    isInternal = isInternal,
                    textContent = text,
                    hasInMemoryMask = mask != null,
                )
        }

        /** One animation frame's in-memory state. */
        private class FrameData(
            val id: Long,
            var name: String,
            var durationMs: Int,
            val layers: MutableList<LayerData>,
            var isKeyframe: Boolean = false,
            var activeLayerId: Long = layers.firstOrNull()?.id ?: 0L,
        )

        companion object {
            private const val BYTES_PER_PIXEL = 4L
            private const val OPAQUE_MASK = -0x1000000
            private const val BELOW_CACHE_HEAP_SHARE = 8L
            private const val LIVE_HEAP_SHARE = 6L
            private const val MAX_HISTORY = 30
            private val NO_SYMMETRY = SymmetryEngine.Settings()
            private const val OPACITY_MERGE_MS = 1_500L
            private const val EDIT_MERGE_MS = 1_500L
            private const val TEXT_LAYER_NAME = 32

            /** Pixel content is written as a single file per layer; undo keeps versions in memory. */
            private const val RASTER_VERSION = 1
            private const val MASK_PREFIX = "mask"
            private const val PHYSICAL_PREFIX = "phys"
        }
    }
