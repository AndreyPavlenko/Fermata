package me.aap.fermata.ui.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_launcher
import fermata.shared.generated.resources.nav_home
import fermata.shared.generated.resources.nav_menu
import fermata.shared.generated.resources.nav_settings
import fermata.shared.generated.resources.nav_voice
import me.aap.fermata.nav.Launcher
import me.aap.fermata.nav.MenuAction
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.SettingsRoute
import me.aap.fermata.ui.KeyHost
import me.aap.fermata.ui.LocalKeyHost
import me.aap.fermata.ui.focusRing
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

enum class NavLayout(val width: Dp, internal val launchers: List<String>) {
	/** Fullscreen video: no navigation. */
	Hidden(0.dp, emptyList()),

	/** Portrait phone: bottom navigation bar. */
	Bar(0.dp, listOf("folders", "tv", "search")),

	/** Car displays under 800dp: icon-only rail. */
	CompactRail(64.dp, listOf("folders", "tv", "playlists", "search")),

	/** Car, TV, desktop. */
	Rail(84.dp, CompactRail.launchers)
	;

	companion object {
		fun of(width: Dp) = when {
			width < 600.dp -> Bar
			width < 800.dp -> CompactRail
			else -> Rail
		}
	}
}

/** Focus of the rail/bar of a [NavigationShell] in the UI of [host]. */
class NavFocus(private val host: KeyHost = KeyHost()) {
	internal val requester = FocusRequester()
	internal var inside = false

	/**
	 * D-pad fallback when the focus did not move in [d]: inside the rail/bar only toward the content leaves it;
	 * elsewhere the focus enters the screen (recovers a lost one), else toward the rail/bar its selected item.
	 */
	fun move(d: FocusDirection, layout: NavLayout): Boolean {
		val bar = layout == NavLayout.Bar
		val inward = if (bar) FocusDirection.Up else FocusDirection.Right
		val outward = if (bar) FocusDirection.Down else FocusDirection.Left
		return if (inside) {
			d != inward || host.enterFocusRoot(d)
		} else {
			host.enterFocusRoot(d) || (d == outward && layout != NavLayout.Hidden && requester.requestFocus())
		}
	}
}

private class Dest(val key: String?, val label: String, val icon: @Composable () -> Unit, val onClick: () -> Unit)

private val ItemShape = RoundedCornerShape(16.dp)

/**
 * The app navigation docked beside the [content], never over it: the desktop native surfaces would paint over it.
 * A start rail on wide [layout]s, else a bottom bar. [current] is the [Navigator.current]: a launcher id,
 * [Navigator.SYSTEM] for Settings, or null for Home; [onSelect] gets the same keys. [stack] is the current back stack.
 */
@Composable
fun NavigationShell(
	layout: NavLayout,
	launchers: List<Launcher>,
	current: String?,
	onSelect: (String?) -> Unit,
	menu: List<MenuAction>,
	menuOpen: Boolean,
	onMenu: (Boolean) -> Unit,
	onVoice: (() -> Unit)?,
	focus: NavFocus,
	modifier: Modifier = Modifier,
	stack: List<Route> = emptyList(),
	content: @Composable () -> Unit
) {
	val select = { key: String? -> { if (key != current) onSelect(key) } }
	val shown = layout.launchers.mapNotNull { id -> launchers.firstOrNull { it.id == id } }
	val dests =
		listOf(Dest(null, stringResource(Res.string.nav_home), { Icon(Icons.Filled.Home, null) }, select(null))) +
			shown.map { l ->
				Dest(l.id, l.title, { LauncherIcon(l.icon, null, LocalContentColor.current, Modifier.size(24.dp)) }, select(l.id))
			}
	// The system stack also holds non-Settings pages (e.g. the log): Settings is selected only over its own root.
	val system = current == Navigator.SYSTEM
	val inSettings = system && stack.firstOrNull() is SettingsRoute
	val settings =
		Dest(Navigator.SYSTEM, stringResource(Res.string.nav_settings), { Icon(Icons.Filled.Settings, null) }) {
			if (!system || stack.lastOrNull() !is SettingsRoute) onSelect(Navigator.SYSTEM)
		}
	val selected = { d: Dest -> if (d === settings) inSettings else d.key == current }
	// Home takes the focus when the current launcher has no item.
	val focusKey = current.takeIf { c -> if (system) inSettings else shown.any { it.id == c } }
	val group = Modifier.onFocusChanged { focus.inside = it.hasFocus }.focusGroup()
	val ring = Modifier.focusRing(ItemShape)
	val itemModifier = { d: Dest -> if (d.key == focusKey) ring.focusRequester(focus.requester) else ring }
	val label = @Composable { d: Dest -> Text(d.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
	// The item ring is the only focus indicator: no ripple one.
	val plainRipple = @Composable { block: @Composable () -> Unit ->
		CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration, content = block)
	}
	val bar = layout == NavLayout.Bar
	val rail = layout.width > 0.dp
	val car = LocalCarKeyboard.current != null
	// One tree for all layouts: the content keeps its state when the layout changes.
	BoxWithConstraints(modifier.fillMaxSize()) {
		val short = maxHeight < 480.dp
		Row(Modifier.fillMaxSize()) {
			if (rail) {
				plainRipple {
					// The D-pad enters the rail sideways. Down is Android looking for the first item after the focused one is
					// gone, e.g. with a closed player panel: the screen takes the focus.
					val host = LocalKeyHost.current
					val enter =
						Modifier.focusProperties {
							onEnter = {
								if (requestedFocusDirection == FocusDirection.Down) {
									val _ = host.enterFocusRoot(FocusDirection.Enter)
								}
							}
						}
					NavigationRail(
						enter.then(group).width(layout.width).fillMaxHeight(),
						header = {
							val shape = RoundedCornerShape(14.dp)
							Box {
								Image(
									painterResource(Res.drawable.ic_launcher),
									stringResource(Res.string.nav_menu),
									Modifier
										.padding(vertical = if (short) 2.dp else 8.dp)
										.size(if (car) 56.dp else 48.dp)
										.focusRing(shape)
										.clip(shape)
										.clickable(role = Role.Button) { onMenu(true) }
								)
								AppMenu(menu, menuOpen, { onMenu(false) })
							}
						},
						windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)
					) {
						val showLabel = layout == NavLayout.Rail && !short
						val itemSize = if (car) Modifier.sizeIn(minWidth = 56.dp, minHeight = 56.dp) else Modifier
						val item = @Composable { d: Dest ->
							NavigationRailItem(
								selected(d),
								d.onClick,
								d.icon,
								itemModifier(d)
									.then(itemSize)
									.then(if (showLabel) Modifier else Modifier.semantics { contentDescription = d.label }),
								label = if (showLabel) ({ label(d) }) else null,
								alwaysShowLabel = true
							)
						}
						val voice = onVoice?.let {
							Dest("voice", stringResource(Res.string.nav_voice), { Icon(Icons.Filled.Mic, null) }, it)
						}
						val items = if (short) dests + listOfNotNull(voice) else dests
						val scroll = rememberScrollState()
						// All items have the same height.
						val itemHeight = { (scroll.maxValue + scroll.viewportSize) / items.size }
						val snap = rememberSnapFlingBehavior(
							remember(scroll, items.size) {
								object : SnapLayoutInfoProvider {
									override fun calculateSnapOffset(velocity: Float): Float {
										val h = itemHeight()
										return ((scroll.value + h / 2) / h * h - scroll.value).toFloat()
									}
								}
							}
						)
						val viewport = scroll.viewportSize
						LaunchedEffect(focusKey, viewport, items.size) {
							val i = items.indexOfFirst { it.key == focusKey }
							if (i < 0 || viewport == 0) return@LaunchedEffect
							val h = itemHeight()
							scroll.scrollTo(scroll.value.coerceAtLeast((i + 1) * h - viewport).coerceAtMost(i * h))
						}
						val railBg = NavigationRailDefaults.ContainerColor
						Box(Modifier.weight(1f).fillMaxWidth()) {
							Column(
								Modifier
									.fillMaxWidth()
									// Whole items only: a cut one is unreadable and hard to tap.
									.layout { m, c ->
										val h = m.minIntrinsicHeight(c.maxWidth) / items.size
										val fit = (c.maxHeight / h).coerceAtLeast(1) * h
										val p = m.measure(c.copy(maxHeight = fit.coerceAtMost(c.maxHeight)))
										layout(p.width, p.height) { p.place(0, 0) }
									}
									.verticalScroll(scroll, flingBehavior = snap),
								horizontalAlignment = Alignment.CenterHorizontally
							) {
								items.forEach { item(it) }
							}
							if (scroll.canScrollBackward) {
								Box(
									Modifier
										.align(Alignment.TopCenter)
										.fillMaxWidth()
										.height(16.dp)
										.background(Brush.verticalGradient(listOf(railBg, Color.Transparent))),
									contentAlignment = Alignment.TopCenter
								) {
									Icon(Icons.Filled.KeyboardArrowUp, null, Modifier.size(14.dp), MaterialTheme.colorScheme.onSurfaceVariant)
								}
							}
							if (scroll.canScrollForward) {
								Box(
									Modifier
										.align(Alignment.BottomCenter)
										.fillMaxWidth()
										.height(16.dp)
										.background(Brush.verticalGradient(listOf(Color.Transparent, railBg))),
									contentAlignment = Alignment.BottomCenter
								) {
									Icon(Icons.Filled.KeyboardArrowDown, null, Modifier.size(14.dp), MaterialTheme.colorScheme.onSurfaceVariant)
								}
							}
						}
						if (!short) voice?.let { item(it) }
						item(settings)
						if (!short) Spacer(Modifier.size(8.dp))
					}
				}
				VerticalDivider()
			}
			Column(Modifier.weight(1f)) {
				Box(
					Modifier.weight(1f).consumeWindowInsets(
						when {
							bar -> WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)
							rail -> WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
							else -> WindowInsets(0)
						}
					)
				) {
					CompositionLocalProvider(LocalAppMenu provides if (bar) menu else emptyList(), content = content)
					// For the menu key: the bar has no menu button.
					if (bar) Box(Modifier.align(Alignment.TopEnd)) { AppMenu(menu, menuOpen, { onMenu(false) }) }
				}
				if (bar) {
					plainRipple {
						NavigationBar(group) {
							(dests + settings).forEach { d ->
								NavigationBarItem(selected(d), d.onClick, d.icon, itemModifier(d), label = { label(d) })
							}
						}
					}
				}
			}
		}
	}
}
