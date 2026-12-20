package com.openminis.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.ui.theme.ThemePresets

/**
 * [batch2-theme] Settings › Appearance: theme presets plus a custom palette.
 * Selecting one writes the appearance prefs; MainActivity listens and
 * re-themes the whole app (chat and settings derive from the same tokens).
 */
@Composable
internal fun ThemePresetSection() {
    val context = LocalContext.current
    val version by ThemePresets.version.collectAsState()
    val selected = remember(version) { ThemePresets.selectedId(context) }
    var showCustom by remember { mutableStateOf(false) }

    SettingsSection(
        header = stringResource(R.string.theme_preset_title),
        footer = stringResource(R.string.theme_preset_footer),
    ) {
        val names = mapOf(
            ThemePresets.DEFAULT_ID to R.string.theme_preset_default,
            "ocean" to R.string.theme_preset_ocean,
            "forest" to R.string.theme_preset_forest,
            "sunset" to R.string.theme_preset_sunset,
            "mono" to R.string.theme_preset_mono,
        )
        ThemePresets.PRESETS.forEach { preset ->
            SettingsChoiceRow(
                title = stringResource(names[preset.id] ?: R.string.theme_preset_default),
                selected = selected == preset.id,
                onSelect = { ThemePresets.select(context, preset.id) },
                leading = { Swatches(preset.light) },
                showDivider = true,
            )
        }
        SettingsChoiceRow(
            title = stringResource(R.string.theme_preset_custom),
            subtitle = stringResource(R.string.theme_preset_custom_sub),
            selected = selected == ThemePresets.CUSTOM_ID,
            onSelect = {
                ThemePresets.select(context, ThemePresets.CUSTOM_ID)
                showCustom = true
            },
            leading = {
                val picks = remember(version) { ThemePresets.customPicks(context) }
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (pick in picks) Swatch(Color(pick))
                }
            },
            showDivider = false,
        )
        if (selected == ThemePresets.CUSTOM_ID) {
            SettingsValueRow(
                title = stringResource(R.string.theme_custom_edit),
                value = "",
                onClick = { showCustom = true },
                showDivider = false,
            )
        }
    }

    if (showCustom) {
        CustomPaletteDialog(onDismiss = { showCustom = false })
    }
}

@Composable
private fun Swatch(color: Color) {
    Box(
        modifier = Modifier
            .size(16.dp)
            .clip(CircleShape)
            .background(color)
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
    )
}

@Composable
private fun Swatches(tokens: ThemePresets.DesignTokens) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Swatch(Color(tokens.primary))
        Swatch(Color(tokens.background))
        Swatch(Color(tokens.surface))
        Swatch(Color(tokens.text))
    }
}

@Composable
private fun CustomPaletteDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val picks = remember { ThemePresets.customPicks(context) }
    var primary by remember { mutableStateOf(ThemePresets.toHex(picks[0])) }
    var background by remember { mutableStateOf(ThemePresets.toHex(picks[1])) }
    var surface by remember { mutableStateOf(ThemePresets.toHex(picks[2])) }
    var text by remember { mutableStateOf(ThemePresets.toHex(picks[3])) }
    val fields = listOf(
        Triple(R.string.theme_custom_primary, primary) { v: String -> primary = v },
        Triple(R.string.theme_custom_background, background) { v: String -> background = v },
        Triple(R.string.theme_custom_surface, surface) { v: String -> surface = v },
        Triple(R.string.theme_custom_text, text) { v: String -> text = v },
    )
    val allValid = fields.all { ThemePresets.parseHex(it.second) != null }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.theme_custom_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    stringResource(R.string.theme_custom_body),
                    style = MaterialTheme.typography.bodySmall,
                )
                for ((labelRes, value, onChange) in fields) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val parsed = ThemePresets.parseHex(value)
                        Swatch(if (parsed != null) Color(parsed) else Color.Transparent)
                        OutlinedTextField(
                            value = value,
                            onValueChange = onChange,
                            label = { Text(stringResource(labelRes)) },
                            placeholder = { Text("#528AD2") },
                            singleLine = true,
                            isError = parsed == null,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = allValid,
                onClick = {
                    ThemePresets.setCustomPick(
                        context, ThemePresets.KEY_CUSTOM_PRIMARY, ThemePresets.parseHex(primary)!!,
                    )
                    ThemePresets.setCustomPick(
                        context, ThemePresets.KEY_CUSTOM_BACKGROUND, ThemePresets.parseHex(background)!!,
                    )
                    ThemePresets.setCustomPick(
                        context, ThemePresets.KEY_CUSTOM_SURFACE, ThemePresets.parseHex(surface)!!,
                    )
                    ThemePresets.setCustomPick(
                        context, ThemePresets.KEY_CUSTOM_TEXT, ThemePresets.parseHex(text)!!,
                    )
                    ThemePresets.select(context, ThemePresets.CUSTOM_ID)
                    onDismiss()
                },
            ) { Text(stringResource(R.string.theme_custom_apply)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.perm_cancel)) }
        },
    )
}
