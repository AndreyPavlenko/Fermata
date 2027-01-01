package me.aap.fermata.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.media.Segment
import me.aap.fermata.media.Span
import me.aap.fermata.nav.BackHandlers
import me.aap.fermata.nav.LocalBackHandlers
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.VideoScale
import me.aap.fermata.player.VideoScalePref
import me.aap.fermata.test.FakePlayer
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.test.testPlaybackService
import me.aap.fermata.ui.controls.VideoControlPanel

/** The test platform is desktop: the video surface is heavyweight, nothing may overlap it. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class MediaPlayerUiTest {
	private object Root : MediaProvider {
		override val name = "root"
		override val scheme = "t"

		override suspend fun children() = emptyList<Media>()

		override suspend fun get(id: String): Media? = null

		override suspend fun meta(m: Media) = null
	}

	private object Movie : Playable {
		override val name = "movie.mkv"
		override val parent: Browsable = Root

		override suspend fun url() = ""
	}

	/** Hourly programs. */
	private object Channel : Archived {
		override val name = "channel"
		override val parent: Browsable = Root
		override val live = true

		override suspend fun url() = "http://live"

		override suspend fun archiveWindow() = 24 * HOUR

		override suspend fun program(time: Long) = (time - time % HOUR).let { Span(it, it + HOUR, "Program") }

		override suspend fun archive(start: Long) = Segment("http://archive", start, start + HOUR)
	}

	private val main = UnconfinedTestDispatcher()
	private val player = FakePlayer()
	private val calls = mutableListOf<String>()
	private val handlers = BackHandlers()
	private var width by mutableStateOf(1280.dp)
	private lateinit var service: PlaybackService
	private lateinit var vm: VideoViewModel

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(main)
		service = testPlaybackService(player)
		vm = VideoViewModel(PlayerFactory { player }, service)
	}

	@AfterTest
	fun tearDown() {
		service.release()
		Dispatchers.resetMain()
	}

	private fun ComposeUiTest.show(media: Playable = Movie) = setContent {
		val state = player.state.collectAsState()
		val controls =
			remember {
				PlayerControls(
					service,
					state,
					MutableStateFlow(MediaKind.Video),
					mutableStateOf(false),
					mutableStateOf(false),
					{},
					{},
					{ calls += "stop" },
					service::setSpeed,
					{},
					FocusRequester()
				)
			}
		CompositionLocalProvider(LocalBackHandlers provides handlers) {
			Box(Modifier.size(width, 720.dp)) {
				MediaPlayer(media, vm, controls, listOf(VideoControlPanel(vm)), { _, m, _, _, _ -> Box(m.testTag(SURFACE)) })
			}
		}
	}

	private fun ComposeUiTest.bounds(text: String) = onNodeWithText(text).getBoundsInRoot()

	@Test
	fun desktopChromeAndOptionsNeverOverlapVideo() = runComposeUiTest {
		show()
		vm.showAudioMenu()
		waitForIdle()
		val video = onNodeWithTag(SURFACE).getBoundsInRoot()
		// Wide: the options are a right pane beside the video, the deck below it.
		assertTrue(bounds("Audio Options").left >= video.right)
		assertTrue(onNodeWithContentDescription("Play").getBoundsInRoot().top >= video.bottom)
		// Narrow: the options are a sheet between the video and the deck.
		width = 600.dp
		waitForIdle()
		val narrow = onNodeWithTag(SURFACE).getBoundsInRoot()
		assertTrue(narrow.height >= 240.dp)
		assertTrue(bounds("Audio Options").top >= narrow.bottom)
		assertTrue(onNodeWithContentDescription("Play").getBoundsInRoot().top >= narrow.bottom)
	}

	@Test
	fun stopAndVolumeOnlyWhenRoom() = runComposeUiTest {
		show()
		onNodeWithContentDescription("Mute").assertExists()
		onNodeWithContentDescription("Stop").performClick()
		assertEquals(listOf("stop"), calls)
		width = 360.dp
		onNodeWithContentDescription("Stop").assertDoesNotExist()
		onNodeWithContentDescription("Mute").assertDoesNotExist()
		onNodeWithContentDescription("Play").assertExists()
	}

	@Test
	fun audioDrawerTogglesStepsAndResets() = runComposeUiTest {
		show()
		onNodeWithContentDescription("Audio Options").performClick()
		assertEquals(VideoMenu.Audio, vm.ui.value.menu)
		onNodeWithText("+0.05").performClick()
		onNodeWithText("+50").performClick()
		onNodeWithText("Reset").performClick()
		assertEquals(
			listOf("speed:1.05", "delay:50", "speed:1.0", "delay:0"),
			player.events.filter { it.startsWith("speed") || it.startsWith("delay") }
		)
		onNodeWithContentDescription("Close").performClick()
		assertEquals(null, vm.ui.value.menu)
		onNodeWithText("Audio Options").assertDoesNotExist()
	}

	@Test
	fun videoDrawerShowsAndSelectsVideoScale() = runComposeUiTest {
		try {
			show()
			onNodeWithContentDescription("Video Options").performClick()
			assertEquals(VideoMenu.Video, vm.ui.value.menu)
			listOf("Video Scale", "Best Fit", "Fill", "Stretch", "Original", "4:3", "16:9").forEach {
				onNodeWithText(it).assertExists()
			}
			onNodeWithText("Fill").performClick()
			onNodeWithText("16:9").performClick()
			assertEquals(VideoScale.Ratio16x9, vm.videoScale.value)
			assertEquals(listOf(VideoScale.Fill, VideoScale.Ratio16x9), player.videoScales.takeLast(2))
			onNodeWithContentDescription("Close").performClick()
			assertEquals(null, vm.ui.value.menu)
		} finally {
			MediaPrefs.reset(Movie, VideoScalePref)
		}
	}

	@Test
	fun backClosesMenuThenFullscreenThenLeaves() = runComposeUiTest {
		show()
		vm.toggleFullscreen()
		vm.showAudioMenu()
		waitForIdle()
		assertTrue(runOnIdle(handlers::handle))
		assertEquals(null, vm.ui.value.menu)
		assertTrue(vm.ui.value.fullscreen)
		assertTrue(runOnIdle(handlers::handle))
		assertFalse(vm.ui.value.fullscreen)
		assertFalse(runOnIdle(handlers::handle))
	}

	@Test
	fun playbackErrorRendersBelowVideoAndCloses() = runComposeUiTest {
		show()
		player.state.value = player.state.value.copy(status = Player.State.Status.Error, error = "Stream offline")
		waitForIdle()
		val video = onNodeWithTag(SURFACE).getBoundsInRoot()
		assertTrue(bounds("Stream offline").top >= video.bottom)
		onNodeWithText("Retry").assertExists()
		onNodeWithText("Close").performClick()
		assertEquals(listOf("stop"), calls)
	}

	@Test
	fun touchedControlsStayVisible() = runComposeUiTest {
		show()
		repeat(3) {
			waitForIdle()
			runOnIdle { main.scheduler.advanceTimeBy(3_000) }
			onNodeWithContentDescription("Stop").performClick()
		}
		assertEquals(3, calls.size)
		runOnIdle { main.scheduler.advanceTimeBy(5_001) }
		onNodeWithContentDescription("Stop").assertDoesNotExist()
	}

	@Test
	fun draggedControlsStayVisible() = runComposeUiTest {
		show()
		val stop = onNodeWithContentDescription("Stop")
		stop.performTouchInput { down(center) }
		repeat(3) {
			runOnIdle { main.scheduler.advanceTimeBy(3_000) }
			stop.performTouchInput { moveBy(Offset(1f, 0f)) }
		}
		stop.assertExists().performTouchInput { up() }
	}

	@Test
	fun liveBadgeOnlyAtLiveEdge() = runComposeUiTest {
		show(Channel)
		service.play(Channel)
		waitUntil { service.timeline.value?.live == true }
		onNodeWithText("LIVE", true).assertExists()
		service.play(Channel, at = Clock.System.now().toEpochMilliseconds() - 3 * HOUR)
		waitUntil { service.timeline.value?.live == false }
		onNodeWithText("LIVE", true).assertDoesNotExist()
	}

	private companion object {
		const val SURFACE = "surface"
		const val HOUR = 3_600_000L
	}
}
