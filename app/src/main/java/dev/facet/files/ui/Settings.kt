package dev.facet.files.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import dev.facet.files.FilesViewModel
import dev.facet.files.SPLIT_RATIOS
import dev.facet.files.ThemeMode

@Composable
fun SettingsScreen(model: FilesViewModel) {
    val haptics = rememberHaptics()
    Page("Settings", onBack = { model.overlay = null }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            Header("Theme")
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = model.themeMode == mode,
                        onClick = {
                            haptics.tap()
                            model.chooseTheme(mode)
                        },
                        label = { Text(mode.label) },
                    )
                }
            }

            Header("Icon size")
            Slider(
                value = model.iconScale,
                onValueChange = model::chooseIconScale,
                valueRange = 0.7f..1.6f,
                steps = 8,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                FolderArt((52 * model.iconScale).dp, null)
                Text("  ${(model.iconScale * 100).toInt()}%")
            }

            Header("Folder color")
            FolderColorPicker(model)

            Header("Browsing")
            Toggle("Show hidden files", model.showHidden) { model.toggleHidden() }
            Toggle("Show folders and files as a grid", model.grid) { model.toggleGrid() }
            Toggle("Show home screen as a grid", model.homeGrid) { model.toggleHomeGrid() }

            Header("Split view")
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(false to "Side by side", true to "Top and bottom").forEach { (stacked, label) ->
                    FilterChip(
                        selected = model.splitStacked == stacked,
                        onClick = {
                            haptics.tap()
                            model.chooseSplitDirection(stacked)
                        },
                        label = { Text(label) },
                    )
                }
            }
            val first = (model.splitRatio * 100).roundToInt()
            Text("Pane sizes  $first : ${100 - first}", Modifier.padding(start = 16.dp, top = 8.dp))
            Slider(
                value = model.splitRatio,
                onValueChange = model::chooseSplitRatio,
                valueRange = SPLIT_RATIOS,
                steps = 7,
                modifier = Modifier.padding(horizontal = 16.dp),
            )

            Header("Feedback")
            Toggle("Vibrate on touch and actions", model.hapticsEnabled) { model.toggleHaptics() }
        }
    }
}

@Composable
private fun FolderColorPicker(model: FilesViewModel) {
    val start = model.folderColor ?: LocalLightScheme.current.primary.toArgb()
    val hsv = remember { FloatArray(3).also { android.graphics.Color.colorToHSV(start, it) } }
    var hue by remember { mutableFloatStateOf(hsv[0]) }
    var saturation by remember { mutableFloatStateOf(hsv[1]) }
    var brightness by remember { mutableFloatStateOf(hsv[2]) }
    fun apply() = model.chooseFolderColor(android.graphics.Color.HSVToColor(floatArrayOf(hue, saturation, brightness)))

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        ColorWheel(hue, saturation) { h, s ->
            hue = h
            saturation = s
            apply()
        }
        Text("Brightness", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge)
        Slider(
            value = brightness,
            onValueChange = {
                brightness = it
                apply()
            },
            valueRange = 0.2f..1f,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            FolderArt(72.dp, null, color = model.folderColor?.let { Color(it) })
            TextButton(
                onClick = { model.chooseFolderColor(null) },
                enabled = model.folderColor != null,
            ) { Text("Use theme color") }
        }
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, toggle: () -> Unit) {
    val haptics = rememberHaptics()
    val change = {
        haptics.tap()
        toggle()
    }
    ListItem(
        modifier = Modifier.clickable(onClick = change),
        headlineContent = { Text(label) },
        trailingContent = { Switch(checked, onCheckedChange = { change() }) },
    )
}
