package io.rustterm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(store: SettingsStore, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val settings = store.settings

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item { Text("Appearance", style = MaterialTheme.typography.titleMedium) }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Palettes.all.forEach { palette ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { store.update { it.copy(paletteName = palette.name) } }
                                .border(
                                    width = if (palette.name == settings.paletteName) 2.dp else 1.dp,
                                    color = if (palette.name == settings.paletteName) palette.accent else Color(0x33FFFFFF),
                                    shape = RoundedCornerShape(10.dp),
                                )
                                .background(palette.background)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                palette.ansi.take(6).forEach { color ->
                                    Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(color))
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                palette.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.foreground,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }

            item {
                Text("Font size: ${settings.fontSizeSp.toInt()} sp", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = settings.fontSizeSp,
                    onValueChange = { store.update { s -> s.copy(fontSizeSp = it) } },
                    valueRange = 9f..26f,
                    steps = 16,
                )
            }

            item {
                Text("Cursor", style = MaterialTheme.typography.bodyMedium)
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    CursorStyle.entries.forEachIndexed { index, style ->
                        SegmentedButton(
                            selected = settings.cursorStyle == style,
                            onClick = { store.update { it.copy(cursorStyle = style) } },
                            shape = SegmentedButtonDefaults.itemShape(index, CursorStyle.entries.size),
                        ) { Text(style.name) }
                    }
                }
            }

            item {
                Text("Background opacity: ${(settings.backgroundOpacity * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = settings.backgroundOpacity,
                    onValueChange = { store.update { s -> s.copy(backgroundOpacity = it) } },
                    valueRange = 0.35f..1f,
                )
            }

            item { HorizontalDivider() }
            item { Text("Behaviour", style = MaterialTheme.typography.titleMedium) }

            item {
                ToggleRow("Animations and cursor blink", settings.animations) { value ->
                    store.update { it.copy(animations = value) }
                }
            }
            item {
                ToggleRow("Extra keys row", settings.extraKeys) { value ->
                    store.update { it.copy(extraKeys = value) }
                }
            }
            item {
                ToggleRow("Bold text is bright", settings.boldIsBright) { value ->
                    store.update { it.copy(boldIsBright = value) }
                }
            }

            item {
                Text("Scrollback: ${settings.scrollback} lines", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = settings.scrollback.toFloat(),
                    onValueChange = { store.update { s -> s.copy(scrollback = it.toInt()) } },
                    valueRange = 500f..20000f,
                    steps = 3,
                )
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}
