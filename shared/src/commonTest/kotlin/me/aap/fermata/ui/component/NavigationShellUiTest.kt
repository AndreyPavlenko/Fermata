package me.aap.fermata.ui.component

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_folders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Launcher
import me.aap.fermata.nav.LogRoute
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.SettingsRoute
import me.aap.fermata.ui.FocusRoot
import me.aap.fermata.ui.KeyHost
import me.aap.fermata.ui.KeyboardModeState
import me.aap.fermata.ui.LocalKeyHost
import me.aap.fermata.ui.LocalKeyboardMode
import me.aap.fermata.ui.focusRing

@OptIn(ExperimentalTestApi::class)
class NavigationShellUiTest {
	private val launchers =
		listOf("folders" to "Folders", "tv" to "TV", "playlists" to "Playlists", "search" to "Search", "browser" to "Browser")
			.map { (id, title) -> Launcher(id, title, IconRef.Res(Res.drawable.ic_folders), SettingsRoute) }
	private lateinit var focusManager: FocusManager
	private val carKeyboard =
		object : SoftwareKeyboardController {
			override fun show() {}

			override fun hide() {}
		}

	private fun ComposeUiTest.shell(
		width: Dp,
		focus: NavFocus = NavFocus(),
		onSelect: (String?) -> Unit = {},
		height: Dp = 600.dp,
		car: Boolean = false,
		launcher: () -> String? = { null },
		stack: () -> List<Route> = { emptyList() }
	) = setContent {
		focusManager = LocalFocusManager.current
		CompositionLocalProvider(LocalCarKeyboard provides if (car) carKeyboard else null) {
			Box(Modifier.size(width, height)) {
				val s = stack()
				val current = if (s.isEmpty()) launcher() else Navigator.SYSTEM
				NavigationShell(NavLayout.of(width), launchers, current, onSelect, emptyList(), false, {}, {}, focus, stack = s) {
					// Stands in for the desktop browser/video SwingPanel.
					Box(Modifier.fillMaxSize().testTag("pane")) { Box(Modifier.size(100.dp).testTag("item").focusable()) }
				}
			}
		}
	}

	private fun ComposeUiTest.bounds(text: String) = onNodeWithText(text).getUnclippedBoundsInRoot()

	/** Every rail item at 800x400dp is either scrolled out or fully visible. */
	private fun ComposeUiTest.assertWholeItems() {
		val shown =
			listOf("Home", "Folders", "TV", "Playlists", "Search", "Voice AI", "Settings").mapNotNull { name ->
				val node = onNodeWithContentDescription(name).fetchSemanticsNode()
				// Clipped by the parents, unlike the size.
				val b = node.boundsInRoot
				if (b.height > 0f) {
					assertEquals(node.size.height.toFloat(), b.height, "$name is cut")
					with(density) {
						assertTrue(b.height >= 48.dp.toPx(), "$name is ${b.height}px high")
						assertTrue(b.top >= 0f && b.bottom <= 400.dp.toPx(), "$name is outside: $b")
					}
				}
				b.takeIf { it.height > 0f }
			}
		shown.zipWithNext().forEach { (a, b) -> assertTrue(a.bottom <= b.top, "$a overlaps $b") }
		onNodeWithContentDescription("Settings").assertIsDisplayed()
	}

	private fun smallScreenShowsWholeItems(car: Boolean) = runComposeUiTest {
		var launcher by mutableStateOf<String?>("search")
		shell(800.dp, height = 400.dp, car = car, launcher = { launcher })
		listOf("search" to "Search", null to "Home", "playlists" to "Playlists").forEach { (id, title) ->
			launcher = id
			onNodeWithContentDescription(title).assertIsSelected().assertIsDisplayed()
			assertWholeItems()
		}
		onNodeWithContentDescription("Voice AI").performScrollTo().assertIsDisplayed()
		assertWholeItems()
		// A drag released between two items.
		onNodeWithContentDescription("Playlists").performTouchInput {
			down(center)
			moveBy(Offset(0f, 48.dp.toPx()), 500)
			up()
		}
		assertWholeItems()
	}

	@Test
	fun smallScreenShowsWholeItems() = smallScreenShowsWholeItems(false)

	@Test
	fun smallCarScreenShowsWholeItems() = smallScreenShowsWholeItems(true)

	@Test
	fun layoutFollowsWidth() {
		assertEquals(NavLayout.Bar, NavLayout.of(599.dp))
		assertEquals(NavLayout.CompactRail, NavLayout.of(600.dp))
		assertEquals(NavLayout.CompactRail, NavLayout.of(799.dp))
		assertEquals(NavLayout.Rail, NavLayout.of(800.dp))
	}

	@Test
	fun wideRailIsDockedBesideThePane() = runComposeUiTest {
		shell(1000.dp)
		onNodeWithContentDescription("Menu").assertExists()
		listOf("Home", "Folders", "TV", "Playlists", "Search", "Voice AI", "Settings").forEach {
			onNodeWithText(it).assertExists()
		}
		onNodeWithText("Browser").assertDoesNotExist()
		val pane = onNodeWithTag("pane").getUnclippedBoundsInRoot()
		assertTrue(pane.left >= 84.dp, "pane at ${pane.left}")
		assertEquals(1000.dp, pane.right)
		listOf("Home", "Search", "Voice AI", "Settings").forEach {
			assertTrue(bounds(it).right <= pane.left, "$it overlaps the pane")
		}
	}

	@Test
	fun compactRailUnder800dp() = runComposeUiTest {
		shell(700.dp)
		val left = onNodeWithTag("pane").getUnclippedBoundsInRoot().left
		assertTrue(left >= 64.dp && left < 84.dp, "pane at $left")
		onNodeWithText("Home").assertDoesNotExist()
		onNodeWithContentDescription("Home").assertExists()
		onNodeWithContentDescription("Settings").assertExists()
	}

	@Test
	fun portraitBarIsBelowThePane() = runComposeUiTest {
		val selected = mutableListOf<String?>()
		shell(400.dp, onSelect = { selected += it })
		onNodeWithContentDescription("Menu").assertDoesNotExist()
		onNodeWithText("Playlists").assertDoesNotExist()
		val pane = onNodeWithTag("pane").getUnclippedBoundsInRoot()
		assertEquals(0.dp, pane.left)
		listOf("Home", "Folders", "TV", "Search", "Settings").forEach {
			assertTrue(bounds(it).top >= pane.bottom, "$it overlaps the pane")
		}
		onNodeWithText("Home").performClick()
		onNodeWithText("Settings").performClick()
		assertEquals(listOf<String?>(Navigator.SYSTEM), selected)
	}

	@Test
	fun settingsSelectedOnlyOverItsRoot() = runComposeUiTest {
		val selected = mutableListOf<String?>()
		var stack by mutableStateOf<List<Route>>(listOf(LogRoute))
		shell(400.dp, onSelect = { selected += it }) { stack }
		onNodeWithText("Settings").assertIsNotSelected().performClick()
		assertEquals(listOf<String?>(Navigator.SYSTEM), selected)
		stack = listOf(SettingsRoute)
		onNodeWithText("Settings").assertIsSelected().performClick()
		assertEquals(listOf<String?>(Navigator.SYSTEM), selected)
		stack = listOf(SettingsRoute, LogRoute)
		onNodeWithText("Settings").assertIsSelected().performClick()
		assertEquals(listOf<String?>(Navigator.SYSTEM, Navigator.SYSTEM), selected)
	}

	@Test
	fun dpadMovesBetweenRailAndPane() = runComposeUiTest {
		val focus = NavFocus()
		shell(1000.dp, focus)
		// Nothing focused: toward the rail enters its selected item.
		runOnIdle { assertTrue(focus.move(FocusDirection.Left, NavLayout.Rail)) }
		onNodeWithText("Home").assertIsFocused()
		runOnIdle { assertTrue(focusManager.moveFocus(FocusDirection.Right)) }
		onNodeWithTag("item").assertIsFocused()
		runOnIdle { assertTrue(focusManager.moveFocus(FocusDirection.Left)) }
		runOnIdle { assertTrue(focus.inside) }
		// Away from the content the focus stays in the rail.
		runOnIdle { assertTrue(focus.move(FocusDirection.Left, NavLayout.Rail)) }
		runOnIdle { assertTrue(focus.inside) }
	}

	/** Android then looks for the first item down from the top, which is the menu in the rail. */
	@Test
	fun closedPanelReturnsFocusToTheScreen() = runComposeUiTest {
		var panel by mutableStateOf(true)
		setContent {
			focusManager = LocalFocusManager.current
			Box(Modifier.size(1000.dp, 600.dp)) {
				NavigationShell(NavLayout.Rail, launchers, null, {}, emptyList(), false, {}, {}, NavFocus()) {
					Row {
						FocusRoot {
							// A nested group, as a scrolled screen has.
							Column(Modifier.focusGroup()) {
								repeat(3) { Box(Modifier.testTag("row$it").focusRing(CircleShape).size(100.dp).focusable()) }
							}
						}
						if (panel) Box(Modifier.testTag("stop").size(100.dp).focusable())
					}
				}
			}
		}
		onNodeWithTag("row1").requestFocus()
		onNodeWithTag("stop").requestFocus().assertIsFocused()
		panel = false
		waitForIdle()
		runOnIdle { assertTrue(focusManager.moveFocus(FocusDirection.Down)) }
		onNodeWithTag("row1").assertIsFocused()
	}

	/** The phone and the car may show the app at the same time. */
	@Test
	fun railEntersTheScreenOfItsHost() = runComposeUiTest {
		val hosts = listOf("car", "phone").associateWith { KeyHost() }
		val focus = hosts.mapValues { NavFocus(it.value) }
		setContent {
			focusManager = LocalFocusManager.current
			Row {
				hosts.forEach { (name, host) ->
					Box(Modifier.size(400.dp, 600.dp)) {
						CompositionLocalProvider(LocalKeyHost provides host) {
							NavigationShell(NavLayout.Rail, launchers, null, {}, emptyList(), false, {}, {}, focus.getValue(name)) {
								FocusRoot { Box(Modifier.testTag(name).size(100.dp).focusable()) }
							}
						}
					}
				}
			}
		}
		// Nothing is focused: the search finds the menu in the rail of the car.
		runOnIdle { assertTrue(focusManager.moveFocus(FocusDirection.Down)) }
		onNodeWithTag("car").assertIsFocused()
		runOnIdle { assertTrue(focusManager.moveFocus(FocusDirection.Left)) }
		runOnIdle {
			val car = focus.getValue("car")
			assertTrue(car.inside)
			assertTrue(car.move(FocusDirection.Right, NavLayout.Rail))
		}
		onNodeWithTag("car").assertIsFocused()
	}

	/** Else the shown video controls focus Back, the last item used before the rail, not play. */
	@Test
	fun requestedItemWinsOverTheRestoredOne() = runComposeUiTest {
		setContent {
			focusManager = LocalFocusManager.current
			Row {
				Box(Modifier.testTag("rail").size(100.dp).focusable())
				FocusRoot {
					Column { listOf("back", "play").forEach { Box(Modifier.testTag(it).size(100.dp).focusable()) } }
				}
			}
		}
		onNodeWithTag("back").requestFocus().assertIsFocused()
		runOnIdle { assertTrue(focusManager.moveFocus(FocusDirection.Left)) }
		onNodeWithTag("rail").assertIsFocused()
		onNodeWithTag("play").requestFocus().assertIsFocused()
		// The D-pad returns to the last item, not to the closest one.
		runOnIdle { assertTrue(focusManager.moveFocus(FocusDirection.Left)) }
		runOnIdle { assertTrue(focusManager.moveFocus(FocusDirection.Right)) }
		onNodeWithTag("play").assertIsFocused()
	}

	@Test
	fun screenRestoresFocusOnReturn() = runComposeUiTest {
		var screen by mutableStateOf("first")
		setContent {
			val saved = rememberSaveableStateHolder()
			CompositionLocalProvider(LocalKeyboardMode provides remember { KeyboardModeState(active = true) }) {
				saved.SaveableStateProvider(screen) {
					FocusRoot {
						Column(Modifier.focusGroup()) {
							repeat(3) { Box(Modifier.testTag("$screen$it").focusRing(CircleShape).size(100.dp).focusable()) }
						}
					}
				}
			}
		}
		onNodeWithTag("first1").requestFocus().assertIsFocused()
		screen = "second"
		onNodeWithTag("second2").requestFocus().assertIsFocused()
		screen = "first"
		onNodeWithTag("first1").assertIsFocused()
	}
}
