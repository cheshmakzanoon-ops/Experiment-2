package com.artflow.studio.domain.repository.canvas

import com.artflow.studio.core.animation.AnimationTimeline
import com.artflow.studio.core.canvas.LayerTransform
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.color.ColorProfiles
import com.artflow.studio.core.pixels.IntBounds
import com.artflow.studio.core.pixels.LayerMaskSource
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.pixels.SelectionMask
import com.artflow.studio.core.render.PhysicalPaintSnapshot
import com.artflow.studio.core.three.MaterialChannel
import com.artflow.studio.core.three.PreparedModelImport
import com.artflow.studio.domain.model.animation.AnimationFrame
import com.artflow.studio.domain.model.animation.AnimationSettings
import com.artflow.studio.domain.model.brush.BrushParams
import com.artflow.studio.domain.model.brush.Stroke
import com.artflow.studio.domain.model.brush.StrokeDestination
import com.artflow.studio.domain.model.layer.AdjustmentType
import com.artflow.studio.domain.model.layer.BlendMode
import com.artflow.studio.domain.model.layer.FilterType
import com.artflow.studio.domain.model.layer.Layer
import com.artflow.studio.domain.model.layer.LayerBlendContract
import com.artflow.studio.domain.model.layer.LayerEffects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * The editor's document API.
 *
 * `CanvasRepository` owns the editable document: layer stacks, pixel data, masks, adjustment and
 * filter parameters, animation frames and undo history. Everything in it is expressed in terms of
 * [PixelBuffer] (pure Kotlin pixel data) or immutable domain models, which is what lets the tools
 * stay testable and lets the compositor be shared by the live canvas, the saved file and exports.
 */
interface CanvasRepository {
    // -----------------------------------------------------------------------------------------
    // Canvas lifecycle
    // -----------------------------------------------------------------------------------------

    /** Creates a blank canvas of [width] x [height]. Returns the canvas id. */
    suspend fun createCanvas(
        width: Int,
        height: Int,
        dpi: Int,
    ): Long

    /**
     * Loads the saved project, or creates a blank canvas when there is nothing saved yet.
     * This is the entry point used when the editor screen opens.
     */
    suspend fun loadOrCreate(
        projectId: Long,
        width: Int,
        height: Int,
        dpi: Int,
    ): CanvasState?

    /** Loads a saved project. Returns null when no document exists. */
    suspend fun loadCanvas(projectId: Long): CanvasState?

    /** True when an autosave newer than the last explicit save exists. */
    suspend fun hasRecovery(projectId: Long): Boolean

    /** True when an autosave exists that has not yet been recovered or explicitly discarded. */
    suspend fun hasUnresolvedRecovery(projectId: Long): Boolean

    /** A failed primary load can show recovery choices, but its temporary blank canvas is never artwork. */
    val isRecoveryPlaceholder: Boolean get() = false

    /** Restores the autosave copy; used by the crash-recovery prompt. */
    suspend fun recoverAutosave(projectId: Long): CanvasState?

    /**
     * Persists the document: full-fidelity JSON plus a flattened PNG and a gallery thumbnail.
     * @return the thumbnail path, or null when there was nothing to save.
     */
    suspend fun saveCanvas(projectId: Long): String?

    /**
     * Saves and returns metadata from that exact committed snapshot. [onSaved] runs after its
     * document and previews are durable, while other saves are excluded, so metadata publication
     * cannot be reordered behind a later save. It must not recursively start another save.
     */
    suspend fun saveCanvasSnapshot(
        projectId: Long,
        onSaved: suspend (SavedCanvas) -> Unit = {},
    ): SavedCanvas?

    /** Writes the rolling autosave without touching the saved document. */
    suspend fun autosave(projectId: Long)

    /** Explicitly discards only the recovery snapshot, never the saved artwork. */
    suspend fun discardRecovery(projectId: Long)

    /** Releases recovery protection only if the new artwork contains this exact snapshot. */
    suspend fun finishRecoveryCopy(
        projectId: Long,
        copyId: Long,
    )

    /** Discard this session's work on exit, preserving recovery offered when the artwork opened. */
    suspend fun discardSessionAutosave(projectId: Long)

    /** True when there are unsaved changes. */
    fun hasUnsavedChanges(): Boolean

    /** Monotone in-memory revision. Reload/dispose also invalidate transient tool references. */
    val contentRevision: Long

    /** Total undo steps currently held. */
    val undoDepth: Int

    /**
     * Changes whenever the history does (a new step, an undo, a redo or a reset), so a tool can
     * tell whether its own step is still the latest one even when old steps were trimmed.
     */
    val historyMark: Long get() = undoDepth.toLong()

    /**
     * Where the history cursor stands as a trim-proof coordinate: a new step moves it forward, undo back and
     * redo forward again, and discarding old entries at the history cap leaves it unchanged. Unlike
     * [undoDepth], two points on one timeline can be compared even after older steps were evicted.
     */
    val historyPosition: Long get() = undoDepth.toLong()

    /**
     * Changes whenever the active selection is replaced, and only then. A selection is immutable once
     * published, so observers can skip rebuilding selection-derived state (overlay bitmaps, counts,
     * contours) for the invalidations that left it untouched. Negative means "unknown": always refresh.
     */
    val selectionRevision: Long get() = -1L

    /** Total redo steps currently held. */
    val redoDepth: Int

    /** The project this canvas belongs to, or 0 when unsaved. */
    fun projectId(): Long

    /** Read-only preflight for an import's additional decoded raster/mask planes and layer slots. */
    fun canImportLayers(
        rasterPlanes: Int,
        layers: Int,
    ): Boolean = rasterPlanes >= 0 && layers >= 0

    /**
     * Captures the destination before [prepare], then publishes its complete result as one undo
     * step only if that same artwork/frame/revision remains open. Failure never publishes a prefix.
     * Returns the imported layers with their actual repository identifiers.
     */
    suspend fun importLayers(prepare: suspend (LayerImportDestination) -> PreparedLayerImport): List<Layer> =
        error("This canvas does not support atomic layer imports")

    // -----------------------------------------------------------------------------------------
    // Strokes
    // -----------------------------------------------------------------------------------------

    /** Capacity explanation when [beginStroke] or [beginRasterEdit] rejects an edit; reset by the next attempt. */
    val editRejectionReason: String? get() = null

    fun beginStroke(
        x: Float,
        y: Float,
        pressure: Float,
        brushParams: BrushParams,
        layerId: Long,
        isEraser: Boolean = false,
        destination: StrokeDestination = StrokeDestination.LAYER,
        /** Wall-clock milliseconds of the first sample, normally the touch-down. */
        timestamp: Long = System.currentTimeMillis(),
    ): Long

    fun continueStroke(
        strokeId: Long,
        x: Float,
        y: Float,
        pressure: Float,
        tiltX: Float = 0f,
        tiltY: Float = 0f,
        /** Wall-clock milliseconds of the sample, so speed is measured between the samples' own times. */
        timestamp: Long = System.currentTimeMillis(),
    )

    fun endStroke(strokeId: Long)

    fun cancelStroke(strokeId: Long)

    /**
     * Releases canvas-sized caches for a finished segment that is still provisional. Its points
     * remain visible in previews until [endStroke] or [cancelStroke]; pixels and history are untouched.
     * Later samples, if any, are rendered without retaining another full-canvas live cache.
     */
    fun sealStrokeSegment(strokeId: Long) {}

    /** Strokes currently in flight, so the canvas view can render the live stroke. */
    fun activeStroke(strokeId: Long): Stroke?

    /**
     * Symmetry guide applied to every committed stroke (Phase 33).
     *
     * The repository owns this because the mirrored copies have to be baked into the layer pixels
     * together with the original, or the saved file would only contain one of them.
     */
    fun setSymmetry(settings: com.artflow.studio.core.symmetry.SymmetryEngine.Settings)

    /**
     * Asks listeners to re-composite without changing the document.
     *
     * Interactive pixel tools mutate a provisional session buffer. The display uses
     * compositePreview; saving and exporting use only committed layer content.
     */
    fun requestPreviewRefresh()

    /** Replaces the stroke list of a layer (transform commits, symmetry replay). */
    suspend fun replaceLayerStrokes(
        layerId: Long,
        strokes: List<Stroke>,
    ): Boolean

    // -----------------------------------------------------------------------------------------
    // Pixel editing
    // -----------------------------------------------------------------------------------------

    /**
     * An open pixel-editing session on one layer.
     *
     * Interactive tools (smudge, clone, heal, liquify) call [CanvasRepository.beginRasterEdit]
     * once for the gesture and then mutate the buffer repeatedly, which keeps the undo history at
     * one entry per gesture instead of one per pointer sample.
     */
    class RasterEditSession internal constructor(
        val layerId: Long,
        val buffer: PixelBuffer,
        internal val snapshotToken: Long,
        val contentRevision: Long,
        val alphaLocked: Boolean,
        val physicalSource: PhysicalPaintSnapshot = PhysicalPaintSnapshot.EMPTY,
    ) {
        internal var transformedPhysical: PhysicalPaintSnapshot? = null
        internal var geometricPreview = false

        fun markGeometricPreview() {
            geometricPreview = true
        }

        val physicalPaintChanged: Boolean get() = transformedPhysical?.sameContent(physicalSource) == false

        /** Prepare off the UI thread before committing; failure leaves the live layer unchanged. */
        fun transformPhysical(
            source: PhysicalPaintSnapshot = physicalSource,
            selection: SelectionMask? = null,
            render: (PixelBuffer, PixelBuffer) -> Unit,
        ) {
            transformedPhysical = source.transformed(selection, render)
        }
    }

    /**
     * Declares that every change the caller makes to [session]'s buffer will be reported through
     * [markPreviewDamage], so previews can redraw just those areas while the session is open.
     */
    fun trackPreviewDamage(session: RasterEditSession) {}

    /** Reports that [session]'s buffer changed inside [area] (canvas pixels, inclusive). */
    fun markPreviewDamage(
        session: RasterEditSession,
        area: IntBounds,
    ) {}

    /** A caller-owned copy of the layer's committed pixels. */
    suspend fun layerPixels(layerId: Long): PixelBuffer?

    /** A copy-on-write physical source that remains unchanged through subsequent edits and Reset. */
    suspend fun physicalPaintSource(layerId: Long): PhysicalPaintSnapshot = PhysicalPaintSnapshot.EMPTY

    /** The topmost visible layer with paint at canvas pixel ([x], [y]), for Layer Select; null when none. */
    suspend fun layerAt(
        x: Int,
        y: Int,
    ): Long? = null

    /** Starts a provisional edit. Exactly one undo entry is created only on a successful commit. */
    suspend fun beginRasterEdit(layerId: Long): RasterEditSession?

    /** Commits a still-valid session into memory; save/autosave handle durable storage. */
    suspend fun commitRasterEdit(
        session: RasterEditSession,
        description: String,
    ): Boolean

    /** Discards only this provisional session without altering committed pixels or history. */
    suspend fun cancelRasterEdit(session: RasterEditSession)

    /** Commits edits to several layers as one undoable step: all of them, or none. */
    suspend fun commitRasterEdits(
        sessions: List<RasterEditSession>,
        description: String,
    ): Boolean = sessions.all { commitRasterEdit(it, description) }

    /** [applyRasterEdit] for several layers at once, committed as one undoable step. */
    suspend fun applyRasterEdits(
        layerIds: List<Long>,
        description: String,
        preparePhysical: ((RasterEditSession) -> Unit)? = null,
        edit: (Long, PixelBuffer) -> Unit,
    ): Boolean {
        val sessions = layerIds.map { beginRasterEdit(it) }
        return try {
            val open = sessions.filterNotNull()
            if (open.size != layerIds.size) return false
            if (preparePhysical != null) {
                PhysicalPaintSnapshot.requireTransformCapacity(open.map { it.physicalSource })
                open.forEach { it.markGeometricPreview() }
            }
            withContext(Dispatchers.Default) {
                open.forEach {
                    edit(it.layerId, it.buffer)
                    preparePhysical?.invoke(it)
                }
            }
            commitRasterEdits(open, description)
        } finally {
            withContext(NonCancellable) { sessions.filterNotNull().forEach { cancelRasterEdit(it) } }
        }
    }

    /** One-shot pixel edit: snapshots, applies [edit], persists and invalidates. */
    suspend fun applyRasterEdit(
        layerId: Long,
        description: String,
        edit: (PixelBuffer) -> Unit,
    ): Boolean

    /** Replaces a layer's pixels wholesale (image import, text rasterisation, paste). */
    suspend fun setLayerPixels(
        layerId: Long,
        buffer: PixelBuffer,
        description: String,
    ): Boolean

    /**
     * Inserts copied pixels above the active layer as one undo step, or leaves the document untouched.
     * [isPrivate] carries the copied content's privacy provenance: pixels taken from a private layer stay
     * out of the time-lapse after Paste, exactly as with the combined copy-and-paste command.
     */
    suspend fun pasteLayer(
        pixels: PixelBuffer,
        materialChannel: MaterialChannel = MaterialChannel.COLOR,
        isPrivate: Boolean = false,
    ): Long

    /**
     * Copies the active layer's selected pixels into a new layer, optionally removing that coverage
     * from the source. Both changes commit together as one undo step. Returns a private clipboard copy.
     */
    suspend fun copySelectionToLayer(cut: Boolean): PixelBuffer

    /** Removes selected source pixels as one transaction and returns their private clipboard copy. */
    suspend fun cutSelection(): PixelBuffer

    /** Copies the selected visible composite and its privacy from one frozen set of layers, including pinned frames. */
    suspend fun copyMergedSelection(): CanvasClipboardSnapshot

    /**
     * Affine transform of the active layer, its linked peers and all their masks, as one undo step.
     * Rejects selections, in-flight gestures and stale callers; never transforms another frame.
     * Geometry is about the canvas centre. Off-canvas content is clipped and recoverable by Undo.
     */
    suspend fun transformLayer(
        layerId: Long,
        parameters: LayerTransform.Parameters,
        expectedRevision: Long,
    ): Boolean

    /** Sets the ink colour used by subsequent strokes. */
    fun setStrokeColor(color: Int)

    fun getStrokeColor(): Int

    /** The secondary colour new strokes carry for their colour dynamics. */
    fun setSecondaryColor(color: Int) = Unit

    // -----------------------------------------------------------------------------------------
    // Selection
    // -----------------------------------------------------------------------------------------

    /** An owned coverage snapshot. Null means unrestricted; an empty mask means select nothing. */
    fun selection(): SelectionMask?

    /** Owns a copy of canvas-sized coverage. Empty means select nothing; only null clears it. */
    fun setSelection(mask: SelectionMask?)

    /** Clears the selection and supersedes pending selection computations. */
    fun clearSelection()

    /**
     * Selections kept by Save & Load, oldest first. They belong to the artwork, so they are written
     * with the document and restored when it is opened again.
     */
    fun savedSelections(): List<SelectionMask> = emptyList()

    /** A new value signals a change to the saved slots, including transforms and history traversal. */
    val savedSelectionRevision: Long get() = -1L

    /** Replaces the saved-selection slots; the next document save stores them with the artwork. */
    fun setSavedSelections(masks: List<SelectionMask>) = Unit

    /** Caller-owned input for a selection computation. All lifecycle methods run on the UI thread. */
    class SelectionEditSession internal constructor(
        val width: Int,
        val height: Int,
        val original: SelectionMask?,
    )

    /** Supersedes older requests from either the canvas View or the selection panel. */
    fun beginSelectionEdit(): SelectionEditSession

    /** Publishes only into the same document revision, frame, layer and selection context. */
    fun commitSelectionEdit(
        session: SelectionEditSession,
        mask: SelectionMask,
    ): Boolean

    /** Cancels only this request, not a newer selection or any artwork/history. */
    fun cancelSelectionEdit(session: SelectionEditSession)

    // -----------------------------------------------------------------------------------------
    // Layers
    // -----------------------------------------------------------------------------------------

    suspend fun addLayer(
        name: String? = null,
        index: Int? = null,
        opacity: Float = 1.0f,
        isPrivate: Boolean = false,
    ): Layer

    suspend fun removeLayer(layerId: Long): Boolean

    /** Adds an editable text layer above the active one showing [pixels]; one undo step. */
    suspend fun addTextLayer(
        text: com.artflow.studio.core.text.TextLayerContent,
        pixels: PixelBuffer,
    ): Long? = null

    /** Replaces a text layer's words and pixels, keeping it editable; one undo step. */
    suspend fun setTextLayer(
        layerId: Long,
        text: com.artflow.studio.core.text.TextLayerContent,
        pixels: PixelBuffer,
    ): Boolean = false

    suspend fun reorderLayer(
        layerId: Long,
        newIndex: Int,
    ): Boolean

    suspend fun duplicateLayer(layerId: Long): Long?

    suspend fun mergeLayers(
        sourceLayerId: Long,
        targetLayerId: Long,
    ): Boolean

    /** Merges a run of neighbouring layers into the lowest one in one step, as pinching layers does in Procreate. */
    suspend fun mergeLayerRange(layerIds: List<Long>): Boolean = false

    suspend fun mergeVisibleLayers(keepOriginals: Boolean = false): Long?

    suspend fun mergeLayerDown(layerId: Long): Boolean

    /** Flattens the layer stack into a single layer (destructive, undoable). */
    suspend fun flattenAllLayers(): Long?

    suspend fun setLayerVisibility(
        layerId: Long,
        isVisible: Boolean? = null,
    ): Boolean

    /**
     * Touch and hold a layer's visibility box: show only that layer (with its groups and contents),
     * or, when it is already the only one shown, restore the visibility from before. One undo step.
     */
    suspend fun toggleLayerSolo(layerId: Long): Boolean = false

    suspend fun setLayerOpacity(
        layerId: Long,
        opacity: Float,
    ): Boolean

    enum class LayerParameter { OPACITY, MASK_DENSITY, MASK_FEATHER }

    /** Opaque identity for one pointer gesture; only the repository that opened it may accept it. */
    class LayerParameterGesture(
        val layerId: Long,
        val parameter: LayerParameter,
    )

    /**
     * Opens one live parameter gesture without creating history. Its first actual change uses the
     * normal bounded undo admission; later samples share that entry until the gesture ends.
     * Opening another gesture, changing the destination or moving history invalidates the old one.
     * Ordinary setters remain available for keyboard/accessibility edits with their existing behavior.
     * Like stroke pointer callbacks, begin/update/end must all run on the editor's UI thread.
     */
    fun beginLayerParameterGesture(
        layerId: Long,
        parameter: LayerParameter,
    ): LayerParameterGesture? = null

    fun updateLayerParameterGesture(
        gesture: LayerParameterGesture,
        value: Float,
    ): Boolean = false

    /** Release and pointer cancellation keep accepted values, then seal their undo group. */
    fun endLayerParameterGesture(gesture: LayerParameterGesture) = Unit

    suspend fun setLayerName(
        layerId: Long,
        newName: String,
    ): Boolean

    suspend fun setLayerLock(
        layerId: Long,
        isLocked: Boolean,
    ): Boolean

    /** An explicit standard blend selection also clears a native import's compatibility contract. */
    suspend fun setLayerBlendMode(
        layerId: Long,
        blendMode: BlendMode,
        blendContract: LayerBlendContract = LayerBlendContract.STANDARD,
    ): Boolean

    suspend fun setLayerAlphaLock(
        layerId: Long,
        isLocked: Boolean? = null,
    ): Boolean

    suspend fun setLayerClippingMask(
        layerId: Long,
        isClipping: Boolean? = null,
    ): Boolean

    /** Turns Drawing Assist on or off for a layer: symmetry and guide snapping apply only where it is on. */
    suspend fun setLayerDrawingAssist(
        layerId: Long,
        enabled: Boolean,
    ): Boolean = false

    fun isDrawingAssisted(layerId: Long): Boolean = true

    /** Marks a layer private: it stays in the artwork but is left out of the time-lapse. */
    suspend fun setLayerPrivate(
        layerId: Long,
        isPrivate: Boolean,
    ): Boolean = false

    /** Sets the outline and drop shadow drawn around a layer; null removes them. One undo step. */
    suspend fun setLayerEffects(
        layerId: Long,
        effects: LayerEffects?,
    ): Boolean = false

    /** Makes a layer the fill reference whose lines bound ColorDrop on other layers (one at a time). */
    suspend fun setLayerFillReference(
        layerId: Long,
        enabled: Boolean,
    ): Boolean = false

    /** Marks a layer as a reference image (visible on the reference panel, never composited). */
    suspend fun setLayerReference(
        layerId: Long,
        isReference: Boolean,
    ): Boolean

    /** Links several layers so they move and transform together (Phase 28). */
    suspend fun linkLayers(layerIds: List<Long>): Boolean

    suspend fun unlinkLayer(layerId: Long): Boolean

    /** Puts [layerIds] in a new group placed above the active layer; returns the group id. */
    suspend fun groupLayers(layerIds: List<Long>): Long?

    /** Deletes several layers as one step, always keeping one paintable layer; returns how many went. */
    suspend fun removeLayers(layerIds: List<Long>): Int = layerIds.count { removeLayer(it) }

    /** Removes the group header and keeps its layers in place. */
    suspend fun ungroupLayers(groupId: Long): Boolean

    fun getAllLayers(): List<Layer>

    fun getActiveLayer(): Layer?

    fun setActiveLayer(layerId: Long): Boolean

    fun getActiveLayerId(): Long

    /** Selects an editable layer for a 3D texture channel, creating one as an undoable edit if needed. */
    suspend fun selectMaterialChannel(channel: MaterialChannel): Long? = null

    /** Value painted into a scalar material map; independent from the artist's current color. */
    fun setMaterialPaintValue(value: Float) {}

    // -----------------------------------------------------------------------------------------
    // Masks, adjustments and filters
    // -----------------------------------------------------------------------------------------

    /** Adds a layer mask, optionally initialised from a selection. */
    suspend fun addLayerMask(
        layerId: Long,
        fromSelection: SelectionMask? = null,
    ): Boolean

    /** Creates a mask from a named source without changing original layer pixels. */
    suspend fun createLayerMask(
        layerId: Long,
        source: LayerMaskSource,
    ): Boolean

    suspend fun removeLayerMask(layerId: Long): Boolean

    suspend fun invertLayerMask(layerId: Long): Boolean

    suspend fun setLayerMaskEnabled(
        layerId: Long,
        enabled: Boolean,
    ): Boolean

    suspend fun setLayerMaskDensity(
        layerId: Long,
        density: Float,
    ): Boolean

    suspend fun setLayerMaskFeather(
        layerId: Long,
        radius: Float,
    ): Boolean

    /** Paints on a layer mask (white reveals, black hides). */
    suspend fun paintLayerMask(
        layerId: Long,
        x: Float,
        y: Float,
        radius: Float,
        reveal: Boolean,
    ): Boolean

    /** Adds an adjustment layer at [index] (top when null). */
    suspend fun addAdjustmentLayer(
        type: AdjustmentType,
        index: Int? = null,
    ): Layer?

    suspend fun setAdjustmentParameter(
        layerId: Long,
        key: String,
        value: Float,
    ): Boolean

    suspend fun setAdjustmentParameters(
        layerId: Long,
        values: Map<String, Float>,
    ): Boolean

    suspend fun resetAdjustment(layerId: Long): Boolean

    /** Adds a filter layer above the active layer. */
    suspend fun addFilterLayer(
        type: FilterType,
        index: Int? = null,
    ): Layer?

    suspend fun setFilterAmount(
        layerId: Long,
        amount: Float,
    ): Boolean

    /** Bakes a filter layer's effect into the layer below it. */
    suspend fun rasterizeFilterLayer(layerId: Long): Boolean

    // -----------------------------------------------------------------------------------------
    // Canvas operations
    // -----------------------------------------------------------------------------------------

    suspend fun resizeCanvas(
        width: Int,
        height: Int,
        resample: Boolean,
        anchor: com.artflow.studio.core.canvas.CanvasOperations.Anchor = com.artflow.studio.core.canvas.CanvasOperations.Anchor.CENTER,
    ): Boolean

    suspend fun cropCanvas(bounds: IntBounds): Boolean

    suspend fun rotateCanvas(degrees: Int): Boolean

    suspend fun flipCanvas(vertical: Boolean): Boolean

    suspend fun trimTransparent(): Boolean

    suspend fun setCanvasDpi(dpi: Int): Boolean

    /** The 3D model (OBJ text) this artwork is painted onto, or null for a flat artwork. */
    suspend fun loadModel(): String? = null

    /** Makes this artwork the texture of [objText]'s model. */
    suspend fun saveModel(objText: String): Boolean = false

    /**
     * Publishes a prepared model and inserts its typed texture planes as one undoable layer change.
     * Refuses dimensions, capacity or stale destinations without changing layers, selection or history.
     * Model-file publication must finish before the layer commit; its I/O failures are reported to the caller.
     * Undo restores the texture-layer change, following the existing separate lifetime of the saved model.
     */
    suspend fun importModel(prepared: PreparedModelImport): Boolean = false

    /** Time spent changing the artwork, saved with it (Procreate's tracked time). */
    fun trackedTimeMs(): Long = 0L

    fun addTrackedTime(ms: Long) {}

    /** The colour space pixel values are stored in. */
    fun getColorProfile(): ColorProfile = ColorProfile.SRGB

    /** Converts an sRGB colour from the interface into the stored space, so it looks the same on this canvas. */
    fun documentColor(srgb: Int): Int = ColorProfiles.convert(srgb, ColorProfile.SRGB, getColorProfile())

    /** Converts a stored colour back to sRGB for display in the interface. */
    fun displayColor(stored: Int): Int = ColorProfiles.convert(stored, getColorProfile(), ColorProfile.SRGB)

    /**
     * Like [displayColor], for a colour the artist just sampled with the eyedropper. The interface holds
     * 8-bit sRGB, which cannot represent a colour outside that gamut; the repository remembers the exact stored
     * colour it came from, so painting with the sample unchanged reproduces it instead of its clamped form.
     */
    fun sampledColor(stored: Int): Int = displayColor(stored)

    /**
     * Switches [profile] and converts stored colours to it, so the canvas looks the same. Fails, changing
     * nothing, while a stroke or edit is in progress.
     */
    suspend fun setColorProfile(
        profile: ColorProfile,
        undoable: Boolean = true,
    ): Boolean = false

    /** Stores a background expressed in [sourceProfile]; interface callers supply sRGB by default. */
    suspend fun setCanvasBackgroundColor(
        color: Int,
        sourceProfile: ColorProfile = ColorProfile.SRGB,
    ): Boolean

    suspend fun clearCanvas(color: Int = -1)

    /** Applies an adjustment to every layer (destructive, undoable). */
    suspend fun applyAdjustmentToCanvas(
        type: AdjustmentType,
        parameters: Map<String, Float>,
        toAllLayers: Boolean,
    ): Boolean

    // -----------------------------------------------------------------------------------------
    // Animation
    // -----------------------------------------------------------------------------------------

    /** The timeline state; collected by the UI. */
    val timeline: StateFlow<AnimationTimeline.State>

    fun frames(): List<AnimationFrame>

    fun activeFrameIndex(): Int

    suspend fun addFrame(duplicateCurrent: Boolean)

    /** @return true when a frame was actually removed (never removes the last frame). */
    suspend fun deleteFrame(index: Int): Boolean

    /** Copies the frame at [index] to the frame clipboard. @return false when there is no such frame. */
    suspend fun copyFrame(index: Int): Boolean

    /**
     * Inserts a copy of the copied frame at [insertAt], which becomes the active frame.
     * @return false when nothing is copied or the copy does not fit this canvas.
     */
    suspend fun pasteFrame(insertAt: Int): Boolean

    suspend fun moveFrame(
        from: Int,
        to: Int,
    ): Boolean

    suspend fun selectFrame(index: Int)

    suspend fun setFrameDuration(
        index: Int,
        durationMs: Int,
    ): Boolean

    suspend fun updateAnimationSettings(settings: AnimationSettings)

    /** Composites every frame; used by animation export and playback preview. */
    suspend fun compositeAllFrames(maxFrames: Int = 240): List<PixelBuffer>

    /** Renders one frame without allocating the entire animation. */
    suspend fun compositeFrame(
        index: Int,
        transparentBackground: Boolean = false,
    ): PixelBuffer?

    /** Renders only a frame's own artwork for onion skinning, without persistent pins or background color. */
    suspend fun compositeOnionFrame(index: Int): PixelBuffer?

    /** Provisional pixel-tool preview; never used by persistence or exports. */
    suspend fun compositePreview(): PixelBuffer?

    /** A transparent scalar-map overlay, including provisional strokes only when requested. */
    suspend fun compositeMaterial(
        channel: MaterialChannel,
        provisional: Boolean = false,
    ): PixelBuffer? = null

    /** A preview composite and the area that changed since the previous frame (null: all of it). */
    class PreviewFrame(
        val buffer: PixelBuffer,
        val dirty: IntBounds?,
    )

    /**
     * Like [compositePreview], but while only strokes in progress change, recomposites just the
     * area they touched. The buffer may be reused by the next call, so copy what you need first.
     */
    suspend fun compositePreviewFrame(): PreviewFrame? = compositePreview()?.let { PreviewFrame(it, null) }

    // -----------------------------------------------------------------------------------------
    // Compositing and invalidation
    // -----------------------------------------------------------------------------------------

    /** Flattens the document with the normal visible-layer/adjustment policy. */
    suspend fun compositeBuffer(): PixelBuffer? = compositeBuffer(includeHidden = false, applyAdjustments = true)

    /** The artwork as the time-lapse records it: private layers left out. */
    suspend fun compositeWithoutPrivateLayers(): PixelBuffer? = compositeBuffer()

    /** Flattens the document with an explicit compositing policy. Callers own the returned buffer. */
    suspend fun compositeBuffer(
        includeHidden: Boolean,
        applyAdjustments: Boolean,
    ): PixelBuffer?

    /**
     * Captures pixels, layer properties, selection and frame timing from one document revision.
     * [animationPlayback] filters all-frame requests before allocation, then records the encoded
     * cycle in [CanvasExportSnapshot.frameOrder]. Other all-frame requests retain every source frame.
     * [animationLoopOverride] lets a file's repeat setting determine the last ping-pong hold
     * without changing the original timeline. A null value follows the editor's playback settings.
     */
    suspend fun exportSnapshot(
        allFrames: Boolean,
        includeHidden: Boolean,
        includeLayers: Boolean,
        preserveLayerMasks: Boolean = false,
        animationPlayback: Boolean = false,
        includeMaterials: Boolean = false,
        animationLoopOverride: Boolean? = null,
    ): CanvasExportSnapshot

    /** Layer rasters alongside their properties, for PSD export. */
    suspend fun layerBuffers(): List<Pair<Layer, PixelBuffer>>

    /** PNG bytes of the flattened document (flattened preview / saving). */
    suspend fun getCanvasBitmap(): ByteArray?

    /** Canvas dimensions. */
    fun getCanvasSize(): CanvasSize

    /** Background colour as ARGB. */
    fun getBackgroundColor(): Int

    /** Observe invalidation events so the canvas view knows when to re-upload its texture. */
    fun observeCanvasInvalidation(): Flow<CanvasInvalidationEvent>

    /** Undo the most recent operation. Returns true when something was undone. */
    fun undo(): Boolean

    /** A shape drag removes the previous stroke temporarily. It must be possible to put it back. */
    fun undoForShapeEdit(): Boolean = undo()

    /** Redo the most recently undone operation. */
    fun redo(): Boolean

    /** Releases transient render/tile caches under OS memory pressure without altering document state. */
    fun trimMemory() = Unit

    /** Releases caches. The repository is a singleton, so this only frees memory. */
    fun dispose()

    // -----------------------------------------------------------------------------------------
    // Physical Paint Studio & Seamless Tiling
    // -----------------------------------------------------------------------------------------

    /** Current seamless tiling mode for stroke wrapping and 3x3 canvas preview. */
    fun seamlessTileMode(): com.artflow.studio.core.canvas.SeamlessTileMode = com.artflow.studio.core.canvas.SeamlessTileMode.NONE

    /** Updates the document's seamless tiling mode and marks the document dirty. */
    fun setSeamlessTileMode(mode: com.artflow.studio.core.canvas.SeamlessTileMode) = Unit

    /** Dynamic 3D impasto raking-light azimuth in degrees (0..360). */
    fun physicalLightAngle(): Float = 45f

    /** Dynamic 3D impasto raking-light elevation in degrees (5..85). */
    fun physicalLightElevation(): Float = 35f

    /** Dynamic 3D impasto relief shading depth (0..1). */
    fun physicalImpastoDepth(): Float = 0.5f

    /** Updates the document's 3D impasto raking-light parameters and refreshes preview. */
    fun setPhysicalLighting(
        angle: Float,
        elevation: Float,
        impastoDepth: Float,
    ) = Unit

    /** True when at least one visible layer in the active frame still has wet physical paint. */
    fun hasActiveWetPaint(): Boolean = false

    /**
     * Advances live watercolor diffusion by one tick across visible wet layers with optional
     * accelerometer tilt gravity ([gravityX], [gravityY] in -1..1). Returns true while wet paint remains.
     */
    suspend fun stepPhysicalDiffusion(
        gravityX: Float = 0f,
        gravityY: Float = 0f,
        diffusionRate: Float = 0.22f,
        evaporationRate: Float = 0.025f,
    ): Boolean = false

    /** Dries all wet paint on [layerId] while keeping 3D impasto ridges intact (undoable). */
    suspend fun dryPhysicalLayer(layerId: Long): Boolean = false

    /** Dries all wet paint across every layer in the active frame (undoable). */
    suspend fun dryAllPhysicalLayers(): Boolean = false

    /** Re-wets painted pixels on [layerId] so dried watercolor can bleed again (undoable). */
    suspend fun rewetPhysicalLayer(
        layerId: Long,
        amount: Float = 0.7f,
    ): Boolean = false
}

/** Complete state of a canvas, returned after creating or loading a project. */
data class CanvasState(
    val id: Long,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val backgroundColor: Int,
    val layerIds: List<Long>,
    val activeLayerId: Long,
    val zoom: Float,
    val offsetX: Float,
    val offsetY: Float,
    val rotation: Float,
    val frameCount: Int = 1,
    val activeFrameIndex: Int = 0,
    val hasUnsavedChanges: Boolean = false,
)

/** Canvas dimensions. */
data class CanvasSize(
    val width: Int,
    val height: Int,
    val dpi: Int,
)

/** What part of the canvas needs redrawing. */
sealed class CanvasInvalidationEvent {
    /** Full canvas redraw needed. */
    object Full : CanvasInvalidationEvent()

    /** Partial redraw for a region. */
    data class Region(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) : CanvasInvalidationEvent()

    /** A stroke was completed. */
    data class StrokeCompleted(
        val strokeId: Long,
    ) : CanvasInvalidationEvent()

    /** The layer stack changed (add/remove/reorder/visibility). */
    object LayersChanged : CanvasInvalidationEvent()

    /** The active frame changed. */
    data class FrameChanged(
        val index: Int,
    ) : CanvasInvalidationEvent()
}

/** Caller-owned merged clipboard pixels with the privacy provenance of the layers that produced them. */
data class CanvasClipboardSnapshot(
    val pixels: PixelBuffer,
    val isPrivate: Boolean,
)

/** Immutable caller-owned export data; later editor changes cannot alter this snapshot. */
data class CanvasExportSnapshot(
    val frames: List<PixelBuffer>,
    val delaysMs: List<Int>,
    val layers: List<Pair<Layer, PixelBuffer>>,
    val selection: SelectionMask?,
    /** Stack effects need a rendered PSD appearance layer; includes filters as well as adjustments. */
    val hasAdjustmentLayers: Boolean,
    /** Every layer group of the exported frame, hidden ones included, so layered formats keep the folders. */
    val groups: List<Layer> = emptyList(),
    /** Identities of the rendered sources, in [frames] order. Playback order is already resolved in [frameOrder]. */
    val frameIds: List<Long> = emptyList(),
    /** Settings of the original timeline, captured with the pixels before any source filtering. */
    val animation: AnimationSettings = AnimationSettings(),
    /** Effective coverage for unmasked entries in [layers] and folder masks, keyed by layer id. */
    val layerMasks: Map<Long, PixelBuffer> = emptyMap(),
    /** Output sequence as indices into [frames]; repeated ping-pong samples share their rendered buffer. */
    val frameOrder: List<Int> = frames.indices.toList(),
    /** Material-map overlays from the same frozen document revision as the color image. */
    val materialMaps: Map<MaterialChannel, PixelBuffer> = emptyMap(),
    val hasMaterialLayers: Boolean = false,
)
