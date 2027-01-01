package me.aap.fermata.cast

import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.PlaybackSource
import me.aap.fermata.player.Player
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.player.PlayerContractTest
import me.aap.fermata.player.PlayerError
import me.aap.fermata.player.SubCue
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.TrackSelection

/** The receiver: LOADs get the queued replies, then a PLAYING status; [receive] delivers its later statuses. */
internal class FakeTransport : CastTransport {
	lateinit var listener: CastTransport.Listener
	val requests = CopyOnWriteArrayList<JsonObject>()
	val sent = CopyOnWriteArrayList<JsonObject>()
	val shared = CopyOnWriteArrayList<File>()
	val replies = ArrayDeque<JsonObject?>()
	override val baseUrl = "http://cast/"
	override val volume: Float? = null

	override fun share(file: File, type: String) = "${baseUrl}shared/${file.name}".also { shared += file }

	override fun unshareAll() = Unit

	override suspend fun request(payload: JsonObject, timeoutMs: Long): JsonObject? {
		requests += payload
		return synchronized(replies) { if (replies.isEmpty()) status("PLAYING", 0.0) else replies.removeFirst() }
	}

	override fun send(payload: JsonObject) {
		sent += payload
	}

	override fun setVolume(level: Float) = Unit

	override fun close() = Unit

	fun reply(json: JsonObject?) = synchronized(replies) { replies.addLast(json) }

	fun receive(json: JsonObject) = listener.onMessage(CastClient.NS_MEDIA, json)

	val loads get() = requests.filter { it["type"]?.jsonPrimitive?.contentOrNull == "LOAD" }

	companion object {
		fun status(
			state: String,
			time: Double? = null,
			idleReason: String? = null,
			extra: JsonObjectBuilder.() -> Unit = {}
		) = buildJsonObject {
			put("type", "MEDIA_STATUS")
			putJsonArray("status") {
				addJsonObject {
					put("mediaSessionId", 1)
					put("playerState", state)
					time?.let { put("currentTime", it) }
					idleReason?.let { put("idleReason", it) }
					extra()
				}
			}
		}
	}
}

/** Probes with [media] (or fails with [error]) and records the sessions; serves [sidecarVtt]. */
internal class FakeProducer : CastProducer {
	override var listener: CastProducer.Listener? = null
	val opened = CopyOnWriteArrayList<MediaItem>()
	val sessions = CopyOnWriteArrayList<CastProducer.Session>()
	val idled = CopyOnWriteArrayList<CastProducer.Media>()
	val receiver = CopyOnWriteArrayList<Pair<Long, Boolean>>()

	@Volatile
	var media = CastProducer.Media(1L, 60_000L, seekable = true)

	@Volatile
	var error: PlayerError? = null
	var sidecarVtt = "WEBVTT\n\n00:00.000 --> 00:01.000\nhi\n"

	override fun open(
		item: MediaItem,
		source: PlaybackSource?,
		formats: CastProducer.Formats
	): Deferred<CastProducer.Media> {
		opened += item
		return CompletableDeferred<CastProducer.Media>().apply {
			error?.let { completeExceptionally(CastException(it)) } ?: complete(media)
		}
	}

	/** The keyframe distance before a session's start. */
	@Volatile
	var leadMs = 0L

	override suspend fun produce(media: CastProducer.Media, session: CastProducer.Session): Long {
		sessions += session
		return session.startMs - leadMs
	}

	override fun idle(media: CastProducer.Media) {
		idled += media
	}

	@Volatile
	var stops = 0

	override fun stop() {
		stops++
	}

	override fun setSubTracks(primary: TrackId?, secondary: TrackId?) = Unit

	override fun updateReceiver(positionMs: Long, paused: Boolean) {
		receiver += positionMs to paused
	}

	override suspend fun sidecar(primary: TrackId, secondary: TrackId?, yellow: Boolean) = sidecarVtt

	override fun addSubTrack(id: TrackId, uri: String, lang: String, headers: Map<String, String>) = Unit

	override fun addCues(trackId: TrackId, cues: List<SubCue>) = Unit

	override fun setTrackFile(trackId: TrackId, uri: String) = Unit

	override fun cues(trackId: TrackId, fromIndex: Int, generation: Long) =
		Player.CueSlice(generation, fromIndex, emptyList())

	override fun generateSubtitles(
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		lookaheadMs: Int
	) = Unit

	override fun translateSubtitles(translator: String, modelsDir: String, lang: String, src: TrackId, srcLang: String) =
		Unit

	override fun release(onReleased: () -> Unit) = onReleased()
}

/** A [RemotePlayer] over fakes, its lane on one thread [sync] drains. */
internal class RemoteFixture(subScale: Int = 100, source: (String) -> PlaybackSource? = { null }) {
	val transport = FakeTransport()
	val producer = FakeProducer()
	val root: File = createTempDirectory("cast").toFile()
	val clock = AtomicLong(1_000_000_000L)
	private val executor = Executors.newSingleThreadExecutor { Thread(it, "Remote lane").apply { isDaemon = true } }
	val player =
		RemotePlayer(
			{ l -> transport.also { it.listener = l } },
			producer,
			root,
			source,
			probe = { CAPS },
			settings = { CastSettings(CastProducer.Formats(1080, hevc = false, uhd = false), subScale) },
			context = executor.asCoroutineDispatcher(),
			nanos = clock::get
		)

	fun sync() {
		executor.submit {}.get()
	}

	fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
		val deadline = System.currentTimeMillis() + timeoutMs
		while (true) {
			sync()
			if (condition()) return
			check(System.currentTimeMillis() < deadline) { "Timed out: ${player.state.value}" }
			Thread.sleep(10)
		}
	}

	companion object {
		val CAPS =
			listOf(
				"ISO MP4/M4A",
				"video/x-h264, stream-format=(string)avc, profile=(string)high, width=(int)1920, height=(int)1080",
				"audio/mpeg, mpegversion=(int)4, stream-format=(string)raw"
			)
	}
}

class RemotePlayerContractTest : PlayerContractTest() {
	private lateinit var fixture: RemoteFixture

	override fun create(): Player = RemoteFixture().also { fixture = it }.player

	override fun sync() = fixture.sync()

	override fun openFailing() {
		fixture.producer.error = PlayerError(PlayerError.Domain.Source, message = "missing")
		player.open(MediaItem("file:///missing.mp4"))
	}

	override fun playToEnd() {
		fixture.producer.error = null
		player.open(MediaItem("http://host/short.mp4"))
		player.play()
		await { it.status == Status.Playing }
		// The end of stream once: repeated, it is not reported again.
		val end = FakeTransport.status("IDLE", idleReason = "FINISHED")
		fixture.transport.receive(end)
		fixture.transport.receive(end)
	}

	override fun setTitle(title: String, subtitle: String) {
		(player as RemotePlayer).mutableState.update { it.copy(title = title, subtitle = subtitle) }
	}
}

class RemotePlayerTest {
	private val fixtures = mutableListOf<RemoteFixture>()

	private fun fixture(subScale: Int = 100, source: (String) -> PlaybackSource? = { null }) =
		RemoteFixture(subScale, source).also(fixtures::add)

	// Release deletes the root.
	@AfterTest
	fun tearDown() = fixtures.forEach { it.player.release() }

	private val JsonObject.media get() = getValue("media").jsonObject

	private fun JsonObject.str(key: String) = get(key)?.jsonPrimitive?.contentOrNull

	@Test
	fun castModeRows() {
		var probed = 0
		val type = { t: String? ->
			{
				probed++
				t
			}
		}

		fun mode(
			headers: Boolean = false,
			shareable: Boolean = true,
			http: Boolean = false,
			failed: Boolean = false,
			selection: TrackSelection = TrackSelection(),
			burnIn: Boolean = false,
			contentType: String? = "video/mp4"
		) = castMode(headers, shareable, http, failed, selection, SUBS, burnIn, type(contentType))

		val hls = CastMode.Hls(burnIn = false)
		assertEquals(hls, mode(headers = true, http = true))
		assertEquals(hls, mode(shareable = false))
		assertEquals(0, probed, "decided before probing")
		assertEquals(hls, mode(contentType = null))
		assertEquals(hls, mode(selection = TrackSelection(audioTrack = 1)))
		assertEquals(hls, mode(selection = TrackSelection(videoTrack = 2)))
		// Bitmaps are burnt in; text renditions only as the fallback.
		assertEquals(CastMode.Hls(burnIn = true), mode(selection = TrackSelection(subPrimary = BITMAP)))
		listOf(TrackId.Generated, TEXT, TrackId.translated(EXT1, "de")).forEach {
			assertEquals(hls, mode(selection = TrackSelection(subPrimary = EXT1, subSecondary = it)), "$it")
		}
		assertEquals(CastMode.Hls(burnIn = true), mode(selection = TrackSelection(subPrimary = TEXT), burnIn = true))
		assertEquals(CastMode.Direct(sidecar = true), mode(selection = TrackSelection(subPrimary = EXT1)))
		assertEquals(
			CastMode.Direct(sidecar = true),
			mode(selection = TrackSelection(subPrimary = EXT1, subSecondary = EXT2))
		)
		assertEquals(CastMode.Direct(sidecar = false), mode())
		assertEquals(CastMode.Direct(sidecar = false), mode(shareable = false, http = true))
		assertEquals(hls, mode(failed = true))
	}

	@Test
	fun directWithSidecarAndFontScale() {
		val f = fixture(subScale = 150)
		val file = File(f.root.parentFile, "media-${System.nanoTime()}.mp4").apply { writeText("x") }
		try {
			val vtt = "file:///subs/en.vtt"
			val ext = TrackId.external(vtt)
			f.player.open(MediaItem(file.toURI().toString(), selection = TrackSelection(subPrimary = ext)))
			assertEquals(ext, f.player.addSubTrack(vtt, "en"))
			f.await { f.transport.loads.isNotEmpty() && f.player.state.value.status == Status.Playing }

			val load = f.transport.loads.single()
			assertEquals("http://cast/shared/${file.name}", load.media.str("contentId"))
			assertEquals("video/mp4", load.media.str("contentType"))
			assertEquals("BUFFERED", load.media.str("streamType"))
			assertEquals(listOf(file), f.transport.shared)
			assertEquals(1, f.producer.idled.size)
			assertTrue(f.producer.sessions.isEmpty())
			val track = load.media.getValue("tracks").jsonArray.single().jsonObject
			assertEquals("http://cast/1/subs.vtt", track.str("trackContentId"))
			assertEquals("text/vtt", track.str("trackContentType"))
			assertEquals(listOf(track.getValue("trackId")), load.getValue("activeTrackIds").jsonArray.toList())
			assertEquals(1.5, load.media.getValue("textTrackStyle").jsonObject.getValue("fontScale").jsonPrimitive.double)
			assertEquals(f.producer.sidecarVtt, File(f.root, "1/subs.vtt").readText())
		} finally {
			file.delete()
		}
	}

	@Test
	fun explicitAudioZeroDoesNotRestartDefaultSession() {
		val f = fixture()
		f.player.open(MediaItem("http://host/a.mp4"))
		f.await { f.player.state.value.status == Status.Playing }
		f.player.select(TrackSelection(audioTrack = 0))
		f.sync()
		Thread.sleep(500) // Restarts are debounced by 300 ms.
		f.sync()
		assertEquals(1, f.transport.loads.size)
	}

	@Test
	fun failedDirectLoadFallsBackToHls() {
		val f = fixture()
		f.transport.reply(null)
		f.transport.reply(FakeTransport.status("PLAYING", 0.0))
		f.player.open(MediaItem("http://host/a.mp4", startMs = 5_000))
		f.await { f.transport.loads.size == 2 && f.player.state.value.status == Status.Playing }

		val (direct, hls) = f.transport.loads
		assertEquals("http://host/a.mp4", direct.media.str("contentId"))
		assertEquals("http://cast/2/master.m3u8", hls.media.str("contentId"))
		assertEquals(RemotePlayer.HLS, hls.media.str("contentType"))
		assertEquals("LIVE", hls.media.str("streamType"))
		assertEquals(5_000L, f.producer.sessions.single().startMs)
	}

	@Test
	fun receiverErrorPlayingDirectlyFallsBackToHls() {
		val f = fixture()
		f.player.open(MediaItem("http://host/a.mp4"))
		f.await { f.player.state.value.status == Status.Playing }
		f.transport.receive(FakeTransport.status("PLAYING", 12.0))
		f.transport.receive(FakeTransport.status("IDLE", idleReason = "ERROR"))
		f.await { f.transport.loads.size == 2 }

		assertEquals(12_000L, f.producer.sessions.single().startMs)
		assertEquals(RemotePlayer.HLS, f.transport.loads.last().media.str("contentType"))
	}

	@Test
	fun hlsPositionIsSessionStartPlusMonotonicReceiverTime() {
		val f = fixture()
		f.transport.reply(FakeTransport.status("PLAYING", 5.0))
		f.player.open(MediaItem("http://host/a.mkv", mapOf("Cookie" to "c"), startMs = 10_000))
		f.await { f.player.state.value.status == Status.Playing }

		assertEquals(10_000L, f.producer.sessions.single().startMs)
		val s = f.player.state.value
		assertEquals(15_000L, s.positionMs)
		assertEquals(f.clock.get(), s.positionAtNanos)
		assertEquals(17_000L, s.currentPositionMs(f.clock.get() + 2_000_000_000L))
		assertEquals(listOf(5_000L to false), f.producer.receiver.toList())

		// Paused, it stays; the receiver's time maps to the session's start.
		f.clock.addAndGet(3_000_000_000L)
		f.transport.receive(FakeTransport.status("PAUSED", 8.0))
		f.await { f.player.state.value.status == Status.Paused }
		assertEquals(18_000L, f.player.state.value.currentPositionMs(f.clock.get() + 9_000_000_000L))
		assertEquals(8_000L to true, f.producer.receiver.last())
	}

	@Test
	fun hlsSessionFromTheKeyframePlaysFromTheRequestedStart() {
		val f = fixture()
		f.producer.leadMs = 4_000
		f.transport.reply(FakeTransport.status("PLAYING", 4.0))
		f.player.open(MediaItem("http://host/a.mkv", mapOf("Cookie" to "c"), startMs = 10_000))
		f.await { f.player.state.value.status == Status.Playing }

		assertEquals(4.0, f.transport.loads.single()["currentTime"]?.jsonPrimitive?.double)
		assertEquals(10_000L, f.player.state.value.positionMs)
	}

	@Test
	fun hlsSeekRebuildsTheSession() {
		val f = fixture()
		f.player.open(MediaItem("http://host/a.mkv", mapOf("Cookie" to "c")))
		f.await { f.player.state.value.status == Status.Playing }
		File(f.root, "1").mkdirs()

		f.player.seekTo(30_000)
		f.await { f.player.state.value.seekTargetMs == 30_000L }
		f.await { f.transport.loads.size == 2 && f.player.state.value.seekTargetMs == null }

		assertEquals(listOf(0L, 30_000L), f.producer.sessions.map { it.startMs })
		assertEquals(listOf("1", "2"), f.producer.sessions.map { it.dir.name })
		assertEquals("http://cast/2/master.m3u8", f.transport.loads.last().media.str("contentId"))
		assertEquals(30_000L, f.player.state.value.positionMs)
		assertTrue(!File(f.root, "1").exists(), "the previous session is deleted once replaced")
	}

	@Test
	fun subtitlesPickTheHlsSession() {
		val f = fixture()
		f.producer.media =
			f.producer.media.copy(subTracks = listOf(SubTrack(BITMAP, "en"), SubTrack(TEXT, "de", isText = true)))
		f.transport.reply(
			FakeTransport.status("PLAYING", 0.0) {
				putJsonObject("media") {
					putJsonArray("tracks") {
						addJsonObject {
							put("trackId", 7)
							put("type", "TEXT")
						}
					}
				}
			}
		)
		// A growing text track: a WebVTT rendition the receiver is told to show.
		f.player.open(MediaItem("http://host/a.mp4", selection = TrackSelection(subPrimary = TEXT)))
		f.await { f.transport.sent.any { it.str("type") == "EDIT_TRACKS_INFO" } }
		assertEquals(false, f.producer.sessions.single().burnIn)
		val edit = f.transport.sent.single { it.str("type") == "EDIT_TRACKS_INFO" }
		assertEquals(7, edit.getValue("activeTrackIds").jsonArray.single().jsonPrimitive.int)

		// A bitmap one: burnt in.
		f.player.select(TrackSelection(subPrimary = BITMAP))
		f.await { f.producer.sessions.size == 2 }
		assertEquals(true, f.producer.sessions.last().burnIn)
		assertEquals(BITMAP, f.producer.sessions.last().selection.subPrimary)
	}

	@Test
	fun lateGenerationRestartsTheSessionOnce() {
		val f = fixture()
		val generate = { f.player.generateSubtitles("model", "vad", "de", false, 0) }
		val selection = TrackSelection(subPrimary = TrackId.Generated)
		f.player.open(MediaItem("http://host/a.mp4", startMs = 5_000L, selection = selection))
		f.await { f.transport.loads.size == 1 }
		generate()
		f.await { f.transport.loads.size == 2 }
		generate()
		f.sync()
		f.sync()
		assertEquals(listOf(5_000L, 5_000L), f.producer.sessions.map { it.startMs })
	}

	@Test
	fun closedReceiverFailsOnce() {
		var closed = 0
		val transport = FakeTransport()
		val executor = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
		val p =
			RemotePlayer(
				{ l -> transport.also { it.listener = l } },
				FakeProducer(),
				createTempDirectory("cast").toFile(),
				settings = { CastSettings(CastProducer.Formats(1080, hevc = false, uhd = false), 100) },
				onClosed = { closed++ },
				context = executor.asCoroutineDispatcher()
			)
		try {
			executor.submit {}.get()
			transport.listener.onClose()
			transport.listener.onMessage(CastClient.NS_CONNECTION, buildJsonObject { put("type", "CLOSE") })
			executor.submit {}.get()
			executor.submit {}.get()
			assertEquals(1, closed)
			assertEquals(Status.Error, p.state.value.status)
			assertEquals(PlayerError.Domain.Network, p.state.value.errorInfo?.domain)
		} finally {
			p.release()
		}
	}

	@Test
	fun stopUnloadsTheReceiver() {
		val f = fixture()
		f.player.open(MediaItem("http://host/a.mp4"))
		f.await { f.player.state.value.status == Status.Playing }
		val epoch = f.player.state.value.epoch
		f.player.stop()
		val s = f.player.state.value
		assertEquals(Status.Idle, s.status)
		assertTrue(s.epoch > epoch)
		f.await { f.transport.sent.any { it.str("type") == "STOP" } }
		// Statuses of the stopped media no longer apply.
		f.transport.receive(FakeTransport.status("PLAYING", 3.0))
		f.sync()
		assertEquals(Status.Idle, f.player.state.value.status)
		assertNull(f.player.state.value.error)
	}

	@Test
	fun receiverStatusKeepsTheError() {
		val f = fixture()
		f.player.open(MediaItem("http://host/a.mkv", mapOf("Cookie" to "c")))
		f.await { f.player.state.value.status == Status.Playing }
		f.producer.listener!!.onError(PlayerError(PlayerError.Domain.Pipeline, message = "boom"))
		f.await { f.player.state.value.status == Status.Error }
		assertTrue(f.transport.sent.any { it.str("type") == "STOP" })
		assertEquals(f.producer.media, f.producer.idled.last())

		f.transport.receive(FakeTransport.status("PLAYING", 3.0))
		f.sync()
		assertEquals(Status.Error, f.player.state.value.status)
		assertEquals("boom", f.player.state.value.error)
	}

	@Test
	fun sourceErrorStopsThePreviousMedia() {
		var fail = false
		val f = fixture { if (fail) throw IOException("boom") else null }
		f.player.open(MediaItem("http://host/a.mp4"))
		f.await { f.player.state.value.status == Status.Playing }
		fail = true
		f.player.open(MediaItem("http://host/b.mp4"))
		f.await { f.player.state.value.status == Status.Error }
		assertEquals(PlayerError.Domain.Source, f.player.state.value.errorInfo?.domain)
		assertEquals(1, f.producer.stops)
		assertEquals(1, f.producer.opened.size)
		assertTrue(f.transport.sent.any { it.str("type") == "STOP" })

		// The receiver's statuses of the previous media no longer apply.
		f.transport.receive(FakeTransport.status("PLAYING", 3.0))
		f.sync()
		assertEquals(Status.Error, f.player.state.value.status)

		fail = false
		f.player.open(MediaItem("http://host/c.mp4"))
		f.await { f.player.state.value.status == Status.Playing }
		assertEquals("http://host/c.mp4", f.transport.loads.last().media.str("contentId"))
	}

	@Test
	fun staleStatusDuringHlsSeekKeepsTheTarget() {
		val f = fixture()
		f.player.open(MediaItem("http://host/a.mkv", mapOf("Cookie" to "c")))
		f.await { f.player.state.value.status == Status.Playing }
		f.player.seekTo(30_000)
		f.await { f.player.state.value.seekTargetMs == 30_000L }
		// The previous session's position, before the new one LOADs.
		f.transport.receive(FakeTransport.status("PLAYING", 5.0))
		f.sync()
		assertEquals(30_000L, f.player.state.value.positionMs)
		f.await { f.transport.loads.size == 2 && f.player.state.value.seekTargetMs == null }
		assertEquals(30_000L, f.player.state.value.positionMs)
	}

	private companion object {
		val EXT1 = TrackId.external("file:///a.srt")
		val EXT2 = TrackId.external("file:///b.srt")
		val BITMAP = TrackId.embedded(0)
		val TEXT = TrackId.embedded(1)
		val SUBS =
			listOf(
				SubTrack(BITMAP, "en"),
				SubTrack(TEXT, "de", isText = true),
				SubTrack(EXT1, "en", true),
				SubTrack(EXT2, "fr", true)
			)
	}
}
