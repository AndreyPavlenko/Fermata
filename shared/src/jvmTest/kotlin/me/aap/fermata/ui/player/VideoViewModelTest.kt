package me.aap.fermata.ui.player

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.aap.fermata.core.platform.fullscreenState
import me.aap.fermata.playback.PREVIEW_MAX_BITRATE
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.VideoScale
import me.aap.fermata.test.FakePlayer
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalCoroutinesApi::class)
class VideoViewModelTest {
	private val dispatcher = StandardTestDispatcher()
	private val store = ViewModelStore()
	private val services = mutableListOf<PlaybackService>()

	@BeforeTest
	fun setUp() {
		Dispatchers.setMain(dispatcher)
		installTestPlatform()
	}

	@AfterTest
	fun tearDown() {
		store.clear() // cancels viewModelScope and releases pip players
		services.forEach(PlaybackService::release)
		Dispatchers.resetMain()
	}

	@Test
	fun openSkipsSubtitleGenerationWhenDisabled() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)

		vm.playbackService.open("file:///video.mp4")
		advanceUntilIdle()

		assertEquals(listOf("open"), player.events)
	}

	@Test
	fun seekForwardsLatestTargetWithoutWaitingForPositionPoll() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)

		vm.playbackService.open("video.mp4")
		vm.seekTo(1_000)
		vm.seekTo(2_000)

		assertEquals(listOf("open", "seek:1000", "seek:2000"), player.events)
	}

	@Test
	fun openingCurrentMediaDoesNotRestartAndSavedPositionStartsIt() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)

		vm.playbackService.open("video.mp4", 12_000)
		player.state.value = player.state.value.copy(status = Player.State.Status.Playing, durationMs = 60_000)
		dispatcher.scheduler.runCurrent()
		vm.playbackService.open("video.mp4", 0)
		vm.playbackService.open("other.mp4")

		// Prerolled at the position: no seek after the start.
		assertEquals(listOf("open", "open"), player.events)
		assertEquals(listOf(12_000L, 0L), player.items.map { it.startMs })
	}

	@Test
	fun videoMenuSelectsTrackAndCloses() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)

		vm.showVideoMenu()
		assertEquals(VideoMenu.Video, vm.ui.value.menu)
		vm.setVideoTrack(2)
		vm.closeMenu()

		assertEquals(listOf("select"), player.events)
		assertEquals(2, player.state.value.videoTrack)
		assertEquals(null, vm.ui.value.menu)
	}

	@Test
	fun videoSurfaceTogglesControlsAndAutoHides() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)
		vm.playbackService.open("video.mp4")
		player.state.value = player.state.value.copy(status = Player.State.Status.Playing)
		dispatcher.scheduler.runCurrent()
		assertFalse(vm.ui.value.controlsVisible)

		vm.onVideoClick()
		assertTrue(vm.ui.value.controlsVisible)
		vm.onVideoClick()
		assertFalse(vm.ui.value.controlsVisible)
		vm.onVideoClick()
		dispatcher.scheduler.advanceTimeBy(5_000)
		dispatcher.scheduler.runCurrent()
		assertFalse(vm.ui.value.controlsVisible)
	}

	@Test
	fun zeroSpeedPausesAndPositiveSpeedResumes() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)

		vm.setSpeed(0f)
		vm.setSpeed(1.5f)

		assertEquals(listOf("speed:0.0", "pause", "speed:1.5", "play"), player.events)
	}

	@Test
	fun subtitleTogglePairsOnlyText() = runTest(dispatcher) {
		val player = FakePlayer()
		val (en, de, pgs) = (0..2).map(TrackId::embedded)
		val gen = TrackId.Generated
		player.state.value =
			Player.State(
				subTrack = gen,
				subTracks = listOf(SubTrack(en, "en", isText = true), SubTrack(de, "de", isText = true), SubTrack(pgs, "pgs"))
			)
		val vm = createViewModel(player)
		val selection = { player.state.value.subTrack to player.state.value.subTrack2 }

		vm.toggleSubTrack(en)
		assertEquals(gen to en, selection()) // text pairs with generated
		vm.toggleSubTrack(de)
		assertEquals(gen to de, selection()) // replaces the secondary
		vm.toggleSubTrack(gen)
		vm.toggleSubTrack(en)
		assertEquals(de to en, selection())
		vm.toggleSubTrack(pgs)
		assertEquals(pgs to null, selection()) // bitmap never pairs
		vm.toggleSubTrack(en)
		assertEquals(en to null, selection())
		vm.toggleSubTrack(de)
		vm.toggleSubTrack(en)
		assertEquals(de to null, selection()) // removing primary promotes secondary
		vm.setSubTracks(gen)
		assertEquals(gen to null, selection())
	}

	@Test
	fun decoderErrorReachesUiAndRetryReopens() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)

		vm.playbackService.open("video.mp4")
		player.state.value =
			player.state.value.copy(
				status = Player.State.Status.Error,
				error = "Input sample size is too small"
			)
		dispatcher.scheduler.runCurrent()
		assertEquals(Player.State.Status.Error, vm.playbackService.state.value.status)
		assertEquals("Input sample size is too small", vm.playbackService.state.value.error)

		vm.retry()
		dispatcher.scheduler.runCurrent()
		// Reopened, never stopped first.
		assertEquals(listOf("open", "open"), player.events)
		assertEquals(Player.State.Status.Buffering, vm.playbackService.state.value.status)
		assertEquals("file://video.mp4", vm.playbackService.state.value.uri)
		assertEquals(null, vm.playbackService.state.value.error)
	}

	@Test
	fun retryWithoutMediaDoesNothing() = runTest(dispatcher) {
		val player = FakePlayer()
		createViewModel(player).retry()
		assertEquals(emptyList(), player.events)
	}

	@Test
	fun activatePipSwapsRolesWithoutReopening() = runTest(dispatcher) {
		val created = mutableListOf<FakePlayer>()
		val factory = PlayerFactory { FakePlayer().also(created::add) }
		val vm = newVm(factory)
		val main = vm.player.value as FakePlayer
		vm.playbackService.open("main.mp4", headers = mapOf("A" to "1"))
		vm.addPip("pip.mp4", mapOf("B" to "2"))
		val pip = vm.ui.value.pipPlayers.single() as FakePlayer
		// A preview: muted, capped.
		assertEquals(-1, pip.items.single().selection.audioTrack)
		assertEquals(PREVIEW_MAX_BITRATE, pip.maxBitrate)

		vm.activatePip(pip)

		assertSame(pip, vm.player.value)
		assertSame(pip, vm.playbackService.player)
		assertEquals(mapOf("B" to "2"), vm.playbackService.activeHeaders)
		assertEquals(listOf(main), vm.ui.value.pipPlayers)
		// Both keep playing: neither released nor reopened.
		assertFalse(pip.released || main.released)
		assertEquals(1, pip.items.size)
		assertEquals(1, main.items.size)
		assertEquals(0, pip.maxBitrate)
		assertEquals(0, pip.state.value.audioTrack)
		assertEquals(PREVIEW_MAX_BITRATE, main.maxBitrate)
		assertEquals(-1, main.state.value.audioTrack)

		// And back: the demoted main keeps its media and headers.
		vm.activatePip(main)
		assertSame(main, vm.playbackService.player)
		assertEquals(mapOf("A" to "1"), vm.playbackService.activeHeaders)
		assertTrue(vm.playbackService.current.value?.name.orEmpty().endsWith("main.mp4"))
		assertEquals(listOf(main, pip), created)
		vm.removePip(pip)
		assertTrue(pip.released)
		assertEquals(emptyList(), vm.ui.value.pipPlayers)
	}

	@Test
	fun menuKeepsControlsUntilClosedAndTogglesOff() = runTest(dispatcher) {
		val vm = createViewModel(FakePlayer())

		vm.showSubMenu()
		dispatcher.scheduler.advanceTimeBy(6_000)
		dispatcher.scheduler.runCurrent()
		assertEquals(VideoMenu.Subtitle, vm.ui.value.menu)
		assertTrue(vm.ui.value.controlsVisible)

		vm.showSubMenu()
		assertEquals(null, vm.ui.value.menu)
		dispatcher.scheduler.advanceTimeBy(5_001)
		dispatcher.scheduler.runCurrent()
		assertFalse(vm.ui.value.controlsVisible)
	}

	@Test
	fun videoScrollChangesVolumeWithinBounds() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)

		vm.onVideoScroll(-200f)
		vm.onVideoScroll(50f)

		assertEquals(listOf("volume:0.0", "volume:0.5"), player.events)
	}

	@Test
	fun setVideoScaleReachesPlayerAndState() = runTest(dispatcher) {
		val player = FakePlayer()
		val vm = createViewModel(player)

		vm.setVideoScale(VideoScale.Fill)

		assertEquals(listOf(VideoScale.Fill), player.videoScales)
		assertEquals(VideoScale.Fill, vm.videoScale.value)
	}

	@Test
	fun stopAndAudioExitFullscreenWhileNextVideoKeepsIt() = runTest(dispatcher) {
		val vm = createViewModel(FakePlayer())

		vm.playbackService.open("video1.mp4")
		dispatcher.scheduler.runCurrent()
		vm.toggleFullscreen()
		assertTrue(vm.ui.value.fullscreen)
		assertTrue(fullscreenState.value)

		vm.playbackService.open("video2.mp4")
		dispatcher.scheduler.runCurrent()
		assertTrue(vm.ui.value.fullscreen)
		assertTrue(fullscreenState.value)

		vm.playbackService.stop()
		dispatcher.scheduler.runCurrent()
		assertFalse(vm.ui.value.fullscreen)
		assertFalse(fullscreenState.value)

		vm.playbackService.open("video3.mp4")
		dispatcher.scheduler.runCurrent()
		vm.toggleFullscreen()
		assertTrue(fullscreenState.value)

		vm.playbackService.open("song.mp3")
		dispatcher.scheduler.runCurrent()
		assertFalse(vm.ui.value.fullscreen)
		assertFalse(fullscreenState.value)
	}

	private fun createViewModel(player: FakePlayer) = newVm(PlayerFactory { player })

	private fun newVm(factory: PlayerFactory): VideoViewModel {
		val service = PlaybackService(factory).also(services::add)
		return ViewModelProvider
			.create(store, viewModelFactory { initializer { VideoViewModel(factory, service) } })[VideoViewModel::class]
	}
}
