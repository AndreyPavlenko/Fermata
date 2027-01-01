package me.aap.fermata.ui.settings

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.dragAndDrop
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.flowOf
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.ProxyEnabled
import me.aap.fermata.core.util.ProxyHost
import me.aap.fermata.core.util.ProxyPort
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.player.CastMaxHeight
import me.aap.fermata.player.CastPass4k
import me.aap.fermata.player.CastPassHevc
import me.aap.fermata.player.CastSubtitleScale
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalTestApi::class)
class NetworkSettingsUiTest {
	private val prevBackend = Log.backend
	private val hasError = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)

	@BeforeTest
	fun setUp() {
		installTestPlatform()
	}

	@AfterTest
	fun tearDown() {
		MediaPrefs.set(null, ProxyEnabled, false)
		MediaPrefs.set(null, ProxyHost, "")
		MediaPrefs.set(null, ProxyPort, 0)
		MediaPrefs.set(null, CastPassHevc, false)
		MediaPrefs.set(null, CastPass4k, false)
		MediaPrefs.set(null, CastMaxHeight, 1080)
		MediaPrefs.set(null, CastSubtitleScale, 100)
		Log.backend = prevBackend
	}

	private fun ComposeUiTest.host() = onAllNodes(hasSetTextAction())[0]

	private fun ComposeUiTest.port() = onAllNodes(hasSetTextAction())[1]

	// assertTextEquals also compares the label ("Text") that stays on the field, so check the editable value only
	private fun ComposeUiTest.portText(text: String) =
		port().assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(text)))

	@Test
	fun proxySwitchEnablesProxy() = runComposeUiTest {
		setContent { ProxyScreen {} }
		onNode(isToggleable()).performClick()
		assertTrue(MediaPrefs[null, ProxyEnabled])
	}

	@Test
	fun proxyFieldsShowErrorWhenEnabledAndInvalid() = runComposeUiTest {
		MediaPrefs.set(null, ProxyEnabled, true)
		setContent { ProxyScreen {} }
		host().assert(hasError)
		port().assert(hasError)
		host().performTextInput("example.com")
		port().performTextInput("8080")
		host().assert(hasError.not())
		port().assert(hasError.not())
	}

	@Test
	fun proxyPersistsOnlyValidHostAndPort() = runComposeUiTest {
		setContent { ProxyScreen {} }
		host().performTextInput("example.com")
		assertEquals("", MediaPrefs[null, ProxyHost])
		port().performTextInput("8080")
		assertEquals("example.com", MediaPrefs[null, ProxyHost])
		assertEquals(8080, MediaPrefs[null, ProxyPort])
		// Invalid port keeps the input in the field, the last valid pair stays persisted
		port().performTextClearance()
		portText("")
		assertEquals(8080, MediaPrefs[null, ProxyPort])
		assertEquals("example.com", MediaPrefs[null, ProxyHost])
	}

	@Test
	fun proxyClearingBothFieldsClearsStoredPair() = runComposeUiTest {
		MediaPrefs.set(null, ProxyHost, "example.com")
		MediaPrefs.set(null, ProxyPort, 8080)
		setContent { ProxyScreen {} }
		host().performTextClearance()
		assertEquals("example.com", MediaPrefs[null, ProxyHost])
		port().performTextClearance()
		assertEquals("", MediaPrefs[null, ProxyHost])
		assertEquals(0, MediaPrefs[null, ProxyPort])
	}

	@Test
	fun proxyRejectsNonDigitAndLongPort() = runComposeUiTest {
		setContent { ProxyScreen {} }
		port().performTextInput("12a")
		portText("")
		port().performTextInput("12345")
		portText("12345")
		port().performTextInput("6")
		portText("12345")
	}

	@Test
	fun chromecastSwitchesWritePrefs() = runComposeUiTest {
		setContent { ChromecastScreen {} }
		onAllNodes(isToggleable())[0].performClick()
		onAllNodes(isToggleable())[1].performClick()
		assertTrue(MediaPrefs[null, CastPassHevc])
		assertTrue(MediaPrefs[null, CastPass4k])
	}

	@Test
	fun chromecastDropdownsShowDefaultsAndWritePrefs() = runComposeUiTest {
		setContent { ChromecastScreen {} }
		onNodeWithText("1080p").assertExists()
		onNodeWithText("100%").assertExists()
		onNodeWithText("1080p").performClick()
		onNodeWithText("1440p").performClick()
		assertEquals(1440, MediaPrefs[null, CastMaxHeight])
		onNodeWithText("100%").performClick()
		onNodeWithText("150%").performClick()
		assertEquals(150, MediaPrefs[null, CastSubtitleScale])
	}

	@Test
	fun logRendersEmptyBackend() = runComposeUiTest {
		setContent { LogScreen {} }
		onNodeWithText("Log").assertExists()
		onNodeWithText("Search").assertExists()
	}

	@Test
	fun logFilterShowsOnlyMatchingLines() = runComposeUiTest {
		Log.backend =
			object : Log.Backend {
				override fun write(level: Log.Level, msg: String) {}

				override fun tail() = flowOf(listOf("[I][app] started", "[E][net] failed", "[W][net] slow"))
			}
		setContent { LogScreen {} }
		onNodeWithText("[I][app] started").assertExists()
		onAllNodes(hasSetTextAction()).onFirst().performTextInput("NET")
		onNodeWithText("[E][net] failed").assertExists()
		onNodeWithText("[W][net] slow").assertExists()
		onNodeWithText("[I][app] started").assertDoesNotExist()
	}

	@Test
	@Suppress("DEPRECATION")
	fun logLinesCanBeSelectedAndCopied() = runComposeUiTest {
		Log.backend =
			object : Log.Backend {
				override fun write(level: Log.Level, msg: String) {}

				override fun tail() = flowOf(listOf("[I][app] started", "[E][net] failed"))
			}
		lateinit var clipboard: ClipboardManager
		setContent {
			clipboard = LocalClipboardManager.current
			LogScreen {}
		}
		val first = onNodeWithText("[I][app] started")
		first.performMouseInput { dragAndDrop(Offset(0f, centerY), Offset(right, centerY)) }
		first.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
		waitForIdle()
		assertEquals("[I][app] started", clipboard.getText()?.text)
	}
}
