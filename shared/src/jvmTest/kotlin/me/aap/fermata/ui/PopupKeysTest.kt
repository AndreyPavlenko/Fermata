package me.aap.fermata.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import me.aap.fermata.addons.browser.ui.PageSession
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.installPlatform
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.DropdownMenu
import me.aap.fermata.ui.component.PlayUrlDialog
import me.aap.fermata.ui.component.WebDialogHost
import me.aap.fermata.web.WebDialog

/** The keys as the desktop window routes them: [AppKeyInput.handle] before and [AppKeyInput.unhandled] after the UI. */
@OptIn(ExperimentalTestApi::class, InternalComposeUiApi::class)
class PopupKeysTest {
	private object NoPrefs : PrefStore() {
		override fun <T> get(key: String, deserializer: (String) -> T): T? = null

		override fun <T> set(key: String, value: T?, serializer: (T) -> String) = Unit
	}

	private val host = KeyHost()
	private val actions = mutableListOf<KeyAction>()
	private val moves = mutableListOf<FocusDirection>()
	private var shown = 0
	private var menu by mutableStateOf(false)
	private var dialog by mutableStateOf(false)

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		host.handler =
			KeyEventHandler(KeyBindings(NoPrefs), CoroutineScope(Dispatchers.Unconfined)) {
				if (it != KeyAction.Back || !host.closePopup()) actions += it
			}
		host.moveFocus = {
			moves += it
			true
		}
		host.showControls = { shown++ }
		AppKeyInput.add(host)
	}

	@AfterTest
	fun tearDown() = AppKeyInput.remove(host)

	private fun ComposeUiTest.content(popups: @Composable () -> Unit = {}) {
		setContent {
			CompositionLocalProvider(LocalKeyHost provides host) {
				Column {
					DropdownMenu(menu, { menu = false }) {
						DropdownMenuItem({ Text("Item") }, {})
					}
					if (dialog) {
						AlertDialog(
							{ dialog = false },
							{ TextButton({}, Modifier.testTag("ok")) { Text("OK") } },
							{ TextButton({}, Modifier.testTag("cancel")) { Text("Cancel") } }
						)
					}
					popups()
				}
			}
		}
		waitForIdle()
	}

	private fun ComposeUiTest.handle(key: Key) = runOnIdle {
		AppKeyInput.handle(KeyEvent(key, KeyEventType.KeyDown)).also {
			AppKeyInput.handle(KeyEvent(key, KeyEventType.KeyUp))
		}
	}

	private fun ComposeUiTest.unhandled(key: Key) = runOnIdle {
		AppKeyInput.unhandled(KeyEvent(key, KeyEventType.KeyDown))
	}

	/** D1 */
	@Test
	fun escapeClosesTheTopPopupFirst() = runComposeUiTest {
		content()
		dialog = true
		waitForIdle()
		menu = true
		waitForIdle()
		assertTrue(handle(Key.Escape))
		waitForIdle()
		assertFalse(menu)
		assertTrue(dialog)
		assertTrue(handle(Key.Escape))
		waitForIdle()
		assertFalse(dialog)
		assertEquals(emptyList(), actions)
		handle(Key.Escape)
		assertEquals(listOf(KeyAction.Back), actions)
	}

	/** D3 */
	@Test
	fun popupTakesArrowsAndOkOfHiddenControls() = runComposeUiTest {
		content()
		listOf<(Boolean) -> Unit>({ dialog = it }, { menu = it }).forEach { open ->
			open(true)
			waitForIdle()
			listOf(Key.DirectionLeft, Key.DirectionDown, Key.Enter).forEach { assertFalse(handle(it)) }
			assertTrue(handle(Key.MediaPlayPause))
			assertEquals(listOf(KeyAction.PlayPause), actions)
			assertEquals(0, shown)
			assertTrue(host.popups.isNotEmpty())
			open(false)
			waitForIdle()
			actions.clear()
		}
		assertTrue(handle(Key.DirectionLeft))
		assertTrue(handle(Key.DirectionDown))
		assertTrue(handle(Key.Enter))
		assertEquals(listOf(KeyAction.Rewind), actions)
		assertEquals(2, shown)
	}

	/** D4 */
	@Test
	fun unhandledArrowsMoveInTheDialog() = runComposeUiTest {
		content()
		host.showControls = null
		dialog = true
		waitForIdle()
		onNodeWithTag("cancel").requestFocus().assertIsFocused()
		assertTrue(unhandled(Key.DirectionRight))
		onNodeWithTag("ok").assertIsFocused()
		assertEquals(emptyList(), moves)
		dialog = false
		waitForIdle()
		assertTrue(unhandled(Key.DirectionRight))
		assertEquals(listOf(FocusDirection.Right), moves)
	}

	/** D4 */
	@Test
	fun playUrlFieldIsFocusedOnOpenAndTakesAllKeys() = runComposeUiTest {
		content { PlayUrlDialog({}, {}) }
		onNode(hasSetTextAction()).assertIsFocused()
		listOf(Key.MediaPlayPause, Key.Escape, Key.M).forEach { assertFalse(handle(it)) }
		assertEquals(emptyList(), actions)
	}

	/** A menu opened by a right click leaves the focus in the text field. */
	@Test
	fun fieldBehindPopupDoesNotTakeItsKeys() = runComposeUiTest {
		content { OutlinedTextField("text", {}, Modifier.excludeKeyBindingsOnFocus()) }
		onNode(hasSetTextAction()).requestFocus().assertIsFocused()
		assertFalse(handle(Key.MediaPlayPause))
		menu = true
		waitForIdle()
		assertEquals(1, host.editors.size)
		assertTrue(handle(Key.MediaPlayPause))
		assertFalse(handle(Key.DirectionLeft))
		assertEquals(listOf(KeyAction.PlayPause), actions)
		assertEquals(0, shown)
		assertTrue(handle(Key.Escape))
		waitForIdle()
		assertFalse(menu)
		assertEquals(listOf(KeyAction.PlayPause), actions)
		assertFalse(handle(Key.MediaPlayPause))
	}

	/** D12: only the Compose part, not the focus of the native view. */
	@Test
	fun pageDialogsTakeKeys() = runComposeUiTest {
		val page = PageSession()
		val results = mutableListOf<Boolean>()
		content { WebDialogHost(page) }
		listOf(WebDialog.Kind.ALERT, WebDialog.Kind.CONFIRM).forEach { kind ->
			page.show(WebDialog(kind, "Message") { ok, _ -> results += ok })
			waitForIdle()
			assertTrue(handle(Key.Escape))
			waitForIdle()
			onNodeWithText("Message").assertDoesNotExist()
		}
		assertEquals(listOf(false, false), results)
		assertEquals(emptyList(), actions)
		page.show(WebDialog(WebDialog.Kind.PROMPT, "Message") { ok, _ -> results += ok })
		waitForIdle()
		onNode(hasSetTextAction()).assertIsFocused().performKeyInput { pressKey(Key.Enter) }
		assertEquals(listOf(false, false, true), results)
	}

	@Test
	fun closingPopupReturnsFocusToTheOpener() = runComposeUiTest {
		content { TextButton({}, Modifier.testTag("opener")) { Text("Open") } }
		onNodeWithTag("opener").requestFocus()
		menu = true
		waitForIdle()
		onNodeWithText("Item").assertExists()
		handle(Key.Escape)
		waitForIdle()
		onNodeWithText("Item").assertDoesNotExist()
		onNodeWithTag("opener").assertIsFocused()
	}

	/** It would open the on-screen keyboard. */
	@Test
	fun fieldIsNotFocusedOnOpenOnAndroid() = runComposeUiTest {
		installPlatform(
			object : Platform by getPlatform() {
				override val videoOverlaySupported = true
			}
		)
		content { PlayUrlDialog({}, {}) }
		onNode(hasSetTextAction()).assertIsNotFocused()
	}
}
