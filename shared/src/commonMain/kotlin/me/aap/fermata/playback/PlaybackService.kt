package me.aap.fermata.playback

import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.charset
import io.ktor.http.isSuccess
import io.ktor.http.takeFrom
import io.ktor.utils.io.charsets.Charsets
import io.ktor.utils.io.core.readText
import io.ktor.utils.io.readBuffer
import kotlin.math.ceil
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.aap.fermata.core.cache.FileCache
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.core.platform.AudioFocus
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.http
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Cue
import me.aap.fermata.media.ExternalMedia
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.MediaSettings
import me.aap.fermata.media.Playable
import me.aap.fermata.media.SubtitleFile
import me.aap.fermata.media.TextTranslate
import me.aap.fermata.media.TrackTranslation
import me.aap.fermata.media.autoTrack
import me.aap.fermata.media.mediaKind
import me.aap.fermata.media.parseCues
import me.aap.fermata.player.AudioLang
import me.aap.fermata.player.AudioSelector
import me.aap.fermata.player.AudioTrackPref
import me.aap.fermata.player.CastDevice
import me.aap.fermata.player.Caster
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerError
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.SubCue
import me.aap.fermata.player.SubLang
import me.aap.fermata.player.SubSelector
import me.aap.fermata.player.SubTrack2Pref
import me.aap.fermata.player.SubTrackPref
import me.aap.fermata.player.SubtitleScale
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.TrackRef
import me.aap.fermata.player.TrackSelection
import me.aap.fermata.player.VideoScale
import me.aap.fermata.player.VideoScalePref
import me.aap.fermata.player.restore
import me.aap.fermata.player.sig
import me.aap.fermata.player.subtitles.AutoSubtitles
import me.aap.fermata.player.subtitles.AutoTranslate
import me.aap.fermata.player.subtitles.GenerateLang
import me.aap.fermata.player.subtitles.LLM_LANGUAGES
import me.aap.fermata.player.subtitles.OPUS_MT
import me.aap.fermata.player.subtitles.SubtitlesLangs
import me.aap.fermata.player.subtitles.SubtitlesLookahead
import me.aap.fermata.player.subtitles.TranslateLang
import me.aap.fermata.player.subtitles.TranslateSrcLang
import me.aap.fermata.player.subtitles.TranslatorEngine
import me.aap.fermata.player.subtitles.defaultTranslateLang
import me.aap.fermata.player.subtitles.ensureTranslationModels
import me.aap.fermata.player.subtitles.generateWhisperSubtitles
import me.aap.fermata.player.subtitles.iso639
import me.aap.fermata.player.subtitles.opusMtModels
import me.aap.fermata.player.subtitles.translationModels
import me.aap.fermata.player.subtitles.translationRoute
import me.aap.fermata.player.subtitles.translatorEngine
import me.aap.fermata.player.text
import okio.Path.Companion.toPath

/** Multi-view previews play muted, without subtitles or Whisper, at most at this bitrate. */
const val PREVIEW_MAX_BITRATE = 1_500_000

/** The selection of a multi-view preview: audio deselected. */
val PREVIEW_SELECTION = TrackSelection(audioTrack = -1)

class PlaybackFailure(val media: Playable, val opening: Boolean)

/**
 * [translate] translates the text subtitle tracks, after [ensureModels] has fetched the models of the language pair;
 * [subtitleCache] keeps the translations of the external ones. The media moves to a [caster] target's player and back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackService(
	playerFactory: PlayerFactory,
	private val audioFocus: AudioFocus = AudioFocus.None,
	private val caster: Caster? = null,
	private val translate: TextTranslate = { _, _, _, _, _ -> error("No translator") },
	private val ensureModels: suspend (
		engine: TranslatorEngine,
		src: String,
		tgt: String,
		onProgress: (Int) -> Unit
	) -> Boolean = ::ensureTranslationModels,
	private val subtitleCache: FileCache? = null,
	clock: () -> Long = { Clock.System.now().toEpochMilliseconds() }
) {
	private val _localPlayer = MutableStateFlow(playerFactory.create())

	/** The player of the media without their own [Playable.player]; [adopt] swaps it. */
	val localPlayer: StateFlow<Player> = _localPlayer.asStateFlow()

	/** The current [localPlayer]. */
	val player: Player get() = _localPlayer.value
	private val _remotePlayer = MutableStateFlow<Player?>(null)

	/** The [caster] target's player: it plays the media instead of the [localPlayer] while set. */
	val remotePlayer: StateFlow<Player?> = _remotePlayer.asStateFlow()

	// Plays the media without their own Playable.player.
	private val mediaPlayer: Player get() = _remotePlayer.value ?: player
	private val active = MutableStateFlow(player)

	/** The [Playable.player] of the current media, null for the [localPlayer] and [remotePlayer]. */
	val customPlayer: Player? get() = active.value.takeUnless { it === player || it === _remotePlayer.value }

	/** State of the active player: the [customPlayer], else the [remotePlayer], else the [localPlayer]. */
	val state: StateFlow<Player.State> = ActiveState(active)

	private val _current = MutableStateFlow<Playable?>(null)
	val current: StateFlow<Playable?> = _current.asStateFlow()
	private val _reopened = MutableSharedFlow<Playable>(extraBufferCapacity = 1)

	/** Emitted when [play] or [open] targets the already-current media, so the UI can bring its player back. */
	val reopened: SharedFlow<Playable> = _reopened.asSharedFlow()
	private val _kind = MutableStateFlow(MediaKind.Video)

	/** Kind of [current]: an audio extension is final, otherwise the tracks reported for it decide. */
	val kind: StateFlow<MediaKind> = _kind.asStateFlow()
	private val _ended = MutableStateFlow(false)

	/** The last track of [current]'s parent ended; an earlier one advances to the next instead. */
	val ended: StateFlow<Boolean> = _ended.asStateFlow()
	private val _failures =
		MutableSharedFlow<PlaybackFailure>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

	/** Opening or playback failed without a retry or a next item. */
	val failures: SharedFlow<PlaybackFailure> = _failures.asSharedFlow()
	private val _whisperProgress = MutableStateFlow<Int?>(null)
	val whisperProgress: StateFlow<Int?> = _whisperProgress.asStateFlow()
	private val _translateProgress = MutableStateFlow<Int?>(null)

	/** Translation model download progress. */
	val translateProgress: StateFlow<Int?> = _translateProgress.asStateFlow()
	private val _translationError = MutableStateFlow<String?>(null)
	val translationError: StateFlow<String?> = _translationError.asStateFlow()
	private val _videoScale = MutableStateFlow(VideoScale.BestFit)
	val videoScale: StateFlow<VideoScale> = _videoScale.asStateFlow()
	private val _subtitles = MutableStateFlow(NO_CUES)

	/**
	 * Cues of the primary and secondary subtitle tracks sorted by start: every cue the player stored, kept across seeks
	 * and track switches; reset on a new media or a replaced track.
	 */
	val subtitles: StateFlow<List<List<SubCue>>> = _subtitles.asStateFlow()

	// Cues read so far per track of the active player's media.
	private val trackCues = HashMap<TrackId, TrackCues>()
	private var cuesOf: CuesKey? = null

	// External subtitles of the current media and their player tracks.
	private var activeSubtitles = emptyList<SubtitleFile>()
	private var extFiles = emptyMap<TrackId, SubtitleFile>()
	private val skips = MutableStateFlow<List<LongRange>>(emptyList())
	private var translation: Translation? = null
		set(value) {
			field = value
			_translateSource.value = value?.src
		}
	private val _translateSource = MutableStateFlow<TrackId?>(null)

	/** Source of the shown translation: [TrackId.Generated] or a text track, null = none. */
	val translateSource: StateFlow<TrackId?> = _translateSource.asStateFlow()

	// Translation of a text track: the job preparing or running it, the translation of an external one.
	private var translateJob: Job? = null
	private var trackTranslation: TrackTranslation? = null
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
	private val translateScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
	private var openJob: Job? = null
	private var whisperJob: Job? = null
	private var trackJob: Job? = null
	private var audioPicked = false
	private var subPicked = false
	private var subsDone = false
	private var advanceJob: Job? = null
	private var kindResolved = false
	private var whisperVersion = 0

	// The media player's media. Pending from play until opened: seeks and selections change it meanwhile.
	private var item = MediaItem("")
	private var pending = false

	/** HTTP headers of the media player's media. */
	val activeHeaders: Map<String, String> get() = item.headers

	// States of the media player's current media have an epoch from mediaEpoch on; doneEpoch ended or failed.
	private var mediaEpoch = Long.MAX_VALUE
	private var doneEpoch = -1L
	private var retried = false
	private var lastSavedBucket = -1L
	private var focused = false
	private var resumeOnFocus = false
	private val archive = ArchiveTimeline(scope, ::reopen, clock)

	/** Non-null while an [Archived] media is played and its EPG program is known. */
	val timeline: StateFlow<Timeline?> = archive.timeline

	// The active player's own state: unlike [state], it reaches the collectors with no lag behind the player's cues.
	private val playerState = active.flatMapLatest { it.state }.distinctUntilChanged()

	init {
		scope.launch {
			MediaPrefs.changes.collect {
				when (it) {
					SubtitleScale -> mediaPlayer.setSubtitleScale(MediaPrefs[_current.value, SubtitleScale])

					// setVideoScale has applied it already.
					VideoScalePref -> {
						val s = MediaPrefs[_current.value, VideoScalePref]
						if (s != _videoScale.value) applyVideoScale(s)
					}
				}
			}
		}
		scope.launch {
			// The active player: another one may own the focus.
			val remote = _remotePlayer.map { it != null }.distinctUntilChanged()
			combine(
				playerState.map {
					it.status
				}.distinctUntilChanged(),
				remote,
				active
			) { s, r, _ -> syncAudioFocus(s, r) }.collect()
		}
		caster?.let { c -> scope.launch { c.target.collect(::handOver) } }
		scope.launch {
			playerState.collect { s ->
				val media = current.value ?: return@collect
				if (customPlayer != null || s.epoch < mediaEpoch) return@collect
				if (!kindResolved && s.status in SAVED_STATUSES && (s.audioTracks.isNotEmpty() || s.videoTracks.isNotEmpty())) {
					kindResolved = true
					if (s.videoTracks.isEmpty()) _kind.value = MediaKind.Audio
				}
				val end = s.status == Player.State.Status.Ended
				if (s.status == Player.State.Status.Playing) retried = false
				if ((end || s.status == Player.State.Status.Error) && s.epoch == doneEpoch) return@collect
				if (s.status == Player.State.Status.Error) return@collect onError(media, s)
				if (end) doneEpoch = s.epoch
				if (archive.onState(s) && end) return@collect
				if (end) {
					savePosition(media, s.durationMs)
					advance(media)
				} else if (s.status in SAVED_STATUSES) {
					val pos = s.currentPositionMs()
					val bucket = pos / 5_000L
					if (pos > 0L && bucket != lastSavedBucket) {
						MediaLib.setPosition(media, pos, s.durationMs)
						lastSavedBucket = bucket
					}
				}
			}
		}
		scope.launch {
			playerState
				.map { it.translationMissing }
				.distinctUntilChanged()
				.filterNotNull()
				.collect(::fetchTranslationModels)
		}
		scope.launch {
			active
				.flatMapLatest { p -> p.state.map { CuesKey(p, it.epoch, it.cuesVersion, it.subTrack, it.subTrack2) } }
				.distinctUntilChanged()
				.collect(::readCues)
		}
		scope.launch {
			// A handover can replace the player with one reporting an identical state.
			combine(playerState, skips, active) { _, ranges, _ -> ranges }
				.distinctUntilChanged { a, b -> a.isEmpty() && b.isEmpty() }
				.collectLatest { ranges ->
					if (ranges.isEmpty()) return@collectLatest
					val media = current.value ?: return@collectLatest
					val p = active.value
					var i = -1
					while (current.value === media && active.value === p && skips.value == ranges) {
						val s = p.state.value
						if (
							pending || customPlayer != null || s.status != Player.State.Status.Playing ||
							s.epoch < mediaEpoch || s.seekTargetMs != null || !(s.speed > 0)
						) {
							return@collectLatest
						}
						val pos = s.currentPositionMs()
						if (i < 0 || pos >= ranges[i].last) {
							i = ranges.indexOfFirst { it.last - pos > 150 }
							if (i < 0) return@collectLatest
						}
						val range = ranges[i]
						if (pos < range.first) {
							delay(ceil((range.first - pos) / s.speed.toDouble()).toLong())
						} else {
							// No suspension between consuming the range and seeking: the update cancels this timer.
							skips.value = ranges.toMutableList().apply { removeAt(i) }
							p.seekTo(if (s.durationMs > 0) minOf(range.last, s.durationMs) else range.last)
							return@collectLatest
						}
					}
				}
		}
		// Every seek path (service, skip, media session, car) publishes the target.
		scope.launch {
			playerState
				.map { it.seekTargetMs }
				.distinctUntilChanged()
				.filterNotNull()
				.collect { trackTranslation?.prioritize(it) }
		}
	}

	private fun syncAudioFocus(status: Player.State.Status, remote: Boolean) {
		// Paused keeps the focus only to resume after a transient loss, else the car resumes the focus holder.
		val paused = status == Player.State.Status.Paused && !resumeOnFocus
		if (remote || paused || status !in ACTIVE_STATUSES || active.value.ownFocus) {
			releaseAudioFocus()
		} else if (status == Player.State.Status.Playing && !focused) {
			focused = audioFocus.request(::onAudioFocus)
			if (!focused) pause()
		}
	}

	private fun onAudioFocus(change: AudioFocus.Change) {
		when (change) {
			AudioFocus.Change.Gain -> {
				if (resumeOnFocus) resume()
			}

			// The speech recognizer takes the transient focus while listening. The focus is kept, else Android Auto mutes the speech.
			AudioFocus.Change.LossTransient -> {
				val s = state.value
				if ((s.isPlaying || s.status == Player.State.Status.Buffering) && !s.listening) pause(true)
			}

			AudioFocus.Change.Loss -> {
				releaseAudioFocus()
				pause()
			}
		}
	}

	private fun releaseAudioFocus() {
		resumeOnFocus = false
		if (focused) audioFocus.release()
		focused = false
	}

	/** Plays the next media of [media]'s parent, or reports [ended] after the last one. */
	private fun advance(media: Playable, end: Boolean = true) {
		val p = mediaPlayer
		val epoch = doneEpoch
		advanceJob =
			scope.launch {
				val next = MediaLib.adjacent(media, true)
				if (!isActive || _current.value !== media) return@launch
				// Retry and handover reopen the same media while the next item is being looked up.
				if (!end) {
					if (p !== mediaPlayer || epoch < mediaEpoch) return@launch
					val s = p.state.value
					if (s.epoch != epoch || s.status != Player.State.Status.Error) return@launch
				}
				if (next != null) {
					play(next)
				} else if (end) {
					MediaLib.reshuffle()
					_ended.value = true
				} else {
					_failures.tryEmit(PlaybackFailure(media, opening = false))
				}
			}
	}

	/** Retries a recoverable (network) error once, skips media the player cannot decode in a playlist. */
	private fun onError(media: Playable, s: Player.State) {
		val e = s.errorInfo
		doneEpoch = s.epoch
		if (e?.recoverable == true && !retried) {
			retried = true
			retry()
		} else if (e?.domain == PlayerError.Domain.Codec && !media.live) {
			advance(media, end = false)
		} else {
			_failures.tryEmit(PlaybackFailure(media, opening = false))
		}
	}

	/** [at] is the real epoch ms to play an [Archived] media from. */
	fun play(media: Playable, positionMs: Long? = null, at: Long? = null) {
		val status = state.value.status
		if (at == null && _current.value?.id == media.id && status in ACTIVE_STATUSES) {
			_reopened.tryEmit(media)
			return
		}
		saveCurrentPosition()
		cancelWhisper()
		openJob?.cancel()
		archive.reset()
		mediaEpoch = Long.MAX_VALUE
		retried = false
		lastSavedBucket = -1L
		val custom = media.player
		activate(custom ?: mediaPlayer)
		if (custom != null) {
			item = MediaItem("")
			pending = false
			setCurrent(media)
			MediaLib.setLast(media)
			MediaLib.flush()
			custom.play()
			return
		}
		item =
			MediaItem("", startMs = positionMs ?: if (at == null && media.provider.persistent) MediaLib.position(media) else 0L)
		// At once, not on the first position save: the list marks the new track without a lag.
		if (media.provider.persistent) MediaLib.setLast(media)
		pending = true
		setCurrent(media)
		openJob =
			prepare(media) {
				// Remote receivers show it: a part of the opened item.
				val meta = async { MediaLib.meta(media) }
				val url =
					((media as? Archived)?.let { archive.start(it, at) } ?: media.url()).let {
						if ("://" in it) it else "file://$it"
					}
				val headers = media.headers()
				val subtitles = media.subtitles()
				val ranges = media.skips()
				val m = meta.await()
				if (!isActive || _current.value !== media) return@prepare
				Log.i { "Playing $url" }
				activeSubtitles = subtitles
				skips.value = ranges
				mediaPlayer.setSubtitleScale(MediaPrefs[media, SubtitleScale])
				applyVideoScale(MediaPrefs[media, VideoScalePref])
				openItem(item.copy(uri = url, headers = headers, meta = m, cuesKey = url))
				addSubtitles()
				restoreTracks(media)
			}
	}

	private fun prepare(media: Playable, block: suspend CoroutineScope.() -> Unit) = scope.launch {
		try {
			coroutineScope(block)
		} catch (e: Exception) {
			if (e is CancellationException) throw e
			Log.w(e) { "Failed to open ${media.id}" }
			if (isActive && _current.value === media) _failures.tryEmit(PlaybackFailure(media, opening = true))
		}
	}

	fun open(uri: String, positionMs: Long = 0L, headers: Map<String, String> = emptyMap()) {
		val media = ExternalMedia(uri)
		val full = if ("://" in uri) uri else "file://$uri"
		if (_current.value?.id == media.id && item.uri == full && state.value.status in ACTIVE_STATUSES) {
			_reopened.tryEmit(media)
			return
		}
		saveCurrentPosition()
		cancelWhisper()
		openJob?.cancel()
		openJob = null
		archive.reset()
		activate(mediaPlayer)
		setCurrent(media)
		retried = false
		lastSavedBucket = -1L
		Log.i { "Opening $full" }
		mediaPlayer.setSubtitleScale(MediaPrefs[media, SubtitleScale])
		applyVideoScale(MediaPrefs[media, VideoScalePref])
		openItem(MediaItem(full, headers, positionMs))
		restoreTracks(media)
	}

	/** Opens [next] on the [mediaPlayer] as the current media's item. */
	private fun openItem(next: MediaItem, previous: Player.State? = null) {
		val p = mediaPlayer
		// A station URL is stable, but each connection starts a different subtitle timeline at zero.
		val network = "://" in next.uri && !next.uri.startsWith("file://", ignoreCase = true) &&
			Vfs.of(next.uri) === Vfs.local // Files on a remote file system have a stable timeline.
		val fresh = current.value?.live == true || previous?.live == true ||
			(network && (previous == null || (!previous.seekable && previous.durationMs <= 0)))
		item = if (fresh) next.copy(cuesKey = "session:${Uuid.random()}") else next
		pending = false
		mediaEpoch = p.state.value.epoch + 1
		if (!item.selection.fromGenerated) stopWhisper()
		p.open(item)
	}

	/**
	 * Moves the current media to [device]'s player, or back to the local one when null: reopened where it was, with its
	 * selection, subtitles, Whisper and translation, and its cuesKey, so the new player finds the cues stored so far.
	 */
	private fun handOver(device: CastDevice?) {
		val prev = _remotePlayer.value
		if (prev == null && device == null) return
		val from = mediaPlayer
		val s = from.state.value
		val media =
			current.value?.takeIf {
				customPlayer == null && !pending && item.uri.isNotEmpty() && s.epoch >= mediaEpoch &&
					s.status != Player.State.Status.Idle && s.status != Player.State.Status.Ended
			}
		val pos = media?.let(::resumePosition) ?: 0L
		saveCurrentPosition()
		// Stops the old player's translation too.
		cancelWhisper()
		mediaEpoch = Long.MAX_VALUE
		doneEpoch = -1L
		retried = false
		from.stop()
		prev?.release()
		val next = device?.let { caster?.createPlayer(it) }
		_remotePlayer.value = next
		val to = mediaPlayer
		if (active.value === from) active.value = to
		Log.i { "Playback moved to ${device?.name ?: "this device"}" }
		if (media == null) return
		to.setSubtitleScale(MediaPrefs[media, SubtitleScale])
		openItem(item.copy(startMs = pos), s)
		if (s.status == Player.State.Status.Paused) to.pause()
		addSubtitles()
		restoreTracks(media)
	}

	/** Where to reopen the current [media]: live and archive streams restart at their live edge or segment. */
	private fun resumePosition(media: Playable): Long {
		val s = mediaPlayer.state.value
		return if (!media.live && archive.timeline.value == null) {
			s.currentPositionMs().takeIf { s.epoch >= mediaEpoch && it > 0L } ?: item.startMs
		} else {
			0L
		}
	}

	/**
	 * Makes [candidate], a preview playing [media] with [headers], the [localPlayer] without reopening it, and returns
	 * the previous one demoted to a preview: no audio, a capped bitrate, no subtitles or Whisper. While casting, returns
	 * [candidate] unchanged.
	 */
	fun adopt(candidate: Player, media: Playable?, headers: Map<String, String>): Player {
		val prev = player
		if (candidate === prev) return prev
		// Casting: the media is on the remote player, the local one must stay.
		if (_remotePlayer.value != null) return candidate
		saveCurrentPosition()
		// Stops the translation of the previous player too.
		cancelWhisper()
		openJob?.cancel()
		archive.reset()
		val custom = customPlayer
		prev.generateSubtitles("", "", "", false, 0)
		prev.select(PREVIEW_SELECTION)
		prev.setMaxBitrate(PREVIEW_MAX_BITRATE)
		val s = candidate.state.value
		mediaEpoch = Long.MAX_VALUE
		_localPlayer.value = candidate
		active.value = candidate
		custom?.release()
		val m = media ?: ExternalMedia(s.uri)
		setCurrent(m)
		item = MediaItem(s.uri, headers)
		pending = false
		mediaEpoch = s.epoch
		doneEpoch = -1L
		retried = false
		lastSavedBucket = -1L
		candidate.setMaxBitrate(0)
		candidate.select(item.selection)
		candidate.setSubtitleScale(MediaPrefs[m, SubtitleScale])
		applyVideoScale(MediaPrefs[m, VideoScalePref], candidate)
		// The preview had no external subtitles: added before the tracks are restored, as on play.
		openJob =
			prepare(m) {
				val subtitles = m.subtitles()
				val ranges = m.skips()
				if (!isActive || _current.value !== m) return@prepare
				activeSubtitles = subtitles
				skips.value = ranges
				addSubtitles()
				restoreTracks(m)
			}
		return prev
	}

	private fun setCurrent(media: Playable?) {
		val same = media != null && _current.value?.id == media.id
		// Also when called by the advance itself: nothing suspends after this.
		advanceJob?.cancel()
		audioPicked = false
		subPicked = false
		subsDone = false
		activeSubtitles = emptyList()
		skips.value = emptyList()
		extFiles = emptyMap()
		kindResolved = media != null && mediaKind(media.name) == MediaKind.Audio
		_kind.value = if (kindResolved) MediaKind.Audio else MediaKind.Video
		_ended.value = false
		_current.value = media
		if (same) _reopened.tryEmit(media)
	}

	/** Changes the media's selection: of the pending item, else applied to the [mediaPlayer]. */
	private fun select(change: (TrackSelection) -> TrackSelection) {
		item = item.copy(selection = change(item.selection))
		if (!pending) mediaPlayer.select(item.selection)
	}

	private fun pickSubtitles() {
		subPicked = true
		subsDone = true
		if (audioPicked) trackJob?.cancel()
	}

	private fun selectSubtitles(primary: TrackId?, secondary: TrackId?) {
		if (primary != item.selection.subPrimary || secondary != item.selection.subSecondary) {
			select { it.copy(subPrimary = primary, subSecondary = secondary) }
		}
	}

	/** Shows the generated subtitles in [lang] (empty = default), saved as the media choice, paired if possible. */
	fun generateSubtitles(lang: String = "") {
		pickSubtitles()
		MediaPrefs.set(current.value, GenerateLang, lang)
		val (p, s) = pairWith(TrackId.Generated, mediaPlayer.state.value)
		val translated = p?.isTranslated == true || s?.isTranslated == true
		if (!translated) stopTranslation()
		saveSubTracks(p, s)
		startWhisper {
			whisper(lang)
			if (translated) translation?.takeIf { it.src.isGenerated }?.let { mediaPlayer.translateBy(it) }
			selectSubtitles(p, s)
		}
	}

	fun setSubTracks(primary: TrackId?, secondary: TrackId? = null) {
		pickSubtitles()
		showSubTracks(primary, secondary)
		saveSubTracks(primary, secondary)
	}

	/** Selects the tracks, stopping the translation and the Whisper setup they do not need. */
	private fun showSubTracks(primary: TrackId?, secondary: TrackId?) {
		val translated = primary?.isTranslated == true || secondary?.isTranslated == true
		if (!translated) stopTranslation()
		if (primary?.fromGenerated != true && secondary?.fromGenerated != true) {
			whisperJob?.cancel()
			whisperJob = null
			_whisperProgress.value = null
			stopWhisper()
		}
		selectSubtitles(primary, secondary)
	}

	/**
	 * The player keeps Whisper across media: the next one would wait for its lookahead, up to a minute if that never
	 * fills, and be transcribed in the language of the previous one.
	 */
	private fun stopWhisper() = mediaPlayer.generateSubtitles("", "", "", false, 0)

	private fun saveSubTracks(primary: TrackId?, secondary: TrackId?) = subRef(primary)?.let {
		save(SubTrackPref, it)
		save(SubTrack2Pref, secondary?.let(::subRef))
	}

	/** Text, generated or translated: shown together with another such track. */
	private fun pairable(track: TrackId, s: Player.State) =
		track.isGenerated || track.isTranslated || s.subTracks.any { it.id == track && it.isText }

	/**
	 * The selection showing [track]: kept if shown (a translation replaces the shown one), else with the primary if both
	 * are [pairable], else alone.
	 */
	private fun pairWith(track: TrackId, s: Player.State): Pair<TrackId?, TrackId?> {
		val p = s.subTrack
		val sec = s.subTrack2
		val shown = { t: TrackId? -> t == track || (track.isTranslated && t?.isTranslated == true) }
		return when {
			shown(p) -> track to sec
			shown(sec) -> p to track
			p != null && pairable(p, s) && pairable(track, s) -> p to track
			else -> track to null
		}
	}

	/** Track tap: toggles it off when shown, else shows it, see [pairWith]. */
	fun toggleSubTrack(id: TrackId) {
		val s = mediaPlayer.state.value
		when (id) {
			s.subTrack -> setSubTracks(s.subTrack2)
			s.subTrack2 -> setSubTracks(s.subTrack)
			else -> pairWith(id, s).let { (p, q) -> setSubTracks(p, q) }
		}
	}

	/** Hides the translation, keeping the other shown track. */
	fun hideTranslation() = mediaPlayer.state.value.let { s ->
		listOf(s.subTrack, s.subTrack2).firstOrNull { it?.isTranslated == true }?.let(::toggleSubTrack)
	}

	fun setAudioTrack(idx: Int) {
		audioPicked = true
		if (subsDone) trackJob?.cancel()
		select { it.copy(audioTrack = idx) }
		mediaPlayer.state.value.audioTracks
			.firstOrNull { it.index == idx }
			?.let { save(AudioTrackPref, TrackRef(TrackId.embedded(idx), it.sig)) }
	}

	fun setVideoTrack(idx: Int) = select { it.copy(videoTrack = idx) }

	fun setAudioDelay(ms: Long) = active.value.setAudioDelay(ms)

	/** Applies [scale] and saves it for the current media. */
	fun setVideoScale(scale: VideoScale) {
		applyVideoScale(scale)
		current.value?.let { MediaPrefs.set(it, VideoScalePref, scale) }
	}

	private fun applyVideoScale(scale: VideoScale, p: Player = mediaPlayer) {
		_videoScale.value = scale
		p.setVideoScale(scale)
	}

	fun setVolume(volume: Float) = active.value.setVolume(volume.coerceIn(0f, 1f))

	/** Speed 0 pauses, leaving it resumes. */
	fun setSpeed(speed: Float) {
		val p = active.value
		val resume = p.state.value.speed == 0f && speed > 0f
		p.setSpeed(speed)
		if (speed == 0f) {
			pause()
		} else if (resume) {
			p.play()
		}
	}

	private fun save(s: Setting<TrackRef?>, ref: TrackRef?) = current.value?.let { MediaPrefs.set(it, s, ref) }

	/** Off, generated, a translation (by its source's signature) or a known track. */
	private fun subRef(id: TrackId?): TrackRef? {
		val sig = { t: TrackId -> mediaPlayer.state.value.subTracks.firstOrNull { it.id == t }?.sig }
		return when {
			id == null || id.isGenerated -> TrackRef(id)
			id.isTranslated -> TrackRef(id, id.source?.let(sig).orEmpty())
			else -> sig(id)?.let { TrackRef(id, it) }
		}
	}

	/** Reads on the shown tracks' cues; a new player or media starts over. */
	private fun readCues(k: CuesKey) {
		if (k.player !== cuesOf?.player || k.epoch != cuesOf?.epoch) trackCues.clear()
		cuesOf = k
		_subtitles.value = listOf(readTrack(k.player, k.subTrack), readTrack(k.player, k.subTrack2))
	}

	/** Merges the cues [p] stored for [track] since the last read into its sorted list. */
	private fun readTrack(p: Player, track: TrackId?): List<SubCue> {
		if (track == null) return emptyList()
		val t = trackCues.getOrPut(track, ::TrackCues)
		val slice = p.cues(track, t.next, t.generation)
		if (slice.generation != t.generation) t.log = ArrayList()
		t.generation = slice.generation
		t.next = slice.nextIndex
		var copied = false
		slice.cues.forEach { c ->
			if (t.log.isEmpty() || t.log.last().startMs <= c.startMs) {
				t.log.add(c)
			} else {
				// Out of order: the published prefixes must not change, so the first insert copies.
				if (!copied) t.log = ArrayList(t.log).also { copied = true }
				val i = t.log.binarySearch { it.startMs.compareTo(c.startMs) }
				t.log.add(if (i < 0) -i - 1 else i + 1, c)
			}
		}
		return CuePrefix(t.log, t.log.size)
	}

	/** Adds [activeSubtitles] to the opened media. */
	private fun addSubtitles() {
		val p = mediaPlayer
		extFiles =
			buildMap {
				activeSubtitles.forEach { f -> p.addSubTrack(f.url, f.lang, item.headers, f.name)?.let { put(it, f) } }
			}
	}

	private suspend fun whisper(lang: String) {
		val m = current.value
		mediaPlayer.generateWhisperSubtitles(
			lang,
			MediaPrefs[m, SubtitlesLangs],
			MediaPrefs[m, SubtitlesLookahead],
			::reportWhisperProgress
		)
	}

	/**
	 * Shows the translation of [src] (generated, started if needed, or a text track) to [lang] from [srcLang], saved as the
	 * choice of the media; empty langs: the media [TranslateLang], the [sourceLang]. Paired as by [pairWith].
	 */
	fun translateSubtitles(lang: String = "", src: TrackId = TrackId.Generated, srcLang: String = "") {
		pickSubtitles()
		val m = current.value
		// No global value: nothing stored without a media.
		if (lang.isNotEmpty()) MediaPrefs.set(m, TranslateLang, lang)
		MediaPrefs.set(m, TranslateSrcLang, srcLang)
		val tgt = lang.ifEmpty { MediaPrefs[m, TranslateLang].ifEmpty { defaultTranslateLang() } }
		val (p, s) = pairWith(TrackId.translated(src, tgt), mediaPlayer.state.value)
		saveSubTracks(p, s)
		startTranslation(src, tgt, srcLang.ifEmpty { sourceLang(src) }, p, s)
	}

	/** ISO 639-1 language of the text track [id], empty if unknown. */
	fun sourceLang(id: TrackId): String = mediaPlayer.state.value.subTracks
		.firstOrNull { it.id == id }
		?.lang
		?.let(::iso639)
		.orEmpty()

	/**
	 * Shows the translation of [src] from [srcLang] to [tgt] as [primary] and [secondary] without changing preferences.
	 * [reopened]: the player was opened with its selection, so a generated track shown does not mean Whisper runs.
	 */
	private fun startTranslation(
		src: TrackId,
		tgt: String,
		srcLang: String,
		primary: TrackId?,
		secondary: TrackId?,
		reopened: Boolean = false
	) {
		val p = mediaPlayer
		val s = p.state.value
		val generating = !reopened && listOf(s.subTrack, s.subTrack2).any { it?.fromGenerated == true }
		stopTranslation()
		_translationError.value = null
		val engine = translatorEngine()
		if (engine.id != OPUS_MT && tgt !in LLM_LANGUAGES) {
			_translationError.value = "no translation model for $tgt"
			// The track shown with the translation stays.
			val other = listOf(primary, secondary).firstOrNull { it?.isTranslated == false } ?: return
			if (other.isGenerated && !generating) {
				startWhisper {
					whisper(MediaPrefs[current.value, GenerateLang])
					selectSubtitles(other, null)
				}
			} else {
				showSubTracks(other, null)
			}
			return
		}
		val t = Translation(engine, src, tgt)
		translation = t
		if (src.isGenerated) {
			val translateShown = {
				p.translateBy(t)
				selectSubtitles(primary, secondary)
			}
			if (generating) {
				translateShown()
			} else {
				startWhisper {
					whisper(MediaPrefs[current.value, GenerateLang])
					// Unless another track was chosen while generating.
					if (translation == t) translateShown()
				}
			}
			return
		}
		val file = extFiles[src]
		if (file != null) p.translateBy(t, srcLang)
		selectSubtitles(primary, secondary)
		val headers = item.headers
		val shown = primary == src || secondary == src
		translateJob =
			translateScope.launch {
				try {
					check(srcLang.isNotEmpty()) { "Unknown subtitles language" }
					if (file == null) {
						// The player translates the embedded track.
						if (srcLang == tgt || models(t, srcLang)) p.translateBy(t, srcLang)
						return@launch
					}
					// The same track the player writes: its own translations go to TrackId.translated too.
					val tr = TrackId.translated(src, tgt)
					val sub = { c: List<Cue> -> p.addCues(tr, c.map { SubCue(0, it.startMs, it.endMs, it.text) }) }
					val cues = loadedCues(p, src, shown) ?: withContext(Dispatchers.Default) { fetchCues(file.url, headers) }
					if (srcLang == tgt) return@launch sub(cues)
					val track = TrackTranslation(cues, srcLang, tgt, engine, translate, subtitleCache)
					withContext(Dispatchers.Default) {
						track.cachedCompletePath()
					}?.let { return@launch p.setTrackFile(tr, "file://$it") }
					if (!models(t, srcLang)) return@launch
					trackTranslation = track
					track.prioritize(p.state.value.let { it.seekTargetMs ?: it.currentPositionMs() })
					track.run(sub)?.let { p.setTrackFile(tr, "file://$it") }
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.w(e) { "Translation of subtitle track ${src.value} failed" }
					fail(t, e.message ?: e.toString())
				}
			}
	}

	/** The cues of [src] the player loaded, awaited briefly while it loads them if [shown]; null if not loaded. */
	private suspend fun loadedCues(p: Player, src: TrackId, shown: Boolean): List<Cue>? {
		val read = { p.cues(src, 0).cues.takeIf { it.isNotEmpty() } }
		val cues =
			read() ?: if (shown) withTimeoutOrNull(2.seconds) { p.state.first { read() != null }.let { read() } } else null
		return cues?.map { Cue(it.startMs, it.endMs, it.text) }?.sortedBy(Cue::startMs)
	}

	/** Stops the translation: its jobs and the player's translation. */
	private fun stopTranslation() {
		val t = translation ?: return
		translation = null
		translateJob?.cancel()
		translateJob = null
		trackTranslation = null
		// A fetch left running does not report anymore.
		_translateProgress.value = null
		mediaPlayer.translateBy(t, lang = "")
	}

	private fun Player.translateBy(t: Translation, srcLang: String = "", lang: String = t.tgt) =
		translateSubtitles(t.engine.impl, t.engine.path, lang, t.src, srcLang)

	/** Shows [error] of [t] unless another translation has replaced it. */
	private fun fail(t: Translation, error: String) {
		if (t == translation) _translationError.value = error
	}

	/**
	 * Fetches the models translating [src] by [t], reporting the progress while [t] is active; false, with the error, if
	 * impossible.
	 */
	private suspend fun models(t: Translation, src: String): Boolean = t.downloads.withLock {
		val pair = "$src-${t.tgt}"
		try {
			ensureModels(t.engine, src, t.tgt) { if (t == translation) _translateProgress.value = it }.also {
				if (!it) fail(t, "no translation model for $pair")
			}
		} catch (e: Exception) {
			if (e is CancellationException) throw e
			Log.w(e) { "Translation model $pair download failed" }
			fail(t, e.message ?: e.toString())
			false
		} finally {
			if (t == translation) _translateProgress.value = null
		}
	}

	private fun fetchTranslationModels(src: String) {
		val t = translation ?: return
		val fetch = t.fetches[src]
		when {
			fetch?.isActive == true -> {
				return
			}

			fetch != null -> {
				fail(t, "translation model $src-${t.tgt} is unusable")
				// Broken files are downloaded again on the next Translate. A GGUF is verified and too large for that.
				if (t.engine.id == OPUS_MT) {
					translateScope.launch(Dispatchers.Default) {
						translationRoute(translationModels(), src, t.tgt).forEach {
							getPlatform().fileSystem.deleteRecursively(opusMtModels.dir / it.model.pair)
						}
					}
				}
				return
			}
		}
		t.fetches[src] =
			translateScope.launch {
				if (models(t, src) && t == translation) mediaPlayer.translateBy(t, src)
			}
	}

	private val Player.State.settled get() = status in SAVED_STATUSES

	/**
	 * Once the tracks of the opened media are known, selects the saved or preferred ones, or generates subtitles.
	 * Track lists can precede their language and title tags, even when playback has started.
	 */
	private fun restoreTracks(media: Playable) {
		trackJob?.cancel()
		val sub = MediaPrefs[media, SubTrackPref]
		subsDone = subPicked && sub == null
		if (audioPicked && subsDone) return

		val from = mediaEpoch
		val reopened = item.selection.fromGenerated
		val prefs = MediaSettings({ TrackStore(appPrefs) }, { TrackStore(MediaLib.prefs) })
		// Freeze selectors and language fallbacks at every level for this opening, including absent values.
		generateSequence<Media>(media) { it.parent }.forEach { prefs.own(it, AudioSelector) }
		listOf(AudioSelector, AudioLang, SubSelector, SubLang).forEach { prefs.own(null, it) }
		val audio = prefs[media, AudioTrackPref]
		val sub2 = prefs[media, SubTrack2Pref]
		val translate = sub == null && prefs[media, AutoTranslate]
		val autoGen = translate || (sub == null && prefs[media, AutoSubtitles])
		val waitForTags = autoGen && prefs[media, SubSelector].isNotBlank()

		fun subtitles(s: Player.State): Boolean {
			val tracks = s.subTracks
			val lang = if (autoGen) null else SubLang
			fun auto() = prefs.autoTrack(tracks, media, SubSelector, lang, { it.text }, { it.lang })?.id
			fun target() = prefs[media, TranslateLang].ifEmpty { defaultTranslateLang() }

			// Off, generated and translated are kept as saved, the other tracks are found by their signature.
			var missing = false
			fun resolve(ref: TrackRef?): TrackId? {
				val id = ref?.id ?: return null
				val src = id.source ?: id
				val found = when {
					src.isGenerated -> src
					id.isTranslated -> tracks.restore(ref.copy(id = src))
					else -> tracks.restore(ref)
				}
				if (found == null) {
					missing = true
					return null
				}
				return if (id.isTranslated) TrackId.translated(found, id.lang.ifEmpty { target() }) else found
			}

			val primary: TrackId?
			val secondary: TrackId?
			if (sub == null) {
				val match = auto()
				if (match != null) {
					selectSubtitles(match, null)
					return false
				}
				if (!autoGen || (waitForTags && !s.settled)) return false
				primary = if (translate) TrackId.translated(TrackId.Generated, target()) else TrackId.Generated
				secondary = null
			} else {
				val resolved = resolve(sub)
				val q = resolve(sub2)
				if (missing && !s.settled) return false
				val p = resolved ?: if (sub.id?.isTranslated == false) auto() else null
				// The source is gone: the other track stays.
				primary = p ?: q
				secondary = if (p == null || q == p) null else q
			}
			val tr = primary?.takeIf(TrackId::isTranslated) ?: secondary?.takeIf(TrackId::isTranslated)
			if (tr != null) {
				val src = checkNotNull(tr.source)
				val srcLang = if (src.isGenerated) "" else sourceLang(src).ifEmpty { prefs[media, TranslateSrcLang] }
				startTranslation(src, tr.lang, srcLang, primary, secondary, reopened)
			} else if (primary?.isGenerated == true || secondary?.isGenerated == true) {
				startWhisper {
					whisper(prefs[media, GenerateLang])
					selectSubtitles(primary, secondary)
				}
			} else {
				selectSubtitles(primary, secondary)
				return !missing
			}
			return true
		}

		trackJob =
			scope.launch {
				state
					.filter { it.epoch >= from && (it.audioTracks.isNotEmpty() || it.settled) }
					.distinctUntilChanged { a, b ->
						a.audioTracks == b.audioTracks && a.subTracks == b.subTracks && a.settled == b.settled
					}
					.collect { s ->
						val tracks = s.audioTracks
						if (!audioPicked && tracks.size > 1) {
							val idx = tracks.restore(audio)
								?: prefs.autoTrack(tracks, media, AudioSelector, AudioLang, { it.text }, { it.lang })?.index
							if (idx != null && idx != item.selection.audioTrack) select { it.copy(audioTrack = idx) }
						}
						if (!subsDone) subsDone = subtitles(s)
						if (audioPicked && subsDone) cancel()
					}
			}
	}

	/** Each media level is a single store entry shared by all its settings. */
	private class TrackStore(private val source: PrefStore) : PrefStore() {
		private val values = mutableMapOf<String, String?>()

		override fun <T> get(key: String, deserializer: (String) -> T): T? {
			if (key !in values) values[key] = source.get(key) { it }
			return values[key]?.let(deserializer)
		}

		override fun <T> set(key: String, value: T?, serializer: (T) -> String) = error("Read-only track settings")
	}

	private fun startWhisper(action: suspend () -> Unit) {
		whisperJob?.cancel()
		val version = ++whisperVersion
		_whisperProgress.value = 0
		val job =
			scope.launch(start = CoroutineStart.LAZY) {
				try {
					action()
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.w(e) { "Subtitle setup failed, continuing playback without it" }
				} finally {
					if (version == whisperVersion && whisperJob === currentCoroutineContext()[Job]) {
						_whisperProgress.value = null
					}
				}
			}
		whisperJob = job
		job.start()
	}

	private fun cancelWhisper() {
		whisperVersion++
		trackJob?.cancel()
		trackJob = null
		whisperJob?.cancel()
		whisperJob = null
		_whisperProgress.value = null
		stopTranslation()
		translateScope.coroutineContext.cancelChildren()
		_translationError.value = null
	}

	private fun reportWhisperProgress(progress: Int) {
		if (whisperJob?.isActive == true) _whisperProgress.value = progress
	}

	/** Reopens the current media where it was (no stop and seek), with its selection. */
	fun retry() {
		customPlayer?.let { return it.play() }
		val media = current.value
		if (pending || media == null || item.uri.isEmpty()) return
		Log.i { "Retrying ${item.uri}" }
		// A failed start retries its position.
		openItem(item.copy(startMs = resumePosition(media)), mediaPlayer.state.value)
		addSubtitles()
		restoreTracks(media)
	}

	fun pause() = pause(false)

	/** [transient] is set before pausing: a player may publish the state, thus sync the focus, synchronously. */
	private fun pause(transient: Boolean) {
		if (resumeOnFocus && !state.value.isPlaying) releaseAudioFocus()
		resumeOnFocus = transient
		val persistent = current.value?.provider?.persistent == true
		saveCurrentPosition()
		active.value.pause()
		if (persistent) MediaLib.flush()
	}

	fun resume() {
		resumeOnFocus = false
		active.value.run {
			if (state.value.speed == 0f) setSpeed(1f)
			play()
		}
	}

	/** Moves within the current media if its player supports it. */
	fun skip(forward: Boolean) = active.value.skip(forward)

	/** [skip], else plays the adjacent media. */
	suspend fun adjacent(forward: Boolean) {
		if (!skip(forward)) current.value?.let { MediaLib.adjacent(it, forward) }?.let(::play)
	}

	fun stop() {
		// Idle releases the focus, but an async player may publish it after a focus gain.
		resumeOnFocus = false
		val persistent = current.value?.provider?.persistent == true
		saveCurrentPosition()
		openJob?.cancel()
		openJob = null
		cancelWhisper()
		archive.reset()
		setCurrent(null)
		item = MediaItem("")
		pending = false
		mediaEpoch = Long.MAX_VALUE
		lastSavedBucket = -1L
		val p = mediaPlayer
		active.value.takeIf { it !== p }?.stop()
		activate(p)
		p.stop()
		if (persistent) MediaLib.flush()
	}

	/** Seeks the active player; while the media is opening, it starts there. */
	fun seekTo(ms: Long) {
		if (pending) item = item.copy(startMs = ms) else active.value.seekTo(ms)
	}

	/** Seeks the [timeline] to the real epoch ms [time]. */
	fun seekTime(time: Long) = archive.seek(time)

	private fun reopen(url: String) {
		Log.i { "Reopening $url" }
		openItem(item.copy(uri = url, startMs = 0L, cuesKey = url))
	}

	fun release() {
		openJob?.cancel()
		scope.cancel()
		releaseAudioFocus()
		customPlayer?.release()
		_remotePlayer.value?.release()
		player.release()
	}

	/** Releases the previous custom player, stops the media one when switching away from it. */
	private fun activate(p: Player) {
		val prev = active.value
		if (prev === p) return
		if (prev === mediaPlayer) prev.stop() else prev.release()
		active.value = p
	}

	private fun saveCurrentPosition() {
		val media = current.value ?: return
		val s = state.value
		if (customPlayer != null || s.epoch < mediaEpoch) return
		val pos = s.currentPositionMs()
		// Else not started or reopening: the player is not at the saved position yet, it must stay.
		val valid = s.status in SAVED_STATUSES || s.status == Player.State.Status.Ended || (pos > 0L && lastSavedBucket >= 0L)
		if (valid) savePosition(media, pos)
	}

	private fun savePosition(media: Playable, position: Long) {
		val s = state.value
		MediaLib.setPosition(media, if (s.status == Player.State.Status.Ended) s.durationMs else position, s.durationMs)
	}

	/** Redirects followed by hand: the media [headers], credentials included, stay on the host of [url]. */
	private suspend fun fetchCues(url: String, headers: Map<String, String>): List<Cue> {
		if ("://" !in url || url.startsWith("file://")) {
			val fs = getPlatform().fileSystem
			val p = url.removePrefix("file://").toPath()
			check((fs.metadataOrNull(p)?.size ?: 0L) <= MAX_SUBTITLE_BYTES) { "Over $MAX_SUBTITLE_BYTES bytes" }
			return parseCues(fs.read(p) { readUtf8() }).sortedBy(Cue::startMs)
		}
		val host = Url(url).host
		var u = url
		var h = headers
		repeat(MAX_SUBTITLE_REDIRECTS + 1) {
			noRedirect
				.prepareGet(u) { h.forEach { (k, v) -> header(k, v) } }
				.execute { r ->
					val location = r.headers[HttpHeaders.Location]
					if (r.status.value in 300..399 && location != null) {
						val next = URLBuilder(u).takeFrom(location)
						if (!next.host.equals(host, true)) h = emptyMap()
						u = next.buildString()
						return@execute null
					}
					check(r.status.isSuccess()) { "HTTP ${r.status}" }
					val body = r.bodyAsChannel().readBuffer(MAX_SUBTITLE_BYTES + 1)
					check(body.size <= MAX_SUBTITLE_BYTES) { "Over $MAX_SUBTITLE_BYTES bytes" }
					parseCues(body.readText(r.charset() ?: Charsets.UTF_8)).sortedBy(Cue::startMs)
				}?.let { return it }
		}
		error("Over $MAX_SUBTITLE_REDIRECTS redirects")
	}

	private companion object {
		val SAVED_STATUSES = setOf(Player.State.Status.Playing, Player.State.Status.Paused)
		val ACTIVE_STATUSES = SAVED_STATUSES + Player.State.Status.Buffering
		const val MAX_SUBTITLE_BYTES = 8L shl 20
		const val MAX_SUBTITLE_REDIRECTS = 5
		val NO_CUES = List(2) { emptyList<SubCue>() }
		val noRedirect by lazy { http.config { followRedirects = false } }
	}
}

/** Translation of the track [src] to [tgt] by [engine], fixed at its start: the preferences may change meanwhile. */
private data class Translation(val engine: TranslatorEngine, val src: TrackId, val tgt: String) {
	/** One download at a time. Per translation: a stale one must not block the next translation. */
	val downloads = Mutex()

	/** Model fetches by source language; a model still reported missing after its fetch is unusable. */
	val fetches = HashMap<String, Job>()
}

/** What the shown cues depend on. */
private data class CuesKey(
	val player: Player,
	val epoch: Long,
	val version: Long,
	val subTrack: TrackId?,
	val subTrack2: TrackId?
)

/** A track's [log] sorted by start, read from the player's append log up to [next] of [generation]. */
private class TrackCues {
	var generation = 0L
	var next = 0
	var log = ArrayList<SubCue>()
}

/** The first [size] cues of [log], unchanged by later appends to it. */
private class CuePrefix(private val log: List<SubCue>, override val size: Int) : AbstractList<SubCue>() {
	override fun get(index: Int): SubCue {
		if (index !in 0..<size) throw IndexOutOfBoundsException("$index of $size")
		return log[index]
	}
}

/** Synchronous state of the [active] player, unlike `stateIn`, which lags behind it. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private class ActiveState(private val active: StateFlow<Player>) : StateFlow<Player.State> {
	override val value get() = active.value.state.value
	override val replayCache get() = listOf(value)

	override suspend fun collect(collector: FlowCollector<Player.State>): Nothing {
		active.flatMapLatest { it.state }.distinctUntilChanged().collect(collector)
		awaitCancellation()
	}
}
