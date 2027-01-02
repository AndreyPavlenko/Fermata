package me.aap.fermata.ui.controls

import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.unit.dp
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import me.aap.fermata.addon.DockState
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.installPlatform
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.AudioTrack
import me.aap.fermata.player.CastDevice
import me.aap.fermata.player.Caster
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.player.SubCue
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.subtitles.languageDisplayName
import me.aap.fermata.player.subtitles.translateLangs
import me.aap.fermata.test.FakePlayer
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.test.testPlaybackService
import me.aap.fermata.ui.player.PlaybackError

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class PlayerControlsUiTest {
	private object Root : MediaProvider {
		override val name = "root"
		override val scheme = "t"

		override suspend fun children() = emptyList<Media>()

		override suspend fun get(id: String): Media? = null

		override suspend fun meta(m: Media) = null
	}

	private object Track : Playable {
		override val name = "track.mp3"
		override val parent: Browsable = Root

		override suspend fun url() = ""
	}

	private val player = FakePlayer()
	private val calls = mutableListOf<String>()
	private lateinit var service: PlaybackService

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
		service = testPlaybackService(player)
	}

	@AfterTest
	fun tearDown() {
		service.release()
		Dispatchers.resetMain()
	}

	private fun ComposeUiTest.show(content: @Composable (PlayerControls) -> Unit) {
		setContent {
			val state = player.state.collectAsState()
			val controls =
				remember {
					PlayerControls(
						service,
						state,
						MutableStateFlow(MediaKind.Audio),
						mutableStateOf(true),
						mutableStateOf(false),
						{ calls += "next" },
						{ calls += "prev" },
						{ calls += "stop" },
						{},
						{},
						FocusRequester()
					)
				}
			content(controls)
		}
	}

	private fun status(s: Status) {
		player.state.value = player.state.value.copy(status = s)
	}

	@Test
	fun castButtonAsksForMissingLocalNetwork() = runComposeUiTest {
		var asked = 0
		installPlatform(
			object : Platform by getPlatform() {
				override val localNetworkMissing get() = asked == 0

				override suspend fun requestLocalNetwork(retry: Boolean) {
					asked++
				}
			}
		)
		val found = MutableStateFlow(emptyList<CastDevice>())
		val caster =
			object : Caster {
				override val devices = found
				override val target = MutableStateFlow<CastDevice?>(null)

				override fun discover(enabled: Boolean) = Unit

				override fun cast(device: CastDevice?) = Unit

				override fun createPlayer(device: CastDevice) = player
			}
		show { CompositionLocalProvider(LocalCaster provides caster) { CastButton(false) } }
		onNodeWithContentDescription("Cast").performClick()
		waitForIdle()
		assertEquals(1, asked)
		onNodeWithContentDescription("Cast").assertDoesNotExist()
		found.value = listOf(CastDevice("id", "TV", "host", 1, true))
		onNodeWithContentDescription("Cast").performClick()
		onNodeWithText("TV").assertExists()
		assertEquals(1, asked)
	}

	@Test
	fun playButtonReflectsStatusAndToggles() = runComposeUiTest {
		show { PlayButton(it) }
		onNodeWithContentDescription("Play").performClick()
		assertEquals(listOf("play"), player.events)
		onNodeWithContentDescription("Pause").performClick()
		assertEquals(listOf("play", "pause"), player.events)
		status(Status.Buffering)
		onNodeWithContentDescription("Pause").assertExists()
		status(Status.Error)
		onNodeWithContentDescription("Retry").assertExists()
	}

	@Test
	fun transportStopAndSkipButtons() = runComposeUiTest {
		show { Transport(it, rememberSeek(it, Track), 40, Color.Black, false, true, Arrangement.Center) }
		onNodeWithContentDescription("Stop").performClick()
		onNodeWithContentDescription("Next").performClick()
		onNodeWithContentDescription("Previous").performClick() // no previous: ignored
		assertEquals(listOf("stop", "next"), calls)
	}

	@Test
	fun seekBarSeeksOnceOnRelease() = runComposeUiTest {
		player.state.value = player.state.value.copy(durationMs = 100_000, status = Status.Paused)
		show { SeekBlock(rememberSeek(it, Track), Modifier.width(400.dp)) }
		onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
			.performSemanticsAction(SemanticsActions.SetProgress) { check(it(50_000f)) }
		waitForIdle()
		assertEquals(listOf(50_000L), player.seeks)
	}

	@Test
	fun playbackErrorRetryAndClose() = runComposeUiTest {
		setContent { PlaybackError("boom", { calls += "retry" }, { calls += "close" }, Modifier) }
		onNodeWithText("Playback failed").assertExists()
		onNodeWithText("boom").assertExists()
		onNodeWithText("Retry").assertIsEnabled().performClick()
		onNodeWithText("Close").performClick()
		assertEquals(listOf("retry", "close"), calls)
	}

	@Test
	fun translateOpensSourceSubmenu() = runComposeUiTest {
		player.state.value = player.state.value.copy(subTracks = listOf(SubTrack(E0, "en", true), SubTrack(E1, "pgs")))
		show { SubtitleButton(it) }
		onNodeWithContentDescription("Subtitles").performClick()
		onNodeWithText("Translate").performClick()
		onNodeWithText("Select stream to translate").assertExists()
		onNodeWithText("Generated").assertExists()
		onNodeWithText("en").assertExists()
		onNodeWithText("pgs").assertDoesNotExist()
		onNodeWithText("Off").assertDoesNotExist()
	}

	@Test
	fun translateAsksTargetLanguage() = runComposeUiTest {
		val langs = translateLangs
		translateLangs = listOf("de", "fr")
		try {
			player.state.value = player.state.value.copy(subTracks = listOf(SubTrack(E0, "en", true)))
			show { SubtitleButton(it) }
			onNodeWithContentDescription("Subtitles").performClick()
			onNodeWithText("Translate").performClick()
			onNodeWithText("en").performClick()
			onNodeWithText("Select target language").assertExists()
			onNodeWithText("Select stream to translate").assertDoesNotExist()
		} finally {
			translateLangs = langs
		}
	}

	@Test
	fun translateAsksSourceLanguageForUntaggedTrack() = runComposeUiTest {
		val langs = translateLangs
		translateLangs = listOf("de")
		try {
			player.state.value =
				player.state.value.copy(
					subTracks = listOf(SubTrack(E0, "", true)),
					audioTracks = listOf(AudioTrack(0, "es", "", ""))
				)
			show { SubtitleButton(it) }
			onNodeWithContentDescription("Subtitles").performClick()
			onNodeWithText("Translate").performClick()
			onNodeWithText("#1").performClick()
			waitUntilExactlyOneExists(hasText("Select source language"))
			onNodeWithText(languageDisplayName("en")).assertExists()
		} finally {
			translateLangs = langs
		}
	}

	@Test
	fun generateTogglesOffKeepingPairedTrack() = runComposeUiTest {
		player.state.value =
			player.state.value.copy(subTracks = listOf(SubTrack(E0, "en", true)), subTrack = E0, subTrack2 = TrackId.Generated)
		show { SubtitleButton(it) }
		onNodeWithContentDescription("Subtitles").performClick()
		onNodeWithText("Generate").performClick()
		assertEquals(E0 to null, player.state.value.let { it.subTrack to it.subTrack2 })
	}

	@Test
	fun subtitleFollowRestartsAfterCueRefill() = runComposeUiTest {
		service.play(Track)
		player.state.value = player.state.value.copy(subTrack = E0)
		val cue = { i: Int -> SubCue(0, i * 1000L, i * 1000L + 1000, "a$i") }
		player.addCues(E0, (0 until 100).map(cue))
		player.state.value = player.state.value.copy(positionMs = 50_500)
		setContent { Box(Modifier.fillMaxSize()) { SubtitlePane(service, Track.id, null) } }
		waitUntilExactlyOneExists(hasText("a50"))
		onNode(hasScrollToIndexAction()).performScrollToIndex(0)
		player.state.value = player.state.value.copy(positionMs = 51_500)
		waitForIdle()
		// A replaced track refills the list: the first cue changes and following restarts at the playhead.
		player.replaceCues(E0, (1..100).map(cue))
		waitUntilExactlyOneExists(hasText("a51"))
	}

	@Test
	fun subtitleFollowSurvivesInterruptedScroll() = runComposeUiTest {
		service.play(Track)
		player.state.value = player.state.value.copy(subTrack = E0, subTrack2 = E1)
		player.addCues(E0, (0 until 100).map { SubCue(0, it * 1000L, it * 1000L + 800, "a$it") })
		player.addCues(E1, (0 until 100).map { SubCue(0, it * 1000L, it * 1000L + 800, "b$it") })
		mainClock.autoAdvance = false
		player.state.value = player.state.value.copy(positionMs = 50_400)
		setContent { Box(Modifier.size(360.dp, 640.dp)) { SubtitlePane(service, Track.id, null) } }
		// Let the initial scroll start, then enter the gap before it finishes and advance through rapid cues.
		mainClock.advanceTimeBy(32)
		player.state.value = player.state.value.copy(positionMs = 50_900)
		mainClock.advanceTimeBy(32)
		player.state.value = player.state.value.copy(positionMs = 51_400)
		mainClock.advanceTimeBy(32)
		player.state.value = player.state.value.copy(positionMs = 52_400)
		mainClock.autoAdvance = true
		waitUntilExactlyOneExists(hasText("a52"))
		waitUntilExactlyOneExists(hasText("b52"))
	}

	@Test
	fun subtitleFollowsAppendedCueInBothSlots() = runComposeUiTest {
		service.play(Track)
		player.state.value = player.state.value.copy(subTrack = E0, subTrack2 = E1)
		setContent { Box(Modifier.size(640.dp, 360.dp)) { SubtitlePane(service, Track.id, null) } }
		for (i in 0 until 25) {
			player.addCues(E0, listOf(SubCue(0, i * 1000L, i * 1000L + 900, "orig-$i")))
			player.addCues(E1, listOf(SubCue(0, i * 1000L, i * 1000L + 900, "tr-$i")))
			player.state.value = player.state.value.copy(positionMs = i * 1000L + 500)
			waitForIdle()
		}
		waitUntilExactlyOneExists(hasText("orig-24"))
		waitUntilExactlyOneExists(hasText("tr-24"))
	}

	@Test
	fun actionRowStopOnlyWhenRoom() = runComposeUiTest {
		var width by mutableStateOf(400.dp)
		show { ActionRow(it, Track, builtInActions, Modifier.width(width)) }
		onNodeWithContentDescription("Stop").performClick()
		assertEquals(listOf("stop"), calls)
		width = 160.dp
		onNodeWithContentDescription("Stop").assertDoesNotExist()
	}

	@Test
	fun volumeMuteRestoresLevel() = runComposeUiTest {
		player.state.value = player.state.value.copy(volume = 0.4f)
		show { VolumeRow(it) }
		onNodeWithText("40%").assertExists()
		onNodeWithContentDescription("Mute").performClick()
		onNodeWithContentDescription("Unmute").performClick()
		assertEquals(listOf("volume:0.0", "volume:0.4"), player.events)
	}

	@Test
	fun miniDockOpensAndStopsWhenRoom() = runComposeUiTest {
		var width by mutableStateOf(400.dp)
		show {
			val dock = remember { DockState(DockState.Side.Bottom, false, AnchoredDraggableState(false)) { calls += "open" } }
			Box(Modifier.width(width)) { MiniControlPanel.Content(it, Track, dock, Modifier) }
		}
		onNodeWithContentDescription("Expand player").performClick()
		onNodeWithContentDescription("Stop").performClick()
		assertEquals(listOf("open", "stop"), calls)
		width = 300.dp
		onNodeWithContentDescription("Stop").assertDoesNotExist()
		onNodeWithContentDescription("Play").assertExists()
	}

	@Test
	fun audioBarStopsWhenRoom() = runComposeUiTest {
		val panel = AudioControlPanel(mutableStateOf(emptyList()))
		var width by mutableStateOf(613.dp)
		show { Box(Modifier.width(width)) { panel.Content(it, Track, null, Modifier) } }
		onAllNodesWithContentDescription("Stop")[0].assertIsDisplayed().performClick()
		assertEquals(listOf("stop"), calls)
		width = 360.dp
		onAllNodesWithContentDescription("Stop")[0].assertIsNotDisplayed()
	}

	private companion object {
		val E0 = TrackId.embedded(0)
		val E1 = TrackId.embedded(1)
	}
}
