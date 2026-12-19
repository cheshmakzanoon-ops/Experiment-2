@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.artflow.studio.presentation.ui.components.color

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.artflow.studio.R
import com.artflow.studio.core.color.ColorHarmony
import com.artflow.studio.core.color.ColorWheelState
import com.artflow.studio.core.color.Palette
import com.artflow.studio.core.color.PaletteLibrary
import com.artflow.studio.presentation.ui.theme.LocalArtFlowFlags

/**
 * Colour picker (Phases 31-32).
 *
 * Procreate's Disc, Classic, Harmony, Value and Palettes modes as tabs, with the colour history
 * below. Everything writes through a single `onColorSelected` callback, so the editor has exactly
 * one place that reacts to a colour change.
 */
@Composable
fun ColorPanel(
    color: Int,
    recentColors: List<Int>,
    palettes: List<Palette>,
    onColorSelected: (Int) -> Unit,
    onClearRecents: () -> Unit,
    onSavePalette: (String, List<Int>) -> Unit,
    palettesEdit: PaletteEdits,
    modifier: Modifier = Modifier,
    sources: PaletteSources = PaletteSources(),
    /** The secondary colour and swapping it with the primary; null hides the swatch. */
    secondary: SecondarySwatch? = null,
) {
    var mode by remember { mutableStateOf(ColorHarmony.ColorMode.HSV) }
    var harmony by remember { mutableStateOf(ColorHarmony.Harmony.COMPLEMENTARY) }
    var tab by rememberSaveable { mutableStateOf(ColorTab.DISC) }
    // The colour when the panel opened, like Procreate's secondary swatch: tap to go back to it.
    val previous = remember { color }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 300.dp || LocalDensity.current.fontScale > 1.3f
            Column {
                if (compact) ColorReadout(color)
                Row(
                    modifier = if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!compact) ColorReadout(color, Modifier.weight(1f))
                    Swatch(previous, { onColorSelected(previous) }, stringResource(R.string.color_previous))
                    secondary?.let { Swatch(it.color, it.onSwap, stringResource(R.string.color_secondary_swap)) }
                    Box(
                        modifier =
                            Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(Color(color))
                                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
                    )
                }
            }
        }

        when (tab) {
            ColorTab.DISC -> ColorWheel(color = color, onColorSelected = onColorSelected)
            ColorTab.CLASSIC -> ClassicPicker(color = color, onColorSelected = onColorSelected)
            ColorTab.HARMONY -> HarmonyTab(color, harmony, { harmony = it }, onColorSelected)
            ColorTab.VALUE -> ValueTab(color, mode, { mode = it }, onColorSelected)
            ColorTab.PALETTES -> {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    sources.fromFile?.let { OutlinedButton(onClick = it) { Text("Import palette") } }
                    sources.fromPhoto?.let { OutlinedButton(onClick = it) { Text("New from photo") } }
                    sources.fromCamera?.let { OutlinedButton(onClick = it) { Text("From camera") } }
                }
                PaletteManager(palettes, color, onColorSelected, palettesEdit)
                NamedColors(onColorSelected)
            }
        }

        // Procreate's default palette sits under every picker except the Palettes tab itself.
        palettes
            .firstOrNull { it.name == palettesEdit.defaultName }
            ?.takeIf { tab != ColorTab.PALETTES }
            ?.let { DefaultPaletteRow(it, color, onColorSelected) }

        ScrollableTabRow(selectedTabIndex = tab.ordinal, edgePadding = 0.dp) {
            ColorTab.entries.forEach { entry ->
                Tab(selected = tab == entry, onClick = { tab = entry }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(entry.label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(12.dp), softWrap = false)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel(stringResource(R.string.color_history))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    val name = "My palette"
                    onSavePalette(name, recentColors.take(16))
                }) { Text(stringResource(R.string.color_save_as_palette), style = MaterialTheme.typography.labelSmall) }
                IconButton(onClick = onClearRecents) {
                    Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.color_clear_recent))
                }
            }
        }
        if (recentColors.isEmpty()) {
            Text(
                stringResource(R.string.color_history_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(recentColors) { swatch ->
                    Swatch(color = swatch, onClick = { onColorSelected(swatch) })
                }
            }
        }
    }
}

@Composable
private fun ColorReadout(
    color: Int,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Text(stringResource(R.string.color_title), style = MaterialTheme.typography.titleMedium)
        val cmyk =
            com.artflow.studio.core.color.IccColorManager
                .srgbToCmyk(color)
        val outOfGamut =
            com.artflow.studio.core.color.IccColorManager
                .isOutOfCmykGamut(color)
        val cmykText =
            "C${(cmyk.c * 100).toInt()} M${(cmyk.m * 100).toInt()} " +
                "Y${(cmyk.y * 100).toInt()} K${(cmyk.k * 100).toInt()}" +
                if (outOfGamut) " · Out of CMYK gamut" else ""
        Text(
            text = "${ColorHarmony.nameOf(color)} · ${ColorHarmony.toHex(color)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = cmykText,
            style = MaterialTheme.typography.labelSmall,
            color = if (outOfGamut) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Procreate's colour modes, as tabs. */
private enum class ColorTab(
    val label: String,
) {
    DISC("Disc"),
    CLASSIC("Classic"),
    HARMONY("Harmony"),
    VALUE("Value"),
    PALETTES("Palettes"),
}

@Composable
private fun HarmonyTab(
    color: Int,
    harmony: ColorHarmony.Harmony,
    onHarmony: (ColorHarmony.Harmony) -> Unit,
    onColorSelected: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ColorWheel(color = color, onColorSelected = onColorSelected)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(ColorHarmony.Harmony.entries.toList()) { entry ->
                FilterChip(
                    selected = harmony == entry,
                    onClick = { onHarmony(entry) },
                    label = { Text(entry.displayName, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
        Text(harmony.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(ColorHarmony.harmony(color, harmony)) { swatch ->
                Swatch(color = swatch, onClick = { onColorSelected(swatch) })
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(ColorHarmony.tintsAndShades(color)) { swatch ->
                Swatch(color = swatch, onClick = { onColorSelected(swatch) })
            }
        }
    }
}

@Composable
private fun ValueTab(
    color: Int,
    mode: ColorHarmony.ColorMode,
    onMode: (ColorHarmony.ColorMode) -> Unit,
    onColorSelected: (Int) -> Unit,
) {
    // Black carries no saturation or hue, and grey carries no hue. Keep those edits even
    // when the parent reflects the same ARGB value back from the slider or exact entry.
    var hsv by remember { mutableStateOf(ColorWheelState.fromArgb(color)) }
    var externalColor by remember { mutableIntStateOf(color) }
    if (externalColor != color) {
        externalColor = color
        if (color != hsv.argb) hsv = hsv.withArgb(color)
    }
    val channels =
        if (mode == ColorHarmony.ColorMode.HSV) {
            listOf("H" to hsv.hue, "S" to hsv.saturation, "V" to hsv.value)
        } else {
            ColorHarmony.formatChannels(color, mode)
        }

    fun changeChannel(
        index: Int,
        value: Float,
    ) {
        if (mode != ColorHarmony.ColorMode.HSV) {
            onColorSelected(ColorHarmony.withChannel(color, mode, index, value))
            return
        }
        val previous = hsv.argb
        hsv =
            when (index) {
                0 -> hsv.copy(hue = value)
                1 -> hsv.copy(saturation = value)
                else -> hsv.withValue(value)
            }
        val selected = hsv.argb
        if (selected != previous) onColorSelected(selected)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // The Hex field below is always shown, so Hex is not a separate mode with sliders of its own.
            ColorHarmony.ColorMode.entries.filter { it != ColorHarmony.ColorMode.HEX }.forEach { entry ->
                FilterChip(
                    selected = mode == entry,
                    onClick = { onMode(entry) },
                    label = { Text(entry.displayName, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
        channels.forEachIndexed { index, (label, value) ->
            ChannelSlider(
                label = label,
                value = value,
                range = ColorHarmony.channelRange(mode, index),
                readout = ColorHarmony.formatChannelValue(mode, index, value),
                parse = { text -> ColorHarmony.parseChannelValue(mode, index, text) },
                onChange = { newValue -> changeChannel(index, newValue) },
            )
        }
        HexField(color = color, onColorSelected = onColorSelected)
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun channelName(label: String): String =
    when (label) {
        "H" -> stringResource(R.string.editor_channel_hue)
        "S" -> stringResource(R.string.editor_channel_saturation)
        "V" -> stringResource(R.string.colorwheel_brightness)
        "R" -> stringResource(R.string.editor_channel_red)
        "G" -> stringResource(R.string.editor_channel_green)
        "B" -> stringResource(R.string.editor_channel_blue)
        "C" -> stringResource(R.string.editor_channel_cyan)
        "M" -> stringResource(R.string.editor_channel_magenta)
        "Y" -> stringResource(R.string.editor_channel_yellow)
        "K" -> stringResource(R.string.editor_channel_black)
        else -> label
    }

@Composable
private fun ChannelSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    readout: String,
    parse: (String) -> Float?,
    onChange: (Float) -> Unit,
) {
    var typing by remember { mutableStateOf(false) }
    val name = channelName(label)
    val exact = stringResource(R.string.brushparameterslider_exact_value, name)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.width(34.dp), style = MaterialTheme.typography.labelMedium)
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            modifier =
                Modifier.weight(1f).semantics {
                    contentDescription = name
                    stateDescription = readout
                },
        )
        // Tap the number to type an exact value, as in Procreate's Value tab.
        TextButton(
            onClick = { typing = true },
            contentPadding = PaddingValues(horizontal = 4.dp),
            modifier =
                Modifier.widthIn(min = 56.dp).semantics {
                    contentDescription = exact
                    stateDescription = readout
                },
        ) {
            Text(text = readout, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
    if (typing) {
        ChannelValueDialog(label, name, readout, parse, onDismiss = { typing = false }) {
            onChange(it)
            typing = false
        }
    }
}

@Composable
private fun ChannelValueDialog(
    label: String,
    name: String,
    current: String,
    parse: (String) -> Float?,
    onDismiss: () -> Unit,
    onValue: (Float) -> Unit,
) {
    var text by remember { mutableStateOf(current) }
    val parsed = parse(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(8) },
                label = { Text(name) },
                singleLine = true,
                isError = parsed == null,
                supportingText = { if (parsed == null) Text(stringResource(R.string.color_value_invalid)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { parsed?.let(onValue) }),
            )
        },
        confirmButton = { TextButton(onClick = { parsed?.let(onValue) }, enabled = parsed != null) { Text(stringResource(R.string.ok)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun HexField(
    color: Int,
    onColorSelected: (Int) -> Unit,
) {
    var text by remember(color) { mutableStateOf(ColorHarmony.toHex(color).removePrefix("#")) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it.take(8) },
        label = { Text(stringResource(R.string.color_hex)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
        keyboardActions =
            KeyboardActions(onDone = {
                ColorHarmony.parseHex(text)?.let(onColorSelected)
            }),
        trailingIcon = {
            TextButton(onClick = { ColorHarmony.parseHex(text)?.let(onColorSelected) }) { Text(stringResource(R.string.color_apply)) }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Where a new palette can come from: a swatch file, a photo, or the camera; null hides that button. */
data class PaletteSources(
    val fromFile: (() -> Unit)? = null,
    val fromPhoto: (() -> Unit)? = null,
    val fromCamera: (() -> Unit)? = null,
)

/** Procreate's secondary colour swatch: its colour, and swapping it with the primary. */
data class SecondarySwatch(
    val color: Int,
    val onSwap: () -> Unit,
)

@Composable
private fun Swatch(
    color: Int,
    onClick: () -> Unit,
    description: String? = null,
) {
    val transparent = color ushr 24 == 0
    val hex = remember(color) { ColorHarmony.toHex(color) }
    val name =
        if (transparent) {
            stringResource(R.string.editor_transparent_colour)
        } else {
            remember(color) { ColorHarmony.nameOf(color) }
        }
    val label = description ?: stringResource(R.string.editor_colour_swatch_name, name)
    val target = if (LocalArtFlowFlags.current.largeTouchTargets) 56.dp else 48.dp
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier =
            Modifier
                .size(target)
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics {
                    contentDescription = label
                    stateDescription = hex
                }.wrapContentSize()
                .size(34.dp)
                .background(Color(color), shape)
                .border(1.dp, MaterialTheme.colorScheme.outline, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (transparent) Icon(Icons.Default.Block, contentDescription = null)
    }
}

/** The default palette's swatches in one scrolling row. */
@Composable
private fun DefaultPaletteRow(
    palette: Palette,
    currentColor: Int,
    onColorSelected: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionLabel(palette.name)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(palette.colors) { entry ->
                Swatch(
                    color = entry,
                    onClick = { onColorSelected(entry) },
                    description = ColorHarmony.nameOf(entry) + if (ColorHarmony.distance(entry, currentColor) < 24f) ", current" else "",
                )
            }
        }
    }
}

@Composable
private fun NamedColors(onColorSelected: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel("Named colours")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(ColorHarmony.NAMED_COLORS) { (name, value) ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Swatch(color = value, onClick = { onColorSelected(value) })
                    Text(name, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
        }
    }
}

/** Small helper used by the brush sheet: a row of the built-in palettes. */
@Composable
fun BuiltInPaletteRow(
    onColorSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PaletteLibrary.BUILT_IN.firstOrNull()
    LazyRow(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(palette?.colors ?: emptyList()) { entry ->
            Box(
                modifier =
                    Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(entry))
                        .clickable { onColorSelected(entry) },
            )
        }
    }
}

/** Converts an ARGB int to a Compose colour; kept here so UI files share one conversion. */
fun Int.toComposeColor(): Color = Color(this)
