package me.aap.fermata.api

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.ExternalMedia
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Launcher
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.NavStore
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.PlayerRoute
import me.aap.fermata.nav.routeSerializers
import me.aap.fermata.playback.PlaybackFailure
import me.aap.fermata.test.FakePlayer
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.test.testPlaybackService

@OptIn(ExperimentalCoroutinesApi::class)
class AppControlTest {
	private val dispatcher = StandardTestDispatcher()
	private val player = FakePlayer()
	private val playback by lazy { testPlaybackService(player) }

	@BeforeTest
	fun setUp() {
		Dispatchers.setMain(dispatcher)
		installTestPlatform()
	}

	@AfterTest
	fun tearDown() {
		playback.release()
		Dispatchers.resetMain()
	}

	@Test
	fun quickSeeksAddUp() = runTest(dispatcher) {
		player.state.value = player.state.value.copy(positionMs = 10_000L, seekTargetMs = 20_000L)
		control().run {
			advanceUntilIdle()
			seekBy(10_000L)
		}
		assertEquals(listOf(30_000L), player.seeks)
	}

	@Test
	fun httpLinksPlayOnlyMediaUnlessClaimed() = runTest(dispatcher) {
		val control = control { it.startsWith("https://web.host/") }

		assertFalse(control.openLink("https://example.com/watch?v=1.mp4"))
		assertNull(playback.current.value)

		assertTrue(control.openLink("https://web.host/video.m3u8"))
		assertNull(playback.current.value)

		assertTrue(control.openLink("https://example.com/live/index.M3U8?token=1"))
		assertNotNull(playback.current.value)
	}

	@Test
	fun unclaimedHttpLinksOpenInBrowser() = runTest(dispatcher) {
		val opened = ArrayList<String>()
		val control = control(browser = opened::add) { it.startsWith("https://web.host/") }

		assertTrue(control.openLink("https://web.host/watch"))
		assertTrue(control.openLink("https://example.com/video.mp4"))
		assertTrue(control.openLink("rtsp://example.com/live"))
		assertTrue(opened.isEmpty())

		assertTrue(control.openLink("https://example.com/watch"))
		assertEquals(listOf("https://example.com/watch"), opened)
	}

	@Test
	fun failedOpeningClosesPlayer() = runTest(dispatcher) {
		val launcher = Launcher("ext", "External", IconRef.Image { ByteArray(0) }, MediaRoute("ext://"))
		val control = control(launchers = listOf(launcher))
		val failures = mutableListOf<PlaybackFailure>()
		backgroundScope.launch { playback.failures.collect { failures += it } }
		runCurrent()
		listOf(0L, 1_000L).forEach { wait ->
			val media = object : Playable by ExternalMedia("bad.mp4") {
				override suspend fun url(): String {
					delay(wait)
					error("blocked")
				}
			}
			playback.play(media)
			runCurrent()
			if (wait > 0) {
				assertEquals(PlayerRoute(media.id), control.navigator.currentStack?.lastOrNull())
				advanceUntilIdle()
				runCurrent()
			}
			assertSame(media, failures.single().media)
			assertTrue(failures.single().opening)
			assertNull(playback.current.value)
			assertTrue(control.navigator.stacks.values.flatten().none { it is PlayerRoute })
			failures.clear()
		}
	}

	@Test
	fun reopeningPlayingVideoFromHomeAndListReturnsToPlayerWithoutRestart() = runTest(dispatcher) {
		val provider =
			object : MediaProvider {
				override val name = "TV"
				override val scheme = "testtv"
				lateinit var ch: Playable

				override suspend fun children() = listOf(ch)

				override suspend fun get(id: String) = ch.takeIf { it.id == id }

				override suspend fun meta(m: Media) = null
			}
		val ch =
			object : Playable {
				override val name = "Arena"
				override val parent: Browsable = provider
				override val live = true

				override suspend fun url() = "https://example.com/live.m3u8"
			}
		provider.ch = ch
		val reg = MediaLib.register(provider)
		try {
			val launcher = Launcher("tv", "TV", IconRef.Image { ByteArray(0) }, MediaRoute("testtv://"))
			val control = control(launchers = listOf(launcher))
			advanceUntilIdle()

			assertTrue(control.open(ch.id))
			advanceUntilIdle()
			assertEquals("tv", control.navigator.current)
			assertEquals(PlayerRoute(ch.id), control.navigator.currentStack?.lastOrNull())
			assertEquals(1, player.opened.size)

			// Switch to home without stopping, then click the currently playing item on home.
			control.home()
			assertNull(control.navigator.current)
			assertTrue(control.open(ch.id))
			advanceUntilIdle()
			assertEquals("tv", control.navigator.current)
			assertEquals(PlayerRoute(ch.id), control.navigator.currentStack?.lastOrNull())
			assertEquals(1, player.opened.size)

			// On the channel list without PlayerRoute, clicking the currently playing channel reopens the video.
			assertTrue(control.show(ch))
			assertFalse(control.navigator.currentStack?.lastOrNull() is PlayerRoute)
			playback.play(ch)
			advanceUntilIdle()
			assertEquals("tv", control.navigator.current)
			assertEquals(PlayerRoute(ch.id), control.navigator.currentStack?.lastOrNull())

			// Back closes the player even if the playback was stopped behind it.
			playback.stop()
			assertTrue(control.pop())
			assertFalse(control.navigator.currentStack?.lastOrNull() is PlayerRoute)
			assertEquals(1, player.opened.size)

			// Stop closes the player left open in another launcher, without going there.
			advanceUntilIdle()
			playback.play(ch)
			advanceUntilIdle()
			assertEquals(PlayerRoute(ch.id), control.navigator.currentStack?.lastOrNull())
			control.home()
			control.stop()
			assertNull(control.navigator.current)
			assertEquals(listOf(launcher.root), control.navigator.stacks["tv"])
		} finally {
			reg.close()
		}
	}

	private fun control(
		launchers: List<Launcher> = emptyList(),
		browser: ((String) -> Boolean)? = null,
		claims: (String) -> Boolean = { false }
	) = AppControl(
		playback,
		Navigator(
			object : NavStore {
				override fun load() = null

				override fun save(value: String) = Unit
			},
			routeSerializers {},
			launchers
		),
		if (launchers.isEmpty()) emptyFlow() else flowOf(launchers),
		{ false },
		{ false },
		{ addon -> browser?.takeIf { addon == "browser" }?.let { b -> { url -> b(url) } } },
		{ listOf(Pair<String, suspend (String) -> Boolean>("web") { claims(it) }) }
	) {}
}
