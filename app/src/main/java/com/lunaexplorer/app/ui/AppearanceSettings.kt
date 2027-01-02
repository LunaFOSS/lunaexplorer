@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lunaexplorer.app.model.ThumbnailContext
import com.lunaexplorer.app.model.THUMBNAIL_PERCENT
import com.lunaexplorer.app.model.withThumbnailQuality
import com.lunaexplorer.app.model.Accent
import com.lunaexplorer.app.model.HIDDEN_FADE_PERCENT
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.SyntaxScheme
import com.lunaexplorer.app.model.ThemeMode
import kotlin.math.round
import kotlin.math.roundToInt

@Composable
internal fun AppearanceSettings(preferences: Preferences, onChange: (Preferences) -> Unit,
    onThumbnails: () -> Unit, onEditColor: (ThemeColor) -> Unit) {
    LunaColors(preferences, onChange)
    if (preferences.theme == ThemeMode.CUSTOM) {
        CustomThemeColors(preferences.customTheme, onEditColor) { onChange(preferences.copy(customTheme = it)) }
    } else if (preferences.accent == Accent.CUSTOM) {
        Spacer(Modifier.height(10.dp))
        val draft = remember { ColorDraft(preferences.accentSeed) }
        ColourPicker(draft) { onChange(preferences.copy(accentSeed = it)) }
        Text("Luna keeps the hue and picks readable shades of it for text, surfaces and highlights.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    Spacer(Modifier.height(10.dp))
    SwitchRow("Colorful icons", preferences.colorfulIcons) { onChange(preferences.copy(colorfulIcons = it)) }

    SettingsLink("Thumbnail quality", "", onOpen = onThumbnails)

    SettingsSectionHeading("Interface size")
    PercentSetting("Size", "Interface size", round(preferences.uiScale * 100).toInt(), SIZE_PERCENT) {
        onChange(preferences.copy(uiScale = it / 100f))
    }
    SizePreview(preferences.uiScale)
    Text("Pinch with two fingers anywhere to change this. The preview shows the new size.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)

    SettingsSectionHeading("Hidden items")
    PercentSetting("Icon fade", "Hidden item icon fade", preferences.hiddenIconFade, HIDDEN_FADE_PERCENT) {
        onChange(preferences.copy(hiddenIconFade = it))
    }
    Spacer(Modifier.height(8.dp))
    PercentSetting("Text fade", "Hidden item text fade", preferences.hiddenTextFade, HIDDEN_FADE_PERCENT) {
        onChange(preferences.copy(hiddenTextFade = it))
    }
    HiddenPreview(preferences)

    SettingsSectionHeading("Code colors")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SyntaxScheme.entries.forEach { scheme ->
            FilterChip(
                selected = preferences.syntaxScheme == scheme,
                onClick = { onChange(preferences.copy(syntaxScheme = scheme)) },
                label = { Text(scheme.label) },
            )
        }
    }
    SyntaxPreview()
    Spacer(Modifier.height(32.dp))
}

/** Colored by hand, not tokenized: the sample must show every token class of the chosen scheme at once. */
@Composable
private fun SyntaxPreview() {
    val theme = LocalSyntaxTheme.current
    val sample = remember(theme) {
        buildAnnotatedString {
            fun put(text: String, rgb: Int? = null) {
                if (rgb == null) append(text) else withStyle(SpanStyle(color = Color(rgb or 0xFF000000.toInt()))) { append(text) }
            }
            put("// Phase of the moon\n", theme.comment)
            put("@Composable\n", theme.metadata)
            put("fun ", theme.keyword); put("phase"); put("(", theme.mark); put("day"); put(": ", theme.punctuation)
            put("Int"); put(")", theme.mark); put(": ", theme.punctuation); put("String "); put("=\n", theme.mark)
            put("    if ", theme.keyword); put("(", theme.mark); put("day "); put("< ", theme.mark); put("15", theme.literal)
            put(") ", theme.mark); put("\"waxing\"", theme.string); put(" else ", theme.keyword)
            put("\"waning\"", theme.string)
        }
    }
    Surface(
        Modifier.padding(top = 10.dp).fillMaxWidth().testTag("syntaxPreview"),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(sample, Modifier.padding(14.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp,
            color = MaterialTheme.colorScheme.onSurface)
    }
}

private val SIZE_PERCENT = 70..160
private const val PERCENT_STEP = 5

@Composable
private fun PercentSetting(label: String, description: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        var typed by remember { mutableStateOf(value.toString()) }
        LaunchedEffect(value) { typed = value.toString() }
        OutlinedTextField(
            value = typed,
            onValueChange = { text ->
                val digits = text.filter { it.isDigit() }.take(3)
                typed = digits
                // Below the range may be an unfinished number. Above it cannot be, and must not leave
                // the prefix that was typed on the way there as the setting.
                digits.toIntOrNull()?.takeIf { it >= range.first }?.let { onChange(it.coerceAtMost(range.last)) }
            },
            label = { Text(label) },
            suffix = { Text("%") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.width(124.dp)
                .onFocusChanged { if (!it.isFocused) typed = value.toString() }
                .semantics { contentDescription = description },
        )
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(round(it / PERCENT_STEP).toInt() * PERCENT_STEP) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first) / PERCENT_STEP - 1,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun HiddenPreview(preferences: Preferences) {
    Surface(
        Modifier.padding(top = 10.dp).fillMaxWidth().testTag("hiddenPreview"),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            KindIcon(Icons.Outlined.Folder, Hue.FOLDER, null, plainSize = 26.dp, badgeSize = 36.dp,
                plainTint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.alpha(1f - preferences.hiddenIconFade / 100f))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.alpha(1f - preferences.hiddenTextFade / 100f)) {
                Text(".config", style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                Text("Folder  ·  12 items", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

// Only the preview takes the new density: rescaling the settings window would restart the
// slider's pointer input mid-drag.
@Composable
private fun SizePreview(scale: Float) {
    val base = LocalDensity.current
    Surface(
        Modifier.padding(top = 10.dp).fillMaxWidth().height(88.dp).testTag("sizePreview"),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Box(Modifier.fillMaxSize().clipToBounds().padding(horizontal = 14.dp),
            contentAlignment = Alignment.CenterStart) {
            CompositionLocalProvider(LocalDensity provides Density(base.density * scale, base.fontScale)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KindIcon(Icons.Outlined.Folder, Hue.FOLDER, null, plainSize = 26.dp, badgeSize = 36.dp,
                        plainTint = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("sizePreviewIcon"))
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("Downloads", style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Folder  ·  128 items", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ColourPicker(draft: ColorDraft, onPick: (Int) -> Unit = {}) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))
                .background(Color(draft.color)))
            Spacer(Modifier.width(12.dp))
            OutlinedTextField(
                value = draft.hex,
                onValueChange = { if (draft.type(it)) onPick(draft.color) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                isError = !draft.valid, placeholder = { Text("#RRGGBB") },
                label = { Text("Hex") }, singleLine = true, modifier = Modifier.weight(1f),
            )
        }
        val hues = remember { (0..6).map { Color.hsl(it * 60f, 1f, .5f) } }
        ColorSlider("Hue", draft.hue, hues, 360f) { onPick(draft.adjust(hue = it)) }
        ColorSlider("Saturation", draft.saturation, listOf(
            Color.hsl(draft.hue, 0f, draft.lightness), Color.hsl(draft.hue, 1f, draft.lightness),
        )) { onPick(draft.adjust(saturation = it)) }
        ColorSlider("Lightness", draft.lightness, listOf(
            Color.Black, Color.hsl(draft.hue, draft.saturation, .5f), Color.White,
        )) { onPick(draft.adjust(lightness = it)) }
    }
}

@Composable
private fun ColorSlider(label: String, value: Float, colors: List<Color>, maximum: Float = 1f, onChange: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
        val number = if (maximum == 360f) "${round(value).toInt()}°" else "${round(value * 100).toInt()}%"
        Text(number, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val slider = remember(maximum) { SliderState(value, trackRange = 0f..maximum) }
    slider.value = value
    Slider(slider, onChange, Modifier.semantics { contentDescription = label },
        track = {
            val stops = if (LocalLayoutDirection.current == LayoutDirection.Rtl) colors.asReversed() else colors
            Box(Modifier.fillMaxWidth().height(16.dp)
                .background(Brush.horizontalGradient(stops), CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape))
        },
        thumb = {
            Box(Modifier.size(24.dp).border(2.dp, Color.Black, CircleShape)
                .padding(2.dp).border(2.dp, Color.White, CircleShape))
        },
    )
}

@Composable
internal fun ThumbnailQualitySettings(preferences: Preferences, onChange: (Preferences) -> Unit) {
    for (context in ThumbnailContext.entries) {
        when (context) {
            ThumbnailContext.FILE_LIST -> SettingsSectionHeading("Local folders")
            ThumbnailContext.NETWORK -> SettingsSectionHeading("Network and vault folders")
            ThumbnailContext.SEARCH -> SettingsSectionHeading("Search and pickers")
            ThumbnailContext.LOCKBOX_LIST -> SettingsSectionHeading("Lockbox tag browser")
            else -> Unit
        }
        ThumbnailSlider(context, preferences.thumbnailPercentages[context] ?: context.defaultPercent) {
            onChange(preferences.withThumbnailQuality(context, it))
        }
    }
    TextButton(onClick = { onChange(preferences.copy(thumbnailPercentages = emptyMap())) },
        enabled = preferences.thumbnailPercentages.isNotEmpty()) { Text("Reset thumbnail quality") }
}

@Composable
private fun ThumbnailSlider(context: ThumbnailContext, value: Int, onChange: (Int) -> Unit) {
    var percent by remember(context, value) { mutableIntStateOf(value) }
    Column(Modifier.fillMaxWidth().settingsSearchAnchor(context.label).padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(context.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text("$percent%", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
        }
        val slider = remember {
            SliderState(percent.toFloat(), THUMBNAIL_PERCENT.last - THUMBNAIL_PERCENT.first - 1,
                THUMBNAIL_PERCENT.first.toFloat()..THUMBNAIL_PERCENT.last.toFloat())
        }
        slider.value = percent.toFloat()
        Slider(
            state = slider,
            onValueChange = { percent = it.roundToInt() },
            onValueChangeFinished = { if (percent != value) onChange(percent) },
            track = { SliderDefaults.Track(sliderState = it, drawTick = { _, _ -> }) },
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = context.label
                stateDescription = "$percent%"
            },
        )
    }
}
