package me.aap.fermata.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.service_metadata
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import me.aap.fermata.core.platform.AppLocale
import me.aap.fermata.core.platform.AppUpdater
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.applyAppLanguage
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.installPlatform
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.service.ServiceProvider
import me.aap.fermata.core.service.ServiceType
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.nav.AddonsRoute
import me.aap.fermata.nav.AudioRoute
import me.aap.fermata.nav.ChromecastRoute
import me.aap.fermata.nav.KeyBindingsRoute
import me.aap.fermata.nav.LicensesRoute
import me.aap.fermata.nav.LogRoute
import me.aap.fermata.nav.ProxyRoute
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.ServicesRoute
import me.aap.fermata.nav.SubtitlesRoute
import me.aap.fermata.nav.ThemeRoute
import me.aap.fermata.nav.UpdatesRoute
import me.aap.fermata.player.AudioSelector
import me.aap.fermata.player.SubtitleScale
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.ui.KeyAction
import me.aap.fermata.ui.KeyBinding
import me.aap.fermata.ui.KeyBindings
import me.aap.fermata.ui.KeyGesture
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.theme.ThemeSpec

@OptIn(ExperimentalTestApi::class)
class SettingsUiTest {
	private val closeables = mutableListOf<AutoCloseable>()

	@BeforeTest
	fun setUp() = installTestPlatform()

	@AfterTest
	fun tearDown() {
		closeables.forEach { it.close() }
		closeables.clear()
		listOf("service.test_pick", "key_MediaStop_Click").forEach { appPrefs.set<String>(it, null) { v -> v } }
		MediaPrefs.reset(null, AudioSelector)
		MediaPrefs.reset(null, SubtitleScale)
		applyAppLanguage("")
	}

	private fun <T : Any> ServiceType<T>.provide(id: String, name: String): AutoCloseable =
		Services.register(this, ServiceProvider<T>(id, name) { error("unused") }).also { closeables += it }

	private fun testType(id: String) = ServiceType<Any>(id, Res.string.service_metadata)

	private fun ComposeUiTest.settings(onOpen: (Route) -> Unit = {}) =
		setContent { SettingsScreen(onOpen, onNavigateBack = {}) }

	private fun ComposeUiTest.services(onEvent: (String) -> Unit = {}) = setContent {
		ServicesScreen(onShowStt = { onEvent("stt") }, onShowTts = { onEvent("tts") }, onNavigateBack = {})
	}

	@Test
	fun settingsLinksOpenTheirScreens() = runComposeUiTest {
		val opened = mutableListOf<Route>()
		settings { opened += it }
		listOf(
			"Theme" to ThemeRoute,
			"Audio" to AudioRoute,
			"Subtitles" to SubtitlesRoute,
			"Chromecast" to ChromecastRoute,
			"Network" to ProxyRoute,
			"Key bindings" to KeyBindingsRoute,
			"Addons" to AddonsRoute,
			"Log" to LogRoute,
			"Licenses" to LicensesRoute
		).forEach { (text, route) ->
			onNodeWithText(text).performScrollTo().performClick()
			waitForIdle()
			assertEquals(route, opened.last())
		}
		assertEquals(9, opened.size)
	}

	@Test
	fun updatesLinkShownWithUpdaterOutsideOfCar() = runComposeUiTest {
		val opened = mutableListOf<Route>()
		var car by mutableStateOf(false)
		var hasUpdater by mutableStateOf(false)
		val fakeUpdater =
			object : AppUpdater {
				@Composable
				override fun SettingsRow(onOpen: () -> Unit) = LinkPreferenceRow(Icons.Filled.Refresh, "Updates", onClick = onOpen)

				@Composable
				override fun Screen(onNavigateBack: () -> Unit) = Unit

				@Composable
				override fun Overlay(onOpen: () -> Unit) = Unit
			}
		installPlatform(
			object : Platform by getPlatform() {
				override val updater get() = fakeUpdater.takeIf { hasUpdater }
			}
		)
		val keyboard =
			object : SoftwareKeyboardController {
				override fun show() = Unit

				override fun hide() = Unit
			}
		setContent {
			CompositionLocalProvider(LocalCarKeyboard provides keyboard.takeIf { car }) {
				SettingsScreen({ opened += it }, onNavigateBack = {})
			}
		}
		onNodeWithText("Updates").assertDoesNotExist()

		hasUpdater = true
		waitForIdle()
		onNodeWithText("Updates").performScrollTo().performClick()
		waitForIdle()
		assertEquals(listOf<Route>(UpdatesRoute), opened)

		car = true
		waitForIdle()
		onNodeWithText("Updates").assertDoesNotExist()
	}

	@Test
	fun groupsShowLiveValuesAndSwatchSelectsTheme() = runComposeUiTest {
		var theme by mutableStateOf(ThemeSpec.Presets[0])
		setContent {
			SettingsScreen(
				onOpen = {},
				onNavigateBack = {},
				theme = theme,
				onSelectTheme = { id -> theme = ThemeSpec.Presets.first { it.id == id } }
			)
		}
		// Before scrolling down: a click on an off-screen swatch is lost.
		onNodeWithText("Midnight").assertExists()
		onNodeWithContentDescription("Forest").performClick()
		waitForIdle()
		assertEquals("Forest", theme.id)
		onNodeWithText("Forest").assertExists()
		listOf("Appearance & Theme", "Playback & Media", "Addons & Voice Services", "About").forEach {
			onNodeWithText(it).performScrollTo().assertExists()
		}
		onNodeWithText("Direct connection").performScrollTo().assertExists()
	}

	@Test
	fun servicesLinkShownWithChoiceOrProvider() = runComposeUiTest {
		val opened = mutableListOf<Route>()
		settings { opened += it }
		onNodeWithText("Services").assertDoesNotExist()

		val type = testType("test_gate")
		type.provide("a", "Alpha")
		waitForIdle()
		onNodeWithText("Services").assertDoesNotExist()
		type.provide("b", "Beta")
		waitForIdle()
		onNodeWithText("Services").performScrollTo().performClick()
		waitForIdle()
		assertEquals(listOf<Route>(ServicesRoute), opened)

		closeables.forEach { it.close() }
		closeables.clear()
		waitForIdle()
		onNodeWithText("Services").assertDoesNotExist()
		SpeechToText.provide("stt", "Stt")
		waitForIdle()
		onNodeWithText("Services").assertExists()
	}

	@Test
	fun keyBindingsExpandAndPickAction() = runComposeUiTest {
		val bindings = KeyBindings(appPrefs)
		setContent { KeyBindingsScreen(bindings, onNavigateBack = {}) }
		onNodeWithText("Click").assertDoesNotExist()

		onNodeWithText("Media stop").performClick()
		onNodeWithText("Click").assertExists()
		onNodeWithText("Double click").assertExists()
		onNodeWithText("Long click").assertExists()

		onNodeWithText("Stop").performClick()
		onNodeWithText("Play").performClick()
		waitForIdle()
		assertEquals(KeyAction.Play, bindings.get(KeyBinding.MediaStop, KeyGesture.Click))
		onNodeWithText("Play").assertExists()
	}

	@Test
	fun servicesChoiceFollowsProviderCount() = runComposeUiTest {
		val type = testType("test_a2")
		val alpha = type.provide("a", "Alpha")
		services()
		onNodeWithText("Media metadata").assertDoesNotExist()

		val beta = type.provide("b", "Beta")
		waitForIdle()
		onNodeWithText("Media metadata").assertExists()
		onNodeWithText("Default").assertExists()

		beta.close()
		waitForIdle()
		onNodeWithText("Media metadata").assertDoesNotExist()
		alpha.close()
	}

	@Test
	fun servicesPickStoresPreferredProvider() = runComposeUiTest {
		val type = testType("test_pick")
		type.provide("a", "Alpha")
		type.provide("b", "Beta")
		services()

		onNodeWithText("Default").performClick()
		onNodeWithText("Beta").performClick()
		waitForIdle()
		assertEquals("b", appPrefs.get(type.preferred.key) { it })
		onNodeWithText("Beta").assertExists()
	}

	@Test
	fun servicesLinksShownWithSpeechOrTtsProviders() = runComposeUiTest {
		val events = mutableListOf<String>()
		services { events += it }
		onNodeWithText("Speech recognition").assertDoesNotExist()
		onNodeWithText("Text to speech").assertDoesNotExist()

		SpeechToText.provide("stt", "Stt")
		TextToSpeech.provide("tts", "Tts")
		waitForIdle()
		onNodeWithText("Speech recognition").performClick()
		onNodeWithText("Text to speech").performClick()
		waitForIdle()
		assertEquals(listOf("stt", "tts"), events)
	}

	@Test
	fun audioSelectorWritesPref() = runComposeUiTest {
		setContent { AudioScreen {} }
		val selector = "deu?\neng?"
		onNodeWithText("Audio track selector").performTextInput(selector)
		waitForIdle()
		assertEquals(selector, MediaPrefs[null, AudioSelector])
	}

	@Test
	fun languageDropdownListsSupportedLanguagesAndUpdatesStrings() = runComposeUiTest {
		var language by mutableStateOf("en")
		setContent {
			AppLocale(language) {
				SettingsScreen(
					onOpen = {},
					onNavigateBack = {},
					language = language,
					onSelectLanguage = {
						applyAppLanguage(it)
						language = it
					}
				)
			}
		}
		onNodeWithText("Settings").assertExists()
		onNodeWithText("Language").performScrollTo().performClick()
		waitForIdle()
		onNodeWithText("Suomi").assertDoesNotExist()
		onNodeWithText("Deutsch").performClick()
		waitForIdle()
		assertEquals("de", language)
		onNodeWithText("Einstellungen").assertExists()
		onNodeWithText("Sprache").assertExists()
		onNodeWithText("Deutsch").assertExists()
	}

	@Test
	fun subtitlesSizeDropdownShowsDefaultAndWritesPref() = runComposeUiTest {
		setContent { SubtitlesScreen(null, {}, {}, {}) }
		onNodeWithText("100%").assertExists()
		onNodeWithText("100%").performScrollTo().performClick()
		onNodeWithText("150%").performClick()
		assertEquals(150, MediaPrefs[null, SubtitleScale])
	}
}
