@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.artflow.studio.presentation.ui.components.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.artflow.studio.R
import com.artflow.studio.core.perspective.PerspectiveGuide
import com.artflow.studio.core.pixels.Quad
import com.artflow.studio.core.pixels.SelectionCombineMode
import com.artflow.studio.core.pixels.TransformQuad
import com.artflow.studio.core.pixels.WarpMesh
import com.artflow.studio.core.symmetry.SymmetryEngine
import com.artflow.studio.core.tool.ToolType
import com.artflow.studio.domain.model.brush.MAX_BRUSH_SIZE
import com.artflow.studio.domain.model.brush.MIN_BRUSH_OPACITY
import com.artflow.studio.domain.model.brush.MIN_BRUSH_SIZE
import com.artflow.studio.presentation.ui.theme.LocalArtFlowFlags
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Buttons of the studio top bar, in Procreate's order: workspace menus left, painting tools right. */
enum class StudioButton(
    val label: String,
) {
    GALLERY("Gallery"),
    ACTIONS("Actions"),
    ADJUSTMENTS("Adjustments"),
    SELECTION("Selection"),
    TRANSFORM("Transform"),
    PAINT("Paint"),
    SMUDGE("Smudge"),
    ERASE("Erase"),
    LAYERS("Layers"),
}

private fun StudioButton.icon(): ImageVector =
    when (this) {
        StudioButton.GALLERY -> Icons.Default.Collections
        StudioButton.ACTIONS -> Icons.Default.Build
        StudioButton.ADJUSTMENTS -> Icons.Default.AutoFixHigh
        StudioButton.SELECTION -> Icons.Default.HighlightAlt
        StudioButton.TRANSFORM -> Icons.Default.NearMe
        StudioButton.PAINT -> ToolType.BRUSH.icon()
        StudioButton.SMUDGE -> ToolType.SMUDGE.icon()
        StudioButton.ERASE -> ToolType.ERASER.icon()
        StudioButton.LAYERS -> Icons.Default.Layers
    }

/** Which top-bar button reflects the active tool. */
fun ToolType.studioButton(): StudioButton? =
    when (this) {
        ToolType.BRUSH -> StudioButton.PAINT
        ToolType.SMUDGE -> StudioButton.SMUDGE
        ToolType.ERASER -> StudioButton.ERASE
        ToolType.TRANSFORM, ToolType.MOVE -> StudioButton.TRANSFORM
        ToolType.SELECT_RECTANGLE, ToolType.SELECT_ELLIPSE, ToolType.SELECT_FREEHAND,
        ToolType.SELECT_LASSO, ToolType.SELECT_MAGIC_WAND,
        -> StudioButton.SELECTION
        ToolType.LIQUIFY, ToolType.CLONE_STAMP, ToolType.HEALING -> StudioButton.ADJUSTMENTS
        else -> null
    }

/**
 * Slim bar over the full-bleed canvas. [menuFor] supplies the drop-down content for a button
 * that opens a menu (Actions, Adjustments); [openMenu] names the one currently shown.
 */
@Composable
fun StudioTopBar(
    highlighted: Set<StudioButton>,
    openMenu: StudioButton?,
    onButton: (StudioButton) -> Unit,
    onDismissMenu: () -> Unit,
    menuFor: @Composable ColumnScope.(StudioButton) -> Unit,
    colorSwatch: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
        tonalElevation = 2.dp,
        shadowElevation = 4.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            BoxWithConstraints(
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
            ) {
                val modify: @Composable () -> Unit = {
                    val modifyButtons =
                        listOf(StudioButton.ACTIONS, StudioButton.ADJUSTMENTS, StudioButton.SELECTION, StudioButton.TRANSFORM)
                    modifyButtons.forEach { button ->
                        Box {
                            StudioIconButton(button, button in highlighted || openMenu == button) { onButton(button) }
                            DropdownMenu(expanded = openMenu == button, onDismissRequest = onDismissMenu) { menuFor(button) }
                        }
                    }
                }
                val paint: @Composable () -> Unit = {
                    listOf(StudioButton.PAINT, StudioButton.SMUDGE, StudioButton.ERASE, StudioButton.LAYERS).forEach { button ->
                        StudioIconButton(button, button in highlighted) { onButton(button) }
                    }
                }
                val gallery: @Composable () -> Unit = {
                    TextButton(onClick = { onButton(StudioButton.GALLERY) }, modifier = Modifier.heightIn(min = studioTouchSize())) {
                        Text(StudioButton.GALLERY.label, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (maxWidth < COMPACT_BAR_WIDTH) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            gallery()
                            modify()
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Row(
                                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) { paint() }
                            // Keep ColorDrop outside the scroller so it owns drags in every direction.
                            colorSwatch()
                        }
                    }
                } else {
                    Row(Modifier.heightIn(min = 52.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        gallery()
                        Row(
                            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                        ) { modify() }
                        paint()
                        colorSwatch()
                    }
                }
            }
            HorizontalDivider(thickness = 0.75.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        }
    }
}

/** Below this width one row cannot show every button at full size, so the top bar uses two rows. */
private val COMPACT_BAR_WIDTH = 560.dp

@Composable
internal fun studioTouchSize(): Dp = if (LocalArtFlowFlags.current.largeTouchTargets) 56.dp else 48.dp

@Composable
private fun StudioIconButton(
    button: StudioButton,
    active: Boolean,
    onClick: () -> Unit,
) {
    val activeBg = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    val activeBorder = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
    val pillShape = RoundedCornerShape(12.dp)
    IconToggleButton(
        checked = active,
        onCheckedChange = { onClick() },
        modifier =
            Modifier.size(studioTouchSize()).then(
                if (active) {
                    Modifier.clip(pillShape).background(activeBg, pillShape).border(0.75.dp, activeBorder, pillShape)
                } else {
                    Modifier
                },
            ),
    ) {
        Icon(
            button.icon(),
            contentDescription = button.label,
            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** State shown by the floating sidebar. Size and opacity are the active tool's values. */
data class StudioSidebarState(
    val size: Float,
    val opacity: Float,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val eyedropperActive: Boolean,
    /** The brush's own size and opacity limits, which the sliders span end to end. */
    val sizeRange: ClosedFloatingPointRange<Float> = MIN_BRUSH_SIZE..MAX_BRUSH_SIZE,
    val opacityRange: ClosedFloatingPointRange<Float> = MIN_BRUSH_OPACITY..1f,
)

data class StudioSidebarActions(
    val onSize: (Float) -> Unit,
    val onOpacity: (Float) -> Unit,
    val onModify: () -> Unit,
    val onUndo: () -> Unit,
    val onRedo: () -> Unit,
    /** Touch and hold the modify button: Procreate's QuickMenu. */
    val onQuickMenu: (() -> Unit)? = null,
    /** Touch and hold undo or redo: scrub through the history. */
    val onHistory: () -> Unit = {},
)

/** Brush size slider, modify (eyedropper) button, opacity slider, undo and redo. */
@Composable
fun StudioSidebar(
    state: StudioSidebarState,
    actions: StudioSidebarActions,
    modifier: Modifier = Modifier,
    dockRight: Boolean = false,
) {
    BoxWithConstraints(modifier) {
        val target = studioTouchSize()
        // Leave room for the buttons and gaps. Move history to the next column before a
        // slider would become too small to touch. Allow for independent dp rounding.
        val singleColumn = maxHeight >= target * 5 + SIDEBAR_GAP * 8 + 4.dp
        val fixedHeight = if (singleColumn) target * 3 + SIDEBAR_GAP * 8 else target + SIDEBAR_GAP * 6
        val sliderHeight = ((maxHeight - fixedHeight - 4.dp) / 2).coerceIn(target, MAX_SLIDER)
        // Keep the centre of the artwork exposed even when both dimensions are small.
        val sidebarWidth = (maxWidth / 3).coerceAtLeast(target + SIDEBAR_GAP * 2)
        // The hand preference names a physical edge. Row order follows the reading direction.
        val dockAtEnd = dockRight == (LocalLayoutDirection.current == LayoutDirection.Ltr)
        StudioSidebarContent(state, actions, sliderHeight, singleColumn, sidebarWidth, dockAtEnd)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StudioSidebarContent(
    state: StudioSidebarState,
    actions: StudioSidebarActions,
    sliderHeight: Dp,
    singleColumn: Boolean,
    sidebarWidth: Dp,
    dockAtEnd: Boolean,
) {
    var draggingSize by remember { mutableStateOf(false) }
    var draggingOpacity by remember { mutableStateOf(false) }
    val sizeText = stringResource(R.string.editor_size_value, state.size.roundToInt())
    val opacityText = stringResource(R.string.editor_opacity_value, (state.opacity * 100).roundToInt())
    // Keep the controls pinned under the pointer. The readout gets only the remaining space
    // on the canvas side, even when the number grows or the artist uses large text.
    val readout: @Composable RowScope.() -> Unit = {
        if (draggingSize || draggingOpacity) {
            SliderReadoutPill(
                text = if (draggingSize) sizeText else opacityText,
                previewFraction = if (draggingSize) sizeToSlider(state.size, state.sizeRange) else null,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp, if (dockAtEnd) Alignment.End else Alignment.Start),
    ) {
        if (dockAtEnd) readout()
        Surface(
            modifier = Modifier.widthIn(max = sidebarWidth),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
            border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            shadowElevation = 8.dp,
        ) {
            // A very short split window can need more columns. Scroll across them, leaving
            // vertical gestures to the sliders.
            FlowColumn(
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = SIDEBAR_GAP, vertical = SIDEBAR_GAP * 2),
                maxItemsInEachColumn = if (singleColumn) 5 else 3,
                horizontalArrangement = Arrangement.spacedBy(SIDEBAR_GAP),
                verticalArrangement = Arrangement.spacedBy(SIDEBAR_GAP),
            ) {
                VerticalSlider(
                    value = sizeToSlider(state.size, state.sizeRange),
                    onValueChange = { actions.onSize(sliderToSize(it, state.sizeRange)) },
                    label = stringResource(R.string.studiochrome_brush_size, state.size.roundToInt()),
                    valueDescription = sizeText,
                    height = sliderHeight,
                    onDraggingChanged = { draggingSize = it },
                )
                val pickDescription = stringResource(R.string.studiochrome_pick_colour_from_canvas)
                val modifyBg =
                    if (state.eyedropperActive) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.6f)
                    }
                val modifyBorder =
                    if (state.eyedropperActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                Box(
                    modifier =
                        Modifier
                            .size(studioTouchSize())
                            .semantics {
                                contentDescription = pickDescription
                                selected = state.eyedropperActive
                            }.combinedClickable(
                                role = Role.Button,
                                onClick = actions.onModify,
                                onLongClick = actions.onQuickMenu,
                                onLongClickLabel = actions.onQuickMenu?.let { stringResource(R.string.studiochrome_quickmenu) },
                            ).wrapContentSize()
                            .size(28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(modifyBg)
                            .border(
                                width = 1.75.dp,
                                color = modifyBorder,
                                shape = RoundedCornerShape(8.dp),
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Colorize, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                VerticalSlider(
                    value = toSlider(state.opacity, state.opacityRange),
                    onValueChange = { actions.onOpacity(fromSlider(it, state.opacityRange)) },
                    label = stringResource(R.string.studiochrome_opacity_percent, (state.opacity * 100).roundToInt()),
                    valueDescription = opacityText,
                    height = sliderHeight,
                    onDraggingChanged = { draggingOpacity = it },
                )
                HistoryButton(
                    icon = Icons.AutoMirrored.Filled.Undo,
                    label = stringResource(R.string.undo),
                    enabled = state.canUndo,
                    onClick = actions.onUndo,
                    onHistory = actions.onHistory,
                )
                HistoryButton(
                    icon = Icons.AutoMirrored.Filled.Redo,
                    label = stringResource(R.string.redo),
                    enabled = state.canRedo,
                    onClick = actions.onRedo,
                    onHistory = actions.onHistory,
                )
            }
        }
        if (!dockAtEnd) readout()
    }
}

@Composable
private fun SliderReadoutPill(
    text: String,
    previewFraction: Float?,
    modifier: Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (previewFraction != null) {
                val ringColor = MaterialTheme.colorScheme.primary
                Canvas(Modifier.size(18.dp)) {
                    val radius = (3.dp.toPx() + previewFraction.coerceIn(0f, 1f) * 5.5.dp.toPx())
                    drawCircle(color = ringColor, radius = radius, style = Stroke(width = 1.75.dp.toPx()))
                }
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** Undo or redo; touch and hold either one to scrub through the whole history. */
@Composable
private fun HistoryButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    onHistory: () -> Unit,
) {
    val tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.32f)
    Box(
        Modifier
            .size(studioTouchSize())
            .clip(CircleShape)
            .combinedClickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
                onLongClick = onHistory,
                onLongClickLabel = stringResource(R.string.color_history),
            ).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint)
    }
}

/**
 * The History scrubber: slide to any point between the oldest kept step and the newest redo,
 * watching the canvas change as you go. Procreate has only one-step-at-a-time undo.
 */
@Composable
fun HistoryScrubber(
    undoDepth: Int,
    redoDepth: Int,
    onStep: (Int) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val total = undoDepth + redoDepth
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        shadowElevation = 6.dp,
        modifier = modifier.padding(12.dp).widthIn(max = 480.dp),
    ) {
        BoxWithConstraints(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
            val compact = maxWidth < 280.dp || LocalDensity.current.fontScale > 1.3f
            val history = stringResource(R.string.color_history)
            val position = stringResource(R.string.editor_history_position, undoDepth, total)
            val scrubber: @Composable (Modifier) -> Unit = { track ->
                Slider(
                    value = undoDepth.toFloat(),
                    onValueChange = { onStep(it.roundToInt()) },
                    valueRange = 0f..total.coerceAtLeast(1).toFloat(),
                    steps = (total - 1).coerceAtLeast(0),
                    enabled = total > 0,
                    modifier =
                        track.semantics {
                            contentDescription = history
                            stateDescription = position
                        },
                )
            }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "$history $position",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        modifier = if (compact) Modifier.weight(1f) else Modifier,
                    )
                    if (!compact) scrubber(Modifier.weight(1f).padding(horizontal = 8.dp))
                    TextButton(onClick = onDone) { Text(stringResource(R.string.layeropacityoverlay_done)) }
                }
                if (compact) scrubber(Modifier.fillMaxWidth())
            }
        }
    }
}

private val SIDEBAR_GAP = 2.dp
private val MAX_SLIDER = 170.dp

/** Where [value] sits in [range], from 0 to 1. */
internal fun toSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
): Float = ((value - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)

/** The value at [position] (0 to 1) along [range]. */
internal fun fromSlider(
    position: Float,
    range: ClosedFloatingPointRange<Float>,
): Float = range.start + position.coerceIn(0f, 1f) * (range.endInclusive - range.start)

/** Square-root mapping gives fine control over small brushes, like Procreate's size slider. */
internal fun sizeToSlider(
    size: Float,
    range: ClosedFloatingPointRange<Float> = MIN_BRUSH_SIZE..MAX_BRUSH_SIZE,
): Float = sqrt(((size - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f))

internal fun sliderToSize(
    value: Float,
    range: ClosedFloatingPointRange<Float> = MIN_BRUSH_SIZE..MAX_BRUSH_SIZE,
): Float = range.start + value.coerceIn(0f, 1f).let { it * it } * (range.endInclusive - range.start)

/** A tall rounded slider: drag or tap anywhere along it; top is 1, bottom is 0. */
@Composable
fun VerticalSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    label: String,
    height: Dp,
    modifier: Modifier = Modifier,
    valueDescription: String? = null,
    onDraggingChanged: (Boolean) -> Unit = {},
) {
    val latest by rememberUpdatedState(onValueChange)
    val latestDrag by rememberUpdatedState(onDraggingChanged)
    var focused by remember { mutableStateOf(false) }
    val targetWidth = studioTouchSize()
    val track = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.78f)
    val trackBorder = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    val fill = MaterialTheme.colorScheme.primary.copy(alpha = 0.48f)
    val thumb = MaterialTheme.colorScheme.onSurface
    val thumbRing = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f)
    Canvas(
        modifier =
            modifier
                .width(targetWidth)
                .height(height)
                .semantics {
                    contentDescription = label
                    // A normalized position (especially the square-root size scale) is not a paint value.
                    if (valueDescription != null) stateDescription = valueDescription
                    progressBarRangeInfo = ProgressBarRangeInfo(value.coerceIn(0f, 1f), 0f..1f)
                    setProgress { target ->
                        val next = target.coerceIn(0f, 1f)
                        if (!target.isFinite() || value == next) return@setProgress false
                        latest(next)
                        true
                    }
                }.onFocusChanged { focused = it.isFocused }
                .onKeyEvent { it.adjustSlider(value, latest) }
                .focusable()
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { latestDrag(true) },
                        onDragEnd = { latestDrag(false) },
                        onDragCancel = { latestDrag(false) },
                    ) { change, _ ->
                        change.consume()
                        latest(sliderPosition(change.position.y))
                    }
                }.pointerInput(Unit) {
                    detectTapGestures { latest(sliderPosition(it.y)) }
                }.padding(horizontal = (targetWidth - TRACK_WIDTH) / 2),
    ) {
        val radius = CornerRadius(size.width / 2f)
        drawRoundRect(track, cornerRadius = radius)
        drawRoundRect(trackBorder, cornerRadius = radius, style = Stroke(width = (if (focused) 4.dp else 1.dp).toPx()))
        val travel = size.height - size.width
        val top = (1f - value.coerceIn(0f, 1f)) * travel
        drawRoundRect(fill, topLeft = Offset(0f, top), size = Size(size.width, size.height - top), cornerRadius = radius)
        drawRoundRect(thumb, topLeft = Offset(2.5f, top + 2.5f), size = Size(size.width - 5f, size.width - 5f), cornerRadius = radius)
        drawRoundRect(
            thumbRing,
            topLeft = Offset(2.5f, top + 2.5f),
            size = Size(size.width - 5f, size.width - 5f),
            cornerRadius = radius,
            style = Stroke(width = 1.dp.toPx()),
        )
    }
}

private val TRACK_WIDTH = 26.dp

/** The centre of the drawn thumb stops half a track width before either end. */
private fun PointerInputScope.sliderPosition(y: Float): Float {
    val width = TRACK_WIDTH.toPx()
    val travel = (size.height - width).coerceAtLeast(1f)
    return (1f - (y - width / 2f) / travel).coerceIn(0f, 1f)
}

private fun KeyEvent.adjustSlider(
    value: Float,
    onChange: (Float) -> Unit,
): Boolean {
    if (type != KeyEventType.KeyDown || isShiftPressed) return false
    if (isCtrlPressed || isMetaPressed || isAltPressed) return false
    val target =
        when (key) {
            Key.DirectionUp -> value + 0.01f
            Key.DirectionDown -> value - 0.01f
            Key.PageUp -> value + 0.1f
            Key.PageDown -> value - 0.1f
            Key.MoveHome -> 0f
            Key.MoveEnd -> 1f
            else -> return false
        }.coerceIn(0f, 1f)
    if (target != value) onChange(target)
    return true
}

data class SelectionToolbarActions(
    val onTool: (ToolType) -> Unit,
    val onMode: (SelectionCombineMode) -> Unit,
    val onInvert: () -> Unit,
    val onCopyPaste: () -> Unit,
    val onMore: () -> Unit,
    /** Erases the selected pixels on the active layer. */
    val onClear: () -> Unit,
    val onColorFill: () -> Unit = {},
    /** Drops the selection and leaves the pixels alone. */
    val onDeselect: () -> Unit = {},
    val onSave: () -> Unit = {},
    val onLoad: (Int) -> Unit = {},
    val onDelete: (Int) -> Unit = {},
)

/** Procreate-style selection bar: selection kind, combine mode and the common follow-up actions. */
@Composable
fun SelectionToolbar(
    tool: ToolType,
    mode: SelectionCombineMode,
    actions: SelectionToolbarActions,
    modifier: Modifier = Modifier,
    savedCount: Int = 0,
) {
    var savedMenu by remember { mutableStateOf(false) }
    FloatingBar(modifier) {
        listOf(
            ToolType.SELECT_MAGIC_WAND to "Automatic",
            ToolType.SELECT_FREEHAND to "Freehand",
            ToolType.SELECT_RECTANGLE to "Rectangle",
            ToolType.SELECT_ELLIPSE to "Ellipse",
        ).forEach { (kind, name) ->
            FilterChip(selected = tool == kind, onClick = { actions.onTool(kind) }, label = { Text(name) })
        }
        VerticalDivider(Modifier.height(24.dp))
        listOf(SelectionCombineMode.ADD to "Add", SelectionCombineMode.SUBTRACT to "Remove").forEach { (combine, name) ->
            FilterChip(
                selected = mode == combine,
                onClick = { actions.onMode(if (mode == combine) SelectionCombineMode.REPLACE else combine) },
                label = { Text(name) },
            )
        }
        AssistChip(onClick = actions.onInvert, label = { Text(stringResource(R.string.chip_invert)) })
        AssistChip(onClick = actions.onCopyPaste, label = { Text(stringResource(R.string.chip_copy_paste)) })
        AssistChip(onClick = actions.onMore, label = { Text(stringResource(R.string.chip_feather)) })
        Box {
            AssistChip(onClick = { savedMenu = true }, label = { Text(stringResource(R.string.chip_save_load)) })
            DropdownMenu(expanded = savedMenu, onDismissRequest = { savedMenu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chip_save_selection)) },
                    onClick = {
                        actions.onSave()
                        savedMenu = false
                    },
                )
                repeat(savedCount) { index ->
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.selection_slot, index + 1)) },
                        onClick = {
                            actions.onLoad(index)
                            savedMenu = false
                        },
                        trailingIcon = {
                            IconButton(onClick = { actions.onDelete(index) }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = stringResource(R.string.delete_selection_description, index + 1),
                                )
                            }
                        },
                    )
                }
            }
        }
        AssistChip(onClick = actions.onColorFill, label = { Text(stringResource(R.string.chip_colour_fill)) })
        AssistChip(onClick = actions.onClear, label = { Text(stringResource(R.string.chip_clear)) })
        AssistChip(onClick = actions.onDeselect, label = { Text(stringResource(R.string.chip_deselect)) })
    }
}

data class TransformToolbarActions(
    val onMode: (TransformQuad.Mode) -> Unit,
    val onFlip: (horizontal: Boolean) -> Unit,
    val onRotate: (degrees: Float) -> Unit,
    val onFit: () -> Unit,
    val onReset: () -> Unit,
    val onInterpolation: (TransformQuad.Interpolation) -> Unit,
    val onAssist: (TransformQuad.Assist) -> Unit = {},
)

/** Transform bar: how corner handles behave, plus Procreate's one-tap transform buttons. */
@Composable
fun TransformToolbar(
    mode: TransformQuad.Mode,
    interpolation: TransformQuad.Interpolation,
    actions: TransformToolbarActions,
    modifier: Modifier = Modifier,
    assist: TransformQuad.Assist = TransformQuad.Assist(),
) {
    FloatingBar(modifier) {
        TransformQuad.Mode.entries.forEach { entry ->
            FilterChip(selected = mode == entry, onClick = { actions.onMode(entry) }, label = { Text(entry.displayName) })
        }
        VerticalDivider(Modifier.height(24.dp))
        FilterChip(
            selected = assist.magnetics,
            onClick = { actions.onAssist(assist.copy(magnetics = !assist.magnetics)) },
            label = { Text(stringResource(R.string.chip_magnetics)) },
        )
        FilterChip(
            selected = assist.snapping,
            onClick = { actions.onAssist(assist.copy(snapping = !assist.snapping)) },
            label = { Text(stringResource(R.string.chip_snapping)) },
        )
        if (assist.snapping) {
            Text("Distance ${assist.snapDistance.toInt()}", style = MaterialTheme.typography.labelMedium)
            Slider(
                value = assist.snapDistance,
                onValueChange = { actions.onAssist(assist.copy(snapDistance = it)) },
                valueRange = 1f..TransformQuad.Assist.MAX_SNAP_DISTANCE,
                modifier = Modifier.width(140.dp).semantics { contentDescription = "Snapping distance" },
            )
        }
        VerticalDivider(Modifier.height(24.dp))
        AssistChip(onClick = { actions.onFlip(true) }, label = { Text("Flip Horizontal") })
        AssistChip(onClick = { actions.onFlip(false) }, label = { Text("Flip Vertical") })
        AssistChip(onClick = { actions.onRotate(45f) }, label = { Text("Rotate 45°") })
        AssistChip(onClick = actions.onFit, label = { Text("Fit to Screen") })
        AssistChip(onClick = actions.onReset, label = { Text("Reset") })
        // Tapping cycles Nearest neighbour, Bilinear and Bicubic.
        FilterChip(
            selected = interpolation != TransformQuad.Interpolation.NEAREST,
            onClick = {
                val all = TransformQuad.Interpolation.entries
                actions.onInterpolation(all[(interpolation.ordinal + 1) % all.size])
            },
            label = { Text(stringResource(R.string.chip_interpolation, interpolation.displayName)) },
        )
    }
}

/**
 * The transform box drawn over the artwork: outline, corner and edge handles and the rotation
 * knob. Uses the renderer's view matrix so it stays glued to the pixels at any zoom or rotation.
 */
@Composable
fun TransformOverlay(
    quad: Quad,
    canvasWidth: Int,
    canvasHeight: Int,
    view: ViewTransform,
    modifier: Modifier = Modifier,
    snapping: Boolean = false,
) {
    val accent = MaterialTheme.colorScheme.primary
    val guide = MaterialTheme.colorScheme.tertiary
    Canvas(modifier) {
        val scale = view.scale.coerceAtLeast(0.01f)
        withTransform({
            translate(size.width / 2f + view.offsetX, size.height / 2f + view.offsetY)
            rotate(view.rotationDegrees, pivot = Offset.Zero)
            scale(scale, scale, pivot = Offset.Zero)
            translate(-canvasWidth / 2f, -canvasHeight / 2f)
        }) {
            val line = 1.5f / scale
            val handle = 7f / scale
            if (snapping) {
                // Snapping guides: the canvas edges and centre lines the box currently sits on.
                val (columns, rows) = TransformQuad.alignedGuides(quad, canvasWidth, canvasHeight)
                columns.forEach { drawLine(guide, Offset(it, 0f), Offset(it, canvasHeight.toFloat()), strokeWidth = line) }
                rows.forEach { drawLine(guide, Offset(0f, it), Offset(canvasWidth.toFloat(), it), strokeWidth = line) }
            }
            val points = (0 until 4).map { Offset(quad.x(it), quad.y(it)) }
            for (i in 0 until 4) drawLine(accent, points[i], points[(i + 1) % 4], strokeWidth = line)
            val (kx, ky) = TransformQuad.rotationKnob(quad, KNOB_DISTANCE_PX / scale)
            val topMid = Offset((quad.x0 + quad.x1) / 2f, (quad.y0 + quad.y1) / 2f)
            drawLine(accent, topMid, Offset(kx, ky), strokeWidth = line)
            drawCircle(Color.White, radius = handle, center = Offset(kx, ky))
            drawCircle(accent, radius = handle, center = Offset(kx, ky), style = Stroke(line))
            points.forEach {
                drawCircle(Color.White, radius = handle, center = it)
                drawCircle(accent, radius = handle, center = it, style = Stroke(line))
            }
            for (i in 0 until 4) {
                val mid = Offset((points[i].x + points[(i + 1) % 4].x) / 2f, (points[i].y + points[(i + 1) % 4].y) / 2f)
                drawCircle(accent, radius = handle * 0.6f, center = mid)
            }
        }
    }
}

/** Edit Shape's draggable points over the artwork, glued to the pixels like the transform box. */
@Composable
fun ShapeNodesOverlay(
    nodes: List<Pair<Float, Float>>,
    canvasWidth: Int,
    canvasHeight: Int,
    view: ViewTransform,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val scale = view.scale.coerceAtLeast(0.01f)
        withTransform({
            translate(size.width / 2f + view.offsetX, size.height / 2f + view.offsetY)
            rotate(view.rotationDegrees, pivot = Offset.Zero)
            scale(scale, scale, pivot = Offset.Zero)
            translate(-canvasWidth / 2f, -canvasHeight / 2f)
        }) {
            val line = 2f / scale
            val handle = 9f / scale
            nodes.forEach { (x, y) ->
                drawCircle(Color.White, radius = handle, center = Offset(x, y))
                drawCircle(accent, radius = handle, center = Offset(x, y), style = Stroke(line))
            }
        }
    }
}

/** Warp's Bézier mesh: grid curves through the patch and its sixteen control points. */
@Composable
fun WarpOverlay(
    mesh: WarpMesh,
    canvasWidth: Int,
    canvasHeight: Int,
    view: ViewTransform,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val scale = view.scale.coerceAtLeast(0.01f)
        withTransform({
            translate(size.width / 2f + view.offsetX, size.height / 2f + view.offsetY)
            rotate(view.rotationDegrees, pivot = Offset.Zero)
            scale(scale, scale, pivot = Offset.Zero)
            translate(-canvasWidth / 2f, -canvasHeight / 2f)
        }) {
            val line = 1.2f / scale
            for (k in 0 until mesh.side) {
                val t = k / (mesh.side - 1f)
                val rows = (0..WARP_CURVE_STEPS).map { mesh.evaluate(it / WARP_CURVE_STEPS.toFloat(), t) }
                val columns = (0..WARP_CURVE_STEPS).map { mesh.evaluate(t, it / WARP_CURVE_STEPS.toFloat()) }
                listOf(rows, columns).forEach { curve ->
                    curve.zipWithNext { a, b -> drawLine(accent, Offset(a.first, a.second), Offset(b.first, b.second), strokeWidth = line) }
                }
            }
            for (i in 0 until mesh.pointCount) {
                val center = Offset(mesh.x(i), mesh.y(i))
                drawCircle(Color.White, radius = 6f / scale, center = center)
                drawCircle(accent, radius = 6f / scale, center = center, style = Stroke(line))
            }
        }
    }
}

private const val WARP_CURVE_STEPS = 24

/** What the adjustment overlay reports while an adjustment is open. */
data class AdjustmentOverlayActions(
    val onAmount: (Float) -> Unit,
    val onAngle: (Float) -> Unit,
    val onParameter: (String, Float) -> Unit,
    val onCancel: () -> Unit,
    val onApply: () -> Unit,
    val onPencil: (Boolean) -> Unit = {},
    /** A Pencil-mode touch at a point of the overlay, with the overlay's width and height. */
    val onPaint: (Offset, Float, Float) -> Unit = { _, _, _ -> },
    /** Replaces all of the adjustment's parameters at once (a Gradient Map preset). */
    val onParameters: (Map<String, Float>) -> Unit = {},
)

/** The canvas view's pan, zoom and rotation, as reported to the compose layer. */
data class ViewTransform(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
    val rotationDegrees: Float,
) {
    /** Canvas pixel under [point] of a view [viewWidth] × [viewHeight] showing a canvas of the given size. */
    fun toCanvas(
        point: Offset,
        viewWidth: Float,
        viewHeight: Float,
        canvasWidth: Int,
        canvasHeight: Int,
    ): Offset {
        val dx = point.x - (viewWidth / 2f + offsetX)
        val dy = point.y - (viewHeight / 2f + offsetY)
        val radians = Math.toRadians(-rotationDegrees.toDouble())
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        val factor = scale.coerceAtLeast(0.01f)
        return Offset((dx * c - dy * s) / factor + canvasWidth / 2f, (dx * s + dy * c) / factor + canvasHeight / 2f)
    }

    /** Where canvas pixel [point] appears in a view [viewWidth] × [viewHeight]; the inverse of [toCanvas]. */
    fun toView(
        point: Offset,
        viewWidth: Float,
        viewHeight: Float,
        canvasWidth: Int,
        canvasHeight: Int,
    ): Offset {
        val dx = (point.x - canvasWidth / 2f) * scale
        val dy = (point.y - canvasHeight / 2f) * scale
        val radians = Math.toRadians(rotationDegrees.toDouble())
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        return Offset(dx * c - dy * s + viewWidth / 2f + offsetX, dx * s + dy * c + viewHeight / 2f + offsetY)
    }
}

/**
 * Procreate's Edit Drawing Guide: while open, the perspective guide's vanishing points are handles
 * to drag (one on the horizon carries the horizon with it). Painting resumes after Done.
 */
@Composable
fun VanishingPointEditor(
    perspective: PerspectiveGuide.Settings,
    canvasWidth: Int,
    canvasHeight: Int,
    view: ViewTransform,
    onChange: (PerspectiveGuide.Settings) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    symmetry: SymmetryEngine.Settings = SymmetryEngine.Settings(),
    onSymmetry: (SymmetryEngine.Settings) -> Unit = {},
) {
    val latest by rememberUpdatedState(perspective)
    val latestSymmetry by rememberUpdatedState(symmetry)
    val handle = MaterialTheme.colorScheme.primary
    val axisHandle = MaterialTheme.colorScheme.tertiary

    // Handle positions in canvas pixels: the vanishing points, then the symmetry axis when it is on.
    fun handles(): List<Offset> =
        (0 until latest.activePointCount()).map { i ->
            PerspectiveGuide.pointPosition(latest, i, canvasWidth, canvasHeight).let { (x, y) -> Offset(x, y) }
        } + listOfNotNull(latestSymmetry.takeIf { it.isActive() }?.let { Offset(it.centreX * canvasWidth, it.centreY * canvasHeight) })
    Box(modifier) {
        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(canvasWidth, canvasHeight, view) {
                    var grabbed = -1
                    detectDragGestures(
                        onDragStart = { at ->
                            val points = handles()
                            grabbed =
                                points.indices.minByOrNull { i ->
                                    val shown =
                                        view.toView(points[i], size.width.toFloat(), size.height.toFloat(), canvasWidth, canvasHeight)
                                    (shown - at).getDistance()
                                } ?: -1
                        },
                    ) { change, _ ->
                        change.consume()
                        if (grabbed < 0) return@detectDragGestures
                        val at = view.toCanvas(change.position, size.width.toFloat(), size.height.toFloat(), canvasWidth, canvasHeight)
                        if (grabbed < latest.activePointCount()) {
                            onChange(PerspectiveGuide.dragPoint(latest, grabbed, at.x, at.y, canvasWidth, canvasHeight))
                        } else {
                            onSymmetry(
                                latestSymmetry.copy(
                                    centreX = (at.x / canvasWidth).coerceIn(0f, 1f),
                                    centreY = (at.y / canvasHeight).coerceIn(0f, 1f),
                                ),
                            )
                        }
                    }
                },
        ) {
            handles().forEachIndexed { i, point ->
                val shown = view.toView(point, size.width, size.height, canvasWidth, canvasHeight)
                val colour = if (i < perspective.activePointCount()) handle else axisHandle
                drawCircle(colour, radius = 14.dp.toPx(), center = shown, style = Stroke(width = 3.dp.toPx()))
                drawCircle(colour, radius = 4.dp.toPx(), center = shown)
            }
        }
        Surface(
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 4.dp,
            modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Drag the vanishing points or the symmetry axis", style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = onDone) { Text("Done") }
            }
        }
    }
}

/** Must match the canvas view's rotation-knob distance, in screen pixels. */
private const val KNOB_DISTANCE_PX = 48f

@Composable
private fun FloatingBar(
    modifier: Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.90f),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        shadowElevation = 8.dp,
        modifier = modifier.padding(12.dp),
    ) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            content = content,
        )
    }
}

data class CopyPasteActions(
    val onCut: () -> Unit,
    val onCopy: () -> Unit,
    val onCopyAll: () -> Unit,
    val onDuplicate: () -> Unit,
    val onCutAndPaste: () -> Unit,
    val onCopyAndPaste: () -> Unit,
    val onPaste: () -> Unit,
    val onDismiss: () -> Unit,
)

/** The menu a three-finger swipe down opens. Each choice closes it. */
@Composable
fun CopyPasteMenu(
    canPaste: Boolean,
    actions: CopyPasteActions,
    modifier: Modifier = Modifier,
) {
    fun run(action: () -> Unit): () -> Unit =
        {
            action()
            actions.onDismiss()
        }
    FloatingBar(modifier) {
        Text(stringResource(R.string.copy_paste), style = MaterialTheme.typography.titleSmall)
        AssistChip(onClick = run(actions.onCut), label = { Text(stringResource(R.string.chip_cut)) })
        AssistChip(onClick = run(actions.onCopy), label = { Text(stringResource(R.string.chip_copy)) })
        AssistChip(onClick = run(actions.onCopyAll), label = { Text(stringResource(R.string.chip_copy_all)) })
        AssistChip(onClick = run(actions.onDuplicate), label = { Text(stringResource(R.string.duplicate)) })
        AssistChip(onClick = run(actions.onCutAndPaste), label = { Text(stringResource(R.string.chip_cut_and_paste)) })
        AssistChip(onClick = run(actions.onCopyAndPaste), label = { Text(stringResource(R.string.chip_copy_paste)) })
        AssistChip(onClick = run(actions.onPaste), enabled = canPaste, label = { Text(stringResource(R.string.chip_paste)) })
        IconButton(onClick = actions.onDismiss) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close_copy_paste_description))
        }
    }
}

/**
 * Tablet panels float as popovers anchored under the top bar, leaving the canvas visible, the way
 * Procreate presents Layers and Colours. Tapping outside the popover closes it.
 */
@Composable
fun StudioPopover(
    alignEnd: Boolean,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        )
        Surface(
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
            modifier =
                Modifier
                    .align(if (alignEnd) Alignment.TopEnd else Alignment.TopStart)
                    .padding(top = 8.dp, start = 12.dp, end = 12.dp)
                    .width(400.dp)
                    .heightIn(max = screenHeight * 0.78f),
        ) {
            Column(content = content)
        }
    }
}

/** Phones: a panel rising from the bottom over the canvas, with a scrim that dismisses it. */
@Composable
fun StudioBottomPanel(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.32f))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        )
        Surface(
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
            modifier =
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .heightIn(max = screenHeight * 0.85f),
        ) {
            Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
                Box(
                    Modifier
                        .padding(vertical = 8.dp)
                        .size(width = 32.dp, height = 4.dp)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), CircleShape)
                        .align(Alignment.CenterHorizontally),
                )
                content()
            }
        }
    }
}

/** Whether the device is wide enough for popovers instead of bottom sheets. */
@Composable
fun isWideLayout(): Boolean = LocalConfiguration.current.screenWidthDp >= 600

/**
 * Procreate-style notice: a small pill near the top of the canvas that reads the editor's messages
 * and goes away by itself. It takes no touches, so taps reach whatever lies underneath.
 */
@Composable
fun NoticePill(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    val data = hostState.currentSnackbarData ?: return
    LaunchedEffect(data) {
        delay(if (data.visuals.duration == SnackbarDuration.Long) LONG_NOTICE_MS else SHORT_NOTICE_MS)
        data.dismiss()
    }
    Box(
        modifier
            .background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f), RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(data.visuals.message, color = MaterialTheme.colorScheme.inverseOnSurface, style = MaterialTheme.typography.bodyMedium)
    }
}

private const val SHORT_NOTICE_MS = 4_000L
private const val LONG_NOTICE_MS = 10_000L
