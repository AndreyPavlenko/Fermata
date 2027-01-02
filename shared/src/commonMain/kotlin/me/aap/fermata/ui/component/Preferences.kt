package me.aap.fermata.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.folders_pick_ok
import fermata.shared.generated.resources.settings_default
import fermata.shared.generated.resources.settings_global
import fermata.shared.generated.resources.settings_inherited
import fermata.shared.generated.resources.settings_reset
import fermata.shared.generated.resources.settings_set_here
import kotlin.math.roundToInt
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusRing
import me.aap.fermata.ui.theme.tnum
import org.jetbrains.compose.resources.stringResource

/** Settings screen: top bar with title and back button, vertically scrollable column. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreferenceScreen(
	title: String,
	onNavigateBack: () -> Unit,
	// False for content scrolling on its own, e.g. a lazy list.
	scrollable: Boolean = true,
	content: @Composable ColumnScope.() -> Unit
) {
	val bar = TopAppBarDefaults.pinnedScrollBehavior()
	Scaffold(
		Modifier.nestedScroll(bar.nestedScrollConnection),
		topBar = {
			CompositionLocalProvider(LocalBack provides onNavigateBack) {
				FermataTopBar(title, scrollBehavior = bar)
			}
		}
	) { padding ->
		Column(
			Modifier
				.fillMaxSize()
				.padding(padding)
				.then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier),
			content = content
		)
	}
}

/** Base of every settings row. Clickable when [onClick] != null. */
@Composable
fun PreferenceRow(
	icon: ImageVector,
	title: String,
	modifier: Modifier = Modifier,
	summary: String? = null,
	enabled: Boolean = true,
	onClick: (() -> Unit)? = null,
	trailing: (@Composable () -> Unit)? = null
) = PreferenceRow(
	{ Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary) },
	title,
	modifier,
	summary,
	enabled,
	onClick,
	trailing
)

/** [PreferenceRow] with a custom 20dp [leading] in the tinted 34dp badge, e.g. an addon's `LauncherIcon`. */
@Composable
internal fun PreferenceRow(
	leading: @Composable () -> Unit,
	title: String,
	modifier: Modifier = Modifier,
	summary: String? = null,
	enabled: Boolean = true,
	onClick: (() -> Unit)? = null,
	trailing: (@Composable () -> Unit)? = null
) {
	val ripple = LocalRippleThemeConfiguration.current
	// The ring is the row's only focus indicator; the trailing controls keep the app ripple.
	CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration) {
		ListItem(
			modifier =
				Modifier
					.focusRing(MaterialTheme.shapes.medium)
					.then(modifier)
					.then(if (onClick != null) Modifier.clickable(enabled, role = Role.Button, onClick = onClick) else Modifier)
					.then(if (enabled) Modifier else Modifier.alpha(0.38f)),
			supportingContent = summary?.let { { Text(it) } },
			leadingContent = {
				Box(
					Modifier.size(34.dp).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), MaterialTheme.shapes.small),
					contentAlignment = Alignment.Center
				) { leading() }
			},
			trailingContent =
				trailing?.let {
					{ CompositionLocalProvider(LocalRippleThemeConfiguration provides ripple, content = it) }
				},
			colors = ListItemDefaults.colors(containerColor = Color.Transparent)
		) { Text(title) }
	}
}

/** Navigation row: optional [value] and a chevron at the end. */
@Composable
fun LinkPreferenceRow(
	icon: ImageVector,
	title: String,
	summary: String? = null,
	value: String? = null,
	enabled: Boolean = true,
	onClick: () -> Unit
) = PreferenceRow(icon, title, summary = summary, enabled = enabled, onClick = onClick) {
	Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
		value?.let { ValueText(it) }
		Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
	}
}

@Composable
fun SwitchPreferenceRow(
	icon: ImageVector,
	title: String,
	checked: Boolean,
	summary: String? = null,
	enabled: Boolean = true,
	onCheckedChange: (Boolean) -> Unit
) = PreferenceRow(
	icon,
	title,
	Modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
	summary,
	enabled,
	trailing = { Switch(checked, null) }
)

@Composable
fun <T> DropdownPreferenceRow(
	icon: ImageVector,
	title: String,
	value: String,
	options: List<T>,
	label: (T) -> String,
	summary: String? = null,
	onSelect: (T) -> Unit
) {
	var expanded by remember { mutableStateOf(false) }
	PreferenceRow(icon, title, summary = summary, onClick = { expanded = true }) {
		Box {
			ValueText(value)
			if (expanded) BlockNativeSurfaces()
			DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
				options.forEach { option ->
					val text = label(option)
					DropdownMenuItem(
						text = { Text(text) },
						trailingIcon = if (text == value) ({ Icon(Icons.Filled.Check, null) }) else null,
						onClick = {
							onSelect(option)
							expanded = false
						}
					)
				}
			}
		}
	}
}

/** [selected] keeps the order of [options]; [emptyLabel] describes an empty selection. */
@Composable
internal fun <T> MultiChoicePreferenceRow(
	icon: ImageVector,
	title: String,
	selected: List<T>,
	options: List<T>,
	label: (T) -> String,
	emptyLabel: String,
	summary: String? = null,
	onSelect: (List<T>) -> Unit
) {
	var editing by remember { mutableStateOf<Set<T>?>(null) }
	PreferenceRow(icon, title, summary = summary, onClick = { editing = selected.toSet() }) {
		ValueText(selected.filter { it in options }.ifEmpty { null }?.joinToString(transform = label) ?: emptyLabel)
	}
	val checked = editing ?: return
	AlertDialog(
		onDismissRequest = { editing = null },
		confirmButton = {
			TextButton({
				// Unlisted ones cannot be unchecked, e.g. while the options load.
				onSelect(options.filter { it in checked } + selected.filter { it !in options })
				editing = null
			}) { Text(stringResource(Res.string.folders_pick_ok)) }
		},
		dismissButton = { TextButton({ editing = null }) { Text(stringResource(Res.string.folders_pick_cancel)) } },
		title = { Text(title) },
		text = {
			LazyColumn(Modifier.heightIn(max = 400.dp)) {
				items(options) { option ->
					val on = option in checked
					ListItem(
						leadingContent = { Checkbox(on, null) },
						colors = ListItemDefaults.colors(containerColor = Color.Transparent),
						modifier =
							Modifier.toggleable(on, role = Role.Checkbox) {
								editing =
									if (it) checked + option else checked - option
							}
					) { Text(label(option)) }
				}
			}
		}
	)
}

/** [onChange] is called when the drag ends, or on every step if [live]. The [buttons] are for a step, on a wide range. */
@Composable
fun SliderPreferenceRow(
	icon: ImageVector,
	title: String,
	value: Int,
	range: IntRange,
	valueLabel: @Composable (Int) -> String,
	summary: String? = null,
	live: Boolean = false,
	buttons: Boolean = false,
	onChange: (Int) -> Unit
) {
	val s =
		remember(range) {
			// Omit dense tick dots on wide ranges; roundToInt() still snaps to integers.
			SliderState(
				value.toFloat(),
				(range.last - range.first - 1).takeIf { it in 1..20 } ?: 0,
				range.first.toFloat()..range.last.toFloat()
			)
		}
	// The dragged state must survive its own changes: a new one loses the drag position.
	LaunchedEffect(s, value) { if (s.value.roundToInt() != value) s.value = value.toFloat() }
	Column(Modifier.fillMaxWidth()) {
		PreferenceRow(icon, title, summary = summary) { ValueText(valueLabel(s.value.roundToInt())) }
		// Start aligned with the title: ListItem start padding + icon badge + gap.
		Row(Modifier.padding(start = 62.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
			if (buttons) {
				IconButton({ onChange(value - 1) }, enabled = value > range.first) { Icon(Icons.Filled.Remove, "$title −1") }
			}
			Slider(
				s,
				{
					s.value = it
					if (live) onChange(it.roundToInt())
				},
				Modifier.weight(1f),
				onValueChangeFinished = { if (!live) onChange(s.value.roundToInt()) }
			)
			if (buttons) {
				IconButton({ onChange(value + 1) }, enabled = value < range.last) { Icon(Icons.Filled.Add, "$title +1") }
			}
		}
	}
}

/**
 * `OutlinedTextField` with [icon] as leadingIcon; single-line unless [minLines] > 1.
 * A non-null [obfuscation] makes it a single-line `OutlinedSecureTextField`, ignoring [keyboardActions] and [minLines].
 */
@Composable
fun TextPreferenceRow(
	icon: ImageVector,
	label: String,
	value: String,
	onValueChange: (String) -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	isError: Boolean = false,
	keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
	keyboardActions: KeyboardActions = KeyboardActions.Default,
	obfuscation: TextObfuscationMode? = null,
	minLines: Int = 1,
	trailingIcon: (@Composable () -> Unit)? = null
) {
	val m =
		modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp, vertical = 8.dp)
			.excludeKeyBindingsOnFocus()
	val leading = @Composable { Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
	if (obfuscation != null) {
		OutlinedSecureTextField(
			rememberTextFieldState(value, onValueChange),
			m,
			enabled,
			label = { Text(label) },
			leadingIcon = leading,
			trailingIcon = trailingIcon,
			isError = isError,
			textObfuscationMode = obfuscation,
			keyboardOptions = keyboardOptions
		)
	} else {
		OutlinedTextField(
			value = value,
			onValueChange = onValueChange,
			modifier = m,
			enabled = enabled,
			label = { Text(label) },
			leadingIcon = leading,
			trailingIcon = trailingIcon,
			isError = isError,
			keyboardOptions = keyboardOptions,
			keyboardActions = keyboardActions,
			singleLine = minLines == 1,
			minLines = minLines
		)
	}
}

/** [TextFieldState] bound to [value]: outside changes replace the text, edits go to [onValueChange]. */
@Composable
internal fun rememberTextFieldState(value: String, onValueChange: (String) -> Unit): TextFieldState {
	val state = rememberTextFieldState(value)
	val cur by rememberUpdatedState(value)
	val change by rememberUpdatedState(onValueChange)
	LaunchedEffect(value) { if (!state.text.contentEquals(value)) state.setTextAndPlaceCursorAtEnd(value) }
	LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect { if (it != cur) change(it) } }
	return state
}

@Composable
fun PreferenceHeader(title: String) = Text(
	title,
	Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
	MaterialTheme.colorScheme.primary,
	style = MaterialTheme.typography.titleSmall
)

/** [title] over a tonal card; hairline dividers separate its non-empty children. */
@Composable
fun PreferenceGroup(title: String, content: @Composable () -> Unit) {
	val shape = MaterialTheme.shapes.large
	val line = MaterialTheme.colorScheme.outlineVariant
	// Child boundaries of the last placement, drawn right after it.
	val gaps = remember { mutableListOf<Int>() }
	PreferenceHeader(title)
	Layout(
		content,
		Modifier
			.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
			.fillMaxWidth()
			.clip(shape)
			.background(MaterialTheme.colorScheme.surfaceContainerLow)
			.border(Dp.Hairline, line, shape)
			.drawWithContent {
				drawContent()
				gaps.forEach { y -> drawLine(line, Offset(0f, y.toFloat()), Offset(size.width, y.toFloat())) }
			}
	) { measurables, c ->
		val ps = measurables.map { it.measure(c.copy(minWidth = 0, minHeight = 0)) }
		layout(c.maxWidth, c.constrainHeight(ps.sumOf { it.height })) {
			gaps.clear()
			var y = 0
			ps.forEach { p ->
				if (y > 0 && p.height > 0) gaps += y
				p.place(0, y)
				y += p.height
			}
		}
	}
}

@Composable
fun PreferenceNote(text: String, isError: Boolean = false) = Text(
	text,
	Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
	if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
	style = MaterialTheme.typography.bodySmall
)

@Composable
internal fun SettingSwitch(s: Setting<Boolean>, m: Media?, icon: ImageVector, title: String) =
	Scoped(s, m) { SwitchPreferenceRow(icon, title, MediaPrefs[m, s], it) { v -> MediaPrefs.set(m, s, v) } }

@Composable
internal fun SettingText(
	s: Setting<String>,
	m: Media?,
	icon: ImageVector,
	title: String,
	minLines: Int = 1,
	isError: (String) -> Boolean = { false }
) = Scoped(s, m) { summary ->
	val value = MediaPrefs[m, s]
	Column {
		TextPreferenceRow(
			icon,
			title,
			value,
			{ v -> MediaPrefs.set(m, s, v) },
			isError = isError(value),
			minLines = minLines
		)
		if (summary != null) PreferenceNote(summary)
	}
}

@Composable
internal fun <T> SettingDropdown(
	s: Setting<T>,
	m: Media?,
	icon: ImageVector,
	title: String,
	options: List<T>,
	label: (T) -> String
) = Scoped(s, m) {
	DropdownPreferenceRow(icon, title, label(MediaPrefs[m, s]), options, label, it) { v -> MediaPrefs.set(m, s, v) }
}

@Composable
internal fun <T> SettingMultiChoice(
	s: Setting<List<T>>,
	m: Media?,
	icon: ImageVector,
	title: String,
	options: List<T>,
	label: (T) -> String,
	emptyLabel: String
) = Scoped(s, m) {
	MultiChoicePreferenceRow(icon, title, MediaPrefs[m, s], options, label, emptyLabel, it) { v ->
		MediaPrefs.set(m, s, v)
	}
}

@Composable
internal fun SettingSlider(
	s: Setting<Int>,
	m: Media?,
	icon: ImageVector,
	title: String,
	range: IntRange,
	valueLabel: @Composable (Int) -> String
) = Scoped(s, m) {
	SliderPreferenceRow(icon, title, MediaPrefs[m, s], range, valueLabel, it) { v -> MediaPrefs.set(m, s, v) }
}

/**
 * For [m] != null, passes where the value comes from as the summary (none for [Level.Item])
 * and adds a reset of the own value.
 */
@Composable
internal fun Scoped(s: Setting<*>, m: Media?, row: @Composable (summary: String?) -> Unit) {
	if (m == null) return row(null)
	val own = MediaPrefs.own(m, s) != null
	val src = if (own || s.level == Level.Item) null else MediaPrefs.source(m, s)
	Row(verticalAlignment = Alignment.CenterVertically) {
		Box(Modifier.weight(1f)) {
			row(
				when {
					s.level == Level.Item -> null
					own -> stringResource(Res.string.settings_set_here)
					src == null && s.level == Level.Media -> stringResource(Res.string.settings_default)
					else -> stringResource(Res.string.settings_inherited, src?.name ?: stringResource(Res.string.settings_global))
				}
			)
		}
		if (own) {
			IconButton({ MediaPrefs.reset(m, s) }) {
				Icon(Icons.Filled.Refresh, stringResource(Res.string.settings_reset))
			}
		}
	}
}

/** A row's trailing value: up to two lines in at most half of the width it shares with the title. */
@Composable
internal fun ValueText(value: String) = Text(
	value,
	Modifier.layout { measurable, constraints ->
		// Unbounded when ListItem queries the intrinsic width.
		val max = if (constraints.hasBoundedWidth) constraints.maxWidth / 2 else constraints.maxWidth
		val p = measurable.measure(constraints.copy(minWidth = 0, maxWidth = max))
		layout(p.width, p.height) { p.place(0, 0) }
	},
	color = MaterialTheme.colorScheme.primary,
	style = MaterialTheme.typography.bodyMedium.tnum,
	textAlign = TextAlign.End,
	maxLines = 2,
	overflow = TextOverflow.Ellipsis
)
