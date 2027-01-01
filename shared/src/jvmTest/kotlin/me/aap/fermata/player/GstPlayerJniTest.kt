package me.aap.fermata.player

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import me.aap.fermata.player.Player.State.Status
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue

/** [GstPlayer] against the desktop libFermata (`:desktopApp:jniBuild`), with the [PlayerContractTest]; skipped without it. */
class GstPlayerJniTest : PlayerContractTest() {
	private val missing = "file:///nonexistent/fermata-jni-test-${System.nanoTime()}.mp3"
	private val gst get() = player as GstPlayer

	override fun create(): Player {
		// libFermata links libjawt, which only the JDK's boot library path holds.
		val _ = runCatching { System.loadLibrary("jawt") }
		try {
			GstPlayer.preload()
		} catch (e: LinkageError) {
			assumeNoException(e)
		}
		// Loaded, it must work: a failure here is a broken JNI binding.
		return GstPlayer().also { assertNull(it.state.value.errorInfo, "native player: ${it.state.value.error}") }
	}

	override fun sync() = gst.sync()

	override fun openFailing() = player.open(MediaItem(missing))

	override fun playToEnd() {
		val wav = File.createTempFile("fermata-contract", ".wav").apply { deleteOnExit() }
		wav.writeBytes(silentWav(300))
		player.open(MediaItem(wav.toURI().toString()))
		val s = await(15_000) { it.status == Status.Ended || it.status == Status.Error }
		assumeTrue("cannot play here: ${s.error}", s.status == Status.Ended)
	}

	override fun setTitle(title: String, subtitle: String) {
		@Suppress("UNCHECKED_CAST")
		val flow =
			GstPlayer::class.java
				.getDeclaredField("_state")
				.apply { isAccessible = true }
				.get(player) as MutableStateFlow<Player.State>
		flow.value = flow.value.copy(title = title, subtitle = subtitle)
	}

	/** Mono 16-bit PCM silence of [ms]. */
	private fun silentWav(ms: Int): ByteArray {
		val rate = 8_000
		val data = rate * ms / 1000 * 2
		return ByteBuffer
			.allocate(44 + data)
			.order(ByteOrder.LITTLE_ENDIAN)
			.put("RIFF".toByteArray())
			.putInt(36 + data)
			.put("WAVEfmt ".toByteArray())
			.putInt(16)
			.putShort(1)
			.putShort(1)
			.putInt(rate)
			.putInt(rate * 2)
			.putShort(2)
			.putShort(16)
			.put("data".toByteArray())
			.putInt(data)
			.array()
	}

	@Test
	fun snapshotRoundTrip() {
		player.open(MediaItem(missing))
		sync()
		assertEquals(missing, state.uri)
		assertTrue(state.epoch >= 1, "epoch ${state.epoch}")
		assertTrue(state.positionAtNanos != 0L)
		assertTrue(state.status == Status.Buffering || state.status == Status.Error, "status ${state.status}")
	}

	@Test
	fun epochIncrementsOnOpenAndStop() {
		player.open(MediaItem(missing))
		sync()
		val opened = state.epoch
		player.stop()
		sync()
		val stopped = state.epoch
		assertTrue(stopped > opened, "$stopped > $opened")
		player.open(MediaItem(missing))
		sync()
		assertTrue(state.epoch > stopped, "${state.epoch} > $stopped")
	}

	@Test
	fun syncAppliesEveryCommand() {
		val start = state.epoch
		repeat(3) { player.stop() }
		sync()
		assertEquals(start + 3, state.epoch)
		assertEquals(Status.Idle, state.status)
	}

	@Test
	fun sourceFailureStopsAndKeepsEpochs() {
		var fail = false
		player.release()
		player = GstPlayer { if (fail) throw IOException("boom") else null }
		player.open(MediaItem(missing))
		sync()
		val opened = state.epoch
		fail = true
		player.open(MediaItem(missing))
		sync()
		// The stop issued instead was applied, and the source error survives its snapshot.
		assertTrue(state.epoch > opened, "${state.epoch} > $opened")
		assertEquals(Status.Error, state.status)
		assertEquals(PlayerError.Domain.Source, state.errorInfo?.domain)
		fail = false
		player.stop()
		sync()
		assertEquals(Status.Idle, state.status)
		assertNull(state.errorInfo)
		val stopped = state.epoch
		player.open(MediaItem(missing))
		val s = await { it.epoch > stopped && it.status == Status.Error }
		assertEquals(missing, s.uri)
		assertTrue("boom" !in s.error.orEmpty(), "native error expected: ${s.error}")
	}

	@Test
	fun trackIdsRoundTrip() {
		val ext = TrackId.external("file:///nonexistent/a.srt")
		// Selected before it is added: kept by the player until then.
		player.open(MediaItem(missing, selection = TrackSelection(subPrimary = ext)))
		assertEquals(ext, player.addSubTrack("file:///nonexistent/a.srt", "de", name = "Deutsch"))
		val s = await { it.subTracks.isNotEmpty() && it.status == Status.Error }
		assertEquals(listOf(SubTrack(ext, "de", true, "Deutsch")), s.subTracks)
		assertEquals(ext, s.subTrack)
		assertNull(s.subTrack2)
		player.select(TrackSelection())
		assertNull(await { it.subTrack == null }.subTrack)
	}

	@Test
	fun cuesRoundTrip() {
		player.open(MediaItem(missing))
		sync()
		val before = state.cuesVersion
		val tr = TrackId.translated(TrackId.external("file:///a.srt"), "de")
		val cues = (0 until 500).map { SubCue(0, it * 1_000L, it * 1_000L + 900, "c$it <&> ✓ 😀") }
		player.addCues(tr, cues)
		player.addCues(tr, cues.take(10)) // duplicates are dropped
		val after = await { it.cuesVersion > before }
		assertTrue(after.cuesVersion > before, "${after.cuesVersion} > $before")
		val all = player.cues(tr, 0)
		assertEquals(cues, all.cues)
		assertEquals(500, all.nextIndex)
		val more = SubCue(0, 1L, 2L, "late")
		player.addCues(tr, listOf(more))
		await { it.cuesVersion > after.cuesVersion }
		assertEquals(listOf(more), player.cues(tr, all.nextIndex, all.generation).cues)
		assertTrue(player.cues(TrackId.Generated, 0).cues.isEmpty())
		player.stop()
		sync()
		assertTrue(player.cues(tr, 0).cues.isEmpty())
	}
}

class PlayerStatePositionTest {
	private val playing = Player.State(
		status = Status.Playing,
		positionMs = 1_000,
		positionAtNanos = 5_000_000_000,
		durationMs = 10_000
	)

	@Test
	fun extrapolatesWhilePlaying() {
		assertEquals(1_500L, playing.currentPositionMs(5_500_000_000))
		assertEquals(1_750L, playing.copy(speed = 1.5f).currentPositionMs(5_500_000_000))
		assertEquals(10_000L, playing.currentPositionMs(500_000_000_000)) // clamped to the duration
		assertEquals(1_000L, playing.currentPositionMs(4_000_000_000)) // never before the sample
	}

	@Test
	fun holdsOtherwise() {
		assertEquals(1_000L, playing.copy(status = Status.Paused).currentPositionMs(9_000_000_000))
		assertEquals(1_000L, playing.copy(seekTargetMs = 3_000).currentPositionMs(9_000_000_000))
		assertEquals(1_000L, playing.copy(positionAtNanos = 0).currentPositionMs(9_000_000_000))
		assertEquals(4_000L, playing.copy(durationMs = 0).currentPositionMs(8_000_000_000))
	}
}
