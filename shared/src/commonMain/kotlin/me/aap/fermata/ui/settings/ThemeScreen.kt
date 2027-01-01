package me.aap.fermata.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.RoundedCorner
import androidx.compose.material.icons.filled.Title
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.settings_theme
import fermata.shared.generated.resources.theme_amoled
import fermata.shared.generated.resources.theme_color
import fermata.shared.generated.resources.theme_corners
import fermata.shared.generated.resources.theme_corners_value
import fermata.shared.generated.resources.theme_edit
import fermata.shared.generated.resources.theme_hex
import fermata.shared.generated.resources.theme_mode
import fermata.shared.generated.resources.theme_mode_dark
import fermata.shared.generated.resources.theme_mode_light
import fermata.shared.generated.resources.theme_mode_system
import fermata.shared.generated.resources.theme_name
import fermata.shared.generated.resources.theme_new
import fermata.shared.generated.resources.theme_preview
import fermata.shared.generated.resources.theme_preview_item
import fermata.shared.generated.resources.theme_preview_sub
import fermata.shared.generated.resources.tv_edit
import fermata.shared.generated.resources.tv_remove
import fermata.shared.generated.resources.tv_save
import me.aap.fermata.ui.component.ActionBar
import me.aap.fermata.ui.component.ConfirmRemoveDialog
import me.aap.fermata.ui.component.PreferenceGroup
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.PrimaryAction
import me.aap.fermata.ui.component.SliderPreferenceRow
import me.aap.fermata.ui.component.SwitchPreferenceRow
import me.aap.fermata.ui.component.TextPreferenceRow
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusRing
import me.aap.fermata.ui.theme.Theme
import me.aap.fermata.ui.theme.ThemeSpec
import org.jetbrains.compose.resources.stringResource

private val Swatches =
	intArrayOf(
		0x4F6FE8,
		0x2E8BEA,
		0x1FA2A8,
		0x3E9B6B,
		0x7BA23F,
		0xC9A227,
		0xE07A3F,
		0xD9534F,
		0xD14D7A,
		0xA65AC8,
		0x7461D8,
		0x7A7F8C
	)

private val ThemeSpec.Mode.label
	@Composable get() =
		stringResource(
			when (this) {
				ThemeSpec.Mode.System -> Res.string.theme_mode_system
				ThemeSpec.Mode.Light -> Res.string.theme_mode_light
				ThemeSpec.Mode.Dark -> Res.string.theme_mode_dark
			}
		)

@Composable
fun ThemeScreen(
	themes: List<ThemeSpec>,
	selected: String,
	onSelect: (String) -> Unit,
	onEdit: (id: String, copy: Boolean) -> Unit,
	onRemove: (String) -> Unit,
	onNavigateBack: () -> Unit
) = PreferenceScreen(stringResource(Res.string.settings_theme), onNavigateBack, scrollable = false) {
	var pendingRemoval by remember { mutableStateOf<ThemeSpec?>(null) }
	LazyVerticalGrid(
		GridCells.Adaptive(160.dp),
		Modifier.fillMaxWidth().weight(1f),
		contentPadding = PaddingValues(16.dp),
		horizontalArrangement = Arrangement.spacedBy(12.dp),
		verticalArrangement = Arrangement.spacedBy(12.dp)
	) {
		items(themes, key = { it.id }) { t ->
			ThemeCard(t, t.id == selected, { onSelect(t.id) }, { onEdit(t.id, false) }, { pendingRemoval = t })
		}
	}
	ActionBar { PrimaryAction(stringResource(Res.string.theme_new), Icons.Filled.Add, { onEdit(selected, true) }) }
	pendingRemoval?.let { t ->
		ConfirmRemoveDialog(
			t.name,
			onConfirm = {
				pendingRemoval = null
				onRemove(t.id)
			},
			onDismiss = { pendingRemoval = null }
		)
	}
}

/** Card rendered in its own theme, so it doubles as a preview. */
@Composable
private fun ThemeCard(t: ThemeSpec, selected: Boolean, onClick: () -> Unit, onEdit: () -> Unit, onRemove: () -> Unit) {
	val outer = MaterialTheme.colorScheme
	val border = if (selected) BorderStroke(3.dp, outer.primary) else BorderStroke(Dp.Hairline, outer.outlineVariant)
	Theme(t) {
		val c = MaterialTheme.colorScheme
		val shape = MaterialTheme.shapes.medium
		Surface(shape = shape, color = c.surfaceContainerLow, border = border) {
			Column {
				// Focusable leaf beside edit/remove: focus search never enters a focusable parent's buttons.
				CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration) {
					Column(
						Modifier
							.fillMaxWidth()
							.focusRing(shape)
							.clip(shape)
							.clickable(role = Role.Button, onClick = onClick)
							.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = if (t.builtIn) 12.dp else 4.dp),
						verticalArrangement = Arrangement.spacedBy(8.dp)
					) {
						Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
							listOf(c.primary, c.secondaryContainer, c.tertiary).forEach {
								Box(Modifier.size(20.dp).background(it, CircleShape))
							}
							Spacer(Modifier.weight(1f))
							if (selected) Icon(Icons.Filled.Check, null, tint = c.primary)
						}
						Text(
							t.name,
							style = MaterialTheme.typography.titleMedium,
							color = c.onSurface,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis
						)
						if (t.builtIn) {
							Text(t.mode.label, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
						}
					}
				}
				if (!t.builtIn) {
					Row(
						Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, bottom = 4.dp),
						verticalAlignment = Alignment.CenterVertically
					) {
						Text(
							t.mode.label,
							Modifier.weight(1f),
							style = MaterialTheme.typography.bodySmall,
							color = c.onSurfaceVariant
						)
						IconButton(onEdit) { Icon(Icons.Filled.Edit, stringResource(Res.string.tv_edit)) }
						IconButton(onRemove) { Icon(Icons.Filled.Delete, stringResource(Res.string.tv_remove)) }
					}
				}
			}
		}
	}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemeEditScreen(initial: ThemeSpec, onSave: (ThemeSpec) -> Unit, onNavigateBack: () -> Unit) =
	PreferenceScreen(stringResource(Res.string.theme_edit), onNavigateBack, scrollable = false) {
		var spec by remember(initial) { mutableStateOf(initial) }
		var hex by remember(initial) { mutableStateOf(initial.seed.toHex()) }
		Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
			val inset = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
			TextPreferenceRow(
				Icons.Filled.Title,
				stringResource(Res.string.theme_name),
				spec.name,
				{ spec = spec.copy(name = it) }
			)
			PreferenceGroup(stringResource(Res.string.theme_color)) {
				FlowRow(
					Modifier.padding(12.dp).selectableGroup(),
					horizontalArrangement = Arrangement.spacedBy(12.dp),
					verticalArrangement = Arrangement.spacedBy(12.dp)
				) {
					Swatches.forEach { rgb ->
						Swatch(Color(0xFF000000 or rgb.toLong()), rgb == spec.seed, "#${rgb.toHex()}") {
							spec = spec.copy(seed = rgb)
							hex = rgb.toHex()
						}
					}
				}
				// Not a TextPreferenceRow: fixed width and "#" prefix
				OutlinedTextField(
					hex,
					{ v ->
						hex = v.removePrefix("#").take(6)
						if (hex.isHex()) spec = spec.copy(seed = hex.toInt(16))
					},
					inset.width(160.dp).excludeKeyBindingsOnFocus(),
					label = { Text(stringResource(Res.string.theme_hex)) },
					prefix = { Text("#") },
					singleLine = true,
					isError = !hex.isHex()
				)
			}
			PreferenceGroup(stringResource(Res.string.theme_mode)) {
				SingleChoiceSegmentedButtonRow(inset.fillMaxWidth()) {
					ThemeSpec.Mode.entries.forEachIndexed { i, m ->
						SegmentedButton(
							spec.mode == m,
							{ spec = spec.copy(mode = m) },
							SegmentedButtonDefaults.itemShape(i, ThemeSpec.Mode.entries.size)
						) { Text(m.label) }
					}
				}
				SwitchPreferenceRow(Icons.Filled.DarkMode, stringResource(Res.string.theme_amoled), spec.amoled) {
					spec = spec.copy(amoled = it)
				}
				// Live: the preview follows the drag.
				SliderPreferenceRow(
					Icons.Filled.RoundedCorner,
					stringResource(Res.string.theme_corners),
					spec.corner,
					0..28,
					{ stringResource(Res.string.theme_corners_value, it) },
					live = true
				) { spec = spec.copy(corner = it) }
			}
			PreferenceHeader(stringResource(Res.string.theme_preview))
			Box(inset) { Preview(spec) }
		}
		ActionBar {
			PrimaryAction(
				stringResource(Res.string.tv_save),
				Icons.Filled.Check,
				{ onSave(spec.copy(name = spec.name.trim())) },
				spec.name.isNotBlank() && hex.isHex()
			)
		}
	}

@Composable
private fun Preview(spec: ThemeSpec) = Theme(spec) {
	Surface(
		Modifier.fillMaxWidth().clearAndSetSemantics {},
		MaterialTheme.shapes.large,
		MaterialTheme.colorScheme.surface,
		border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
	) {
		// Display only: keep the D-pad and accessibility out of the sample controls.
		val noFocus = Modifier.focusProperties { canFocus = false }
		Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
			ListItem(
				supportingContent = { Text(stringResource(Res.string.theme_preview_sub)) },
				leadingContent = {
					Box(
						Modifier.size(44.dp).background(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.shapes.medium),
						contentAlignment = Alignment.Center
					) {
						Icon(Icons.Filled.MusicNote, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
					}
				}
			) { Text(stringResource(Res.string.theme_preview_item)) }
			Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
				Button({}, noFocus) { Text(stringResource(Res.string.tv_save)) }
				OutlinedButton({}, noFocus) { Text(stringResource(Res.string.tv_edit)) }
				FilledTonalIconButton({}, noFocus) { Icon(Icons.Filled.Edit, null) }
			}
			Slider(remember { SliderState(0.4f) }, {}, noFocus)
		}
	}
}

/** Selectable [fill] tile with an optional center [dot]; selection insets the fill inside a `primary` ring. */
@Composable
internal fun Swatch(
	fill: Color,
	selected: Boolean,
	label: String,
	dot: Color = Color.Unspecified,
	onClick: () -> Unit
) {
	val shape = MaterialTheme.shapes.medium
	val c = MaterialTheme.colorScheme
	// The focus ring is the only focus indicator.
	CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration) {
		Box(
			Modifier
				.size(48.dp)
				.focusRing(shape)
				.clip(shape)
				.selectable(selected, role = Role.RadioButton, onClick = onClick)
				.semantics { contentDescription = label }
				.border(if (selected) 3.dp else Dp.Hairline, if (selected) c.primary else c.outlineVariant, shape)
				.padding(if (selected) 6.dp else 0.dp)
				.background(fill, shape),
			contentAlignment = Alignment.Center
		) { if (dot.isSpecified) Box(Modifier.size(16.dp).background(dot, CircleShape)) }
	}
}

private fun Int.toHex() = toString(16).padStart(6, '0').uppercase()

private fun String.isHex() = length == 6 && all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
