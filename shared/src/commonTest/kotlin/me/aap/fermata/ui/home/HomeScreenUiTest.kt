package me.aap.fermata.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_folders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Launcher
import me.aap.fermata.nav.LauncherGroup
import me.aap.fermata.nav.SettingsRoute
import me.aap.fermata.ui.FocusRoot
import me.aap.fermata.ui.KeyboardModeState
import me.aap.fermata.ui.LocalKeyboardMode

@OptIn(ExperimentalTestApi::class)
class HomeScreenUiTest {
	private fun launcher(title: String, group: LauncherGroup) =
		Launcher(title.lowercase(), title, IconRef.Res(Res.drawable.ic_folders), SettingsRoute, group)

	private val folders = launcher("Folders", LauncherGroup.Library)
	private val search = launcher("Search", LauncherGroup.Addon)
	private val tv = launcher("Tv", LauncherGroup.Library)
	private val web = launcher("Web", LauncherGroup.Addon)
	private val launchers = listOf(folders, search, tv, web)
	private val song = Resume("song", "Song", null, null, false, "Folders", 1_000, 60_000)

	private fun ComposeUiTest.home(
		resume: List<Resume> = emptyList(),
		onOpen: (Launcher) -> Unit = {},
		onMove: (Int, Int) -> Unit = { _, _ -> },
		onResume: (Resume) -> Unit = {},
		onPlayPause: (Resume) -> Unit = {}
	) = setContent { HomeScreen(launchers, resume, null, onOpen, onMove, onResume, onPlayPause) }

	private fun ComposeUiTest.bounds(text: String): DpRect = onNodeWithText(text).getUnclippedBoundsInRoot()

	@Test
	fun groupsLaunchersIntoSections() = runComposeUiTest {
		home()
		val libs = bounds("MEDIA LIBRARIES").top
		val addons = bounds("ADDONS & TOOLS").top
		listOf("Folders", "Tv").forEach { assertTrue(bounds(it).top in libs..addons, it) }
		listOf("Search", "Web").forEach { assertTrue(bounds(it).top > addons, it) }
		onNodeWithText("CONTINUE PLAYING").assertDoesNotExist()
	}

	@Test
	fun cardOpensItsLauncher() = runComposeUiTest {
		val opened = mutableListOf<Launcher>()
		home(onOpen = { opened.add(it) })
		onNodeWithText("Tv").performClick()
		onNodeWithText("Web").performClick()
		assertEquals(listOf(tv, web), opened)
	}

	@Test
	fun resumeCardOpensAndPlays() = runComposeUiTest {
		val resumed = mutableListOf<Resume>()
		val toggled = mutableListOf<Resume>()
		home(listOf(song), onResume = { resumed.add(it) }, onPlayPause = { toggled.add(it) })
		onNodeWithText("CONTINUE PLAYING").assertExists()
		onNodeWithText("Song").performClick()
		onNodeWithContentDescription("Play").performClick()
		assertEquals(listOf(song), resumed)
		assertEquals(listOf(song), toggled)
	}

	@Test
	fun returnToHomeRestoresFocus() = runComposeUiTest {
		var shown by mutableStateOf(true)
		setContent {
			val saved = rememberSaveableStateHolder()
			CompositionLocalProvider(LocalKeyboardMode provides remember { KeyboardModeState(active = true) }) {
				if (shown) {
					saved.SaveableStateProvider("home") {
						FocusRoot { HomeScreen(launchers, listOf(song), null, {}, { _, _ -> }, {}, {}) }
					}
				}
			}
		}
		listOf("Song", "Folders", "Tv", "Search", "Web").forEach {
			onNodeWithText(it).requestFocus().assertIsFocused()
			shown = false
			onNodeWithText(it).assertDoesNotExist()
			shown = true
			onNodeWithText(it).assertIsFocused()
		}
	}

	@Test
	fun dragReordersWithinGroupOnly() = runComposeUiTest {
		val moves = mutableListOf<Pair<Int, Int>>()
		home(onMove = { from, to -> moves.add(from to to) })
		val center = { text: String -> onNodeWithText(text).fetchSemanticsNode().boundsInRoot.center }
		val drag: (String) -> Unit = { to ->
			val step = (center(to) - center("Folders")) / 10f
			onNodeWithText("Folders").performTouchInput {
				down(this.center)
				advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
				repeat(10) { moveBy(step) }
				up()
			}
		}
		drag("Search")
		drag("Tv")
		assertEquals(listOf(0 to 2), moves)
	}

	@Test
	fun keyLongPressOpensReorderMenuOnCardAndPill() = runComposeUiTest {
		val moves = mutableListOf<Pair<Int, Int>>()
		home(onMove = { from, to -> moves.add(from to to) })
		val longPress: (String, Key) -> Unit = { text, key ->
			onNodeWithText(text).requestFocus().performKeyInput {
				keyDown(key)
				advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
				keyUp(key)
			}
		}
		longPress("Folders", Key.DirectionCenter)
		onNodeWithText("Move earlier").assertDoesNotExist()
		onNodeWithText("Move later").performClick()
		longPress("Web", Key.Enter)
		onNodeWithText("Move later").assertDoesNotExist()
		onNodeWithText("Move earlier").performClick()
		assertEquals(listOf(0 to 2, 3 to 1), moves)
	}

	@Test
	fun focusTraversesResumeThenSections() = runComposeUiTest {
		lateinit var focus: FocusManager
		setContent {
			focus = LocalFocusManager.current
			HomeScreen(launchers, listOf(song), null, {}, { _, _ -> }, {}, {})
		}
		listOf(
			onNodeWithText("Song"),
			onNodeWithContentDescription("Play"),
			onNodeWithText("Folders"),
			onNodeWithText("Tv"),
			onNodeWithText("Search"),
			onNodeWithText("Web")
		).forEach {
			runOnIdle { assertTrue(focus.moveFocus(FocusDirection.Next)) }
			it.assertIsFocused()
		}
	}

	@Test
	fun wideWindowBoundsLibraryCardsAndHidesDuplicateDuration() = runComposeUiTest {
		val dup = Resume("vid", "Movie", "01:00", null, false, "Folders", 1_000, 60_000)
		setContent {
			Box(Modifier.requiredSize(2000.dp, 1000.dp)) {
				HomeScreen(launchers, listOf(dup), null, {}, { _, _ -> }, {}, {})
			}
		}
		onNodeWithText("01:00").assertDoesNotExist()
		onNodeWithText("00:01 / 01:00").assertExists()
		val card = bounds("Folders")
		assertTrue(card.height <= 160.dp, "library card height ${card.height}")
		assertTrue(card.width <= 640.dp, "library card width ${card.width}")
	}
}
