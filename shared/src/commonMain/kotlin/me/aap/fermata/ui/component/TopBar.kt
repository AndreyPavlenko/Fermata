package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.nav_back
import fermata.shared.generated.resources.nav_breadcrumbs
import fermata.shared.generated.resources.nav_menu
import fermata.shared.generated.resources.settings_shuffle
import fermata.shared.generated.resources.sort_by
import fermata.shared.generated.resources.sort_reverse
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.Shuffle
import me.aap.fermata.nav.MenuAction
import me.aap.fermata.ui.focusRing
import me.aap.fermata.ui.theme.tnum
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Back of the current screen: set by the shell while the stack is deeper than its root. */
val LocalBack = compositionLocalOf<(() -> Unit)?> { null }

/** The app menu where the shell has no rail to hold it: [FermataTopBar] shows it in an overflow. */
val LocalAppMenu = compositionLocalOf { emptyList<MenuAction>() }

@Immutable
class Crumb(val title: String, val onClick: () -> Unit)

/** The ancestors of [media], outermost first, opening them on click; the provider is titled [root]. */
@Composable
fun rememberTrail(media: Media?, root: String, onOpen: (Media) -> Unit): List<Crumb> = remember(media, root) {
	generateSequence(media?.parent) { it.parent }
		.map { Crumb(if (it.parent == null) root else it.name) { onOpen(it) } }
		.toList()
		.asReversed()
}

/**
 * Screen top bar: Back while [LocalBack] is set, the clickable [trail] before the [title] on medium and wide panes,
 * an optional [count] pill, then the contextual [actions], the [Shuffle] toggle of the [shuffle] folder (in the menu on
 * narrow panes), the [filter] toggle and the [overflow] + [LocalAppMenu] menu.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FermataTopBar(
	title: String,
	modifier: Modifier = Modifier,
	trail: List<Crumb> = emptyList(),
	count: String? = null,
	filter: FilterState? = null,
	shuffle: Browsable? = null,
	overflow: List<MenuAction> = emptyList(),
	scrollBehavior: TopAppBarScrollBehavior? = null,
	actions: @Composable RowScope.() -> Unit = {}
) = BoxWithConstraints(modifier) {
	val wide = maxWidth >= 840.dp
	val showCrumbs = maxWidth >= 600.dp
	val showShuffle = maxWidth >= SHUFFLE_ACTION_MIN_WIDTH
	val simplifyCrumbs = LocalCarKeyboard.current != null || getPlatform().isTv
	val (head, hidden, tail) =
		remember(trail, wide, showCrumbs, simplifyCrumbs) {
			val crumbs = if (showCrumbs) trail else emptyList()
			if (simplifyCrumbs) {
				Triple(crumbs.takeLast(1), emptyList(), emptyList())
			} else {
				val h =
					when {
						wide && crumbs.size > 2 -> listOf(crumbs.first())
						crumbs.size <= if (wide) 2 else 1 -> crumbs
						else -> emptyList()
					}
				val mid =
					when {
						wide && crumbs.size > 2 -> crumbs.subList(1, crumbs.lastIndex)
						!wide && crumbs.size > 1 -> crumbs.dropLast(1)
						else -> emptyList()
					}
				val t = if (mid.isNotEmpty()) listOf(crumbs.last()) else emptyList()
				Triple(h, mid, t)
			}
		}
	val breadcrumbsLabel = if (hidden.isNotEmpty()) stringResource(Res.string.nav_breadcrumbs) else ""
	val heading: @Composable () -> Unit = {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			val crumbButton: @Composable (Crumb) -> Unit = { c ->
				TextButton(
					c.onClick,
					Modifier.weight(1f, false).widthIn(max = 160.dp).heightIn(min = 48.dp),
					contentPadding = PaddingValues(horizontal = 8.dp)
				) {
					Text(
						c.title,
						color = MaterialTheme.colorScheme.onSurfaceVariant,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						style = MaterialTheme.typography.titleMedium
					)
				}
				Icon(
					Icons.AutoMirrored.Filled.KeyboardArrowRight,
					null,
					Modifier.size(18.dp),
					MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
				)
			}
			head.forEach { crumbButton(it) }
			if (hidden.isNotEmpty()) {
				var collapsedOpen by remember { mutableStateOf(false) }
				Box {
					IconButton({ collapsedOpen = true }, Modifier.size(48.dp)) {
						Icon(Icons.Filled.MoreHoriz, breadcrumbsLabel, tint = MaterialTheme.colorScheme.onSurfaceVariant)
					}
					if (collapsedOpen) BlockNativeSurfaces()
					DropdownMenu(collapsedOpen, { collapsedOpen = false }) {
						hidden.forEach { c ->
							DropdownMenuItem(
								text = { Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
								onClick = {
									collapsedOpen = false
									c.onClick()
								}
							)
						}
					}
				}
				Icon(
					Icons.AutoMirrored.Filled.KeyboardArrowRight,
					null,
					Modifier.size(18.dp),
					MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
				)
			}
			tail.forEach { crumbButton(it) }
			Text(title, Modifier.weight(2f, false).semantics { heading() }, maxLines = 1, overflow = TextOverflow.Ellipsis)
			count?.let {
				Surface(
					Modifier.padding(start = 4.dp),
					shape = CircleShape,
					color = MaterialTheme.colorScheme.surfaceContainerHigh
				) {
					Text(
						it,
						Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
						MaterialTheme.colorScheme.onSurfaceVariant,
						style = MaterialTheme.typography.labelMedium.tnum,
						maxLines = 1,
						softWrap = false
					)
				}
			}
		}
	}
	TopAppBar(
		title = { if (filter == null) heading() else FilterTitle(filter, heading) },
		navigationIcon = {
			LocalBack.current?.let {
				val shape = MaterialTheme.shapes.medium
				CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration) {
					FilledTonalIconButton(it, Modifier.padding(horizontal = 8.dp).focusRing(shape), shape = shape) {
						Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.nav_back))
					}
				}
			}
		},
		actions = {
			actions()
			if (shuffle != null && showShuffle) {
				IconToggleButton(MediaPrefs[shuffle, Shuffle], { MediaPrefs.set(shuffle, Shuffle, it) }) {
					Icon(Icons.Filled.Shuffle, stringResource(Res.string.settings_shuffle))
				}
			}
			filter?.let { FilterAction(it) }
			val appMenu = LocalAppMenu.current
			val menu =
				remember(overflow, appMenu) {
					when {
						overflow.isEmpty() -> appMenu
						appMenu.isEmpty() -> overflow
						else -> overflow + appMenu
					}
				}
			val shuffled = shuffle.takeIf { !showShuffle }
			if (menu.isNotEmpty() || shuffled != null) {
				var open by remember { mutableStateOf(false) }
				IconButton({ open = true }) {
					Icon(Icons.Filled.MoreVert, stringResource(Res.string.nav_menu))
					AppMenu(menu, open, { open = false }) {
						shuffled?.let { ToggleMenuItem(it, Shuffle, Res.string.settings_shuffle) }
					}
				}
			}
		},
		scrollBehavior = scrollBehavior
	)
}

@Composable
internal fun AppMenu(
	actions: List<MenuAction>,
	expanded: Boolean,
	onDismiss: () -> Unit,
	header: @Composable ColumnScope.() -> Unit = {}
) {
	if (expanded) BlockNativeSurfaces()
	// Opened from places with an own focus ring and a plain ripple.
	CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.InsetFocusRingThemeConfiguration) {
		DropdownMenu(expanded, onDismiss) {
			header()
			actions.forEach { a ->
				DropdownMenuItem(
					text = { Text(a.label) },
					onClick = {
						onDismiss()
						a.onClick()
					},
					leadingIcon = { Icon(a.icon, null) }
				)
			}
		}
	}
}

/** Sets the [sort] (one of [options]) and [reverse] settings of [media]; stays open to change both. */
@Composable
internal fun <T> SortMenu(
	media: Media,
	sort: Setting<T>,
	reverse: Setting<Boolean>,
	options: List<T>,
	label: (T) -> StringResource,
	expanded: Boolean,
	onDismiss: () -> Unit
) {
	if (expanded) BlockNativeSurfaces()
	DropdownMenu(expanded, onDismiss) {
		val current = MediaPrefs[media, sort]
		Text(
			stringResource(Res.string.sort_by),
			Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
			color = MaterialTheme.colorScheme.onSurfaceVariant,
			style = MaterialTheme.typography.labelMedium
		)
		options.forEach { option ->
			val selected = option == current
			DropdownMenuItem(
				text = { Text(stringResource(label(option))) },
				onClick = {
					MediaPrefs.set(media, sort, option)
					MediaLib.changed()
				},
				modifier =
					Modifier.semantics {
						role = Role.RadioButton
						this.selected = selected
					},
				leadingIcon = { RadioButton(selected, null) }
			)
		}
		HorizontalDivider()
		ToggleMenuItem(media, reverse, Res.string.sort_reverse, MediaLib::changed)
	}
}

@Composable
private fun ToggleMenuItem(media: Media, setting: Setting<Boolean>, label: StringResource, onChange: () -> Unit = {}) {
	val checked = MediaPrefs[media, setting]
	DropdownMenuItem(
		text = { Text(stringResource(label)) },
		onClick = {
			MediaPrefs.set(media, setting, !checked)
			onChange()
		},
		modifier =
			Modifier.semantics {
				role = Role.Checkbox
				toggleableState = ToggleableState(checked)
			},
		leadingIcon = { Checkbox(checked, null) }
	)
}

private val SHUFFLE_ACTION_MIN_WIDTH = 400.dp
