@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.artflow.studio.presentation.ui.screens.canvas

import android.content.ActivityNotFoundException
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.artflow.studio.R
import com.artflow.studio.core.canvas.CanvasInformation
import com.artflow.studio.core.canvas.CropBox
import com.artflow.studio.core.canvas.ShortcutAction
import com.artflow.studio.core.color.CmykProof
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.color.ViewFilter
import com.artflow.studio.core.export.PsdImportSource
import com.artflow.studio.core.pixels.LayerMaskSource
import com.artflow.studio.core.pixels.LiveAdjustments
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.core.pixels.Quad
import com.artflow.studio.core.pixels.WarpMesh
import com.artflow.studio.core.text.TextLayerContent
import com.artflow.studio.core.three.MaterialChannel
import com.artflow.studio.core.tool.ToolGroup
import com.artflow.studio.core.tool.ToolType
import com.artflow.studio.data.local.FontLibrary
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.data.local.ReferenceImages
import com.artflow.studio.data.renderer.BitmapPixelBridge
import com.artflow.studio.domain.model.brush.BrushParams
import com.artflow.studio.domain.model.brush.MAX_BRUSH_SIZE
import com.artflow.studio.domain.model.brush.MIN_BRUSH_SIZE
import com.artflow.studio.domain.model.brush.StrokeDestination
import com.artflow.studio.domain.model.layer.AdjustmentType
import com.artflow.studio.domain.model.layer.BlendMode
import com.artflow.studio.domain.model.layer.FilterType
import com.artflow.studio.domain.model.layer.Layer
import com.artflow.studio.domain.model.settings.ThemeMode
import com.artflow.studio.domain.model.settings.pressureAndSmoothing
import com.artflow.studio.presentation.ui.LocalShortcutHost
import com.artflow.studio.presentation.ui.components.brush.BrushStudioDialog
import com.artflow.studio.presentation.ui.components.canvas.ArtFlowCanvasView
import com.artflow.studio.presentation.ui.components.canvas.BrushCursor
import com.artflow.studio.presentation.ui.components.canvas.CanvasProjection
import com.artflow.studio.presentation.ui.components.canvas.DragPreview
import com.artflow.studio.presentation.ui.components.canvas.EditorInput
import com.artflow.studio.presentation.ui.components.canvas.EyedropperLoupe
import com.artflow.studio.presentation.ui.components.canvas.NavigationReadout
import com.artflow.studio.presentation.ui.components.canvas.ShapeEditState
import com.artflow.studio.presentation.ui.components.canvas.gestureControls
import com.artflow.studio.presentation.ui.components.canvas.imageDropTarget
import com.artflow.studio.presentation.ui.components.canvas.layerGestures
import com.artflow.studio.presentation.ui.components.canvas.stylusButtons
import com.artflow.studio.presentation.ui.components.color.ColorPanel
import com.artflow.studio.presentation.ui.components.color.PaletteEdits
import com.artflow.studio.presentation.ui.components.color.PaletteSources
import com.artflow.studio.presentation.ui.components.color.SecondarySwatch
import com.artflow.studio.presentation.ui.components.editor.ActionsPanel
import com.artflow.studio.presentation.ui.components.editor.AddActions
import com.artflow.studio.presentation.ui.components.editor.AdjustmentOverlay
import com.artflow.studio.presentation.ui.components.editor.AdjustmentOverlayActions
import com.artflow.studio.presentation.ui.components.editor.AnimationSheet
import com.artflow.studio.presentation.ui.components.editor.BackgroundControls
import com.artflow.studio.presentation.ui.components.editor.BrushOptionsRow
import com.artflow.studio.presentation.ui.components.editor.CanvasActions
import com.artflow.studio.presentation.ui.components.editor.CanvasInfo
import com.artflow.studio.presentation.ui.components.editor.CanvasOpsSheet
import com.artflow.studio.presentation.ui.components.editor.CanvasReference
import com.artflow.studio.presentation.ui.components.editor.ColorChip
import com.artflow.studio.presentation.ui.components.editor.CopyPasteActions
import com.artflow.studio.presentation.ui.components.editor.CopyPasteMenu
import com.artflow.studio.presentation.ui.components.editor.CropBar
import com.artflow.studio.presentation.ui.components.editor.CropOverlay
import com.artflow.studio.presentation.ui.components.editor.FrameClipboard
import com.artflow.studio.presentation.ui.components.editor.GuideAssist
import com.artflow.studio.presentation.ui.components.editor.GuidesOverlay
import com.artflow.studio.presentation.ui.components.editor.GuidesSheet
import com.artflow.studio.presentation.ui.components.editor.HistoryScrubber
import com.artflow.studio.presentation.ui.components.editor.LayerEffectsDialog
import com.artflow.studio.presentation.ui.components.editor.LayerMaskActions
import com.artflow.studio.presentation.ui.components.editor.LayerOpacityOverlay
import com.artflow.studio.presentation.ui.components.editor.LayerOptionActions
import com.artflow.studio.presentation.ui.components.editor.LayerParameterGestureActions
import com.artflow.studio.presentation.ui.components.editor.LayerRowActions
import com.artflow.studio.presentation.ui.components.editor.LayerStackActions
import com.artflow.studio.presentation.ui.components.editor.LayersSheet
import com.artflow.studio.presentation.ui.components.editor.ModelCompanion
import com.artflow.studio.presentation.ui.components.editor.NoticePill
import com.artflow.studio.presentation.ui.components.editor.OnionSwitch
import com.artflow.studio.presentation.ui.components.editor.PageAssistActions
import com.artflow.studio.presentation.ui.components.editor.PageAssistBar
import com.artflow.studio.presentation.ui.components.editor.PrefActions
import com.artflow.studio.presentation.ui.components.editor.QuickAction
import com.artflow.studio.presentation.ui.components.editor.QuickMenuSheet
import com.artflow.studio.presentation.ui.components.editor.RadialQuickMenu
import com.artflow.studio.presentation.ui.components.editor.RecoveryReviewRow
import com.artflow.studio.presentation.ui.components.editor.ReferenceCompanion
import com.artflow.studio.presentation.ui.components.editor.SelectionSheet
import com.artflow.studio.presentation.ui.components.editor.SelectionToolbar
import com.artflow.studio.presentation.ui.components.editor.SelectionToolbarActions
import com.artflow.studio.presentation.ui.components.editor.ShapeNodesOverlay
import com.artflow.studio.presentation.ui.components.editor.SliderRanges
import com.artflow.studio.presentation.ui.components.editor.StudioBottomPanel
import com.artflow.studio.presentation.ui.components.editor.StudioButton
import com.artflow.studio.presentation.ui.components.editor.StudioPopover
import com.artflow.studio.presentation.ui.components.editor.StudioPrefs
import com.artflow.studio.presentation.ui.components.editor.StudioSidebar
import com.artflow.studio.presentation.ui.components.editor.StudioSidebarActions
import com.artflow.studio.presentation.ui.components.editor.StudioSidebarState
import com.artflow.studio.presentation.ui.components.editor.StudioToolDock
import com.artflow.studio.presentation.ui.components.editor.StudioTopBar
import com.artflow.studio.presentation.ui.components.editor.TextSheet
import com.artflow.studio.presentation.ui.components.editor.TimelapseReplay
import com.artflow.studio.presentation.ui.components.editor.TransformOverlay
import com.artflow.studio.presentation.ui.components.editor.TransformSheet
import com.artflow.studio.presentation.ui.components.editor.TransformToolbar
import com.artflow.studio.presentation.ui.components.editor.TransformToolbarActions
import com.artflow.studio.presentation.ui.components.editor.VanishingPointEditor
import com.artflow.studio.presentation.ui.components.editor.VideoActions
import com.artflow.studio.presentation.ui.components.editor.ViewTransform
import com.artflow.studio.presentation.ui.components.editor.WarpOverlay
import com.artflow.studio.presentation.ui.components.editor.icon
import com.artflow.studio.presentation.ui.components.editor.isWideLayout
import com.artflow.studio.presentation.ui.components.editor.studioButton
import com.artflow.studio.presentation.ui.components.export.ExportSheet
import com.artflow.studio.presentation.ui.components.export.rememberExportActions
import com.artflow.studio.presentation.ui.viewmodel.CanvasImportController
import com.artflow.studio.presentation.ui.viewmodel.CanvasUiState
import com.artflow.studio.presentation.ui.viewmodel.CanvasViewModel
import com.artflow.studio.presentation.ui.viewmodel.ExportUiState
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Which panel is open above the canvas. */
private enum class EditorPanel(
    val title: String,
) {
    NONE(""),
    TOOLS("Tool options"),
    COLOUR("Colour"),
    LAYERS("Layers"),
    SELECTION("Selection"),
    GUIDES("Guides"),
    ANIMATION("Animation"),
    CANVAS("Canvas"),
    TEXT("Text"),
    EXPORT("Export"),
    QUICK("Quick menu"),
    ACTIONS("Actions"),
}

/**
 * The editor.
 *
 * The screen is a thin shell: all document state lives in `CanvasRepository`, all editing state in
 * [CanvasViewModel], and the OpenGL surface in [ArtFlowCanvasView]. This composable wires them
 * together and owns only which panel is open.
 */
@Composable
fun CanvasScreen(
    projectId: Long,
    onNavigateBack: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenHelp: () -> Unit = {},
    viewModel: CanvasViewModel = hiltViewModel(),
) {
    val shortcutHost = LocalShortcutHost.current
    val uiState by viewModel.uiState.collectAsState()
    val input by viewModel.input.collectAsState()
    val layers by viewModel.layers.collectAsState()
    val history by viewModel.history.collectAsState()
    val contentRevision by viewModel.contentRevision.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val canPasteFrame by viewModel.frameClipboard.canPaste.collectAsState()
    val timeline by viewModel.timeline.collectAsState()
    val exportState by viewModel.exportState.collectAsState()
    val pendingText by viewModel.pendingText.collectAsState()
    val selection by viewModel.selection.collectAsState()
    val selectionCount by viewModel.selectionCount.collectAsState()
    val dirty by viewModel.dirty.collectAsState()
    val saving by viewModel.saving.collectAsState()
    val resolvingRecovery by viewModel.resolvingRecovery.collectAsState()
    val viewScale by viewModel.viewScale.collectAsState()
    val viewRotation by viewModel.viewRotation.collectAsState()
    val viewOffsetX by viewModel.viewOffsetX.collectAsState()
    val viewOffsetY by viewModel.viewOffsetY.collectAsState()
    val activeLayerId by viewModel.activeLayerId.collectAsState()
    val recentColors by viewModel.recentColors.collectAsState()
    val palettes by viewModel.palettes.collectAsState()
    val timelapseRecording by viewModel.timelapseRecording.collectAsState()

    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val exportActions = rememberExportActions(viewModel)
    val layerParameterGestures =
        remember(viewModel) {
            LayerParameterGestureActions(
                viewModel.layerParameters::begin,
                viewModel.layerParameters::update,
                viewModel.layerParameters::end,
            )
        }

    var panel by remember { mutableStateOf(EditorPanel.NONE) }
    var canvasView by remember { mutableStateOf<ArtFlowCanvasView?>(null) }
    var dragPreview by remember { mutableStateOf<DragPreview?>(null) }
    var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
    var featherRadius by remember { mutableStateOf(8) }
    var showRecoveryDialog by remember(projectId) { mutableStateOf(false) }
    var showBrushEditor by remember { mutableStateOf(false) }
    var showExitConfirm by remember(projectId) { mutableStateOf(false) }
    var focusMode by rememberSaveable(projectId) { mutableStateOf(false) }
    var toolsExpanded by rememberSaveable(projectId) { mutableStateOf(false) }
    var openMenu by remember { mutableStateOf<StudioButton?>(null) }
    var showCopyPaste by remember { mutableStateOf(false) }
    var transformQuad by remember { mutableStateOf<Quad?>(null) }
    var shapeEdit by remember { mutableStateOf<ShapeEditState?>(null) }
    var eyedropper by remember { mutableStateOf<EyedropperLoupe?>(null) }
    var warpMesh by remember { mutableStateOf<WarpMesh?>(null) }
    var brushCursor by remember { mutableStateOf<BrushCursor?>(null) }
    var colorDropThreshold by remember { mutableStateOf<Float?>(null) }
    var continueFilling by remember { mutableStateOf(false) }
    var editingText by remember { mutableStateOf<Layer?>(null) }
    var effectsLayerId by remember { mutableStateOf<Long?>(null) }
    val adjustment by viewModel.adjustments.state.collectAsState()
    val layerThumbnails by viewModel.layerThumbnails.thumbnails.collectAsState()
    val pickedLayers by viewModel.layerBatch.picked.collectAsState()
    LaunchedEffect(canvasView, pickedLayers, activeLayerId) { canvasView?.setTransformCompanions(pickedLayers - activeLayerId) }
    LaunchedEffect(panel, layers, history) {
        if (panel == EditorPanel.LAYERS) viewModel.layerThumbnails.refresh()
    }
    var showReplay by remember(projectId) { mutableStateOf(false) }
    val hasClipboard by viewModel.clipboard.hasContent.collectAsState()
    val wide = isWideLayout()
    var colorDropPosition by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
    var colorChipOrigin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    var contentOrigin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    var showReference by rememberSaveable(projectId) { mutableStateOf(false) }
    var showMixingTray by rememberSaveable(projectId) { mutableStateOf(false) }
    var pinPhysicalHud by rememberSaveable(projectId) { mutableStateOf(false) }
    val seamlessTileMode by viewModel.physicalStudio.seamlessTileMode.collectAsState()
    val physicalLightAngle by viewModel.physicalStudio.physicalLightAngle.collectAsState()
    val physicalLightElevation by viewModel.physicalStudio.physicalLightElevation.collectAsState()
    val physicalImpastoDepth by viewModel.physicalStudio.physicalImpastoDepth.collectAsState()
    val physicalWetPaused by viewModel.physicalStudio.physicalWetPaused.collectAsState()
    val physicalTiltGravity by viewModel.physicalStudio.physicalTiltGravity.collectAsState()
    val hasActiveWetPaint by viewModel.physicalStudio.hasActiveWetPaint.collectAsState()
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    LaunchedEffect(uiState is CanvasUiState.Ready) {
        if (uiState is CanvasUiState.Ready) viewModel.physicalStudio.syncFromDocument()
    }
    LaunchedEffect(canvasView, seamlessTileMode) {
        canvasView?.setSeamlessTileMode(seamlessTileMode)
    }
    LaunchedEffect(shortcutHost, settings.customShortcuts) {
        shortcutHost?.overrides = settings.decodedShortcutOverrides()
    }
    LaunchedEffect(contentRevision) {
        if (uiState is CanvasUiState.Ready) viewModel.physicalStudio.notifyStrokeCommitted()
    }
    androidx.compose.runtime.DisposableEffect(physicalTiltGravity) {
        if (!physicalTiltGravity) {
            onDispose {}
        } else {
            val sensorManager = appContext.getSystemService(android.content.Context.SENSOR_SERVICE) as? android.hardware.SensorManager
            val accel = sensorManager?.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)
            val listener =
                object : android.hardware.SensorEventListener {
                    override fun onSensorChanged(event: android.hardware.SensorEvent) {
                        val gx = (-event.values[0] / android.hardware.SensorManager.GRAVITY_EARTH).coerceIn(-1f, 1f)
                        val gy = (event.values[1] / android.hardware.SensorManager.GRAVITY_EARTH).coerceIn(-1f, 1f)
                        viewModel.physicalStudio.updateTiltGravity(gx, gy)
                    }

                    override fun onAccuracyChanged(
                        sensor: android.hardware.Sensor?,
                        accuracy: Int,
                    ) = Unit
                }
            if (accel != null) {
                sensorManager.registerListener(listener, accel, android.hardware.SensorManager.SENSOR_DELAY_UI)
            }
            onDispose {
                if (accel != null) sensorManager.unregisterListener(listener)
            }
        }
    }
    // The reference image is remembered per artwork; the picker grants lasting read access.
    var referenceUri by rememberSaveable(projectId) { mutableStateOf(ReferenceImages.get(appContext, projectId)) }
    var referenceCanvas by rememberSaveable(projectId) { mutableStateOf(false) }
    var pageAssist by rememberSaveable(projectId) { mutableStateOf(false) }
    var cropBox by remember { mutableStateOf<CropBox.Box?>(null) }
    var cropAspect by remember { mutableStateOf<CropBox.Aspect?>(null) }
    var opacityLayer by remember { mutableStateOf<Long?>(null) }
    var quickMenu by remember { mutableStateOf(false) }
    val navReadout = remember { mutableStateOf<NavigationReadout?>(null) }
    var showHistory by remember { mutableStateOf(false) }
    var editingGuide by remember { mutableStateOf(false) }
    val pageThumbnails by viewModel.pageThumbnails.pages.collectAsState()
    val pageImages =
        remember(pageThumbnails) {
            pageThumbnails.map { page -> page?.let { BitmapPixelBridge.toBitmap(it).asImageBitmap() } }
        }
    LaunchedEffect(pageAssist, history, timeline.frameCount) {
        if (pageAssist) viewModel.pageThumbnails.refresh()
    }
    val canvasPreview by viewModel.canvasPreview.preview.collectAsState()
    val canvasPreviewBitmap =
        remember(canvasPreview) { canvasPreview?.let { BitmapPixelBridge.toBitmap(it) } }
    val modelMesh by viewModel.model.mesh.collectAsState()
    val materialMaps by viewModel.canvasPreview.materialMaps.collectAsState()
    val materialBitmaps = remember(materialMaps) { materialMaps.mapValues { BitmapPixelBridge.toBitmap(it.value) } }
    val materialValue by viewModel.model.paintValue.collectAsState()
    val materialChannel = layers.firstOrNull { it.id == activeLayerId }?.materialChannel ?: MaterialChannel.COLOR
    var showModel by rememberSaveable(projectId) { mutableStateOf(true) }
    var proof by rememberSaveable(projectId) { mutableStateOf(CmykProof.Mode.OFF) }
    var viewFilter by rememberSaveable(projectId) { mutableStateOf(ViewFilter.OFF) }
    LaunchedEffect(showReference, referenceCanvas, contentRevision, history, modelMesh, showModel) {
        val referenceShowsCanvas = showReference && referenceCanvas
        val modelShown = modelMesh != null && showModel
        if (referenceShowsCanvas || modelShown) viewModel.canvasPreview.refresh()
    }
    val modelPainter =
        remember(viewModel) {
            viewModel.model.painter(
                params = { viewModel.input.value.brushParams },
                layer = { viewModel.activeLayerId.value },
                onPreviewChanged = { growing ->
                    if (growing) viewModel.canvasPreview.refreshProvisional() else viewModel.canvasPreview.finishProvisional()
                },
            )
        }
    var referenceImportProject by rememberSaveable(projectId) { mutableStateOf<Long?>(null) }
    val referencePicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (referenceImportProject == projectId && uri != null) {
                if (uri.scheme == "content") {
                    runCatching {
                        appContext.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    referenceUri = uri.toString()
                    ReferenceImages.set(appContext, projectId, referenceUri)
                    showReference = true
                } else {
                    viewModel.notify("Choose a reference image from an Android document provider")
                }
            }
            referenceImportProject = null
        }
    val context = androidx.compose.ui.platform.LocalContext.current
    // Picked or dropped pictures become a new layer.
    // Keep each launcher's token until its own result arrives, even after navigation cancels it.
    var photoRequest by remember { mutableStateOf<CanvasImportController.Request<PixelBuffer>?>(null) }
    var psdRequest by remember { mutableStateOf<CanvasImportController.Request<ByteArray>?>(null) }
    var cameraRequest by remember { mutableStateOf<CanvasImportController.Request<PixelBuffer>?>(null) }
    DisposableEffect(viewModel, projectId) {
        onDispose {
            viewModel.imports.cancel()
            viewModel.layerParameters.cancel()
        }
    }
    val insertImageFrom = { uri: android.net.Uri ->
        canvasView?.cancelActiveGesture()
        viewModel.imports.beginImage().complete {
            BitmapPixelBridge.decodeUri(context.contentResolver, uri)
        }
    }
    val photoPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            val request = photoRequest
            photoRequest = null
            if (uri == null) {
                request?.cancel()
            } else {
                request?.complete { BitmapPixelBridge.decodeUri(context.contentResolver, uri) }
            }
        }
    val capturePhoto =
        rememberCameraCapture(
            onImage = { image ->
                cameraRequest?.complete { image }
                cameraRequest = null
            },
            onError = { message ->
                cameraRequest?.cancel()
                cameraRequest = null
                viewModel.notify(message)
            },
            onCancelled = {
                cameraRequest?.cancel()
                cameraRequest = null
            },
        )
    val takePhoto = {
        if (cameraRequest == null) {
            canvasView?.cancelActiveGesture()
            cameraRequest = viewModel.imports.beginImage()
            capturePhoto()
        }
    }
    val paletteImports = rememberPaletteImports(onPalette = viewModel.paletteActions::addFromColors, onError = viewModel::notify)
    var importedFonts by remember { mutableStateOf(FontLibrary.families(context)) }
    val fontPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val result =
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val owner = coroutineContext
                        FontLibrary.importDetailed(context, uri, checkActive = { owner.ensureActive() })
                    }
                when (result) {
                    is FontLibrary.ImportResult.Failure -> viewModel.notify(result.message)
                    is FontLibrary.ImportResult.Success -> {
                        importedFonts = FontLibrary.families(context)
                        viewModel.setText(input.text, input.textStyle.copy(fontFamily = result.family))
                        if (result.renamedFromCollision) {
                            viewModel.notify("Imported font as ${result.displayName} to keep existing fonts")
                        }
                    }
                }
            }
        }
    val importFont = {
        try {
            fontPicker.launch(arrayOf("font/ttf", "font/otf", "font/sfnt", "application/x-font-ttf", "application/octet-stream"))
        } catch (missing: ActivityNotFoundException) {
            viewModel.notify("No file picker is available on this device")
        }
    }
    val psdPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            val request = psdRequest
            psdRequest = null
            if (uri == null) {
                request?.cancel()
            } else {
                request?.complete {
                    PsdImportSource.read { context.contentResolver.openInputStream(uri) }
                }
            }
        }

    @Suppress("TooGenericExceptionCaught") // Activity-result providers can fail at launch; always retire their request.
    val importPsd = {
        if (psdRequest == null) {
            canvasView?.cancelActiveGesture()
            psdRequest = viewModel.imports.beginPsd()
            try {
                psdPicker.launch("*/*")
            } catch (missing: ActivityNotFoundException) {
                psdRequest?.cancel()
                psdRequest = null
                viewModel.notify("No file picker is available on this device")
            } catch (error: Exception) {
                psdRequest?.cancel()
                psdRequest = null
                viewModel.notify("The file picker could not be opened")
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Activity-result providers can fail at launch; always retire their request.
    val launchPhoto = { isPrivate: Boolean ->
        if (photoRequest == null) {
            canvasView?.cancelActiveGesture()
            photoRequest = viewModel.imports.beginImage(isPrivate)
            try {
                photoPicker.launch("image/*")
            } catch (missing: ActivityNotFoundException) {
                photoRequest?.cancel()
                photoRequest = null
                viewModel.notify("No image picker is available on this device")
            } catch (error: Exception) {
                photoRequest?.cancel()
                photoRequest = null
                viewModel.notify("The image picker could not be opened")
            }
        }
    }
    val insertPhoto = { launchPhoto(false) }
    val insertPrivatePhoto = { launchPhoto(true) }
    val importReference = {
        canvasView?.cancelActiveGesture()
        referenceImportProject = projectId
        try {
            referencePicker.launch(arrayOf("image/*"))
        } catch (missing: ActivityNotFoundException) {
            referenceImportProject = null
            viewModel.notify("No image picker is available on this device")
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, canvasView) {
        val view = canvasView
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> {
                        view?.resumeRendering()
                    }

                    Lifecycle.Event.ON_STOP -> {
                        viewModel.layerParameters.cancel()
                        view?.cancelActiveGesture()
                        view?.pauseRendering()
                        viewModel.saveRecoveryOnBackground()
                    }

                    else -> {
                        Unit
                    }
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(projectId) { viewModel.open(projectId) }

    LaunchedEffect(Unit) {
        viewModel.messageFlow.collect { snackbarHostState.showSnackbar(it) }
    }

    val ready = uiState as? CanvasUiState.Ready
    LaunchedEffect(ready?.recoveryAvailable) {
        if (ready?.recoveryAvailable == true) showRecoveryDialog = true
    }

    // A new edit, document or export cancels the previous preview and never displays stale bytes.
    val exportRunning = exportState is ExportUiState.Running
    LaunchedEffect(panel, projectId, ready?.projectId, contentRevision, ready?.recoveryAvailable, exportRunning) {
        previewBytes = null
        if (panel != EditorPanel.EXPORT || exportRunning) return@LaunchedEffect
        if (ready == null || ready.projectId != projectId || ready.recoveryAvailable) return@LaunchedEffect
        delay(EXPORT_PREVIEW_SETTLE_MS)
        previewBytes = viewModel.exportPreview(projectId, contentRevision)
    }

    val dismissPanel = {
        if (panel == EditorPanel.TEXT) {
            viewModel.cancelText()
            editingText = null
        }
        panel = EditorPanel.NONE
    }
    LaunchedEffect(pendingText) {
        if (pendingText != null) {
            canvasView?.cancelActiveGesture()
            openMenu = null
            // A new Add Text must not edit a text layer left over from an earlier session.
            editingText = null
            panel = EditorPanel.TEXT
        }
    }

    // One Back handler with an explicit order: the innermost open thing closes first, then focus
    // mode ends, and only then does Back offer to leave an artwork with unsaved changes.
    val backTarget =
        when {
            panel != EditorPanel.NONE -> BackTarget.PANEL
            cropBox != null -> BackTarget.CROP
            opacityLayer != null -> BackTarget.OPACITY
            quickMenu -> BackTarget.QUICK_MENU
            showReference -> BackTarget.REFERENCE
            focusMode -> BackTarget.FOCUS
            dirty -> BackTarget.LEAVE
            else -> null
        }
    val performBack: (BackTarget?) -> Unit = { target ->
        when (target) {
            BackTarget.PANEL -> {
                dismissPanel()
            }

            BackTarget.CROP -> {
                cropBox = null
            }

            BackTarget.OPACITY -> {
                opacityLayer = null
            }

            BackTarget.QUICK_MENU -> {
                quickMenu = false
            }

            BackTarget.REFERENCE -> {
                showReference = false
            }

            BackTarget.FOCUS -> {
                canvasView?.cancelActiveGesture()
                focusMode = false
            }

            BackTarget.LEAVE -> {
                showExitConfirm = true
            }

            null -> {
                Unit
            }
        }
    }
    BackHandler(enabled = backTarget != null) { performBack(backTarget) }

    // Hardware-keyboard shortcuts reach the editor through the activity, which asks this lambda.
    val shortcutHandler: (ShortcutAction) -> Boolean = { action ->
        when {
            ready == null -> false
            action == ShortcutAction.CLOSE_PANEL -> {
                // Escape closes what is open; it never leaves the artwork the way Back can.
                (backTarget != null && backTarget != BackTarget.LEAVE).also { if (it) performBack(backTarget) }
            }
            else -> {
                if (action.group != ShortcutAction.Group.VIEW && action.group != ShortcutAction.Group.BRUSH) {
                    canvasView?.cancelActiveGesture()
                }
                runShortcut(
                    action,
                    ShortcutEnvironment(
                        viewModel = viewModel,
                        input = input,
                        canvasView = canvasView,
                        activeLayerId = activeLayerId,
                        toggleInterface = { focusMode = !focusMode },
                        openExport = { panel = EditorPanel.EXPORT },
                    ),
                )
                true
            }
        }
    }
    val currentShortcutHandler by rememberUpdatedState(shortcutHandler)
    DisposableEffect(shortcutHost) {
        val host: (ShortcutAction) -> Boolean = { currentShortcutHandler(it) }
        val release = shortcutHost?.register(host)
        onDispose { release?.invoke() }
    }

    val panelContent: @Composable ColumnScope.() -> Unit = {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                panel.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = dismissPanel) {
                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.canvasscreen_close_panel, panel.title))
            }
        }
        when (panel) {
            EditorPanel.TOOLS -> {
                StudioToolDock(
                    activeTool = input.tool,
                    expanded = toolsExpanded,
                    onToolSelected = { viewModel.setTool(it) },
                    onExpandedChange = { toolsExpanded = it },
                )
                BrushOptionsRow(
                    tool = input.tool,
                    size = (input.smudgeParams?.takeIf { input.tool == ToolType.SMUDGE } ?: input.brushParams).size,
                    opacity = (input.smudgeParams?.takeIf { input.tool == ToolType.SMUDGE } ?: input.brushParams).opacity,
                    eraserSize = input.eraserSize,
                    tolerance = input.fillTolerance,
                    onSizeChanged = viewModel::setBrushSize,
                    onOpacityChanged = viewModel::setBrushOpacity,
                    onEraserSizeChanged = viewModel::setEraserSize,
                    onToleranceChanged = { viewModel.setFillSettings(it, input.fillContiguous) },
                    ranges =
                        SliderRanges(
                            (input.smudgeParams?.takeIf { input.tool == ToolType.SMUDGE } ?: input.brushParams).sizeLimits,
                            (input.smudgeParams?.takeIf { input.tool == ToolType.SMUDGE } ?: input.brushParams).opacityLimits,
                        ),
                )
                ToolOptionsPanel(viewModel, input, canvasView, onChooseCloneSource = dismissPanel)
            }

            EditorPanel.COLOUR -> {
                ColorPanel(
                    color = input.brushColor,
                    recentColors = recentColors,
                    palettes = palettes,
                    onColorSelected = { viewModel.setColor(it) },
                    onClearRecents = { scope.launch { viewModel.clearRecentColors() } },
                    onSavePalette = viewModel.paletteActions::addFromColors,
                    sources = PaletteSources(paletteImports.fromFile, paletteImports.fromPhoto, paletteImports.fromCamera),
                    palettesEdit =
                        PaletteEdits.from(
                            actions = viewModel.paletteActions,
                            onShare = paletteImports.share,
                            defaultName = settings.defaultPaletteName,
                        ),
                    secondary = SecondarySwatch(input.secondaryColor, viewModel::swapColors),
                )
            }

            EditorPanel.LAYERS -> {
                LayersSheet(
                    layers = layers,
                    activeLayerId = activeLayerId,
                    hasSelection = selection != null,
                    rowActions =
                        LayerRowActions(
                            onSelect = { viewModel.setActiveLayer(it) },
                            onVisibility = { id, visible -> viewModel.setLayerVisibility(id, visible) },
                            onSolo = viewModel::toggleLayerSolo,
                            onOpacity = { id, opacity -> viewModel.setLayerOpacity(id, opacity) },
                            onName = { id, name -> viewModel.setLayerName(id, name) },
                            onLock = { id, locked -> viewModel.setLayerLock(id, locked) },
                            onAlphaLock = { id, locked -> viewModel.setLayerAlphaLock(id, locked) },
                            onClipping = { id, clipping -> viewModel.setLayerClippingMask(id, clipping) },
                            onBlendMode = { id, mode: BlendMode -> viewModel.setLayerBlendMode(id, mode) },
                            onDuplicate = { viewModel.duplicateLayer(it) },
                            onDelete = { viewModel.removeLayer(it) },
                            onMergeDown = { viewModel.mergeLayerDown(it) },
                            onSelectContents = { id ->
                                viewModel.setActiveLayer(id)
                                viewModel.selectionFromAlphaOfActiveLayer()
                            },
                            onOpacityMode = { id ->
                                viewModel.setActiveLayer(id)
                                panel = EditorPanel.NONE
                                opacityLayer = id
                            },
                            twoFingerGestures = settings.gestureControls().layerGestures(),
                            parameterGestures = layerParameterGestures,
                        ),
                    stackActions =
                        LayerStackActions(
                            onAddLayer = { viewModel.addLayer() },
                            onReorder = viewModel::reorderLayer,
                            onFlatten = { viewModel.flattenAllLayers() },
                            onMergeVisible = { viewModel.mergeVisibleLayers() },
                            onAddAdjustment = { type: AdjustmentType -> viewModel.addAdjustmentLayer(type) },
                            onAddFilter = { type: FilterType -> viewModel.addFilterLayer(type) },
                            onAdjustmentParameter = { id, key, value -> viewModel.setAdjustmentParameter(id, key, value) },
                            onFilterAmount = { id, amount -> viewModel.setFilterAmount(id, amount) },
                            onInsertPhoto = insertPhoto,
                            onImportPsd = importPsd,
                            onGroupWithBelow = viewModel::groupWithLayerBelow,
                            onUngroup = viewModel::ungroup,
                            onGroupLayers = viewModel.layerBatch::group,
                            onDeleteLayers = viewModel.layerBatch::delete,
                            onMergeLayers = viewModel.layerBatch::merge,
                            onLinkLayers = viewModel.layerBatch::link,
                            background =
                                BackgroundControls(
                                    color = ready?.backgroundColor ?: 0xFFFFFFFF.toInt(),
                                    onUseCurrentColour = {
                                        viewModel.canvasOps.setCanvasBackgroundColor(input.brushColor or 0xFF000000.toInt())
                                    },
                                    onVisible = { shown ->
                                        // Hiding keeps the colour, so showing it again brings the same one back.
                                        val color = ready?.backgroundColor ?: 0xFFFFFFFF.toInt()
                                        viewModel.canvasOps.setCanvasBackgroundColor(
                                            if (shown) color or 0xFF000000.toInt() else color and 0x00FFFFFF,
                                        )
                                    },
                                ),
                        ),
                    maskActions =
                        LayerMaskActions(
                            onAddMask = { viewModel.createLayerMask(it) },
                            onPaintMask = { reveal ->
                                viewModel.paintMask(reveal)
                                panel = EditorPanel.NONE
                            },
                            onRemoveMask = { viewModel.removeLayerMask() },
                            onInvertMask = { viewModel.invertLayerMask() },
                            onMaskEnabled = { viewModel.setLayerMaskEnabled(it) },
                            onMaskDensity = { viewModel.setLayerMaskDensity(it) },
                            onMaskFeather = { viewModel.setLayerMaskFeather(it) },
                            parameterGestures = layerParameterGestures,
                        ),
                    thumbnails = layerThumbnails,
                    optionActions =
                        LayerOptionActions(
                            onSelectContents = viewModel::selectionFromAlphaOfActiveLayer,
                            onCopy = { viewModel.clipboard.copy() },
                            onFill = { viewModel.clipboard.fill(input.brushColor) },
                            onClear = { viewModel.clipboard.clear() },
                            onInvert = { viewModel.applyAdjustmentToCanvas(AdjustmentType.INVERT, emptyMap(), toAllLayers = false) },
                            onReference = viewModel::setLayerReference,
                            onFillReference = viewModel::setLayerFillReference,
                            onDrawingAssist = viewModel::setLayerDrawingAssist,
                            onPrivate = viewModel::setLayerPrivate,
                            onEffects = { effectsLayerId = it.id },
                            onUnlink = viewModel.layerBatch::unlink,
                            onMask = { viewModel.createLayerMask(LayerMaskSource.REVEAL_ALL) },
                            onCombineDown = viewModel::groupWithLayerBelow,
                            onEditText = { layer ->
                                layer.textContent?.let { content ->
                                    viewModel.setText(content.text, content.style)
                                    viewModel.setColor(viewModel.displayColor(content.color))
                                    editingText = layer
                                    panel = EditorPanel.TEXT
                                }
                            },
                        ),
                    picked = pickedLayers,
                    onPicked = viewModel.layerBatch::pick,
                )
            }

            EditorPanel.SELECTION -> {
                Column {
                    ClipboardActions(viewModel, selectionCount > 0)
                    SelectionSheet(
                        mode = input.selectionMode,
                        selectionCount = selectionCount,
                        tolerance = input.fillTolerance,
                        featherRadius = featherRadius,
                        hasSelection = selectionCount > 0,
                        onModeChange = { viewModel.setSelectionMode(it) },
                        onToleranceChange = { viewModel.setFillSettings(it, input.fillContiguous) },
                        onFeatherChange = { featherRadius = it },
                        onSelectAll = { viewModel.selectAll() },
                        onClearSelection = { viewModel.clearSelection() },
                        onInvertSelection = { viewModel.invertSelection() },
                        onApplyFeather = { viewModel.featherSelection(featherRadius) },
                        onSelectionFromLayer = { viewModel.selectionFromAlphaOfActiveLayer() },
                        onTrimToSelection = { viewModel.canvasOps.trimToSelection() },
                        onColorRange = { viewModel.selectionFromColorRange(it, input.fillTolerance) },
                    )
                }
            }

            EditorPanel.GUIDES -> {
                GuidesSheet(
                    symmetry = input.symmetry,
                    perspective = input.perspective,
                    showSymmetryGuides = settings.showSymmetryGuides,
                    showPerspectiveGuides = settings.showPerspectiveGuides,
                    onSymmetry = {
                        // Turning a guide on assists the current layer, like Procreate's Assisted Drawing.
                        if (it.isActive() && !input.symmetry.isActive()) viewModel.setLayerDrawingAssist(activeLayerId, true)
                        viewModel.setSymmetrySettings(it)
                    },
                    onPerspective = {
                        if (it.isActive() && !input.perspective.isActive()) viewModel.setLayerDrawingAssist(activeLayerId, true)
                        viewModel.setPerspectiveSettings(it)
                    },
                    onShowSymmetry = { scope.launch { viewModel.setSymmetryGuidesVisible(it) } },
                    onShowPerspective = { scope.launch { viewModel.setPerspectiveGuidesVisible(it) } },
                    assist =
                        GuideAssist(
                            snapToGuides = input.snapToGuides,
                            onSnap = { viewModel.setSnapToGuides(it) },
                            assisted = layers.firstOrNull { it.id == activeLayerId }?.drawingAssist == true,
                            onAssisted = { viewModel.setLayerDrawingAssist(activeLayerId, it) },
                            onEditPoints = {
                                panel = EditorPanel.NONE
                                editingGuide = true
                            },
                        ),
                )
            }

            EditorPanel.ANIMATION -> {
                AnimationSheet(
                    timeline = timeline,
                    onion =
                        OnionSwitch(
                            enabled = settings.onionSkin,
                            onToggle = { viewModel.toggleOnionSkin(it) },
                        ),
                    onSelectFrame = { viewModel.selectFrame(it) },
                    onAddFrame = { viewModel.addFrame(it) },
                    onDeleteFrame = { viewModel.deleteFrame(it) },
                    onMoveFrame = { from, to -> viewModel.moveFrame(from, to) },
                    onFrameDuration = { index, duration -> viewModel.setFrameDuration(index, duration) },
                    onSettings = { viewModel.updateAnimationSettings(it) },
                    onTogglePlayback = { viewModel.togglePlayback() },
                    clipboard =
                        FrameClipboard(
                            canPaste = canPasteFrame,
                            onCopy = { viewModel.frameClipboard.copy(it) },
                            onPaste = { viewModel.frameClipboard.paste(it) },
                        ),
                )
            }

            EditorPanel.CANVAS -> {
                CanvasOpsSheet(
                    width = ready?.width ?: 0,
                    height = ready?.height ?: 0,
                    dpi = ready?.dpi ?: 72,
                    backgroundColor = ready?.backgroundColor ?: 0xFFFFFFFF.toInt(),
                    onResize = { w, h, resample, anchor -> viewModel.canvasOps.resizeCanvas(w, h, resample, anchor) },
                    onRotate = { viewModel.canvasOps.rotateCanvas(it) },
                    onFlip = { viewModel.canvasOps.flipCanvas(it) },
                    onTrim = { viewModel.canvasOps.trimTransparent() },
                    onDpi = { viewModel.canvasOps.setCanvasDpi(it) },
                    onBackgroundColor = { viewModel.canvasOps.setCanvasBackgroundColor(it) },
                    onClear = { viewModel.clearCanvas(it) },
                )
            }

            EditorPanel.TEXT -> {
                TextSheet(
                    text = input.text,
                    style = input.textStyle,
                    color = input.brushColor,
                    onTextChange = { viewModel.setText(it, input.textStyle) },
                    onStyleChange = { viewModel.setText(input.text, it) },
                    onColorChange = { viewModel.setColor(it) },
                    onPlace = {
                        val pending = pendingText
                        val editing = editingText
                        val editingContent = editing?.textContent
                        when {
                            editing != null && editingContent != null -> {
                                val updated =
                                    editingContent.copy(
                                        text = input.text,
                                        style = input.textStyle,
                                        color = viewModel.documentColor(input.brushColor),
                                    )
                                viewModel.textLayers.edit(editing.id, updated)
                                editingText = null
                            }

                            pending != null -> {
                                // Text goes on its own layer and stays editable, as in Procreate.
                                val content =
                                    TextLayerContent(
                                        input.text,
                                        input.textStyle,
                                        viewModel.documentColor(input.brushColor),
                                        pending.x,
                                        pending.y,
                                    )
                                viewModel.textLayers.place(content)
                                viewModel.cancelText()
                                viewModel.setTool(ToolType.BRUSH)
                            }

                            else -> {
                                viewModel.setTool(ToolType.TEXT)
                                viewModel.notify("Tap the canvas to choose where the text goes")
                            }
                        }
                        panel = EditorPanel.NONE
                    },
                    importedFonts = importedFonts,
                    onImportFont = importFont,
                )
            }

            EditorPanel.EXPORT -> {
                ExportSheet(
                    availableFormats = viewModel.availableFormats(),
                    frameCount = ready?.frameCount ?: 1,
                    canvasWidth = ready?.width ?: 0,
                    canvasHeight = ready?.height ?: 0,
                    canvasDpi = ready?.dpi ?: 72,
                    previewBytes = previewBytes,
                    exportState = exportState,
                    actions = exportActions,
                    animationLoop = timeline.settings.loop,
                )
            }

            EditorPanel.QUICK -> {
                if (ready?.recoveryAvailable == true) RecoveryReviewRow(onReview = { showRecoveryDialog = true })
                QuickMenuSheet(
                    scalePercent = (viewScale * 100).toInt(),
                    rotation = viewRotation.toInt(),
                    onZoomIn = { canvasView?.zoomBy(1.25f) },
                    onZoomOut = { canvasView?.zoomBy(0.8f) },
                    onFit = { canvasView?.fitToView() },
                    onResetView = { canvasView?.resetView() },
                    onRotate = { canvasView?.rotateView(it) },
                    onFlipCanvas = { viewModel.canvasOps.flipCanvas(it) },
                    onRotateCanvas = { viewModel.canvasOps.rotateCanvas(it) },
                    onSelectAll = { viewModel.selectAll() },
                    onClearSelection = { viewModel.clearSelection() },
                    onInvertSelection = { viewModel.invertSelection() },
                    onUndo = { viewModel.undo() },
                    onRedo = { viewModel.redo() },
                    canUndo = history.canUndo,
                    canRedo = history.canRedo,
                )
            }

            EditorPanel.ACTIONS -> {
                ActionsPanel(
                    info =
                        CanvasInfo(
                            ready?.width ?: 0,
                            ready?.height ?: 0,
                            ready?.dpi ?: 72,
                            viewModel.layerTotal(),
                            ready?.frameCount ?: 1,
                            (ready?.colorProfile ?: ColorProfile.SRGB).label,
                            viewModel.trackedTimeMs(),
                            layerLimit =
                                CanvasInformation.layerLimit(
                                    ready?.width ?: 0,
                                    ready?.height ?: 0,
                                    Runtime.getRuntime().maxMemory(),
                                    ProjectStorage.MAX_LAYERS,
                                ),
                        ),
                    prefs =
                        StudioPrefs(
                            settings.rightHandedInterface,
                            input.quickShape,
                            input.touchHoldEyedropper,
                            input.fingerPainting,
                            settings.pressureAndSmoothing,
                            settings.gestureControls(),
                            lightInterface = settings.themeMode == ThemeMode.LIGHT,
                            brushCursor = settings.brushCursor,
                            dynamicBrushScaling = settings.dynamicBrushScaling,
                            selectionMaskVisibility = settings.selectionMaskVisibility,
                            projectCanvas = settings.projectCanvas,
                            stylus = settings.stylusButtons(),
                        ),
                    add =
                        AddActions(
                            onInsertFile = importPsd,
                            onInsertPhoto = insertPhoto,
                            onInsertPrivatePhoto = insertPrivatePhoto,
                            onAddText = {
                                // Add Text starts a new text layer: forget the layer an earlier Edit Text targeted
                                // and any position left pending, or Place would edit or overwrite the wrong one.
                                editingText = null
                                viewModel.cancelText()
                                viewModel.setTool(ToolType.TEXT)
                                panel = EditorPanel.TEXT
                            },
                            onCut = { viewModel.clipboard.copy(cut = true) },
                            onCopy = { viewModel.clipboard.copy() },
                            onCopyCanvas = viewModel.clipboard::copyMerged,
                            onPaste = viewModel.clipboard::paste,
                            onTakePhoto = takePhoto,
                            onCutAndPaste = viewModel.clipboard::cutAndPaste,
                            onDuplicate = viewModel.clipboard::copyAndPaste,
                        ),
                    canvas =
                        CanvasActions(
                            onModelView =
                                modelMesh?.let {
                                    {
                                        panel = EditorPanel.NONE
                                        showModel = true
                                    }
                                },
                            wideColor = ready?.colorProfile == ColorProfile.DISPLAY_P3,
                            onWideColor = { wide ->
                                viewModel.canvasOps.setColorProfile(if (wide) ColorProfile.DISPLAY_P3 else ColorProfile.SRGB)
                            },
                            proof = proof,
                            onProof = { proof = it },
                            viewFilter = viewFilter,
                            onViewFilter = { viewFilter = it },
                            onCropResize = {
                                // Crop & Resize starts with the box on the canvas; Settings has the exact sizes.
                                panel = EditorPanel.NONE
                                canvasView?.cancelActiveGesture()
                                cropAspect = null
                                cropBox = ready?.let { CropBox.Box.of(it.width, it.height) }
                            },
                            onAnimationAssist = { panel = EditorPanel.ANIMATION },
                            onDrawingGuide = { panel = EditorPanel.GUIDES },
                            onReference = {
                                panel = EditorPanel.NONE
                                showReference = true
                            },
                            onMixingTray = {
                                panel = EditorPanel.NONE
                                showMixingTray = !showMixingTray
                            },
                            onPhysicalStudio = {
                                panel = EditorPanel.NONE
                                pinPhysicalHud = !pinPhysicalHud
                            },
                            tileMode = seamlessTileMode,
                            onTileMode = { mode -> viewModel.physicalStudio.setSeamlessTileMode(mode) },
                            onFlip = { viewModel.canvasOps.flipCanvas(it) },
                            onPageAssist = {
                                panel = EditorPanel.NONE
                                pageAssist = true
                            },
                        ),
                    video =
                        VideoActions(
                            onReplay = { showReplay = true },
                            onExport = { fullLength ->
                                viewModel.exportTimelapse(fullLength)
                                panel = EditorPanel.EXPORT
                            },
                            onClear = viewModel::clearTimelapse,
                            quality = settings.timelapseMaxSide,
                            onQuality = { side -> viewModel.updateSettings { it.copy(timelapseMaxSide = side) } },
                            recording = timelapseRecording,
                            onRecording = viewModel::setTimelapseRecording,
                            recordingAllowed = settings.recordTimelapse,
                        ),
                    prefActions =
                        PrefActions(
                            onRightHanded = viewModel::setRightHandedInterface,
                            onQuickShape = viewModel::setQuickShape,
                            onHoldEyedropper = viewModel::setTouchHoldEyedropper,
                            onFingerPainting = viewModel::setFingerPainting,
                            onFullScreen = {
                                panel = EditorPanel.NONE
                                focusMode = true
                            },
                            onMoreSettings = onOpenSettings,
                            onPressureAndSmoothing = viewModel::setPressureAndSmoothing,
                            onGestures = viewModel::setGestureControls,
                            onLightInterface = { light ->
                                viewModel.updateSettings { it.copy(themeMode = if (light) ThemeMode.LIGHT else ThemeMode.DARK) }
                            },
                            onBrushCursor = { on -> viewModel.updateSettings { it.copy(brushCursor = on) } },
                            onDynamicBrushScaling = { on -> viewModel.updateSettings { it.copy(dynamicBrushScaling = on) } },
                            onSelectionMaskVisibility = { v -> viewModel.updateSettings { it.copy(selectionMaskVisibility = v) } },
                            onProjectCanvas = { on -> viewModel.updateSettings { it.copy(projectCanvas = on) } },
                            onStylus = viewModel::setStylusButtons,
                        ),
                    onShare = { panel = EditorPanel.EXPORT },
                    canPaste = hasClipboard,
                    onHelp = onOpenHelp,
                    // Within the panel's column, the list takes only the height that is left.
                    modifier = Modifier.weight(1f, fill = false),
                )
            }

            EditorPanel.NONE -> {
                Unit
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    val focusExitSize = if (settings.largeTouchTargets) 56.dp else 48.dp
    Scaffold(
        topBar = {
            if (!focusMode) {
                StudioTopBar(
                    highlighted = setOfNotNull(input.tool.studioButton(), StudioButton.LAYERS.takeIf { panel == EditorPanel.LAYERS }),
                    openMenu = openMenu,
                    onButton = { button ->
                        canvasView?.cancelActiveGesture()
                        val settling = adjustment != null
                        if (settling && button != StudioButton.GALLERY) viewModel.adjustments.apply()
                        when (button) {
                            StudioButton.GALLERY -> {
                                if (settling) {
                                    // Leave only after the adjustment is committed: the dirty state read now predates it.
                                    scope.launch {
                                        viewModel.adjustments.applyAndWait()
                                        if (viewModel.hasUnsavedChanges()) showExitConfirm = true else onNavigateBack()
                                    }
                                } else if (dirty) {
                                    showExitConfirm = true
                                } else {
                                    onNavigateBack()
                                }
                            }

                            StudioButton.ACTIONS -> {
                                panel = if (panel == EditorPanel.ACTIONS) EditorPanel.NONE else EditorPanel.ACTIONS
                            }

                            StudioButton.ADJUSTMENTS -> {
                                openMenu = button
                            }

                            StudioButton.SELECTION -> {
                                viewModel.setTool(if (input.tool.group == ToolGroup.SELECTION) ToolType.BRUSH else ToolType.SELECT_FREEHAND)
                            }

                            StudioButton.TRANSFORM -> {
                                viewModel.setTool(if (input.tool == ToolType.TRANSFORM) ToolType.BRUSH else ToolType.TRANSFORM)
                            }

                            StudioButton.PAINT -> {
                                if (input.tool == ToolType.BRUSH) showBrushEditor = true else viewModel.setTool(ToolType.BRUSH)
                            }

                            StudioButton.SMUDGE -> {
                                if (input.tool == ToolType.SMUDGE) showBrushEditor = true else viewModel.setTool(ToolType.SMUDGE)
                            }

                            StudioButton.ERASE -> {
                                if (input.tool == ToolType.ERASER) panel = EditorPanel.TOOLS else viewModel.setTool(ToolType.ERASER)
                            }

                            StudioButton.LAYERS -> {
                                panel = if (panel == EditorPanel.LAYERS) EditorPanel.NONE else EditorPanel.LAYERS
                            }
                        }
                    },
                    onDismissMenu = { openMenu = null },
                    menuFor = { button ->
                        val choose: (() -> Unit) -> () -> Unit = { action ->
                            {
                                openMenu = null
                                action()
                            }
                        }
                        listOf(ToolType.LIQUIFY, ToolType.CLONE_STAMP, ToolType.HEALING, ToolType.GRADIENT).forEach { tool ->
                            DropdownMenuItem(
                                text = { Text(tool.displayName) },
                                leadingIcon = { Icon(tool.icon(), contentDescription = null) },
                                onClick = choose { viewModel.setTool(tool) },
                            )
                        }
                        HorizontalDivider()
                        LiveAdjustments.Kind.entries.forEach { kind ->
                            DropdownMenuItem(
                                text = { Text(kind.displayName) },
                                onClick = choose { viewModel.adjustments.start(kind, input.brushColor) },
                            )
                        }
                    },
                    colorSwatch = {
                        ColorChip(
                            color = input.brushColor,
                            onClick = { panel = if (panel == EditorPanel.COLOUR) EditorPanel.NONE else EditorPanel.COLOUR },
                            modifier =
                                Modifier
                                    .onGloballyPositioned { colorChipOrigin = it.positionInWindow() }
                                    .pointerInput(Unit) {
                                        detectDragGestures(
                                            onDragStart = { colorDropPosition = colorChipOrigin + it },
                                            onDrag = { change, delta ->
                                                change.consume()
                                                colorDropPosition = colorDropPosition?.plus(delta)
                                            },
                                            onDragEnd = {
                                                val drop = colorDropPosition
                                                colorDropPosition = null
                                                if (drop != null && canvasView?.colorDrop(drop.x, drop.y) == true) {
                                                    colorDropThreshold = input.fillTolerance.toFloat()
                                                }
                                            },
                                            onDragCancel = { colorDropPosition = null },
                                        )
                                    },
                        )
                    },
                )
            }
        },
    ) { padding ->
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .imageDropTarget(insertImageFrom)
                    .padding(padding)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                    .onGloballyPositioned { contentOrigin = it.positionInWindow() },
        ) {
            colorDropPosition?.let { drop ->
                val half = with(LocalDensity.current) { 20.dp.toPx() }
                val dropOffset =
                    androidx.compose.ui.unit.IntOffset(
                        (drop.x - contentOrigin.x - half).toInt(),
                        (drop.y - contentOrigin.y - half).toInt(),
                    )
                Box(
                    Modifier
                        .zIndex(10f)
                        .offset { dropOffset }
                        .size(40.dp)
                        .background(Color(input.brushColor), CircleShape),
                )
            }
            when (val state = uiState) {
                is CanvasUiState.Loading -> {
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                }

                is CanvasUiState.Error -> {
                    ErrorState(state.message, onRetry = { viewModel.open(projectId) })
                }

                is CanvasUiState.Ready -> {
                    AndroidView(
                        factory = { ctx ->
                            ArtFlowCanvasView(ctx).apply {
                                layoutParams =
                                    ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    )
                                attachToCanvas(state.width, state.height, state.dpi, state.backgroundColor)

                                onColorPicked = { viewModel.onColorPicked(it) }
                                onLayerSelected = { viewModel.setActiveLayer(it) }
                                onSelectionChanged = { mask, count -> viewModel.selectionChanged(mask, count) }
                                onDragPreview = { dragPreview = it }
                                onHistoryChanged = { _, _ -> }
                                onUndoRequested = { viewModel.undo() }
                                onRedoRequested = { viewModel.redo() }
                                onFullscreenRequested = { focusMode = !focusMode }
                                onCopyPasteMenuRequested = { showCopyPaste = true }
                                onClearLayerRequested = { viewModel.clipboard.clear() }
                                onTransformQuadChanged = { transformQuad = it }
                                onShapeEditChanged = { shapeEdit = it }
                                onEyedropperChanged = { eyedropper = it }
                                onWarpMeshChanged = { warpMesh = it }
                                onBrushCursorChanged = { brushCursor = it }
                                onViewChanged = { s, ox, oy, r -> viewModel.onViewChanged(s, ox, oy, r) }
                                onTextPlacementRequested = { x, y -> viewModel.requestTextAt(x, y) }
                                onCloneSourceChanged = { viewModel.onCloneSourceChanged(it) }
                                onStatusMessage = { viewModel.notify(it) }
                                onFillToleranceChanged = viewModel::setFillTolerance
                                onQuickMenuRequested = {
                                    canvasView?.cancelActiveGesture()
                                    quickMenu = true
                                }
                                onNavigationReadout = { navReadout.value = it }
                                setEditorInput(input)
                                setOnionSkinEnabled(settings.onionSkin)
                                setCheckerboardVisible(settings.checkerboard)
                                canvasView = this
                            }
                        },
                        update = { view ->
                            view.setEditorInput(input)
                            view.setActiveLayerId(activeLayerId)
                            view.setOnionSkinEnabled(settings.onionSkin)
                            view.setCheckerboardVisible(settings.checkerboard)
                            view.setWideColor(state.colorProfile == ColorProfile.DISPLAY_P3)
                            view.setProof(proof)
                            view.setViewFilter(viewFilter)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )

                    GuidesOverlay(
                        canvasWidth = state.width,
                        canvasHeight = state.height,
                        view = ViewTransform(viewScale, viewOffsetX, viewOffsetY, viewRotation),
                        symmetry = input.symmetry,
                        showSymmetry = settings.showSymmetryGuides,
                        perspective = input.perspective,
                        showPerspective = settings.showPerspectiveGuides,
                        selection = selection,
                        selectionVisibility = settings.selectionMaskVisibility,
                        preview = dragPreview,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (editingGuide) {
                        VanishingPointEditor(
                            perspective = input.perspective,
                            canvasWidth = state.width,
                            canvasHeight = state.height,
                            view = ViewTransform(viewScale, viewOffsetX, viewOffsetY, viewRotation),
                            onChange = viewModel::setPerspectiveSettings,
                            onDone = { editingGuide = false },
                            modifier = Modifier.fillMaxSize().zIndex(7f),
                            symmetry = input.symmetry,
                            onSymmetry = viewModel::setSymmetrySettings,
                        )
                    }

                    val hasVisibleGuides =
                        (settings.showSymmetryGuides && input.symmetry.isActive()) ||
                            (settings.showPerspectiveGuides && input.perspective.isActive())
                    if (!focusMode && hasVisibleGuides) {
                        // Match the actual overlay conditions. Paint an opaque background without
                        // a Surface's touch interception, so navigation still reaches the canvas.
                        Text(
                            text = stringResource(R.string.canvasscreen_guides_on),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier =
                                Modifier
                                    .align(if (settings.rightHandedInterface) Alignment.TopStart else Alignment.TopEnd)
                                    .padding(8.dp)
                                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            val model3d = modelMesh
            if (model3d != null && showModel && !focusMode) {
                val modelInteractive = panel == EditorPanel.NONE && !showCopyPaste
                ModelCompanion(
                    mesh = model3d,
                    artwork = canvasPreviewBitmap,
                    painter = modelPainter,
                    materialMaps = materialBitmaps,
                    materialChannel = materialChannel,
                    materialValue = materialValue,
                    onMaterialChannel = viewModel.model::selectChannel,
                    onMaterialValue = viewModel.model::setPaintValue,
                    onClose = { showModel = false },
                    interactive = modelInteractive,
                    // Modal content and its scrim keep input precedence without recreating the model view.
                    modifier = Modifier.zIndex(if (modelInteractive) 4f else 0f),
                )
            }
            if (ready != null && !focusMode) {
                StudioSidebar(
                    state =
                        StudioSidebarState(
                            size =
                                when {
                                    input.tool == ToolType.ERASER -> input.eraserSize
                                    input.tool == ToolType.SMUDGE -> (input.smudgeParams ?: input.brushParams).size
                                    else -> input.brushParams.size
                                },
                            opacity = (input.smudgeParams?.takeIf { input.tool == ToolType.SMUDGE } ?: input.brushParams).opacity,
                            canUndo = history.canUndo,
                            canRedo = history.canRedo,
                            eyedropperActive = input.tool == ToolType.EYEDROPPER,
                            sizeRange =
                                when (input.tool) {
                                    ToolType.ERASER -> MIN_BRUSH_SIZE..MAX_BRUSH_SIZE
                                    ToolType.SMUDGE -> (input.smudgeParams ?: input.brushParams).sizeLimits
                                    else -> input.brushParams.sizeLimits
                                },
                            opacityRange =
                                (
                                    input.smudgeParams?.takeIf {
                                        input.tool == ToolType.SMUDGE
                                    } ?: input.brushParams
                                ).opacityLimits,
                        ),
                    actions =
                        StudioSidebarActions(
                            onSize = if (input.tool == ToolType.ERASER) viewModel::setEraserSize else viewModel::setBrushSize,
                            onOpacity = viewModel::setBrushOpacity,
                            onModify = viewModel::startEyedropper,
                            onUndo = viewModel::undo,
                            onRedo = viewModel::redo,
                            onQuickMenu = {
                                // Switched off in Prefs > Gesture controls, a long press on modify does nothing.
                                if (settings.modifyHoldQuickMenu) {
                                    canvasView?.cancelActiveGesture()
                                    quickMenu = true
                                }
                            },
                            onHistory = {
                                canvasView?.cancelActiveGesture()
                                showHistory = true
                            },
                        ),
                    modifier =
                        if (settings.rightHandedInterface) {
                            Modifier.align(Alignment.CenterEnd).padding(end = 8.dp)
                        } else {
                            Modifier.align(Alignment.CenterStart).padding(start = 8.dp)
                        },
                )
            }
            if (showReference && ready != null) {
                // Draw after either sidebar, but before bottom toolbars and modal panels.
                ReferenceCompanion(
                    projectId = projectId,
                    uri = referenceUri,
                    onImport = importReference,
                    onClose = { showReference = false },
                    onColorPicked = viewModel::onColorPicked,
                    // Keep the floating window below the actual focus-exit target.
                    modifier = Modifier.padding(top = if (focusMode) focusExitSize + 8.dp else 0.dp),
                    canvas = CanvasReference(referenceCanvas, canvasPreviewBitmap) { referenceCanvas = it },
                )
            }
            if (showMixingTray && ready != null) {
                com.artflow.studio.presentation.ui.components.editor.SpectralMixingTray(
                    activeBrushColor = input.brushColor,
                    onPickColor = viewModel::onColorPicked,
                    onClose = { showMixingTray = false },
                    modifier = Modifier.padding(top = if (focusMode) focusExitSize + 8.dp else 0.dp),
                )
            }
            val showPhysicalHud =
                ready != null &&
                    !focusMode &&
                    (input.brushParams.physicalMode != com.artflow.studio.domain.model.brush.PhysicalPaintMode.NONE || pinPhysicalHud)
            if (showPhysicalHud) {
                com.artflow.studio.presentation.ui.components.editor.PhysicalPaintHud(
                    state =
                        com.artflow.studio.presentation.ui.components.editor.PhysicalPaintHudState(
                            mode = input.brushParams.physicalMode,
                            hasWetPaint = hasActiveWetPaint,
                            isPaused = physicalWetPaused,
                            tiltGravityEnabled = physicalTiltGravity,
                            lightAngle = physicalLightAngle,
                            lightElevation = physicalLightElevation,
                            impastoDepth = physicalImpastoDepth,
                        ),
                    actions =
                        com.artflow.studio.presentation.ui.components.editor.PhysicalPaintHudActions(
                            onTogglePause = viewModel.physicalStudio::toggleWetPaused,
                            onToggleTiltGravity = viewModel.physicalStudio::toggleTiltGravity,
                            onDryLayer = viewModel.physicalStudio::dryActiveLayer,
                            onDryAll = viewModel.physicalStudio::dryAllLayers,
                            onRewetLayer = viewModel.physicalStudio::rewetActiveLayer,
                            onLightingChange = viewModel.physicalStudio::setPhysicalLighting,
                            onOpenMixingTray = { showMixingTray = !showMixingTray },
                        ),
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                )
            }
            if (ready != null && !focusMode) {
                val toolbarLift = if (pageAssist) PAGE_ASSIST_HEIGHT else 0.dp
                ContextToolbar(viewModel, input, canvasView, Modifier.align(Alignment.BottomCenter).padding(bottom = toolbarLift)) {
                    panel = it
                }
                if (pageAssist) {
                    PageAssistBar(
                        pageCount = timeline.frameCount,
                        activePage = timeline.activeIndex,
                        thumbnails = pageImages,
                        actions =
                            PageAssistActions(
                                onSelect = { viewModel.selectFrame(it) },
                                onAdd = { viewModel.addFrame(false) },
                                onDuplicate = { viewModel.addFrame(true) },
                                onDelete = { viewModel.deleteFrame(it) },
                                onMove = { from, to -> viewModel.moveFrame(from, to) },
                                onClose = { pageAssist = false },
                            ),
                        modifier = Modifier.align(Alignment.BottomCenter).widthIn(max = 720.dp),
                    )
                }
            }
            val quad = transformQuad
            if (quad != null && ready != null && input.tool == ToolType.TRANSFORM) {
                TransformOverlay(
                    quad = quad,
                    canvasWidth = ready.width,
                    canvasHeight = ready.height,
                    view = ViewTransform(viewScale, viewOffsetX, viewOffsetY, viewRotation),
                    modifier = Modifier.fillMaxSize(),
                    snapping = input.transformAssist.snapping,
                )
            }
            shapeEdit?.let { edit ->
                if (edit.editing && ready != null) {
                    ShapeNodesOverlay(
                        nodes = edit.nodes,
                        canvasWidth = ready.width,
                        canvasHeight = ready.height,
                        view = ViewTransform(viewScale, viewOffsetX, viewOffsetY, viewRotation),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                ShapeEditBar(
                    edit = edit,
                    onEdit = { canvasView?.beginShapeEdit() },
                    onDone = { canvasView?.dismissShapeEdit() },
                    modifier = Modifier.align(Alignment.TopCenter).zIndex(4f),
                )
            }
            colorDropThreshold?.let { threshold ->
                ColorDropThresholdBar(
                    threshold = threshold,
                    onChange = { colorDropThreshold = it },
                    // Read the state itself: the slider can finish before the latest value recomposes.
                    onCommit = { colorDropThreshold?.let { latest -> canvasView?.adjustColorDrop(latest.roundToInt()) } },
                    continueFilling = continueFilling,
                    onContinueFilling = {
                        continueFilling = !continueFilling
                        canvasView?.continueFilling = continueFilling
                    },
                    onDone = {
                        colorDropThreshold = null
                        continueFilling = false
                        canvasView?.continueFilling = false
                    },
                    modifier = Modifier.align(Alignment.TopCenter).zIndex(4f),
                )
            }
            eyedropper?.let { loupe -> EyedropperRing(loupe, Modifier.fillMaxSize()) }
            brushCursor?.let { cursor ->
                Canvas(Modifier.fillMaxSize()) {
                    val center = Offset(cursor.x, cursor.y)
                    val radius = cursor.radius.coerceAtLeast(2f)
                    drawCircle(Color.White, radius = radius + 1f, center = center, style = Stroke(1.5f))
                    drawCircle(Color.Black.copy(alpha = 0.7f), radius = radius, center = center, style = Stroke(1f))
                }
            }
            val mesh = warpMesh
            if (mesh != null && ready != null && input.tool == ToolType.TRANSFORM) {
                WarpOverlay(
                    mesh = mesh,
                    canvasWidth = ready.width,
                    canvasHeight = ready.height,
                    view = ViewTransform(viewScale, viewOffsetX, viewOffsetY, viewRotation),
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (showHistory) {
                HistoryScrubber(
                    undoDepth = history.undoDepth,
                    redoDepth = history.redoDepth,
                    onStep = viewModel::jumpToHistory,
                    onDone = { showHistory = false },
                    modifier = Modifier.align(Alignment.BottomCenter).zIndex(6f),
                )
            }
            if (quickMenu) {
                // Every action a QuickMenu slot can hold; settings keep which six are on the ring.
                val catalogue =
                    listOf(
                        QuickAction("New layer", Icons.Default.Add) { viewModel.addLayer() },
                        QuickAction("Merge down", Icons.Default.MergeType) { viewModel.mergeLayerDown(activeLayerId) },
                        QuickAction("Flip horizontal", Icons.Default.Flip) { viewModel.canvasOps.flipCanvas(false) },
                        QuickAction("Flip vertical", Icons.Default.Flip) { viewModel.canvasOps.flipCanvas(true) },
                        QuickAction("Clear layer", Icons.Default.LayersClear) { viewModel.clipboard.clear() },
                        QuickAction("Copy", Icons.Default.ContentCopy) { viewModel.clipboard.copy() },
                        QuickAction("Paste", Icons.Default.ContentPaste) { viewModel.clipboard.paste() },
                        QuickAction("Duplicate layer", Icons.Default.ContentCopy) { viewModel.duplicateActiveLayer() },
                        QuickAction("Undo", Icons.Default.Undo) { viewModel.undo() },
                        QuickAction("Redo", Icons.Default.Redo) { viewModel.redo() },
                        QuickAction("Full screen", Icons.Default.Fullscreen) { focusMode = true },
                        QuickAction("Layers", Icons.Default.Layers) { panel = EditorPanel.LAYERS },
                    )
                RadialQuickMenu(
                    actions = settings.quickMenu.map { label -> catalogue.firstOrNull { it.label == label } ?: catalogue.first() },
                    choices = catalogue,
                    onAssign = { slot, choice ->
                        viewModel.updateSettings { current ->
                            val slots = current.quickMenu.toMutableList()
                            slots[slot] = choice.label
                            current.copy(quickMenu = slots)
                        }
                    },
                    onMore = {
                        quickMenu = false
                        panel = EditorPanel.QUICK
                    },
                    onDismiss = { quickMenu = false },
                    modifier = Modifier.zIndex(7f),
                )
            }
            opacityLayer?.let { id ->
                val layer = layers.firstOrNull { it.id == id }
                if (layer == null) {
                    opacityLayer = null
                } else {
                    LayerOpacityOverlay(
                        opacity = layer.opacity,
                        onChange = { viewModel.setLayerOpacity(id, it) },
                        onDone = { opacityLayer = null },
                        modifier = Modifier.zIndex(5f),
                        layerId = id,
                        parameterGestures = layerParameterGestures,
                    )
                }
            }
            NavigationHud(navReadout, modifier = Modifier.align(Alignment.TopCenter).zIndex(4f))
            val crop = cropBox
            if (crop != null && ready != null) {
                CropOverlay(
                    box = crop,
                    canvasWidth = ready.width,
                    canvasHeight = ready.height,
                    view = ViewTransform(viewScale, viewOffsetX, viewOffsetY, viewRotation),
                    onChange = { cropBox = it },
                    aspect = cropAspect,
                    modifier = Modifier.fillMaxSize().zIndex(5f),
                )
                CropBar(
                    box = crop,
                    aspect = cropAspect,
                    onAspect = { cropAspect = it },
                    onSettings = {
                        cropBox = null
                        panel = EditorPanel.CANVAS
                    },
                    onReset = {
                        cropAspect = null
                        cropBox = CropBox.Box.of(ready.width, ready.height)
                    },
                    onCancel = {
                        cropAspect = null
                        cropBox = null
                    },
                    onDone = {
                        cropAspect = null
                        cropBox = null
                        if (crop != CropBox.Box.of(ready.width, ready.height)) viewModel.canvasOps.cropCanvas(crop.toBounds())
                    },
                    modifier = Modifier.align(Alignment.TopCenter).zIndex(6f),
                )
            }
            adjustment?.let { active ->
                AdjustmentOverlay(
                    state = active,
                    actions =
                        AdjustmentOverlayActions(
                            onAmount = viewModel.adjustments::setAmount,
                            onAngle = viewModel.adjustments::setAngle,
                            onParameter = viewModel.adjustments::setParameter,
                            onParameters = viewModel.adjustments::setParameters,
                            onCancel = viewModel.adjustments::cancel,
                            onApply = viewModel.adjustments::apply,
                            onPencil = viewModel.adjustments::setPencil,
                            onPaint = { point, width, height ->
                                val size = ready
                                if (size != null) {
                                    val view = ViewTransform(viewScale, viewOffsetX, viewOffsetY, viewRotation)
                                    val at = view.toCanvas(point, width, height, size.width, size.height)
                                    if (active.kind.usesPoint) {
                                        viewModel.adjustments.setPoint(at.x, at.y)
                                    } else {
                                        viewModel.adjustments.paintAt(at.x, at.y, input.brushParams.size / 2f)
                                    }
                                }
                            },
                        ),
                    modifier = Modifier.zIndex(5f),
                )
            }
            if (showCopyPaste && ready != null) {
                CopyPasteMenu(
                    canPaste = hasClipboard,
                    actions =
                        CopyPasteActions(
                            onCut = { viewModel.clipboard.copy(cut = true) },
                            onCopy = { viewModel.clipboard.copy() },
                            onCopyAll = viewModel.clipboard::copyMerged,
                            onDuplicate = viewModel::duplicateActiveLayer,
                            onCutAndPaste = viewModel.clipboard::cutAndPaste,
                            onCopyAndPaste = viewModel.clipboard::copyAndPaste,
                            onPaste = viewModel.clipboard::paste,
                            onDismiss = { showCopyPaste = false },
                        ),
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
            if (panel != EditorPanel.NONE && wide) {
                StudioPopover(
                    alignEnd = panel == EditorPanel.COLOUR || panel == EditorPanel.LAYERS,
                    onDismiss = dismissPanel,
                    content = panelContent,
                )
            }
            if (panel != EditorPanel.NONE && !wide) {
                // Phones: the panel rises over the canvas inside the editor window, below the top bar.
                StudioBottomPanel(onDismiss = dismissPanel, content = panelContent)
            }
            // Notices appear near the top centre, as in Procreate, and let taps through to the controls below.
            NoticePill(
                snackbarHostState,
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp, start = 56.dp, end = 56.dp)
                    .zIndex(8f),
            )
            if (focusMode) {
                FilledTonalIconButton(
                    onClick = {
                        canvasView?.cancelActiveGesture()
                        focusMode = false
                    },
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .size(focusExitSize),
                ) {
                    Icon(Icons.Default.FullscreenExit, contentDescription = stringResource(R.string.canvasscreen_exit_focus_mode))
                }
            }
        }
    }

    if (showReplay) {
        val replayFrames by produceState<List<java.io.File>?>(null, projectId, viewModel) {
            viewModel.withTimelapseFrames(projectId) { frames ->
                value = frames
                awaitCancellation()
            }
            showReplay = false
        }
        replayFrames?.let { frames ->
            TimelapseReplay(
                frames = frames,
                onExport = { fullLength ->
                    showReplay = false
                    panel = EditorPanel.EXPORT
                    viewModel.exportTimelapse(fullLength)
                },
                onDismiss = { showReplay = false },
            )
        }
    }

    if (showBrushEditor) {
        // With Smudge active the top-bar picker edits the smudge brush, as its own "Choose Smudge brush"
        // route does; it must neither overwrite the paint brush nor switch the tool to Paint.
        val editingSmudge = input.tool == ToolType.SMUDGE
        BrushStudioDialog(
            initial = if (editingSmudge) input.smudgeParams ?: input.brushParams else input.brushParams,
            onApply = {
                if (editingSmudge) {
                    viewModel.setSmudgeParams(it)
                } else {
                    viewModel.setBrushParams(it)
                    if (input.tool != ToolType.BRUSH) viewModel.setTool(ToolType.BRUSH)
                }
            },
            onDismiss = { showBrushEditor = false },
        )
    }

    val projected by viewModel.projection.image.collectAsState()
    CanvasProjection(settings.projectCanvas, projected) { side ->
        if (side == null) viewModel.projection.stop() else viewModel.projection.start(side)
    }

    layers.firstOrNull { it.id == effectsLayerId }?.let { layer ->
        LayerEffectsDialog(
            layer = layer,
            currentColor = input.brushColor or 0xFF000000.toInt(),
            onApply = { viewModel.setLayerEffects(layer.id, it) },
            onDismiss = { effectsLayerId = null },
        )
    }
    if (ready?.recoveryAvailable == true && (showRecoveryDialog || resolvingRecovery)) {
        RecoveryDialog(
            dirty = dirty,
            busy = resolvingRecovery,
            onDismiss = {
                viewModel.dismissRecovery()
                showRecoveryDialog = false
            },
            onRecover = {
                viewModel.recoverAutosave()
                showRecoveryDialog = false
            },
            onCopy = {
                viewModel.saveRecoveryCopy()
                showRecoveryDialog = false
            },
            onDiscard = {
                viewModel.discardRecovery()
                showRecoveryDialog = false
            },
        )
    }

    if (showExitConfirm) {
        val protected = ready?.recoveryAvailable == true
        AlertDialog(
            onDismissRequest = { if (!saving) showExitConfirm = false },
            title = { Text(stringResource(R.string.canvasscreen_save_changes)) },
            text = {
                val message = if (protected) R.string.recovery_exit_notice else R.string.canvasscreen_this_project_has_unsaved_changes
                Text(stringResource(message))
            },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    if (protected) {
                        showExitConfirm = false
                        showRecoveryDialog = true
                    } else {
                        viewModel.save {
                            showExitConfirm = false
                            onNavigateBack()
                        }
                    }
                }) {
                    Text(
                        when {
                            saving -> stringResource(R.string.canvas_finishing)
                            protected -> stringResource(R.string.recovery_review)
                            else -> stringResource(R.string.canvas_save_and_leave)
                        },
                    )
                }
            },
            dismissButton = {
                FlowRow {
                    TextButton(
                        enabled = !saving,
                        onClick = { showExitConfirm = false },
                    ) { Text(stringResource(R.string.canvasscreen_stay)) }
                    TextButton(enabled = !saving, onClick = {
                        viewModel.discardChanges {
                            showExitConfirm = false
                            onNavigateBack()
                        }
                    }) { Text(stringResource(R.string.canvasscreen_discard_and_leave)) }
                }
            },
        )
    }
}

@Composable
private fun ToolOptionsPanel(
    viewModel: CanvasViewModel,
    input: EditorInput,
    canvasView: ArtFlowCanvasView?,
    onChooseCloneSource: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(input.tool.displayName, style = MaterialTheme.typography.titleMedium)
        Text(
            toolHint(input.tool),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (input.tool == ToolType.GRADIENT) {
            Text(stringResource(R.string.canvasscreen_gradient_direction), style = MaterialTheme.typography.labelMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                com.artflow.studio.core.tool.GradientTool.GradientType.entries.forEach { type ->
                    FilterChip(
                        selected = input.gradientType == type,
                        onClick = { viewModel.setGradient(input.gradient, type) },
                        label = { Text(type.displayName, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
            Text(stringResource(R.string.canvasscreen_ramp), style = MaterialTheme.typography.labelMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                com.artflow.studio.core.tool.GradientTool.Presets.ALL.forEach { preset ->
                    AssistChip(
                        onClick = { viewModel.setGradient(preset, input.gradientType) },
                        label = { Text(preset.name, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
        }

        if (input.tool == ToolType.PAINT_BUCKET) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = input.fillContiguous,
                    onCheckedChange = { viewModel.setFillSettings(input.fillTolerance, it) },
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.canvasscreen_only_fill_the_connected_region), style = MaterialTheme.typography.bodySmall)
            }
            Text("Close gaps up to ${input.fillGapClose} px", style = MaterialTheme.typography.labelSmall)
            Slider(
                value = input.fillGapClose.toFloat(),
                onValueChange = { viewModel.setFillGapClose(it.roundToInt()) },
                valueRange = 0f..16f,
                steps = 15,
                modifier = Modifier.semantics { contentDescription = "Close gaps" },
            )
        }

        if (input.tool == ToolType.SHAPE) {
            Text(stringResource(R.string.brush_adv_shape), style = MaterialTheme.typography.labelMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                com.artflow.studio.presentation.ui.components.canvas.ShapeKind.entries.forEach { kind ->
                    FilterChip(
                        selected = input.shapeKind == kind,
                        onClick = { viewModel.setShapeSettings(kind, input.shapeFilled) },
                        label = { Text(kind.displayName, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = input.shapeFilled,
                    onCheckedChange = { viewModel.setShapeSettings(input.shapeKind, it) },
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.canvasscreen_filled), style = MaterialTheme.typography.bodySmall)
            }
        }

        if (input.tool == ToolType.ERASER) {
            OwnBrushOptions("Erasing", "eraser", input.eraserParams, input.brushParams, viewModel::setEraserParams)
        }
        if (input.tool == ToolType.SMUDGE) {
            Text(
                "Smudge strength ${(input.smudge.strength * 100).toInt()}% · hardness ${(input.smudge.hardness * 100).toInt()}%",
                style = MaterialTheme.typography.bodySmall,
            )
            OwnBrushOptions("Smudging", "smudge", input.smudgeParams, input.brushParams, viewModel::setSmudgeParams)
        }
        if (input.tool == ToolType.LIQUIFY) {
            Text(
                stringResource(R.string.canvasscreen_liquify_mode, input.liquify.mode.displayName),
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                com.artflow.studio.core.tool.LiquifyTool.Mode.entries.forEach { mode ->
                    FilterChip(
                        selected = input.liquify.mode == mode,
                        onClick = { viewModel.setLiquifySettings(input.liquify.copy(mode = mode)) },
                        label = { Text(mode.displayName, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
            val frozenPercent = canvasView?.liquifyFrozenPercent ?: 0
            val hasFrozenAreas = canvasView?.hasLiquifyFrozenAreas == true
            val frozenAmount = if (hasFrozenAreas && frozenPercent == 0) "less than 1" else frozenPercent.toString()
            Text("Frozen area: $frozenAmount% of canvas", style = MaterialTheme.typography.bodySmall)
            Text(
                "Freeze protects pixels from later Liquify strokes. Reset, other edits or leaving Liquify clear the frozen areas.",
                style = MaterialTheme.typography.labelSmall,
            )
            TextButton(onClick = { canvasView?.clearLiquifyFreeze() }, enabled = hasFrozenAreas) { Text("Clear frozen areas") }
            // Liquify paints with the brush size, as the sidebar and the brush outline show it.
            Text("Size ${input.brushParams.size.toInt()} px", style = MaterialTheme.typography.labelSmall)
            Slider(
                value = input.brushParams.size.coerceIn(8f, 400f),
                onValueChange = viewModel::setBrushSize,
                valueRange = 8f..400f,
                modifier = Modifier.semantics { contentDescription = "Liquify size" },
            )
            Text(
                stringResource(R.string.canvasscreen_liquify_distortion, (input.liquify.strength * 100).toInt()),
                style = MaterialTheme.typography.labelSmall,
            )
            Slider(
                value = input.liquify.strength.coerceIn(0f, 1f),
                onValueChange = { viewModel.setLiquifySettings(input.liquify.copy(strength = it)) },
                modifier = Modifier.semantics { contentDescription = "Liquify distortion" },
            )
            Text("Momentum ${(input.liquify.momentum * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
            Slider(
                value = input.liquify.momentum.coerceIn(0f, 1f),
                onValueChange = { viewModel.setLiquifySettings(input.liquify.copy(momentum = it)) },
                modifier = Modifier.semantics { contentDescription = "Liquify momentum" },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Pressure", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                Switch(
                    checked = input.liquify.usePressure,
                    onCheckedChange = { viewModel.setLiquifySettings(input.liquify.copy(usePressure = it)) },
                    modifier = Modifier.semantics { contentDescription = "Liquify pressure" },
                )
            }
            canvasView?.liquifyAdjustGesture?.takeIf { it != 0L }?.let { gesture ->
                // Adjust re-renders the last gesture at a fraction of its distortion when released.
                var amount by remember(gesture) { mutableFloatStateOf(1f) }
                Text("Adjust last gesture ${(amount * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = amount,
                    onValueChange = { amount = it },
                    onValueChangeFinished = { canvasView?.adjustLiquify(amount) },
                    modifier = Modifier.semantics { contentDescription = "Adjust last liquify gesture" },
                )
            }
            TextButton(onClick = {
                canvasView?.resetLiquifyState()
                viewModel.resetLiquify()
            }) { Text("Reset liquify") }
        }
        if (input.tool == ToolType.TRANSFORM) TransformOptions(viewModel, input, canvasView)
        if (input.tool == ToolType.BRUSH) BrushAssistOptions(viewModel, input)
        if (input.tool == ToolType.CLONE_STAMP) {
            CloneOptions(viewModel, input, canvasView, onChooseCloneSource)
        }
    }
}

@Composable
private fun CloneOptions(
    viewModel: CanvasViewModel,
    input: EditorInput,
    canvasView: ArtFlowCanvasView?,
    onChooseSource: () -> Unit,
) {
    val source = canvasView?.cloneSource
    Text(
        if (canvasView?.isChoosingCloneSource != false) {
            stringResource(R.string.canvasscreen_tap_to_set_the_clone_source_then_drag)
        } else {
            "Source: ${source?.first?.roundToInt()}, ${source?.second?.roundToInt()} px"
        },
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedButton(
        onClick = {
            canvasView?.requestCloneSourceSelection()
            onChooseSource()
        },
        enabled = canvasView != null,
    ) {
        Text(if (source == null) "Set clone source" else "Choose new clone source")
    }
    if (source != null && canvasView?.isChoosingCloneSource == true) {
        TextButton(onClick = { canvasView.cancelCloneSourceSelection() }) { Text("Keep current clone source") }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Aligned strokes", modifier = Modifier.weight(1f))
        Switch(
            checked = input.clone.aligned,
            onCheckedChange = { viewModel.setCloneSettings(input.clone.copy(aligned = it)) },
            modifier = Modifier.semantics { contentDescription = "Aligned clone strokes" },
        )
    }
    Text(
        if (input.clone.aligned) "Keep the source offset between strokes." else "Start every stroke from the chosen source.",
        style = MaterialTheme.typography.bodySmall,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Sample all layers", modifier = Modifier.weight(1f))
        Switch(
            checked = input.clone.sampleAllLayers,
            onCheckedChange = { viewModel.setCloneSettings(input.clone.copy(sampleAllLayers = it)) },
            modifier = Modifier.semantics { contentDescription = "Sample all layers for clone" },
        )
    }
}

/**
 * Procreate lets the eraser and Smudge each keep a brush of their own; until one is chosen they use
 * the paint brush. [doing] names the action ("Erasing") and [tool] the tool ("eraser").
 */
@Composable
private fun OwnBrushOptions(
    doing: String,
    tool: String,
    own: BrushParams?,
    paintBrush: BrushParams,
    onChoose: (BrushParams?) -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    Text(
        if (own == null) "$doing with the paint brush" else "$doing with its own brush",
        style = MaterialTheme.typography.bodySmall,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { choosing = true }) { Text("Choose $tool brush") }
        if (own != null) TextButton(onClick = { onChoose(null) }) { Text("Use the paint brush") }
    }
    if (choosing) {
        BrushStudioDialog(
            initial = own ?: paintBrush,
            onApply = onChoose,
            onDismiss = { choosing = false },
        )
    }
}

/** What the active tool does, shown at the top of its options. */
private fun toolHint(tool: ToolType): String =
    when (tool) {
        ToolType.BRUSH -> {
            "Pressure controls size and opacity; tap Brush for the full dynamics panel."
        }

        ToolType.ERASER -> {
            "Erases to transparency on the active layer. Two fingers to navigate; the stylus keeps painting."
        }

        ToolType.SMUDGE -> {
            "Pull colour along the stroke. Lower strength gives a softer blend."
        }

        ToolType.CLONE_STAMP -> {
            "Choose a source, then tap or drag to copy its pixels."
        }

        ToolType.HEALING -> {
            "Spot-heals blemishes by matching the surrounding texture."
        }

        ToolType.LIQUIFY -> {
            "Push, twirl, pinch or bloat pixels with a displacement map."
        }

        ToolType.PAINT_BUCKET -> {
            "Flood fills the area under the tap within the tolerance."
        }

        ToolType.GRADIENT -> {
            "Drag to set the gradient axis; the ramp is chosen in the colour panel."
        }

        ToolType.LASSO_FILL -> {
            "Trace a shape; it fills with the current colour when you lift."
        }

        ToolType.TEXT -> {
            "Tap the canvas to place the current text."
        }

        ToolType.SHAPE -> {
            "Drag to draw the selected shape."
        }

        ToolType.SELECT_MAGIC_WAND -> {
            "Tap to select a colour region."
        }

        ToolType.EYEDROPPER -> {
            "Tap to pick a colour from the artwork."
        }

        ToolType.MOVE -> {
            "Drag to move the active layer's pixels."
        }

        ToolType.TRANSFORM -> {
            "Drag to move, scale or rotate the active layer — or only the selection when one is active."
        }

        ToolType.ZOOM -> {
            "Tap to zoom in; drag up to zoom in or down to zoom out."
        }

        else -> {
            "Drag on the canvas to use this tool."
        }
    }

/** After a ColorDrop, slide to fill more or less of the area, as with Procreate's drop threshold. */
@Composable
private fun ColorDropThresholdBar(
    threshold: Float,
    onChange: (Float) -> Unit,
    onCommit: () -> Unit,
    continueFilling: Boolean,
    onContinueFilling: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier,
) {
    Surface(shape = RoundedCornerShape(16.dp), tonalElevation = 4.dp, modifier = modifier.padding(12.dp).widthIn(max = 420.dp)) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.canvasscreen_color_drop_threshold, (threshold / 255f * 100).roundToInt()),
                style = MaterialTheme.typography.labelMedium,
            )
            Slider(
                value = threshold,
                onValueChange = onChange,
                onValueChangeFinished = onCommit,
                valueRange = 0f..255f,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            // Procreate's Continue Filling: further taps fill more areas with the same colour.
            TextButton(onClick = onContinueFilling) { Text(if (continueFilling) "Filling: tap areas" else "Continue filling") }
            TextButton(onClick = onDone) { Text(stringResource(R.string.layeropacityoverlay_done)) }
        }
    }
}

/**
 * Procreate's eyedropper loupe: a ring around the sampled point, the colour found on its upper half
 * and the colour it replaces on the lower half.
 */
@Composable
private fun EyedropperRing(
    loupe: EyedropperLoupe,
    modifier: Modifier,
) {
    val density = LocalDensity.current
    Canvas(modifier) {
        val radius = with(density) { 56.dp.toPx() }
        val band = with(density) { 18.dp.toPx() }
        val corner = Offset(loupe.x - radius, loupe.y - radius)
        val size = Size(radius * 2, radius * 2)
        drawArc(Color(loupe.color), 180f, 180f, false, corner, size, style = Stroke(band))
        drawArc(Color(loupe.previous), 0f, 180f, false, corner, size, style = Stroke(band))
        drawCircle(Color.White, radius + band / 2, Offset(loupe.x, loupe.y), style = Stroke(2f))
        drawCircle(Color.Black.copy(alpha = 0.5f), radius - band / 2, Offset(loupe.x, loupe.y), style = Stroke(1.5f))
    }
}

/** QuickShape's banner: offers Edit Shape after a shape snaps, then closes node editing. */
@Composable
private fun ShapeEditBar(
    edit: ShapeEditState,
    onEdit: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier,
) {
    Surface(shape = RoundedCornerShape(16.dp), tonalElevation = 4.dp, modifier = modifier.padding(12.dp)) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            val name = edit.label.replaceFirstChar { it.uppercase() }
            Text(
                if (edit.editing) "Drag the points to reshape the $name" else "$name created",
                style = MaterialTheme.typography.labelMedium,
            )
            if (edit.editing) {
                TextButton(onClick = onDone) { Text(stringResource(R.string.layeropacityoverlay_done)) }
            } else {
                TextButton(onClick = onEdit) { Text(stringResource(R.string.canvasscreen_edit_shape)) }
            }
        }
    }
}

/** Non-modal bar for the active tool: selection kinds, transform modes or the mask-painting exit. */
@Composable
private fun ContextToolbar(
    viewModel: CanvasViewModel,
    input: EditorInput,
    canvasView: ArtFlowCanvasView?,
    modifier: Modifier,
    openPanel: (EditorPanel) -> Unit,
) {
    val savedSelections by viewModel.savedSelections.saved.collectAsState()
    when {
        input.tool.group == ToolGroup.SELECTION -> {
            SelectionToolbar(
                tool = input.tool,
                mode = input.selectionMode,
                actions =
                    SelectionToolbarActions(
                        onTool = viewModel::setTool,
                        onMode = viewModel::setSelectionMode,
                        onInvert = viewModel::invertSelection,
                        onCopyPaste = viewModel.clipboard::copyAndPaste,
                        onMore = { openPanel(EditorPanel.SELECTION) },
                        onClear = { viewModel.clipboard.clear() },
                        onDeselect = viewModel::clearSelection,
                        onColorFill = { viewModel.clipboard.fill(input.brushColor) },
                        onSave = {
                            viewModel.savedSelections.save()
                        },
                        onLoad = viewModel.savedSelections::load,
                        onDelete = viewModel.savedSelections::delete,
                    ),
                modifier = modifier,
                savedCount = savedSelections.size,
            )
        }

        input.tool == ToolType.TRANSFORM -> {
            TransformToolbar(
                mode = input.transformMode,
                interpolation = input.transformInterpolation,
                actions =
                    TransformToolbarActions(
                        onMode = viewModel::setTransformMode,
                        onFlip = { horizontal ->
                            canvasView?.transformActiveLayer(flipHorizontal = horizontal, flipVertical = !horizontal)
                        },
                        onRotate = { canvasView?.transformActiveLayer(rotation = it) },
                        onFit = { canvasView?.fitTransformToCanvas() },
                        onReset = { canvasView?.resetTransform() },
                        onInterpolation = viewModel::setTransformInterpolation,
                        onAssist = viewModel::setTransformAssist,
                    ),
                modifier = modifier,
                assist = input.transformAssist,
            )
        }

        input.strokeDestination.isMask -> {
            AssistChip(
                onClick = { viewModel.setTool(ToolType.BRUSH) },
                label = {
                    Text(if (input.strokeDestination == StrokeDestination.MASK_REVEAL) "Mask: reveal · Done" else "Mask: hide · Done")
                },
                modifier = modifier.padding(16.dp),
            )
        }
    }
}

@Composable
private fun ClipboardActions(
    viewModel: CanvasViewModel,
    hasSelection: Boolean,
) {
    val hasClipboard by viewModel.clipboard.hasContent.collectAsState()
    Row(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AssistChip(onClick = { viewModel.clipboard.copy(cut = true) }, label = { Text(if (hasSelection) "Cut" else "Cut layer") })
        AssistChip(onClick = { viewModel.clipboard.copy() }, label = { Text(if (hasSelection) "Copy" else "Copy layer") })
        AssistChip(onClick = viewModel.clipboard::paste, enabled = hasClipboard, label = {
            Text(stringResource(R.string.canvasscreen_paste_as_layer))
        })
    }
}

@Composable
private fun BrushAssistOptions(
    viewModel: CanvasViewModel,
    input: EditorInput,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "StreamLine ${(input.brushParams.smoothing * 100).toInt()}%",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = input.brushParams.smoothing,
            onValueChange = { viewModel.setBrushParams(input.brushParams.copy(smoothing = it)) },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = input.quickShape, onCheckedChange = viewModel::setQuickShape)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.canvasscreen_quickshape_hold_at_the_end_of_a_stroke), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun TransformOptions(
    viewModel: CanvasViewModel,
    input: EditorInput,
    canvasView: ArtFlowCanvasView?,
) {
    var precisionTarget by remember { mutableStateOf<Pair<Layer, Long>?>(null) }
    val layers by viewModel.layers.collectAsState()
    val activeId by viewModel.activeLayerId.collectAsState()
    val selection by viewModel.selection.collectAsState()
    val active = layers.firstOrNull { it.id == activeId }
    precisionTarget?.let { (layer, revision) ->
        Dialog(onDismissRequest = { precisionTarget = null }) {
            Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.heightIn(max = 620.dp)) {
                TransformSheet(
                    layerName = if (layer.linkGroupId == null) layer.name else "${layer.name} + linked layers",
                    hasSelection = selection != null,
                    onApply = { viewModel.transformLayer(layer.id, revision, it) },
                    onClose = { precisionTarget = null },
                )
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            enabled = active != null,
            onClick = { active?.let { precisionTarget = it to viewModel.transformRevision() } },
        ) { Text(stringResource(R.string.layer_whole_transform)) }
        Text(stringResource(R.string.canvasscreen_drag_mode), style = MaterialTheme.typography.labelMedium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            com.artflow.studio.core.pixels.TransformQuad.Mode.entries.forEach { mode ->
                FilterChip(
                    selected = input.transformMode == mode,
                    onClick = { viewModel.setTransformMode(mode) },
                    label = { Text(mode.displayName, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
        if (input.transformMode == com.artflow.studio.core.pixels.TransformQuad.Mode.WARP) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Advanced mesh", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                Switch(
                    checked = input.advancedMesh,
                    onCheckedChange = viewModel::setAdvancedMesh,
                    modifier = Modifier.semantics { contentDescription = "Advanced mesh" },
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AssistChip(onClick = {
                canvasView?.transformActiveLayer(flipHorizontal = true)
            }, label = { Text(stringResource(R.string.editorchrome_flip_h)) })
            AssistChip(onClick = {
                canvasView?.transformActiveLayer(flipVertical = true)
            }, label = { Text(stringResource(R.string.editorchrome_flip_v)) })
            AssistChip(
                onClick = { canvasView?.transformActiveLayer(rotation = 45f) },
                label = { Text(stringResource(R.string.chip_rotate_45)) },
            )
            AssistChip(onClick = {
                canvasView?.transformActiveLayer(rotation = 90f)
            }, label = { Text(stringResource(R.string.editorchrome_rotate_90)) })
            AssistChip(onClick = {
                canvasView?.transformActiveLayer(scaleFactor = 0.5f)
            }, label = { Text(stringResource(R.string.canvasscreen_half_size)) })
            AssistChip(onClick = {
                canvasView?.transformActiveLayer(scaleFactor = 2f)
            }, label = { Text(stringResource(R.string.canvasscreen_double_size)) })
        }
    }
}

@Composable
private fun ErrorState(
    message: String,
    onRetry: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(12.dp))
        Text(message, color = MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(12.dp))
        Button(onClick = onRetry) { Text(stringResource(R.string.canvasscreen_retry)) }
    }
}

/** Room the Page Assist strip takes along the bottom of the canvas. */
private val PAGE_ASSIST_HEIGHT = 150.dp

private const val EXPORT_PREVIEW_SETTLE_MS = 150L

/** What the editor's Back handler closes, most specific first. */
private enum class BackTarget { PANEL, CROP, OPACITY, QUICK_MENU, REFERENCE, FOCUS, LEAVE }
