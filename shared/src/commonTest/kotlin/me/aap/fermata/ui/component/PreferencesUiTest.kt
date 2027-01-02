package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.setting
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Shuffle
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalTestApi::class)
class PreferencesUiTest {
	private val sw = setting("ui.test.prefs.switch", false)
	private val media = setting("ui.test.prefs.media", false, Level.Media)
	private val provider = TestProvider()
	private val album = TestNode("Album", provider)
	private val track = TestNode("Track", album)

	@BeforeTest
	fun setUp() = installTestPlatform()

	@AfterTest
	fun tearDown() {
		MediaPrefs.reset(null, sw)
		MediaPrefs.reset(album, sw)
		MediaPrefs.reset(track, sw)
		MediaPrefs.reset(album, Shuffle)
	}

	@Test
	fun switchTogglesAndReportsValue() = runComposeUiTest {
		val changes = mutableListOf<Boolean>()
		setContent {
			var checked by remember { mutableStateOf(false) }
			SwitchPreferenceRow(Icons.Filled.PlayArrow, "Autoplay", checked) {
				checked = it
				changes.add(it)
			}
		}
		onNode(isToggleable()).assertIsOff().performClick().assertIsOn()
		assertEquals(listOf(true), changes)
	}

	@Test
	fun linkShowsSummaryAndClicksOnlyWhenEnabled() = runComposeUiTest {
		var clicks = 0
		setContent {
			Column {
				LinkPreferenceRow(Icons.Filled.Settings, "Open", "Details") { clicks++ }
				LinkPreferenceRow(Icons.Filled.Settings, "Locked", enabled = false) { clicks++ }
			}
		}
		onNodeWithText("Details").assertExists()
		onNodeWithText("Open").performClick()
		onNodeWithText("Locked").performClick()
		assertEquals(1, clicks)
	}

	@Test
	fun groupShowsTitleAndLinkValue() = runComposeUiTest {
		var clicks = 0
		setContent {
			Column {
				PreferenceGroup("Appearance") {
					LinkPreferenceRow(Icons.Filled.Settings, "Theme", value = "Midnight") { clicks++ }
					SwitchPreferenceRow(Icons.Filled.PlayArrow, "Autoplay", false) {}
				}
			}
		}
		onNodeWithText("Appearance").assertExists()
		onNodeWithText("Autoplay").assertExists()
		onNodeWithText("Midnight").performClick()
		assertEquals(1, clicks)
	}

	@Test
	fun dropdownPickUpdatesValue() = runComposeUiTest {
		val picked = mutableListOf<String>()
		setContent {
			var value by remember { mutableStateOf("Low") }
			DropdownPreferenceRow(Icons.Filled.Settings, "Quality", value, listOf("Low", "High"), { it }) {
				value = it
				picked.add(it)
			}
		}
		onNodeWithText("Low").performClick()
		onAllNodesWithText("High").onFirst().performClick()
		waitForIdle()
		assertEquals(listOf("High"), picked)
		onNodeWithText("High").assertExists()
	}

	@Test
	fun multiChoiceShowsEmptyLabelAndWritesDialogSelection() = runComposeUiTest {
		val saved = mutableListOf<List<String>>()
		setContent {
			var selected by remember { mutableStateOf(emptyList<String>()) }
			MultiChoicePreferenceRow(Icons.Filled.Settings, "Formats", selected, listOf("A", "B", "C"), { it }, "None") {
				selected = it
				saved.add(it)
			}
		}
		onNodeWithText("None").performClick()
		onNodeWithText("B").performClick()
		onNodeWithText("C").performClick()
		onNodeWithText("OK").performClick()
		waitForIdle()
		assertEquals(listOf(listOf("B", "C")), saved)
		onNodeWithText("B, C").assertExists()
	}

	@Test
	fun sliderShowsAndReportsValueOnFinish() = runComposeUiTest {
		val changed = mutableListOf<Int>()
		setContent { SliderPreferenceRow(Icons.Filled.Settings, "Volume", 5, 0..10, { "$it %" }) { changed.add(it) } }
		onNodeWithText("5 %").assertExists()
		onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
			.performTouchInput { click(Offset(width * 0.8f, height / 2f)) }
		waitForIdle()
		val v = changed.single()
		assertTrue(v > 5)
		onNodeWithText("$v %").assertExists()
	}

	@Test
	fun liveSliderFollowsTheDragAndOutsideChanges() = runComposeUiTest {
		var value by mutableStateOf(5)
		setContent {
			SliderPreferenceRow(Icons.Filled.Settings, "Corner", value, 0..28, { "$it dp" }, live = true) { value = it }
		}
		val slider = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
		slider.performTouchInput { down(Offset(width * 0.2f, height / 2f)) }
		(3..8).forEach { i ->
			slider.performTouchInput { moveTo(Offset(width * i / 10f, height / 2f)) }
			waitForIdle()
		}
		slider.performTouchInput { up() }
		waitForIdle()
		assertTrue(value in 20..25, "$value")
		value = 3
		onNodeWithText("3 dp").assertExists()
	}

	@Test
	fun sliderButtonsStepWithinTheRange() = runComposeUiTest {
		var value by mutableStateOf(99)
		setContent {
			SliderPreferenceRow(Icons.Filled.Settings, "X", value, 0..100, { "$it %" }, buttons = true) { value = it }
		}
		onNodeWithContentDescription("X +1").performClick()
		onNodeWithText("100 %").assertExists()
		onNodeWithContentDescription("X +1").assertIsNotEnabled()
		onNodeWithContentDescription("X −1").performClick()
		onNodeWithText("99 %").assertExists()
	}

	@Test
	fun unscopedSettingHasNoSourceText() = runComposeUiTest {
		setContent { SettingSwitch(sw, null, Icons.Filled.PlayArrow, "Autoplay") }
		onNode(isToggleable()).performClick()
		assertEquals(true, MediaPrefs[null, sw])
		onNodeWithText("Inherited from", substring = true).assertDoesNotExist()
	}

	@Test
	fun scopedInheritedValueShowsSource() = runComposeUiTest {
		MediaPrefs.set(album, sw, true)
		setContent { SettingSwitch(sw, track, Icons.Filled.PlayArrow, "Autoplay") }
		onNodeWithText("Inherited from Album").assertExists()
		onNode(isToggleable()).assertIsOn()
	}

	@Test
	fun unsetMediaLevelShowsDefault() = runComposeUiTest {
		setContent { SettingSwitch(media, track, Icons.Filled.PlayArrow, "Auto") }
		onNodeWithText("Default").assertExists()
		onNodeWithText("Inherited from", substring = true).assertDoesNotExist()
	}

	@Test
	fun shuffleIsInTopBarOrMenu() = runComposeUiTest {
		var width by mutableStateOf(500.dp)
		setContent { Box(Modifier.width(width)) { FermataTopBar("Album", shuffle = album) } }
		onNodeWithContentDescription("Shuffle").assertIsOff().performClick().assertIsOn()
		assertEquals(true, MediaPrefs[track, Shuffle])
		width = 360.dp
		waitForIdle()
		onNodeWithContentDescription("Shuffle").assertDoesNotExist()
		onNodeWithContentDescription("Menu").performClick()
		onNodeWithText("Shuffle").assertIsOn().performClick().assertIsOff()
		assertEquals(false, MediaPrefs[track, Shuffle])
	}

	@Test
	fun scopedOwnValueCanBeReset() = runComposeUiTest {
		setContent { SettingSwitch(sw, track, Icons.Filled.PlayArrow, "Autoplay") }
		onNode(isToggleable()).performClick()
		onNodeWithText("Set here").assertExists()
		assertEquals(true, MediaPrefs.own(track, sw))
		onNodeWithContentDescription("Reset").performClick()
		onNodeWithText("Inherited from Global").assertExists()
		onNode(isToggleable()).assertIsOff()
	}
}

private class TestProvider : MediaProvider {
	override val name = "Provider"
	override val scheme = "test"

	override suspend fun children(): List<Media> = emptyList()

	override suspend fun get(id: String): Media? = null

	override suspend fun meta(m: Media): MediaMeta? = null
}

private class TestNode(override val name: String, override val parent: Browsable?) : Browsable {
	override suspend fun children(): List<Media> = emptyList()
}
