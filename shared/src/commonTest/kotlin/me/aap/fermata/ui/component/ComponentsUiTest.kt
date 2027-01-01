package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.tv_search
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.ui.KeyHost
import me.aap.fermata.ui.KeyboardModeState
import me.aap.fermata.ui.LocalKeyHost
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.locals

@OptIn(ExperimentalTestApi::class)
class ComponentsUiTest {
	private val fakeCarKeyboard =
		object : SoftwareKeyboardController {
			override fun show() {}

			override fun hide() {}
		}

	@BeforeTest
	fun setUp() = installTestPlatform()

	@Test
	fun playUrlOkDisabledWhenBlank() = runComposeUiTest {
		setContent { PlayUrlDialog({}, {}) }
		onNodeWithText("OK").assertIsNotEnabled()
	}

	@Test
	fun playUrlOkOpensTrimmedUrl() = runComposeUiTest {
		val opened = mutableListOf<String>()
		setContent { PlayUrlDialog({ opened += it }, {}) }
		onNode(hasSetTextAction()).performClick().performTextInput("  http://a  ")
		onNodeWithText("OK").performClick()
		assertEquals(listOf("http://a"), opened)
	}

	@Test
	fun playUrlEnterOpensTrimmedUrlOnce() = runComposeUiTest {
		val opened = mutableListOf<String>()
		setContent { PlayUrlDialog({ opened += it }, {}) }
		onNode(hasSetTextAction()).performClick().performTextInput(" http://b ")
		onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
		assertEquals(listOf("http://b"), opened)
	}

	@Test
	fun playUrlCancelDismisses() = runComposeUiTest {
		var dismissed = false
		setContent { PlayUrlDialog({}, { dismissed = true }) }
		onNodeWithText("Cancel").performClick()
		assertTrue(dismissed)
	}

	@Test
	fun alertDialogCallbacks() = runComposeUiTest {
		var confirmed = 0
		var dismissed = 0
		setContent {
			AlertDialog(
				onDismissRequest = { dismissed++ },
				confirmButton = { TextButton({ confirmed++ }) { Text("Confirm") } },
				dismissButton = { TextButton({ dismissed++ }) { Text("Cancel") } },
				title = { Text("Title") },
				text = { Text("Body") }
			)
		}
		onNodeWithText("Title").assertExists()
		onNodeWithText("Body").assertExists()
		onNodeWithText("Confirm").performClick()
		onNodeWithText("Cancel").performClick()
		assertEquals(1, confirmed)
		assertEquals(1, dismissed)
	}

	@Test
	fun filterFieldOpensTypesAndEscapeCloses() = runComposeUiTest {
		val state = FilterState()
		setContent {
			Column {
				FilterTitle(state) { Text("Channels") }
				FilterAction(state)
			}
		}
		onNodeWithText("Channels").assertExists()
		onNodeWithContentDescription("Filter").performClick()
		assertTrue(state.active)
		onNodeWithText("Channels").assertDoesNotExist()
		onNode(hasSetTextAction()).performClick().performTextInput("bbc")
		assertEquals("bbc", state.text)
		onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
		assertFalse(state.active)
		assertEquals("", state.text)
		onNodeWithText("Channels").assertExists()
	}

	@Test
	fun filterStateCloseResetsQuery() {
		val state =
			FilterState().apply {
				active = true
				text = "x"
			}
		state.close()
		assertFalse(state.active)
		assertEquals("", state.text)
	}

	@Test
	fun searchFieldImeSearchInvokesOnSearch() = runComposeUiTest {
		var query = ""
		var searched = 0
		setContent {
			SearchField(query, Res.string.tv_search, { searched++ }) { query = it }
		}
		onNode(hasSetTextAction()).performClick().performTextInput("news")
		onNode(hasSetTextAction()).performImeAction()
		assertEquals("news", query)
		assertEquals(1, searched)
	}

	@Test
	fun confirmRemoveDialogConfirmAndCancel() = runComposeUiTest {
		var confirmed = 0
		var dismissed = 0
		setContent {
			ConfirmRemoveDialog("List", { confirmed++ }, { dismissed++ })
		}
		onNodeWithText("Remove \"List\" from the list?").assertExists()
		onNode(hasText("Remove") and hasClickAction()).performClick()
		onNodeWithText("Cancel").performClick()
		assertEquals(1, confirmed)
		assertEquals(1, dismissed)
	}

	@Test
	fun alertDialogHidesNativeSurfaces() = runComposeUiTest {
		val guard = NativeSurfaceGuard()
		var show by mutableStateOf(false)
		setContent {
			CompositionLocalProvider(LocalNativeSurfaceGuard provides guard) {
				if (show) AlertDialog({ show = false }, { TextButton({ show = false }) { Text("OK") } })
			}
		}
		waitForIdle()
		assertFalse(guard.hidden)
		show = true
		waitForIdle()
		assertTrue(guard.hidden)
		show = false
		waitForIdle()
		assertFalse(guard.hidden)
	}

	@Test
	fun nestedBlockersRefcountNativeSurfaces() = runComposeUiTest {
		val guard = NativeSurfaceGuard()
		var first by mutableStateOf(true)
		var second by mutableStateOf(true)
		setContent {
			CompositionLocalProvider(LocalNativeSurfaceGuard provides guard) {
				if (first) BlockNativeSurfaces()
				if (second) BlockNativeSurfaces()
			}
		}
		waitForIdle()
		assertTrue(guard.hidden)
		first = false
		waitForIdle()
		assertTrue(guard.hidden)
		second = false
		waitForIdle()
		assertFalse(guard.hidden)
	}

	/** Not tested in a dialog: the popups of the desktop always provide a focused window. */
	@Test
	fun focusedWindowOverridesUnfocusedOne() = runComposeUiTest {
		val unfocused =
			object : WindowInfo {
				override val isWindowFocused = false
			}
		var focused = false
		setContent {
			CompositionLocalProvider(LocalWindowInfo provides unfocused) {
				FocusedWindow { focused = LocalWindowInfo.current.isWindowFocused }
			}
		}
		waitForIdle()
		assertTrue(focused)
	}

	@Test
	fun carDialogFocusSkipsScrim() = runComposeUiTest {
		lateinit var focus: FocusManager
		setContent {
			CompositionLocalProvider(LocalCarKeyboard provides fakeCarKeyboard) {
				AlertDialog(
					{},
					{ TextButton({}) { Text("OK") } },
					text = { focus = LocalFocusManager.current }
				)
			}
		}
		waitForIdle()
		runOnIdle { focus.moveFocus(FocusDirection.Next) }
		onNodeWithText("OK").assertIsFocused()
	}

	/** The first key moves the focus before the keyboard mode it turns on is composed. */
	@Test
	fun focusRingFollowsKeyboardMode() = runComposeUiTest {
		val keyboard = KeyboardModeState()
		setContent {
			CompositionLocalProvider(*keyboard.locals) { TextButton({}, Modifier.testTag("button")) { Text("Button") } }
		}
		val button = onNodeWithTag("button")

		fun ring() = button.captureToImage().toPixelMap().let { m ->
			(0 until m.height).count {
				m[m.width / 2, it].alpha >
					0.5f
			}
		}
		button.requestFocus().assertIsFocused()
		val text = ring()
		keyboard.activate()
		waitForIdle()
		assertTrue(ring() > text)
		keyboard.deactivate()
		waitForIdle()
		assertEquals(text, ring())
	}

	@Test
	fun textFieldCountsOnlyForItsHost() = runComposeUiTest {
		val hosts = List(2) { KeyHost() }
		setContent {
			Column {
				hosts.forEachIndexed { i, host ->
					CompositionLocalProvider(LocalKeyHost provides host) {
						OutlinedTextField("text", {}, Modifier.excludeKeyBindingsOnFocus(), label = { Text("Field $i") })
					}
				}
			}
		}
		onNodeWithText("Field 0").performClick().assertIsFocused()
		assertEquals(listOf(1, 0), hosts.map { it.editors.size })
	}

	@Test
	fun carArrowsLeaveTextField() = runComposeUiTest {
		setContent {
			CompositionLocalProvider(LocalCarKeyboard provides fakeCarKeyboard) {
				Column {
					listOf("First", "Second").forEach {
						OutlinedTextField("text", {}, Modifier.excludeKeyBindingsOnFocus(), label = { Text(it) })
					}
				}
			}
		}
		onNodeWithText("First").performClick().performKeyInput { pressKey(Key.DirectionDown) }
		onNodeWithText("Second").assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
		onNodeWithText("First").assertIsFocused()
	}

	@OptIn(ExperimentalMaterial3Api::class)
	@Test
	fun breadcrumbCrumbsMeet48DpMinHeightAndSimplifyInCarMode() = runComposeUiTest {
		val trail = listOf(Crumb("Root") {}, Crumb("Artist") {}, Crumb("Album") {})
		var car by mutableStateOf(false)
		setContent {
			CompositionLocalProvider(LocalCarKeyboard provides if (car) fakeCarKeyboard else null) {
				Box(Modifier.width(900.dp)) {
					FermataTopBar("Track", trail = trail)
				}
			}
		}
		onNode(hasText("Root") and hasClickAction()).assertHeightIsAtLeast(48.dp)
		onNodeWithContentDescription("Earlier levels").assertHeightIsAtLeast(48.dp)
		car = true
		waitForIdle()
		onNodeWithContentDescription("Earlier levels").assertDoesNotExist()
		onNode(hasText("Album") and hasClickAction()).assertHeightIsAtLeast(48.dp)
	}
}
