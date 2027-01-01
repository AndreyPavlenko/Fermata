package me.aap.fermata.playback

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import me.aap.fermata.core.cache.FileCache
import me.aap.fermata.core.platform.AudioFocus
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.ExternalMediaProvider
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.media.Segment
import me.aap.fermata.media.Span
import me.aap.fermata.media.SubtitleFile
import me.aap.fermata.media.parseCues
import me.aap.fermata.player.AudioSelector
import me.aap.fermata.player.AudioTrack
import me.aap.fermata.player.AudioTrackPref
import me.aap.fermata.player.CastDevice
import me.aap.fermata.player.Caster
import me.aap.fermata.player.GstPlayer
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerError
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.SubCue
import me.aap.fermata.player.SubLang
import me.aap.fermata.player.SubSelector
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.SubTrackPref
import me.aap.fermata.player.SubtitleScale
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.TrackRef
import me.aap.fermata.player.TrackSelection
import me.aap.fermata.player.VideoScale
import me.aap.fermata.player.VideoScalePref
import me.aap.fermata.player.subtitles.AutoSubtitles
import me.aap.fermata.player.subtitles.AutoTranslate
import me.aap.fermata.player.subtitles.GenerateLang
import me.aap.fermata.player.subtitles.SubtitlesLangs
import me.aap.fermata.player.subtitles.TranslateLang
import me.aap.fermata.player.subtitles.TranslatorEngine
import me.aap.fermata.player.subtitles.selectedWhisperModel
import me.aap.fermata.player.subtitles.whisperModels
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.ui.controls.activeAt
import okio.Path.Companion.toPath
import org.junit.Assume.assumeNoException

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackServiceTest {
	private val dispatcher = StandardTestDispatcher()
	private val services = mutableListOf<PlaybackService>()

	@BeforeTest
	fun setUp() {
		Dispatchers.setMain(dispatcher)
		installTestPlatform()
	}

	@AfterTest
	fun tearDown() {
		services.forEach(PlaybackService::release)
		Dispatchers.resetMain()
	}

	@Test
	fun repeatedCurrentDoesNotReopenAndStopClearsCurrent() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val media =
			me.aap.fermata.media
				.ExternalMedia("video.mp4")

		service.play(media)
		advanceUntilIdle()
		service.play(media)
		service.stop()

		assertEquals(listOf("open", "stop"), player.events)
		assertEquals(null, service.current.value)
	}

	@Test
	fun resumePositionStartsTheMedia() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		service.open("video.mp4", 12_000)
		player.state.value = player.state.value.copy(durationMs = 60_000)
		dispatcher.scheduler.runCurrent()

		// Prerolled there by the player: never a seek from 0.
		assertEquals(12_000L, player.items.single().startMs)
		assertEquals(emptyList(), player.seeks)
	}

	@Test
	fun subtitleCuesAreLossless() = runTest(dispatcher) {
		val player = me.aap.fermata.test.FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val run = { dispatcher.scheduler.runCurrent() }
		val cue = { i: Int -> SubCue(0, i * 10L, i * 10L + 5, "t$i") }
		val none = listOf(emptyList<SubCue>(), emptyList())
		service.open("audio.mp3")
		service.setSubTracks(E0, E1)
		run()

		// Far over the former 100/256 cue caps, nothing is dropped.
		player.addCues(E0, (0 until 1_000).map(cue))
		player.addCues(E1, listOf(cue(7)))
		run()
		assertEquals((0 until 1_000).map(cue), service.subtitles.value[0])
		assertEquals(listOf(cue(7)), service.subtitles.value[1])

		// Seeks keep them; late and out-of-order cues are merged by start.
		service.seekTo(5_000)
		player.seekTo(100)
		player.addCues(E0, listOf(cue(2_000), cue(500).copy(text = "x"), cue(1_500)))
		run()
		val merged = service.subtitles.value[0]
		assertEquals(1_003, merged.size)
		assertEquals(merged.sortedBy(SubCue::startMs), merged)
		assertEquals(listOf("t500", "x"), merged.filter { it.startMs == 5_000L }.map(SubCue::text))

		// A track switch shows the other track's cues; switching back keeps the read ones.
		service.setSubTracks(E1)
		run()
		assertEquals(listOf(listOf(cue(7)), emptyList()), service.subtitles.value)
		service.setSubTracks(E0)
		run()
		assertEquals(merged, service.subtitles.value[0])

		// A replaced track is a new generation: read from its start.
		player.replaceCues(E0, listOf(cue(3), cue(1)))
		run()
		assertEquals(listOf(cue(1), cue(3)), service.subtitles.value[0])

		// A new media (epoch) starts over.
		service.open("other.mp3")
		run()
		assertEquals(none, service.subtitles.value)
		service.setSubTracks(E0)
		player.addCues(E0, listOf(cue(9)))
		run()
		assertEquals(listOf(listOf(cue(9)), emptyList()), service.subtitles.value)
		service.setSubTracks(null)
		run()
		assertEquals(none, service.subtitles.value)
	}

	@Test
	fun activeCuesByBinarySearch() {
		val cues = listOf(SubCue(0, 0, 100, "a"), SubCue(0, 50, 300, "b"), SubCue(0, 200, 250, "c"), SubCue(0, 400, 500, "d"))
		assertEquals(listOf(0, 1), cues.activeAt(60))
		assertEquals(listOf(1, 2), cues.activeAt(200))
		assertEquals(emptyList(), cues.activeAt(350))
		assertEquals(listOf(3), cues.activeAt(499))
		assertEquals(emptyList(), cues.activeAt(500))
		assertEquals(emptyList(), emptyList<SubCue>().activeAt(0))
	}

	@Test
	fun headersGoToPlayer() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		service.play(SubMedia("http://host"))
		advanceUntilIdle()
		service.retry()
		service.open("http://host/v.m3u8")
		assertEquals(listOf(SubMedia.HEADERS, SubMedia.HEADERS, emptyMap()), player.openedHeaders)
	}

	@Test
	fun externalSubtitles() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val fr = SubTrack(E0, "fr", true)
		player.state.value = player.state.value.copy(subTracks = listOf(fr))
		service.play(SubMedia("http://host"))
		advanceUntilIdle()
		// Added to the player with the media headers.
		val de = SubTrack(TrackId.external("http://host/de.vtt"), "de", true)
		val en = SubTrack(TrackId.external("http://host/en.vtt"), "en", true)
		assertEquals(listOf(fr, de, en), service.state.value.subTracks)
		assertEquals(listOf(SubMedia.HEADERS, SubMedia.HEADERS), player.addedHeaders)

		// Shown by the player, external text tracks pair with any text track.
		service.setSubTracks(de.id)
		assertEquals(de.id to null, player.state.value.let { it.subTrack to it.subTrack2 })
		service.toggleSubTrack(en.id)
		assertEquals(de.id to en.id, selection(service))
		service.toggleSubTrack(de.id)
		service.toggleSubTrack(fr.id)
		assertEquals(en.id to fr.id, selection(service))

		// Re-added on retry, with the selection; dropped by another media.
		service.retry()
		assertEquals(listOf(fr, de, en), service.state.value.subTracks)
		assertEquals(en.id to fr.id, selection(service))
		service.open("other.mp4")
		assertEquals(listOf(fr), service.state.value.subTracks)
	}

	@Test
	fun sameLanguageExternalTracksPersisted() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val media =
			SavedMedia("two-de.mp4", listOf(SubtitleFile("http://h/a.de.vtt", "de"), SubtitleFile("http://h/b.de.vtt", "de")))
		val second = TrackId.external("http://h/b.de.vtt")
		val open = {
			service.play(media)
			advanceUntilIdle()
			player.state.value = player.state.value.copy(status = Player.State.Status.Playing)
			runCurrent()
		}
		open()
		assertTrue(TrackId.external("http://h/a.de.vtt") != second)
		service.setSubTracks(second)
		service.stop()
		open()
		// The second of the same-language files, not the first one found by the language.
		assertEquals(second to null, selection(service))
	}

	@Test
	fun vttEntitiesAndTabSettings() {
		val cues =
			parseCues("WEBVTT\n\n00:00:01.000 --> 00:00:02.500\talign:start\n<b>&lt;i&gt;</b> &amp;lt; a&nbsp;b&lrm;c&rlm;\n")
		assertEquals(1, cues.size)
		assertEquals(1_000L to 2_500L, cues[0].startMs to cues[0].endMs)
		assertEquals("<i> &lt; a b‎c‏", cues[0].text)
	}

	/** Of a persistent provider: its prefs are stored. */
	private object Saved : MediaProvider {
		override val name = "saved"
		override val scheme = "pbtest"

		override suspend fun children() = emptyList<Media>()

		override suspend fun get(id: String): Media? = null

		override suspend fun meta(m: Media): MediaMeta? = null
	}

	private class SavedMedia(
		override val name: String,
		private val subs: List<SubtitleFile> = emptyList(),
		private val ranges: List<LongRange> = emptyList()
	) : Playable {
		override val parent: Browsable get() = Saved

		override suspend fun url() = "file:///$name"

		override suspend fun subtitles() = subs

		override suspend fun skips() = ranges
	}

	private val translations = mutableListOf<List<String>>()

	private fun translatingService(
		player: FakePlayer,
		cache: FileCache? = null,
		ensureModels: suspend (TranslatorEngine, String, String, (Int) -> Unit) -> Boolean = { _, _, _, _ -> true }
	) = PlaybackService(
		PlayerFactory { player },
		translate = { _, texts, src, tgt, _ ->
			translations += texts
			texts.map { "$src>$tgt:$it" }
		},
		ensureModels = ensureModels,
		subtitleCache = cache
	).also(services::add)

	/** Runs the main dispatcher until [done], letting the work off it progress. */
	private suspend fun TestScope.until(done: () -> Boolean) {
		var tries = 0
		while (!done() && tries++ < 500) {
			withContext(Dispatchers.Default) { delay(10) }
			runCurrent()
		}
	}

	private fun selection(s: PlaybackService) = s.state.value.let { it.subTrack to it.subTrack2 }

	private fun TestScope.tracks(
		player: FakePlayer,
		audio: List<AudioTrack> = AUDIO,
		subs: List<SubTrack> = SUBS,
		status: Player.State.Status = Player.State.Status.Playing
	) {
		player.state.value = player.state.value.copy(status = status, audioTracks = audio, subTracks = subs)
		runCurrent()
	}

	@Test
	fun selectorsYieldToSavedTracksAndOff() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("selectors.mp4")
		MediaPrefs.set(media, AudioSelector, "Deutsch")
		MediaPrefs.set(media, SubSelector, "Deutsch")
		val open = {
			service.stop()
			service.play(media)
			advanceUntilIdle()
			tracks(player)
		}
		open()
		assertEquals(1, player.state.value.audioTrack)
		assertEquals(E1 to null, selection(service))
		assertNull(MediaPrefs[media, AudioTrackPref])
		assertNull(MediaPrefs[media, SubTrackPref])
		service.setAudioTrack(0)
		service.setSubTracks(E0)
		open()
		assertEquals(0, player.state.value.audioTrack)
		assertEquals(E0 to null, selection(service))
		service.setSubTracks(null)
		open()
		assertEquals(null to null, selection(service))
	}

	@Test
	fun lateTagsUseOpeningSelectorsUntilPicked() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("late.mp4")
		MediaPrefs.set(media, AudioSelector, "Deutsch")
		MediaPrefs.set(media, SubSelector, "Deutsch\nen")
		service.play(media)
		advanceUntilIdle()
		val untagged = AUDIO.map { AudioTrack(it.index, "", "", "Audio") }
		tracks(player, untagged, SUBS.take(1), Player.State.Status.Buffering)
		assertEquals(E0 to null, selection(service))
		MediaPrefs.set(media, AudioSelector, "en")
		MediaPrefs.set(media, SubSelector, "en")
		tracks(player, untagged)
		assertEquals(E1 to null, selection(service))
		service.setSubTracks(null)
		tracks(player)
		assertEquals(1, player.state.value.audioTrack)
		assertEquals(null to null, selection(service))

		service.stop()
		service.play(media)
		advanceUntilIdle()
		tracks(player, untagged)
		service.setAudioTrack(1)
		service.retry()
		tracks(player)
		assertEquals(1, player.state.value.audioTrack)
	}

	@Test
	fun selectorSendsExplicitTrackZeroOnlyOnce() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("zero.mp4")
		MediaPrefs.set(media, AudioSelector, "en")
		service.play(media)
		advanceUntilIdle()
		tracks(player, AUDIO.take(1), status = Player.State.Status.Buffering)
		assertEquals(listOf("open"), player.events)
		tracks(player, status = Player.State.Status.Buffering)
		MediaPrefs.set(media, AudioSelector, "Deutsch")
		tracks(player)
		assertEquals(listOf("open", "select"), player.events)
		service.retry()
		assertEquals(0, player.items.last().selection.audioTrack)
		tracks(player)
		assertEquals(1, player.state.value.audioTrack)
	}

	@Test
	fun externalPicksSurviveRetryAndCast() = runTest(dispatcher) {
		val local = FakePlayer()
		val remote = FakePlayer()
		val caster = FakeCaster(remote)
		val service = PlaybackService(PlayerFactory { local }, caster = caster).also(services::add)
		try {
			MediaPrefs.set(null, AudioSelector, "en")
			MediaPrefs.set(null, SubSelector, "en")
			service.open("http://example/picks.mp4")
			tracks(local)
			assertEquals(E0 to null, selection(service))
			service.setAudioTrack(1)
			service.setSubTracks(E1)
			val picked = TrackSelection(audioTrack = 1, subPrimary = E1)
			service.retry()
			tracks(local)
			assertEquals(picked, local.items.last().selection)
			assertEquals(1, local.state.value.audioTrack)
			assertEquals(E1 to null, selection(service))
			caster.cast(DEVICE)
			runCurrent()
			tracks(remote)
			assertEquals(picked, remote.items.single().selection)
			assertEquals(1, remote.state.value.audioTrack)
			assertEquals(E1 to null, selection(service))
		} finally {
			MediaPrefs.reset(null, AudioSelector)
			MediaPrefs.reset(null, SubSelector)
		}
	}

	@Test
	fun retryDoesNotLeaveSelectorsWatchingTheNextMedia() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val first = SavedMedia("first-selectors.mp4")
		MediaPrefs.set(first, AudioSelector, "Deutsch")
		MediaPrefs.set(first, SubSelector, "Deutsch")
		service.play(first)
		advanceUntilIdle()
		service.retry()
		runCurrent()
		service.play(SavedMedia("second-selectors.mp4"))
		advanceUntilIdle()
		tracks(player)
		assertEquals(listOf("open", "open", "open"), player.events)
	}

	/** Playing, with the generated track shown: Whisper runs already, so nothing is downloaded. */
	private fun FakePlayer.generating() {
		state.value = state.value.copy(status = Player.State.Status.Playing, subTrack = GEN)
	}

	@Test
	fun generatedTranslationRestored() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("generated.mp4")
		val open = {
			service.play(media)
			advanceUntilIdle()
			player.generating()
			runCurrent()
		}
		open()
		service.translateSubtitles("de")
		assertEquals(GEN to GEN_DE, selection(service))

		service.stop()
		open()
		assertEquals(translated("de", GEN), player.events.filter { it.startsWith("translate:de") })
		assertEquals(GEN to GEN_DE, selection(service))
		assertEquals(GEN, service.translateSource.value)
	}

	private fun translated(lang: String, src: TrackId, srcLang: String = "", n: Int = 2) =
		List(n) { "translate:$lang:${src.value}:$srcLang" }

	/** Creates the selected Whisper model, so generating downloads nothing. */
	private inline fun withWhisperModel(block: () -> Unit) {
		val model = whisperModels.path(selectedWhisperModel.file)
		val fs = getPlatform().fileSystem
		fs.createDirectories(model.parent!!)
		fs.write(model) {}
		try {
			block()
		} finally {
			fs.delete(model)
		}
	}

	/** Plays [media] anew, with the embedded text track 0 ("en"), the selection cleared, until [done]. */
	private suspend fun TestScope.reopen(
		service: PlaybackService,
		player: FakePlayer,
		media: me.aap.fermata.media.Playable,
		done: () -> Boolean = { true }
	) {
		service.stop()
		service.play(media)
		advanceUntilIdle()
		tracks(player, subs = SUBS.take(1), status = Player.State.Status.Buffering)
		until(done)
		tracks(player, subs = SUBS.take(1))
	}

	@Test
	fun staticAndGeneratedPair() = runTest(dispatcher) {
		withWhisperModel {
			val player = FakePlayer()
			val service = translatingService(player)
			val media = SavedMedia("pair.mp4")
			reopen(service, player, media)
			service.setSubTracks(E0)
			service.generateSubtitles("en")
			// Saved at once, shown once Whisper is configured, which leaves the selection as is.
			until { "generate:en" in player.events }
			until { selection(service) == (E0 to GEN) }
			assertEquals(E0 to GEN, selection(service))
			service.toggleSubTrack(E0)
			assertEquals(GEN to null, selection(service))
			service.toggleSubTrack(E0)
			assertEquals(GEN to E0, selection(service))
			service.toggleSubTrack(GEN)
			assertEquals(E0 to null, selection(service))
		}
	}

	/** Else the next media waits for the lookahead of the previous one and is transcribed in its language. */
	@Test
	fun whisperStopsBeforeNextMedia() = runTest(dispatcher) {
		withWhisperModel {
			val player = FakePlayer()
			val service = translatingService(player)
			val generated = SavedMedia("whisper-on.mp4")
			val off = SavedMedia("whisper-off.mp4")
			val auto = SavedMedia("whisper-auto.mp4")
			MediaPrefs.set(off, SubTrackPref, TrackRef(null))
			MediaPrefs.set(auto, AutoSubtitles, true)
			reopen(service, player, generated)
			service.generateSubtitles("en")
			until { selection(service).first == GEN }
			// The same media reopened keeps it.
			service.retry()
			assertTrue(player.openedGenerating)

			for (media in listOf(off, SavedMedia("whisper-none.mp4"), generated, auto)) {
				player.generating = true
				service.play(media)
				advanceUntilIdle()
				assertFalse(player.openedGenerating, media.name)
			}
			// Started for the last one.
			tracks(player, subs = emptyList())
			until { player.generating }
			service.setSubTracks(null)
			assertFalse(player.generating)
		}
	}

	@Test
	fun staticGeneratedPersisted() = runTest(dispatcher) {
		withWhisperModel {
			val player = FakePlayer()
			val service = translatingService(player)
			val media = SavedMedia("persist-gen.mp4")
			val pair = E0 to GEN
			reopen(service, player, media)
			service.setSubTracks(E0)
			service.generateSubtitles("es")
			until { selection(service) == pair }
			assertEquals("es", MediaPrefs[media, GenerateLang])
			player.events.clear()
			reopen(service, player, media) { selection(service) == pair }
			assertEquals(pair, selection(service))
			assertEquals(1, player.events.count { it == "generate:es" })

			// Generated first.
			service.toggleSubTrack(E0)
			service.toggleSubTrack(E0)
			assertEquals(GEN to E0, selection(service))
			reopen(service, player, media) { selection(service) == (GEN to E0) }
			assertEquals(GEN to E0, selection(service))
		}
	}

	@Test
	fun staticTranslationPersisted() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("persist-tr.mp4")
		val tr = TrackId.translated(E0, "de")
		reopen(service, player, media)
		service.setSubTracks(E0)
		service.translateSubtitles("de", E0)
		val pair = E0 to tr
		assertEquals(pair, selection(service))
		until { "translate:de:emb:0:en" in player.events }
		reopen(service, player, media) { selection(service) == pair }
		assertEquals(pair, selection(service))
		assertEquals(E0, service.translateSource.value)
		until { player.events.count { it == "translate:de:emb:0:en" } == 2 }
		assertEquals(translated("de", E0, "en"), player.events.filter { it.startsWith("translate:de") })

		// Translation first.
		service.toggleSubTrack(E0)
		service.toggleSubTrack(E0)
		assertEquals(tr to E0, selection(service))
		reopen(service, player, media) { selection(service) == (tr to E0) }
		assertEquals(tr to E0, selection(service))
		assertEquals(E0, service.translateSource.value)
	}

	@Test
	fun savedTranslationWaitsForEmbeddedSourceTags() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("late-source.mp4")
		reopen(service, player, media)
		service.translateSubtitles("de", E0)
		runCurrent()
		val saved = MediaPrefs[media, SubTrackPref]
		service.stop()
		player.events.clear()
		service.play(media)
		advanceUntilIdle()
		tracks(player, subs = listOf(SubTrack(E1, "", true)), status = Player.State.Status.Buffering)
		assertNull(service.translateSource.value)
		val tagged = listOf(SubTrack(E1, "en", true))
		tracks(player, subs = tagged, status = Player.State.Status.Buffering)
		tracks(player, subs = tagged)
		assertEquals(TrackId.translated(E1, "de") to null, selection(service))
		assertEquals(translated("de", E1, "en", 1), player.events.filter { it.startsWith("translate:") })
		assertEquals(saved, MediaPrefs[media, SubTrackPref])
	}

	@Test
	fun missingSavedSubtitleUsesLanguageNotGeneration() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("missing-sub.mp4")
		reopen(service, player, media)
		service.setSubTracks(E0)
		MediaPrefs.set(media, AutoSubtitles, true)
		MediaPrefs.set(media, SubLang, "de")
		service.stop()
		service.play(media)
		advanceUntilIdle()
		tracks(player, subs = SUBS.drop(1), status = Player.State.Status.Buffering)
		assertNull(player.state.value.subTrack)
		tracks(player, subs = SUBS.drop(1))
		assertEquals(E1 to null, selection(service))
		tracks(player)
		assertEquals(E0 to null, selection(service))
	}

	@Test
	fun generatedAndItsTranslationPersisted() = runTest(dispatcher) {
		withWhisperModel {
			val player = FakePlayer()
			val service = translatingService(player)
			val media = SavedMedia("persist-gen-tr.mp4")
			val pair = GEN to GEN_DE
			reopen(service, player, media)
			service.generateSubtitles()
			until { selection(service) == (GEN to null) }
			service.translateSubtitles("de")
			assertEquals(pair, selection(service))
			assertEquals(GEN, service.translateSource.value)
			player.events.clear()
			reopen(service, player, media) { selection(service) == pair }
			assertEquals(pair, selection(service))
			assertTrue(player.events.any { it.startsWith("generate:") }, player.events.toString())
			assertEquals(listOf("translate:de:gen:"), player.events.filter { it.startsWith("translate:de") })

			// The translation keeps Whisper running without the generated track.
			player.events.clear()
			service.toggleSubTrack(GEN)
			assertEquals(GEN_DE to null, selection(service))
			assertEquals(GEN, service.translateSource.value)
			assertEquals(emptyList(), player.events.filter { it.startsWith("translate:") })
			reopen(service, player, media) { selection(service) == (GEN_DE to null) }
			assertEquals(GEN_DE to null, selection(service))
			assertEquals(GEN, service.translateSource.value)
		}
	}

	@Test
	fun selectorPrecedesGenerationAndTranslation() = runTest(dispatcher) {
		withWhisperModel {
			listOf(AutoSubtitles, AutoTranslate).forEach { setting ->
				val player = FakePlayer()
				val service = translatingService(player)
				val media = SavedMedia("fallback-${setting.key}.mp4")
				MediaPrefs.set(media, setting, true)
				MediaPrefs.set(media, SubSelector, "Deutsch")
				MediaPrefs.set(media, SubLang, "en")
				MediaPrefs.set(media, TranslateLang, "de")
				val open = {
					service.play(media)
					advanceUntilIdle()
					tracks(player, subs = SUBS.take(1), status = Player.State.Status.Buffering)
					assertNull(player.state.value.subTrack)
					assertNull(service.whisperProgress.value)
				}
				open()
				tracks(player, status = Player.State.Status.Buffering)
				tracks(player)
				assertEquals(E1 to null, selection(service))
				assertEquals(listOf("open", "select"), player.events)
				service.stop()
				open()
				tracks(player, subs = SUBS.take(1))
				val translate = setting == AutoTranslate
				val expected = if (translate) GEN_DE else GEN
				until { player.state.value.subTrack == expected }
				tracks(player, subs = emptyList())
				assertEquals(expected to null, selection(service))
				assertEquals(1, player.events.count { it.startsWith("generate:") })
				assertEquals(if (translate) 1 else 0, player.events.count { it == "translate:de:gen:" })
				assertNull(MediaPrefs[media, SubTrackPref])
			}
		}
	}

	@Test
	fun autoTranslationSavedAndPlainGeneratedKept() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("auto.mp4")
		MediaPrefs.set(media, AutoTranslate, true)
		MediaPrefs.set(media, TranslateLang, "de")
		val open = {
			service.stop()
			service.play(media)
			advanceUntilIdle()
			player.generating()
			runCurrent()
		}
		val translations = { player.events.count { it == "translate:de:gen:" } }
		open()
		assertEquals(1, translations())
		assertEquals(GEN_DE to null, selection(service))
		assertNull(MediaPrefs[media, SubTrackPref])

		// Auto-translated, the original added under it is restored with it.
		service.toggleSubTrack(GEN)
		open()
		assertEquals(2, translations())
		assertEquals(GEN_DE to GEN, selection(service))

		// The saved plain generated track is not translated.
		try {
			withWhisperModel {
				service.hideTranslation()
				open()
				until { player.events.any { it.startsWith("generate:") } }
				assertEquals(2, translations())
				assertNull(service.translateSource.value)
			}
		} finally {
			// Media level: shared by all the media of the provider.
			MediaPrefs.reset(media, AutoTranslate)
			MediaPrefs.reset(media, TranslateLang)
		}
	}

	@Test
	fun externalTranslationFedAndCached() {
		val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
		server.createContext("/") { x ->
			val body = VTT.encodeToByteArray()
			x.sendResponseHeaders(200, body.size.toLong())
			x.responseBody.use { it.write(body) }
		}
		server.start()
		try {
			runTest(dispatcher) {
				val player = FakePlayer()
				val cache =
					FileCache("t", 1L shl 20, dir = getPlatform().cacheDirPath / "translations-${System.nanoTime()}", suffix = ".srt")
				val service = translatingService(player, cache)
				val base = "http://127.0.0.1:${server.address.port}"
				val media = SubMedia(base)
				val src = TrackId.external("$base/de.vtt")
				// The track the player's own translations go to.
				val tr = TrackId.translated(src, "fr")
				val translate = {
					service.play(media)
					advanceUntilIdle()
					service.translateSubtitles("fr", src)
				}
				translate()
				assertEquals(tr to null, selection(service))
				until { player.trackFiles.isNotEmpty() }
				// Fed while translating, then replaced by the complete file.
				assertEquals(
					VTT_TIMES.indices.map {
						SubCue(0, VTT_TIMES[it], VTT_TIMES[it] + 1_000, "de>fr:c$it")
					},
					player.cues(tr, 0).cues
				)
				assertEquals(listOf(listOf("c0", "c1", "c2")), translations)
				val (id, file) = player.trackFiles.single()
				assertEquals(tr, id)
				assertTrue(file.startsWith("file://") && file.endsWith(".srt"), file)
				val srt = getPlatform().fileSystem.read(file.removePrefix("file://").toPath()) { readUtf8() }
				assertTrue(VTT_TIMES.indices.all { "de>fr:c$it" in srt }, srt)

				// Reopened, the cached file is shown without translating.
				service.open("other.mp4")
				translate()
				until { player.trackFiles.size == 2 }
				assertEquals(listOf(tr to file, tr to file), player.trackFiles)
				assertEquals(1, translations.size)
				assertTrue(player.cues(tr, 0).cues.isEmpty())
			}
		} finally {
			server.stop(0)
		}
	}

	@Test
	fun embeddedTranslationLive() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		service.open("embedded.mp4")
		player.state.value = player.state.value.copy(subTracks = listOf(SubTrack(E0, "en", true)))
		runCurrent()
		service.setSubTracks(E0)
		service.translateSubtitles("de", E0)
		val tr = TrackId.translated(E0, "de")
		// The shown source is paired with its translation, both shown by the player, which translates it.
		assertEquals(E0 to tr, player.state.value.let { it.subTrack to it.subTrack2 })
		until { "translate:de:emb:0:en" in player.events }
		assertEquals(listOf("translate:de:emb:0:en"), player.events.filter { it.startsWith("translate:") })

		// The source toggles beside the translation.
		service.toggleSubTrack(E0)
		assertEquals(tr to null, selection(service))
		service.toggleSubTrack(E0)
		assertEquals(tr to E0, selection(service))
		assertEquals(E0, service.translateSource.value)

		// Translate off keeps the other shown track and stops the player's translation.
		service.hideTranslation()
		assertEquals(E0 to null, selection(service))
		assertEquals("translate::emb:0:", player.events.last { it.startsWith("translate:") })
		assertNull(service.translateSource.value)
	}

	@Test
	fun staleModelDownloadIgnoredAfterTargetSwitch() = runTest(dispatcher) {
		val downloads = mutableMapOf<String, CompletableDeferred<Boolean>>()
		val progress = mutableMapOf<String, (Int) -> Unit>()
		val player = FakePlayer()
		val service =
			translatingService(player) { _, _, tgt, onProgress ->
				progress[tgt] = onProgress
				CompletableDeferred<Boolean>().also { downloads[tgt] = it }.await()
			}
		service.open("switch.mp4")
		player.generating()
		val translate = { tgt: String ->
			service.translateSubtitles(tgt)
			listOf(null, "en").forEach {
				player.state.value = player.state.value.copy(translationMissing = it)
				runCurrent()
			}
			progress.getValue(tgt)(10)
		}
		translate("de")
		assertEquals(10, service.translateProgress.value)
		// Not blocked by the download of the other target.
		translate("fr")
		assertEquals(setOf("de", "fr"), downloads.keys)
		progress.getValue("de")(90)
		assertEquals(10, service.translateProgress.value)

		player.events.clear()
		downloads.getValue("de").complete(true)
		runCurrent()
		assertEquals(emptyList(), player.events)
		assertEquals(10, service.translateProgress.value)

		downloads.getValue("fr").complete(true)
		runCurrent()
		assertEquals(listOf("translate:fr:gen:en"), player.events)
		assertNull(service.translateProgress.value)
	}

	@Test
	fun unsupportedTranslationTargetReported() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		service.open("unsupported.mp4")
		player.state.value = player.state.value.copy(subTracks = listOf(SubTrack(E0, "en", true)))
		runCurrent()
		service.setSubTracks(E0)
		service.translateSubtitles("de", E0)
		runCurrent()
		service.translateSubtitles("la", E0)
		runCurrent()
		assertEquals("no translation model for la", service.translationError.value)
		assertNull(service.translateSource.value)
		// The previous translation is stopped, the source stays.
		assertEquals("translate::emb:0:", player.events.last { it.startsWith("translate:") })
		assertEquals(E0 to null, selection(service))

		service.translateSubtitles("de", E0)
		assertNull(service.translationError.value)
		assertEquals(E0, service.translateSource.value)
	}

	@Test
	fun subtitleSourceLanguageAliases() {
		try {
			GstPlayer.preload()
		} catch (e: LinkageError) {
			assumeNoException(e)
		}
		val player = FakePlayer()
		val service = translatingService(player)
		val tags = listOf("de", "deu", "GER-DE", "und")
		player.state.value =
			player.state.value.copy(subTracks = tags.mapIndexed { i, tag -> SubTrack(TrackId.embedded(i), tag, true) })
		assertEquals(listOf("de", "de", "de", ""), tags.indices.map { service.sourceLang(TrackId.embedded(it)) })
	}

	@Test
	fun unknownSourceLanguageRestored() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = translatingService(player)
		val media = SavedMedia("unknown-language.mp4")
		val open = {
			service.play(media)
			advanceUntilIdle()
			player.state.value =
				player.state.value.copy(
					status = Player.State.Status.Playing,
					subTracks = listOf(SubTrack(E0, "fr-CA", true), SubTrack(E1, "", true)),
					audioTracks = listOf(AudioTrack(0, "es", "", ""))
				)
			runCurrent()
		}
		val shows: suspend (Int) -> Unit = { n ->
			until { player.events.count { it == "translate:de:emb:1:pt" } == n }
			assertEquals(n, player.events.count { it == "translate:de:emb:1:pt" })
		}
		open()
		assertEquals("fr", service.sourceLang(E0))
		MediaPrefs.set(media, SubtitlesLangs, listOf("it"))
		assertEquals("", service.sourceLang(E1))

		// Picked as unknown, the language is restored with the translation.
		service.translateSubtitles("de", E1, "pt")
		runCurrent()
		shows(1)
		service.stop()
		open()
		assertEquals(TrackId.translated(E1, "de") to null, selection(service))
		assertEquals(E1, service.translateSource.value)
		shows(2)
	}

	private class SubMedia(private val base: String) : me.aap.fermata.media.Playable {
		override val name = "sub.mp4"
		override val parent: Browsable get() = ExternalMediaProvider

		override suspend fun url() = "$base/sub.mp4"

		override suspend fun headers() = HEADERS

		override suspend fun subtitles() = listOf(SubtitleFile("$base/de.vtt", "de"), SubtitleFile("$base/en.vtt", "en"))

		companion object {
			val HEADERS = mapOf("X-Token" to "t")
		}
	}

	@Test
	fun customPlayerReplacesDefaultWhileCurrent() = runTest(dispatcher) {
		val player = FakePlayer()
		val custom = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val states = mutableListOf<Player.State.Status>()
		backgroundScope.launch { service.state.collect { states += it.status } }

		service.play(CustomMedia(custom))
		advanceUntilIdle()
		assertSame(custom, service.customPlayer)
		assertEquals(Player.State.Status.Playing, service.state.value.status)
		assertEquals(listOf("stop"), player.events)
		assertTrue(service.skip(true))
		assertEquals(listOf("play", "skip:true"), custom.events)

		service.open("video.mp4")
		advanceUntilIdle()
		assertNull(service.customPlayer)
		assertEquals("release", custom.events.last())
		assertEquals(Player.State.Status.Buffering, service.state.value.status)
		// advanceUntilIdle skips the background collector once the service is idle.
		runCurrent()
		assertTrue(Player.State.Status.Playing in states)
		assertEquals(Player.State.Status.Buffering, states.last())
	}

	@Test
	fun stopStopsCustomPlayer() = runTest(dispatcher) {
		val custom = FakePlayer()
		val service = PlaybackService(PlayerFactory { FakePlayer() }).also(services::add)
		service.play(CustomMedia(custom))
		advanceUntilIdle()
		service.stop()
		assertEquals(listOf("play", "stop", "release"), custom.events)
		assertNull(service.customPlayer)
	}

	@Test
	fun liveStationNeverReplaysPreviousBroadcastCues() = runTest(dispatcher) {
		val player = StorePlayer(CueStore())
		val service = PlaybackService(PlayerFactory { player }) { NOW }.also(services::add)
		service.play(FakeArchived)
		advanceUntilIdle()
		val tracks = listOf(GEN, GEN_DE)
		val broadcast = listOf(SubCue(0, 0, 5000, "old broadcast"))
		tracks.forEach { player.addCues(it, broadcast) }
		service.retry()
		advanceUntilIdle()
		tracks.forEach {
			assertTrue(player.cues(it, 0).cues.isEmpty())
			player.addCues(it, broadcast)
		}
		service.stop()
		service.play(FakeArchived)
		advanceUntilIdle()
		tracks.forEach { assertTrue(player.cues(it, 0).cues.isEmpty()) }

		// A plain HTTP radio URL may not report live until after opening, or at all.
		service.open("http://radio/stream.mp3")
		player.addCues(GEN, broadcast)
		service.retry()
		assertTrue(player.cues(GEN, 0).cues.isEmpty())
	}

	@Test
	fun castHandoverKeepsPositionSelectionAndCues() = runTest(dispatcher) {
		val store = CueStore()
		val local = StorePlayer(store)
		val remote = StorePlayer(store)
		val caster = FakeCaster(remote)
		val service = PlaybackService(PlayerFactory { local }, caster = caster).also(services::add)
		val playing = { p: StorePlayer, pos: Long ->
			p.state.value = p.state.value.copy(status = Player.State.Status.Playing, positionMs = pos, durationMs = 100_000)
			runCurrent()
		}
		val cue = { i: Long -> SubCue(0, i * 1_000, i * 1_000 + 500, "c$i") }
		service.open("http://host/v.mp4")
		service.setAudioTrack(1)
		service.setSubTracks(E0)
		playing(local, 42_000)
		local.addCues(E0, listOf(cue(1)))
		runCurrent()
		val selection = TrackSelection(audioTrack = 1, subPrimary = E0)
		val key = local.items.single().cuesKey

		caster.cast(DEVICE)
		runCurrent()
		assertSame(remote, service.remotePlayer.value)
		assertNull(service.customPlayer)
		assertEquals("stop", local.events.last())
		val there = remote.items.single()
		assertEquals(42_000L, there.startMs)
		assertEquals(selection, there.selection)
		assertEquals(key, there.cuesKey)
		// The receiver's player finds the cues stored so far.
		assertEquals(listOf(cue(1)), service.subtitles.value[0])
		playing(remote, 50_000)
		remote.addCues(E0, listOf(cue(2)))
		runCurrent()
		assertEquals(Player.State.Status.Playing, service.state.value.status)
		assertEquals(listOf(cue(1), cue(2)), service.subtitles.value[0])

		caster.cast(null)
		runCurrent()
		assertNull(service.remotePlayer.value)
		assertEquals(listOf("stop", "release"), remote.events.takeLast(2))
		val back = local.items.last()
		assertEquals(50_000L, back.startMs)
		assertEquals(selection, back.selection)
		assertEquals(key, back.cuesKey)
		assertEquals(listOf(cue(1), cue(2)), service.subtitles.value[0])
	}

	@Test
	fun castHandoverRestartsGenerationAndTranslation() = runTest(dispatcher) {
		withWhisperModel {
			val local = FakePlayer()
			val remote = FakePlayer()
			val caster = FakeCaster(remote)
			val service =
				PlaybackService(PlayerFactory { local }, caster = caster, ensureModels = { _, _, _, _ -> true })
					.also(services::add)
			val media = SavedMedia("cast-gen-tr.mp4")
			reopen(service, local, media)
			service.generateSubtitles()
			until { selection(service) == (GEN to null) }
			service.translateSubtitles("de")
			assertEquals(GEN to GEN_DE, selection(service))

			caster.cast(DEVICE)
			runCurrent()
			tracks(remote, subs = emptyList())
			until { "translate:de:gen:" in remote.events }
			assertEquals(1, remote.events.count { it.startsWith("generate:") }, remote.events.toString())
			assertEquals(GEN to GEN_DE, selection(service))
		}
	}

	@Test
	fun kindByExtensionThenTracks() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val audio = listOf(AudioTrack(0, "", "", ""))
		val playing = { video: List<String> ->
			player.state.value =
				player.state.value.copy(status = Player.State.Status.Playing, videoTracks = video, audioTracks = audio)
			dispatcher.scheduler.runCurrent()
		}

		service.open("song.mp3")
		assertEquals(MediaKind.Audio, service.kind.value)
		playing(listOf("cover"))
		assertEquals(MediaKind.Audio, service.kind.value)

		service.open("http://host/stream")
		assertEquals(MediaKind.Video, service.kind.value)
		playing(emptyList())
		assertEquals(MediaKind.Audio, service.kind.value)
		playing(listOf("late"))
		assertEquals(MediaKind.Audio, service.kind.value)

		service.open("video.mp4")
		assertEquals(MediaKind.Video, service.kind.value)
		playing(listOf("v"))
		assertEquals(MediaKind.Video, service.kind.value)
	}

	@Test
	fun advancesOnEndedUntilLastTrack() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val end = {
			player.state.value = player.state.value.copy(status = Player.State.Status.Ended)
			advanceUntilIdle()
		}
		service.play(Dir.tracks[0])
		advanceUntilIdle()
		end()
		assertEquals("file:///b.mp3", player.opened.last())
		assertSame(Dir.tracks[1], service.current.value)
		assertEquals(false, service.ended.value)

		end()
		assertSame(Dir.tracks[1], service.current.value)
		assertEquals(true, service.ended.value)
	}

	@Test
	fun savedPositionKeptUntilStarted() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val media = SavedMedia("saved-pos.mp4")
		val publish = { status: Player.State.Status, pos: Long ->
			player.state.value = player.state.value.copy(status = status, positionMs = pos, durationMs = 600_000)
			runCurrent()
		}
		val open = {
			service.play(media)
			advanceUntilIdle()
			publish(Player.State.Status.Buffering, 0)
		}
		MediaLib.setPosition(media, 266_000, 600_000)

		// Hangs while starting: paused, sought and stopped, replaced by another media.
		open()
		service.pause()
		publish(Player.State.Status.Buffering, 0)
		service.stop()
		assertEquals(266_000L, MediaLib.position(media))
		open()
		service.seekTo(1_000)
		service.play(SavedMedia("saved-pos2.mp4"))
		advanceUntilIdle()
		assertEquals(266_000L, MediaLib.position(media))

		// Fails to start.
		open()
		assertEquals(266_000L, player.items.last().startMs)
		player.fail()
		advanceUntilIdle()
		player.fail()
		advanceUntilIdle()
		service.stop()
		assertEquals(266_000L, MediaLib.position(media))

		// Started: saved while buffering too, but not when a seek or a reopening hangs at an unknown position.
		open()
		publish(Player.State.Status.Playing, 270_000)
		publish(Player.State.Status.Buffering, 272_000)
		service.pause()
		assertEquals(272_000L, MediaLib.position(media))
		publish(Player.State.Status.Buffering, 0)
		service.stop()
		assertEquals(272_000L, MediaLib.position(media))

		// Back at the start on purpose.
		open()
		publish(Player.State.Status.Playing, 272_000)
		publish(Player.State.Status.Paused, 0)
		service.stop()
		assertEquals(0L, MediaLib.position(media))
	}

	@Test
	fun playCancelsPendingAdvance() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		service.play(Dir.tracks[0])
		advanceUntilIdle()
		player.state.value = player.state.value.copy(status = Player.State.Status.Ended)
		dispatcher.scheduler.runCurrent()
		service.play(Dir.tracks[0])
		advanceUntilIdle()
		assertEquals(listOf("file:///a.mp3", "file:///a.mp3"), player.opened)
		assertSame(Dir.tracks[0], service.current.value)
	}

	@Test
	fun staleEndedIgnored() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		service.play(Dir.tracks[0])
		advanceUntilIdle()
		player.play()
		val stale = player.state.value.copy(status = Player.State.Status.Ended)
		service.stop()
		service.play(Dir.tracks[0])
		advanceUntilIdle()
		val current = player.state.value
		// The end of the previous run of the same uri arrives late: not this run's.
		player.state.value = stale
		advanceUntilIdle()
		assertSame(Dir.tracks[0], service.current.value)
		assertEquals(listOf("file:///a.mp3", "file:///a.mp3"), player.opened)
		player.state.value = current
		player.play()
		player.end()
		advanceUntilIdle()
		assertEquals("file:///b.mp3", player.opened.last())
	}

	private fun TestScope.failures(service: PlaybackService) = mutableListOf<PlaybackFailure>().also { list ->
		backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { service.failures.collect { list += it } }
	}

	@Test
	fun replacedOpeningDoesNotReportFailure() = runTest(dispatcher) {
		val service = PlaybackService(PlayerFactory { FakePlayer() }).also(services::add)
		val failures = failures(service)
		val next = SlowMedia("same.mp4")
		val first = object : Playable by next {
			override suspend fun url(): String = withContext(NonCancellable) {
				delay(500)
				error("replaced")
			}
		}
		service.play(first)
		runCurrent()
		service.play(next)
		advanceUntilIdle()
		assertSame(next, service.current.value)
		assertTrue(failures.isEmpty())
	}

	@Test
	fun latestOpeningFailureWins() = runTest(dispatcher) {
		Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
		val service = PlaybackService(PlayerFactory { FakePlayer() }).also(services::add)
		val failures = mutableListOf<PlaybackFailure>()
		backgroundScope.launch { service.failures.collect { failures += it } }
		runCurrent()
		// Both openings fail before the collector runs again.
		val first = object : Playable by SavedMedia("first.mp4") {
			override suspend fun headers(): Map<String, String> = error("headers")
		}
		val last = object : Playable by SavedMedia("last.mp4") {
			override suspend fun skips(): List<LongRange> = error("ranges")
		}
		service.play(first)
		service.play(last)
		runCurrent()
		assertSame(last, failures.single().media)
		assertTrue(failures.single().opening)
	}

	@Test
	fun errorsRetriedOnceAndManualRetryResumes() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val failures = failures(service)
		service.open("http://host/v.mp4", 12_000)
		runCurrent()
		// Failed before reaching the start: reopened there, never stopped and seeked.
		player.fail()
		runCurrent()
		assertEquals(listOf("open", "open"), player.events)
		assertEquals(12_000L, player.items.last().startMs)
		assertTrue(failures.isEmpty())
		// Retried once: the next error stays.
		player.fail()
		runCurrent()
		assertEquals(2, player.items.size)
		assertEquals(Player.State.Status.Error, service.state.value.status)
		assertEquals("failed", service.state.value.error)
		assertSame(service.current.value, failures.single().media)
		assertFalse(failures.single().opening)

		// Played on, an unrecoverable error stays; retry resumes at the position.
		service.retry()
		player.state.value = player.state.value.copy(status = Player.State.Status.Playing, positionMs = 30_000)
		runCurrent()
		player.fail(PlayerError(PlayerError.Domain.Source, message = "gone"))
		runCurrent()
		assertEquals(3, player.items.size)
		assertEquals(2, failures.size)
		service.retry()
		assertEquals(30_000L, player.items.last().startMs)
		assertEquals(emptyList(), player.seeks)
	}

	@Test
	fun undecodableMediaSkipped() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val failures = failures(service)
		val codec = PlayerError(PlayerError.Domain.Codec, message = "no decoder")
		service.play(Dir.tracks[0])
		advanceUntilIdle()
		player.fail(codec)
		advanceUntilIdle()
		assertEquals("file:///b.mp3", player.opened.last())
		assertTrue(failures.isEmpty())
		// Retrying the same item supersedes its pending codec failure.
		player.fail(codec)
		runCurrent()
		service.retry()
		advanceUntilIdle()
		assertTrue(failures.isEmpty())
		// The last one stays failed, never ended.
		player.fail(codec)
		advanceUntilIdle()
		assertEquals(3, player.items.size)
		assertSame(Dir.tracks.last(), failures.single().media)
		assertFalse(failures.single().opening)
		assertEquals(false, service.ended.value)
		assertEquals(Player.State.Status.Error, service.state.value.status)
	}

	@Test
	fun skipsOncePerOpening() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		val media = SavedMedia("skip.mp4", ranges = listOf(1_000L..3_000L, 5_000L..9_000L))
		service.play(media, 1_500)
		runCurrent()
		player.play()
		runCurrent()
		assertEquals(listOf(3_000L), player.seeks)
		service.seekTo(1_000)
		runCurrent()
		assertEquals(listOf(3_000L, 1_000L), player.seeks)

		player.pause()
		player.state.value = player.state.value.copy(positionMs = 5_500, durationMs = 8_000)
		advanceTimeBy(5_000)
		assertEquals(2, player.seeks.size)
		player.play()
		runCurrent()
		assertEquals(listOf(3_000L, 1_000L, 8_000L), player.seeks)
		service.stop()
		service.play(media, 1_000)
		runCurrent()
		player.play()
		runCurrent()
		assertEquals(listOf(3_000L, 1_000L, 8_000L, 3_000L), player.seeks)
		service.stop()
	}

	@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
	@Test
	fun skipTimerUsesFractionalSpeed() = runTest(dispatcher) {
		val player = FakePlayer()
		// Position advances between state emissions, as on a player supporting extrapolation.
		val timed = object : Player by player {
			override val state = object : StateFlow<Player.State> by player.state {
				override val value: Player.State
					get() = player.state.value.run { copy(positionMs = (testScheduler.currentTime * speed).toLong()) }
			}
		}
		val service = PlaybackService(PlayerFactory { timed }).also(services::add)
		service.play(SavedMedia("speed.mp4", ranges = listOf(1_000L..2_000L)), 0)
		runCurrent()
		player.setSpeed(1.5f)
		player.play()
		advanceTimeBy(667)
		assertTrue(player.seeks.isEmpty())
		runCurrent()
		assertEquals(listOf(2_000L), player.seeks)
	}

	@Test
	fun skipDoesNotSeekPendingOrNextMedia() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		service.play(SavedMedia("first.mp4", ranges = listOf(500L..2_000L)), 0)
		runCurrent()
		player.play()
		runCurrent()
		service.play(SlowMedia("next.mp4"), 600)
		player.state.value = player.state.value.copy(positionMs = 500)
		advanceTimeBy(1_000)
		assertEquals(1, player.items.size)
		runCurrent()
		assertEquals(600L, player.items.last().startMs)
		player.play()
		runCurrent()
		assertTrue(player.seeks.isEmpty())
	}

	@Test
	fun adoptedSkipsSurviveCastHandover() = runTest(dispatcher) {
		val remote = FakePlayer()
		val caster = FakeCaster(remote)
		val service = PlaybackService(PlayerFactory { FakePlayer() }, caster = caster).also(services::add)
		val media = SavedMedia("adopt.mp4", ranges = listOf(0L..1_000L, 2_000L..4_000L))
		val preview = FakePlayer()
		preview.open(MediaItem(media.url()))
		preview.play()
		service.adopt(preview, media, emptyMap())
		runCurrent()
		assertEquals(listOf(1_000L), preview.seeks)
		caster.cast(DEVICE)
		runCurrent()
		remote.play()
		remote.state.value = remote.state.value.copy(positionMs = 0)
		runCurrent()
		assertTrue(remote.seeks.isEmpty())
		remote.state.value = remote.state.value.copy(positionMs = 2_000)
		runCurrent()
		assertEquals(listOf(4_000L), remote.seeks)
	}

	@Test
	fun seekAndSelectionWhileOpeningStartTheMedia() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		service.play(SlowMedia("slow.mp4"))
		runCurrent()
		assertEquals(emptyList(), player.events)
		service.seekTo(7_000)
		service.setAudioTrack(1)
		service.setSubTracks(E0)
		advanceUntilIdle()
		// Not dropped: opened with them.
		val item = player.items.single()
		assertEquals(7_000L, item.startMs)
		assertEquals(TrackSelection(audioTrack = 1, subPrimary = E0), item.selection)
		assertEquals(listOf("open"), player.events)
	}

	@Test
	fun adoptSwapsRolesKeepingPlayersMediaAndHeaders() = runTest(dispatcher) {
		val main = FakePlayer()
		val service = PlaybackService(PlayerFactory { main }).also(services::add)
		service.play(SubMedia("http://host"))
		advanceUntilIdle()
		val uri = "http://other/live.m3u8"
		val preview = FakePlayer()
		preview.setMaxBitrate(PREVIEW_MAX_BITRATE)
		preview.open(MediaItem(uri, mapOf("B" to "2"), selection = PREVIEW_SELECTION))
		val media = me.aap.fermata.media.ExternalMedia(uri)

		assertSame(main, service.adopt(preview, media, mapOf("B" to "2")))
		assertSame(preview, service.localPlayer.value)
		assertSame(media, service.current.value)
		assertEquals(mapOf("B" to "2"), service.activeHeaders)
		// Neither reopened nor released: the adopted one plays with audio, the demoted one muted, capped, no subtitles.
		assertEquals(1 to 1, preview.items.size to main.items.size)
		assertEquals(false, main.released)
		assertEquals(0 to 0, preview.state.value.audioTrack to preview.maxBitrate)
		assertEquals(-1 to PREVIEW_MAX_BITRATE, main.state.value.audioTrack to main.maxBitrate)
		assertEquals(null to null, main.state.value.subTrack to main.state.value.subTrack2)
		service.pause()
		assertEquals("pause", preview.events.last())
		assertEquals(Player.State.Status.Paused, service.state.value.status)
	}

	@Test
	fun adoptRestoresExternalSubtitles() = runTest(dispatcher) {
		val service = PlaybackService(PlayerFactory { FakePlayer() }).also(services::add)
		val media = SubMedia("http://other")
		val preview = FakePlayer()
		preview.open(MediaItem("http://other/sub.mp4", SubMedia.HEADERS, selection = PREVIEW_SELECTION))
		service.adopt(preview, media, SubMedia.HEADERS)
		advanceUntilIdle()
		assertEquals(
			listOf("addsub:http://other/de.vtt", "addsub:http://other/en.vtt"),
			preview.events.filter {
				it.startsWith("addsub:")
			}
		)
		assertEquals(listOf(SubMedia.HEADERS, SubMedia.HEADERS), preview.addedHeaders)
	}

	@Test
	fun adoptWhileCastingKeepsLocalPlayer() = runTest(dispatcher) {
		val local = FakePlayer()
		val remote = FakePlayer()
		val caster = FakeCaster(remote)
		val service = PlaybackService(PlayerFactory { local }, caster = caster).also(services::add)
		service.open("http://host/v.mp4")
		caster.cast(DEVICE)
		runCurrent()
		assertSame(remote, service.remotePlayer.value)
		val preview = FakePlayer()
		val media = me.aap.fermata.media.ExternalMedia("http://other/live.m3u8")

		assertSame(preview, service.adopt(preview, media, emptyMap()))
		assertSame(local, service.localPlayer.value)
		assertTrue(preview.events.isEmpty())
		service.stop()
		assertEquals("stop", remote.events.last())
		service.open("http://host/w.mp4")
		advanceUntilIdle()
		assertEquals("http://host/w.mp4", remote.opened.last())
		caster.cast(null)
		runCurrent()
		assertNull(service.remotePlayer.value)
		assertEquals(false, local.released)
		assertTrue(remote.released)
	}

	/** Resolves its url slowly: the open is pending meanwhile. */
	private class SlowMedia(override val name: String) : me.aap.fermata.media.Playable {
		override val parent: Browsable get() = ExternalMediaProvider

		override suspend fun url(): String {
			delay(1_000)
			return "file:///$name"
		}
	}

	private object Dir : Browsable {
		override val name = "dir"
		override val parent: Browsable get() = ExternalMediaProvider
		val tracks = listOf("a.mp3", "b.mp3").map(::Track)

		// Keeps the advance pending for a while.
		override suspend fun children(): List<Track> {
			delay(1_000)
			return tracks
		}
	}

	private class Track(override val name: String) : me.aap.fermata.media.Playable {
		override val parent: Browsable get() = Dir

		override suspend fun url() = "file:///$name"
	}

	@Test
	fun timelinePosition() {
		val t = Timeline(0, 10_000, "", 1_000, 2_000, 2f, true, false)
		assertEquals(1_200, t.position(2_100))
		assertEquals(1_000, t.copy(running = false).position(5_000))
		assertEquals(2_500, t.copy(anchorTime = 5_000).position(2_500))
	}

	/**
	 * Unconfined Main, as Android's `Main.immediate` runs state collectors inline on the main thread,
	 * while a [StandardTestDispatcher] delivers the state later, as the async GStreamer player does.
	 */
	private fun focusTest(
		status: Player.State.Status = Player.State.Status.Playing,
		main: TestDispatcher = UnconfinedTestDispatcher(),
		block: suspend TestScope.(PlaybackService, FakePlayer, FakeFocus) -> Unit
	) {
		Dispatchers.setMain(main)
		runTest(main) {
			val p = FakePlayer()
			val focus = FakeFocus()
			val service = PlaybackService(PlayerFactory { p }, focus).also(services::add)
			service.open("audio.mp3")
			service.resume()
			p.state.value = p.state.value.copy(status = status)
			advanceUntilIdle()
			p.events.clear()
			block(service, p, focus)
		}
	}

	@Test
	fun transientLossResumesOnGain() = focusTest { _, player, focus ->
		focus.fire(AudioFocus.Change.LossTransient)
		assertEquals(Player.State.Status.Paused, player.state.value.status)
		focus.fire(AudioFocus.Change.Gain)
		assertEquals(listOf("pause", "play"), player.events)
	}

	@Test
	fun transientLossWhileBufferingResumesOnGain() = focusTest(Player.State.Status.Buffering) { _, player, focus ->
		focus.fire(AudioFocus.Change.LossTransient)
		assertEquals(Player.State.Status.Paused, player.state.value.status)
		focus.fire(AudioFocus.Change.Gain)
		assertEquals(listOf("pause", "play"), player.events)
	}

	@Test
	fun userPauseOrStopIsNotResumedOnGain() {
		val acts = listOf<(PlaybackService) -> Unit>(PlaybackService::pause, { it.setSpeed(0f) }, PlaybackService::stop)
		listOf({ UnconfinedTestDispatcher() }, { StandardTestDispatcher() }).forEach { main ->
			acts.forEach { act ->
				focusTest(main = main()) { service, player, focus ->
					focus.fire(AudioFocus.Change.LossTransient)
					advanceUntilIdle()
					act(service)
					// Before the async player publishes the stop.
					focus.fire(AudioFocus.Change.Gain)
					assertTrue("play" !in player.events, "${player.events}")
				}
			}
		}
	}

	@Test
	fun archiveSeek() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }) { NOW }.also(services::add)
		service.play(FakeArchived)
		advanceUntilIdle()
		assertEquals("http://live", player.opened.last())
		assertEquals(NOW, service.timeline.value?.anchorTime)
		assertEquals(true, service.timeline.value?.live)

		service.seekTime(NOW - 600_000)
		advanceUntilIdle()
		assertEquals("http://arch/${NOW - 605_000}", player.opened.last())
		assertEquals(NOW - 605_000, service.timeline.value?.anchorTime)
		assertEquals(false, service.timeline.value?.live)

		service.seekTime(NOW + 1)
		advanceUntilIdle()
		assertEquals("http://live", player.opened.last())

		service.seekTime(0)
		advanceUntilIdle()
		assertEquals("http://arch/${NOW - DAY - 5_000}", player.opened.last())
	}

	@Test
	fun archiveEnded() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }) { NOW }.also(services::add)
		service.play(FakeArchived, at = NOW - HOUR + 5_000)
		advanceUntilIdle()
		assertEquals("http://arch/${NOW - HOUR}", player.opened.last())

		player.state.value = player.state.value.copy(status = Player.State.Status.Ended)
		advanceUntilIdle()
		assertEquals("http://arch/${NOW - 30 * 60_000 - 5_000}", player.opened.last())

		player.state.value = player.state.value.copy(status = Player.State.Status.Ended)
		advanceUntilIdle()
		assertEquals("http://live", player.opened.last())
	}

	@Test
	fun subtitleScaleAppliedOnPlayAndChange() = runTest(dispatcher) {
		try {
			MediaPrefs.set(null, SubtitleScale, 125)
			val player = FakePlayer()
			val service = PlaybackService(PlayerFactory { player }).also(services::add)
			service.open("http://example/v.mp4")
			advanceUntilIdle()
			assertEquals(listOf(125), player.subtitleScales)

			MediaPrefs.set(null, SubtitleScale, 150)
			advanceUntilIdle()
			assertEquals(listOf(125, 150), player.subtitleScales)
		} finally {
			MediaPrefs.reset(null, SubtitleScale)
		}
	}

	@Test
	fun videoScaleAppliedOnPlayAndChange() = runTest(dispatcher) {
		try {
			MediaPrefs.set(null, VideoScalePref, VideoScale.Fill)
			val player = FakePlayer()
			val service = PlaybackService(PlayerFactory { player }).also(services::add)
			service.open("http://example/v.mp4")
			advanceUntilIdle()
			assertEquals(listOf(VideoScale.Fill), player.videoScales)
			assertEquals(VideoScale.Fill, service.videoScale.value)

			MediaPrefs.set(null, VideoScalePref, VideoScale.Stretch)
			advanceUntilIdle()
			assertEquals(listOf(VideoScale.Fill, VideoScale.Stretch), player.videoScales)
			assertEquals(VideoScale.Stretch, service.videoScale.value)
		} finally {
			MediaPrefs.reset(null, VideoScalePref)
		}
	}

	@Test
	fun setVideoScaleSavedForMedia() = runTest(dispatcher) {
		val media = SavedMedia("scaled.mp4")
		try {
			val player = FakePlayer()
			val service = PlaybackService(PlayerFactory { player }).also(services::add)
			service.play(media)
			advanceUntilIdle()
			service.setVideoScale(VideoScale.Original)
			advanceUntilIdle()
			// The pref change it makes does not apply it again.
			assertEquals(listOf(VideoScale.BestFit, VideoScale.Original), player.videoScales)
			assertEquals(VideoScale.Original, MediaPrefs[media, VideoScalePref])

			service.play(SavedMedia("other.mp4"))
			advanceUntilIdle()
			assertEquals(VideoScale.BestFit, service.videoScale.value)
			service.play(media)
			advanceUntilIdle()
			assertEquals(VideoScale.Original, service.videoScale.value)
			assertEquals(VideoScale.Original, player.videoScales.last())
		} finally {
			MediaPrefs.reset(media, VideoScalePref)
		}
	}

	@Test
	fun setVideoScaleNotSavedForExternalMedia() = runTest(dispatcher) {
		val player = FakePlayer()
		val service = PlaybackService(PlayerFactory { player }).also(services::add)
		service.open("http://example/v.mp4")
		advanceUntilIdle()
		service.setVideoScale(VideoScale.Ratio16x9)
		advanceUntilIdle()
		assertEquals(listOf(VideoScale.BestFit, VideoScale.Ratio16x9), player.videoScales)
		assertEquals(VideoScale.Ratio16x9, service.videoScale.value)
		assertEquals(null, MediaPrefs.own(service.current.value, VideoScalePref))
		assertEquals(VideoScale.BestFit, MediaPrefs[null, VideoScalePref])
	}

	/** Hourly programs, segments start 5 s earlier than requested and end at the program end. */
	private object FakeArchived : Archived {
		override val name = "ch"
		override val parent: Browsable get() = ExternalMediaProvider
		override val live get() = true

		override suspend fun url() = "http://live"

		override suspend fun archiveWindow() = DAY

		override suspend fun program(time: Long) = (time - time % HOUR).let { Span(it, it + HOUR, "P") }

		override suspend fun archive(start: Long) =
			Segment("http://arch/${start - 5_000}", start - 5_000, minOf(program(start).end, NOW))
	}

	private companion object {
		val VTT_TIMES = listOf(1_000L, 5_000L, 30_000L)
		val VTT =
			"WEBVTT\n\n" +
				VTT_TIMES.indices.joinToString("\n\n") { i ->
					"00:00:${VTT_TIMES[i] / 1000}.000 --> 00:00:${VTT_TIMES[i] / 1000 + 1}.000\nc$i"
				}
		const val HOUR = 3_600_000L
		const val DAY = 24 * HOUR
		const val NOW = 1_000 * DAY + 30 * 60_000L
		val E0 = TrackId.embedded(0)
		val E1 = TrackId.embedded(1)
		val AUDIO = listOf(AudioTrack(0, "en", "", ""), AudioTrack(1, "de", "", "Deutsch"))
		val SUBS = listOf(SubTrack(E0, "en", true), SubTrack(E1, "de", true, "Deutsch"))
		val GEN = TrackId.Generated
		val GEN_DE = TrackId.translated(GEN, "de")
		val DEVICE = CastDevice("tv", "TV", "192.0.2.1", 8009, video = true)
	}

	/** Also records the headers of the added subtitle files and whether Whisper ran on the last open. */
	private class FakePlayer : me.aap.fermata.test.FakePlayer() {
		val openedHeaders get() = items.map(MediaItem::headers)
		val addedHeaders = mutableListOf<Map<String, String>>()
		var openedGenerating = false
			private set

		override fun open(item: MediaItem) {
			openedGenerating = generating
			super.open(item)
		}

		override fun addSubTrack(uri: String, lang: String, headers: Map<String, String>, name: String): TrackId {
			addedHeaders += headers
			return super.addSubTrack(uri, lang, headers, name)
		}
	}

	/** Cue logs by media cuesKey and track, shared by the players as the native CueRegistry. */
	private class CueStore : HashMap<String, MutableMap<TrackId, MutableList<SubCue>>>()

	/** Stores the cues of its media in [store]: another player opening the same cuesKey reads them. */
	private class StorePlayer(private val store: CueStore) : me.aap.fermata.test.FakePlayer() {
		private val key get() = items.lastOrNull()?.cuesKey

		override fun addCues(trackId: TrackId, cues: List<SubCue>) {
			store.getOrPut(key ?: return) { mutableMapOf() }.getOrPut(trackId) { mutableListOf() } += cues
			state.value = state.value.copy(cuesVersion = state.value.cuesVersion + 1)
		}

		override fun cues(trackId: TrackId, fromIndex: Int, generation: Long): Player.CueSlice {
			val log = key?.let { store[it]?.get(trackId) } ?: return Player.CueSlice(generation, fromIndex, emptyList())
			return Player.CueSlice(1L, log.size, log.subList(fromIndex.coerceIn(0, log.size), log.size).toList())
		}
	}

	private class FakeCaster(private val remote: Player) : Caster {
		override val devices = MutableStateFlow(emptyList<CastDevice>())
		override val target = MutableStateFlow<CastDevice?>(null)

		override fun discover(enabled: Boolean) = Unit

		override fun cast(device: CastDevice?) {
			target.value = device
		}

		override fun createPlayer(device: CastDevice) = remote
	}

	/** Delivers changes only while held, as the system does. */
	private class FakeFocus : AudioFocus {
		private var onChange: ((AudioFocus.Change) -> Unit)? = null

		override fun request(onChange: (AudioFocus.Change) -> Unit) = true.also { this.onChange = onChange }

		override fun release() {
			onChange = null
		}

		fun fire(change: AudioFocus.Change) = onChange?.invoke(change)
	}

	private class CustomMedia(override val player: Player) : me.aap.fermata.media.Playable {
		override val name = "custom"
		override val parent: Browsable get() = ExternalMediaProvider

		override suspend fun url() = error("unused")
	}
}
