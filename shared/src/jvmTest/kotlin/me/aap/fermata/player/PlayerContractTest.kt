package me.aap.fermata.player

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.test.FakePlayer

/**
 * The invariants every [Player] keeps: stop resets the media as a new epoch; error is set iff the status is Error and
 * only the next open or stop clears it; a seek target settles in any state; Ended once per epoch; open after release
 * fails; the core never writes the title. Run by a subclass per implementation.
 */
abstract class PlayerContractTest {
	protected lateinit var player: Player

	protected abstract fun create(): Player

	/** Opens media that fails. */
	protected abstract fun openFailing()

	/** Opens media that plays to its end shortly; skips the test where it cannot play. */
	protected abstract fun playToEnd()

	/** Sets the title and subtitle, as a custom player does. */
	protected abstract fun setTitle(title: String, subtitle: String)

	/** Runs the commands issued so far. */
	protected open fun sync() = Unit

	@BeforeTest
	fun setUp() {
		player = create()
	}

	@AfterTest
	fun tearDown() {
		if (::player.isInitialized) player.release()
	}

	protected val state get() = player.state.value

	/** The state once [condition] holds (or the timeout passed); every sampled state has an error iff it is Error. */
	protected fun await(timeoutMs: Long = 10_000, condition: (Player.State) -> Boolean): Player.State {
		val deadline = System.currentTimeMillis() + timeoutMs
		while (true) {
			sync()
			val s = state
			assertEquals(s.status == Status.Error, s.error != null, "error iff Error: $s")
			assertEquals(s.error, s.errorInfo?.message)
			if (condition(s) || System.currentTimeMillis() > deadline) return s
			Thread.sleep(20)
		}
	}

	@Test
	fun stopResetsMediaAsNewEpoch() {
		openFailing()
		val failed = await { it.status == Status.Error }
		player.stop()
		val s = await { it.status == Status.Idle && it.epoch > failed.epoch }
		assertEquals(Status.Idle, s.status)
		assertTrue(s.epoch > failed.epoch, "${s.epoch} > ${failed.epoch}")
		assertEquals(0L, s.durationMs)
		assertTrue(s.videoTracks.isEmpty() && s.audioTracks.isEmpty() && s.subTracks.isEmpty(), "$s")
		assertNull(s.subTrack)
	}

	@Test
	fun errorUntilNextOpenOrStop() {
		openFailing()
		val failed = await { it.status == Status.Error }
		assertEquals(Status.Error, failed.status)
		// Commands that cannot succeed keep it.
		player.play()
		player.seekTo(1_000)
		assertEquals(Status.Error, await { it.seekTargetMs == null }.status)
		player.stop()
		val s = await { it.status != Status.Error }
		assertNull(s.error)
		assertNull(s.errorInfo)
	}

	@Test
	fun seekTargetSettlesInAnyState() {
		player.seekTo(1_000)
		assertNull(await { it.seekTargetMs == null }.seekTargetMs)
		openFailing()
		await { it.status == Status.Error }
		player.seekTo(2_000)
		assertNull(await { it.seekTargetMs == null }.seekTargetMs)
	}

	@Test
	fun endedOncePerEpoch() {
		val states = CopyOnWriteArrayList<Player.State>()
		val scope = CoroutineScope(Dispatchers.Unconfined)
		scope.launch { player.state.collect { states += it } }
		try {
			playToEnd()
			val ended = await { it.status == Status.Ended }
			assertEquals(Status.Ended, ended.status)
			val ends = states.zipWithNext().count { (a, b) -> a.status != Status.Ended && b.status == Status.Ended }
			assertEquals(1, ends, states.joinToString("\n"))
			// Played again: a new epoch.
			player.play()
			assertTrue(await { it.epoch > ended.epoch }.epoch > ended.epoch)
		} finally {
			scope.cancel()
		}
	}

	@Test
	fun openAfterReleasePublishesError() {
		player.release()
		player.open(MediaItem("file:///contract.mp4"))
		val s = await { it.status == Status.Error }
		assertEquals(Status.Error, s.status)
		assertEquals(PlayerError.Domain.Released, s.errorInfo?.domain)
	}

	@Test
	fun coreNeverWritesTitle() {
		setTitle("Title", "Subtitle")
		openFailing()
		await { it.status == Status.Error }
		player.stop()
		val s = await { it.status == Status.Idle }
		assertEquals("Title" to "Subtitle", s.title to s.subtitle)
	}
}

class FakePlayerContractTest : PlayerContractTest() {
	private val fake get() = player as FakePlayer

	override fun create(): Player = FakePlayer()

	override fun openFailing() {
		player.open(MediaItem("file:///missing.mp4"))
		fake.fail(PlayerError(PlayerError.Domain.Source, message = "missing"))
	}

	override fun playToEnd() {
		player.open(MediaItem("file:///short.wav"))
		player.play()
		// The end of stream once: repeated, it is not reported again.
		fake.end()
		fake.end()
	}

	override fun setTitle(title: String, subtitle: String) {
		fake.state.value = fake.state.value.copy(title = title, subtitle = subtitle)
	}
}
