package me.aap.fermata.cast

import java.io.Closeable
import java.io.File
import java.net.URI
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.aap.fermata.cast.CastClient.Companion.NS_CONNECTION
import me.aap.fermata.cast.CastClient.Companion.NS_RECEIVER
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.monotonicNanos
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.player.AudioTrack
import me.aap.fermata.player.CastMaxHeight
import me.aap.fermata.player.CastPass4k
import me.aap.fermata.player.CastPassHevc
import me.aap.fermata.player.CastSubtitleScale
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.PlaybackSource
import me.aap.fermata.player.Player
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.player.PlayerError
import me.aap.fermata.player.SubCue
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.TrackSelection
import me.aap.fermata.player.toNativeUri

/** The receiver's channel and the HTTP server sharing files with it. */
internal interface CastTransport : Closeable {
	/** Receiver messages by namespace, and the end of the channel. */
	interface Listener {
		fun onMessage(namespace: String, json: JsonObject)

		fun onClose()
	}

	/** Serves the session dirs under the player's root, and the [share]d files. */
	val baseUrl: String

	/** Receiver volume when connected, null if unknown. */
	val volume: Float?

	/** URL of [file] served as [type] until [unshareAll]. */
	fun share(file: File, type: String): String

	fun unshareAll()

	/** A media namespace request (LOAD) and its reply; null if it failed or timed out. */
	suspend fun request(payload: JsonObject, timeoutMs: Long): JsonObject?

	/** A media namespace message, not awaited. */
	fun send(payload: JsonObject)

	fun setVolume(level: Float)

	/** Stops the receiver app, then closes the channel and the server. */
	override fun close()
}

/** The HLS producer of a [RemotePlayer], with the cue store it shares with the local player: the native CastPipeline. */
internal interface CastProducer {
	/** The opened media; [id] identifies it to [produce] and [idle]. */
	data class Media(
		val id: Long,
		val durationMs: Long = 0L,
		val seekable: Boolean = false,
		val live: Boolean = false,
		val videoTracks: List<String> = emptyList(),
		val audioTracks: List<AudioTrack> = emptyList(),
		val subTracks: List<SubTrack> = emptyList()
	)

	/** What the receiver plays as is: larger or other video is transcoded within [maxHeight]. */
	data class Formats(val maxHeight: Int, val hevc: Boolean, val uhd: Boolean)

	/** An HLS session in [dir] at [startMs]; [yellow]: the rendition's secondary [S3] mark. */
	data class Session(
		val dir: File,
		val startMs: Long,
		val selection: TrackSelection,
		val burnIn: Boolean,
		val yellow: Boolean,
		val subScale: Int,
		val maxFiles: Int
	)

	interface Listener {
		fun onCues(version: Long)

		/** The session failed after it was ready. */
		fun onError(error: PlayerError)

		fun onTranslationMissing(src: String)

		fun onSubtitleError(message: String)
	}

	var listener: Listener?

	/** Opens [item], read from [source] if any, with the cues of its cuesKey; its probe, or a [CastException]. */
	fun open(item: MediaItem, source: PlaybackSource?, formats: Formats): Deferred<Media>

	/**
	 * Streams [media] as [session]; returns once its master playlist and first segments are ready, with the media time
	 * they start at: the keyframe up to the session's start.
	 */
	suspend fun produce(media: Media, session: Session): Long

	/** No session: the receiver plays [media] as is. */
	fun idle(media: Media)

	fun stop()

	fun setSubTracks(primary: TrackId?, secondary: TrackId?)

	/** Receiver position in session time and its pause: paces the producer. */
	fun updateReceiver(positionMs: Long, paused: Boolean)

	/** The WebVTT file of the tracks, the external ones loaded first. */
	suspend fun sidecar(primary: TrackId, secondary: TrackId?, yellow: Boolean): String

	fun addSubTrack(id: TrackId, uri: String, lang: String, headers: Map<String, String>)

	fun addCues(trackId: TrackId, cues: List<SubCue>)

	fun setTrackFile(trackId: TrackId, uri: String)

	fun cues(trackId: TrackId, fromIndex: Int, generation: Long): Player.CueSlice

	fun generateSubtitles(modelPath: String, vadModelPath: String, lang: String, useGpu: Boolean, lookaheadMs: Int)

	fun translateSubtitles(translator: String, modelsDir: String, lang: String, src: TrackId, srcLang: String)

	/** [onReleased] runs once the sessions are no longer written, on any thread. */
	fun release(onReleased: () -> Unit)
}

internal class CastException(val error: PlayerError) : Exception(error.message)

/** Cast preferences, read per session. */
internal data class CastSettings(val formats: CastProducer.Formats, val subScale: Int)

internal fun castSettings() = CastSettings(
	CastProducer.Formats(MediaPrefs[null, CastMaxHeight], MediaPrefs[null, CastPassHevc], MediaPrefs[null, CastPass4k]),
	MediaPrefs[null, CastSubtitleScale]
)

internal val logErrors = CoroutineExceptionHandler { _, e -> Log.e(e) { "Cast failure" } }

/**
 * Plays on a cast receiver, see [castMode]: as is (the URL or the file shared by the transport, with the shown external
 * subtitles as a sidecar WebVTT), else streamed by [producer] as HLS sessions in [root]. Commands publish at once; the
 * sessions run serially on [context] and the receiver's MEDIA_STATUS drives the state. [onClosed] runs once the
 * receiver is gone.
 */
internal class RemotePlayer(
	connect: suspend (CastTransport.Listener) -> CastTransport,
	private val producer: CastProducer,
	private val root: File,
	private val source: (String) -> PlaybackSource? = { null },
	private val probe: suspend (String) -> List<String>? = { null },
	private val settings: () -> CastSettings = ::castSettings,
	private val onClosed: () -> Unit = {},
	context: CoroutineContext = Dispatchers.IO.limitedParallelism(1),
	private val nanos: () -> Long = ::monotonicNanos
) : Player,
	CastTransport.Listener,
	CastProducer.Listener {
	// Internal: tests set the title, as only a custom player does.
	internal val mutableState = MutableStateFlow(Player.State())
	override val state: StateFlow<Player.State> = mutableState.asStateFlow()
	private val lane = CoroutineScope(SupervisorJob() + context + logErrors)

	// Guards the published state with epoch, released and extSubs.
	private val lock = Any()
	private var epoch = 0L
	private var released = false
	private val extSubs = mutableListOf<SubTrack>()

	// Lane only: the intent and the session of the opened media.
	private var transport: CastTransport? = null
	private var item: MediaItem? = null
	private var selection = TrackSelection()
	private var startMs = 0L
	private var wantPlay = false
	private var job: Job? = null
	private var src: PlaybackSource? = null // of the opened media, closed by the producer
	private var media: CastProducer.Media? = null
	private var openError: CastException? = null // the probe's: only the receiver may play it, as is
	private var mode: CastMode? = null
	private var format: Pair<String, String?>? = null // uri to its receiver content type
	private var mediaSession: Int? = null
	private var sessionId = 0
	private var sessionStartMs = 0L
	private var rendition = false // the HLS session's text track awaits its activation
	private var generating = false // the producer transcribes
	private val failed = mutableSetOf<String>() // played directly, the receiver failed
	private var gone = false // the receiver

	private val connected =
		lane.async {
			connect(this@RemotePlayer).also { t ->
				transport = t
				t.volume?.let { v -> publish { it.copy(volume = v) } }
			}
		}

	init {
		producer.listener = this
		lane.launch {
			try {
				connected.await()
			} catch (e: Exception) {
				if (e is CancellationException) throw e
				Log.w(e) { "Cast connection failed" }
				closed()
			}
		}
	}

	private fun post(block: suspend CoroutineScope.() -> Unit) = lane.launch(block = block)

	private inline fun publish(change: (Player.State) -> Player.State) = synchronized(lock) { mutableState.update(change) }

	/** Publishes only within epoch [e]. */
	private inline fun update(e: Long, change: (Player.State) -> Player.State) = synchronized(lock) {
		if (e == epoch && !released) mutableState.update(change)
	}

	private val currentEpoch get() = synchronized(lock) { epoch }

	private fun Player.State.withError(e: PlayerError) =
		copy(status = Status.Error, error = e.message, errorInfo = e, seekTargetMs = null)

	/** Ends epoch [e] in [error]: its session stops and the receiver's later statuses no longer apply. Lane. */
	private fun fail(e: Long, error: PlayerError) {
		if (e != currentEpoch) return
		Log.w { "Cast failed: ${error.message}" }
		update(e) { it.withError(error) }
		job?.cancel()
		job = null
		media("STOP")
		mediaSession = null
		media?.let(producer::idle)
	}

	// -- commands ----------------------------------------------------------------

	override fun open(item: MediaItem) {
		val e =
			synchronized(lock) {
				if (released) {
					return mutableState.update { it.withError(PlayerError(PlayerError.Domain.Released, message = "Player released")) }
				}
				extSubs.clear()
				++epoch
			}
		val sel = item.selection.forCast()
		update(e) {
			it.copy(
				uri = item.uri,
				status = Status.Buffering,
				epoch = e,
				durationMs = 0L,
				positionMs = item.startMs,
				positionAtNanos = 0L,
				seekTargetMs = null,
				seekable = false,
				live = false,
				speed = 1f,
				error = null,
				errorInfo = null,
				subtitleError = null,
				translationMissing = null,
				videoTracks = emptyList(),
				videoTrack = sel.videoTrack,
				audioTracks = emptyList(),
				audioTrack = sel.audioTrack ?: 0,
				subTracks = emptyList(),
				subTrack = sel.subPrimary,
				subTrack2 = sel.subSecondary
			)
		}
		// Synchronous: the subtitle tracks added next belong to this media.
		val source =
			try {
				source(item.uri)
			} catch (ex: Exception) {
				Log.e(ex) { "Media source failed: ${item.uri}" }
				// The previous media stops as on any open.
				producer.stop()
				post { fail(e, PlayerError(PlayerError.Domain.Source, message = ex.toString())) }
				return
			}
		val probing = producer.open(item, source, settings().formats)
		post {
			job?.cancel()
			this@RemotePlayer.item = item
			src = source
			selection = sel
			startMs = item.startMs
			wantPlay = true
			media = null
			openError = null
			mode = null
			format = null
			job = launch { opened(e, probing) }
		}
	}

	override fun play() {
		post {
			val s = mutableState.value
			if (item == null || s.status == Status.Error) return@post
			wantPlay = true
			if (s.status != Status.Ended) return@post media("PLAY")
			// Played again from the start: a new epoch.
			val e = synchronized(lock) { ++epoch }
			startMs = 0L
			update(e) {
				it.copy(status = Status.Buffering, epoch = e, positionMs = 0L, positionAtNanos = 0L, seekTargetMs = null)
			}
			restart(e)
		}
	}

	override fun pause() {
		post {
			wantPlay = false
			media("PAUSE")
		}
	}

	override fun stop() {
		synchronized(lock) {
			if (released) return
			val e = ++epoch
			extSubs.clear()
			mutableState.update { Player.State(title = it.title, subtitle = it.subtitle, volume = it.volume, epoch = e) }
		}
		producer.stop()
		post {
			job?.cancel()
			job = null
			item = null
			selection = TrackSelection()
			wantPlay = false
			media = null
			mode = null
			media("STOP")
			mediaSession = null
			transport?.unshareAll()
		}
	}

	// Direct: the receiver seeks. HLS: a new session from the target, debounced: every one reloads the receiver.
	override fun seekTo(posMs: Long) {
		post { seek(posMs) }
	}

	private fun seek(posMs: Long) {
		val s = mutableState.value
		val e = currentEpoch
		val target = posMs.coerceAtLeast(0L).let { if (s.durationMs > 0L) it.coerceAtMost(s.durationMs) else it }
		val m = media
		when {
			// Played as is, the receiver seeks whatever the probe found.
			item == null || s.status == Status.Error || (m != null && !m.seekable && mode !is CastMode.Direct) -> {
				update(e) { it.copy(seekTargetMs = null) }
			}

			s.status == Status.Ended -> {
				val next = synchronized(lock) { ++epoch }
				startMs = target
				update(next) { it.copy(status = Status.Buffering, epoch = next, positionMs = target, seekTargetMs = target) }
				restart(next)
			}

			// Still opening: it starts there.
			m == null -> {
				startMs = target
				update(e) { it.copy(positionMs = target) }
			}

			mode is CastMode.Direct && mediaSession != null -> {
				media("SEEK") { put("currentTime", target / 1000.0) }
				update(e) { it.copy(positionMs = target, positionAtNanos = nanos(), seekTargetMs = null) }
			}

			else -> {
				startMs = target
				update(e) { it.copy(positionMs = target, seekTargetMs = target) }
				restart(e, SEEK_DEBOUNCE_MS)
			}
		}
	}

	private fun TrackSelection.forCast() = if (audioTrack == null) copy(audioTrack = 0) else this

	override fun select(selection: TrackSelection) {
		val sel = selection.forCast()
		publish {
			it.copy(
				videoTrack = sel.videoTrack,
				audioTrack = sel.audioTrack ?: 0,
				subTrack = sel.subPrimary,
				subTrack2 = sel.subSecondary
			)
		}
		producer.setSubTracks(sel.subPrimary, sel.subSecondary)
		post {
			if (sel == this@RemotePlayer.selection) return@post
			this@RemotePlayer.selection = sel
			reload(SEEK_DEBOUNCE_MS)
		}
	}

	/** Restarts the session where it is; an opening one decides with the current selection. Lane. */
	private fun reload(delayMs: Long = 0L) {
		val s = mutableState.value
		if (item == null || media == null || s.status == Status.Error || s.status == Status.Ended) return
		startMs = if (s.seekable) s.currentPositionMs(nanos()) else 0L
		restart(currentEpoch, delayMs)
	}

	// The receiver plays at its own rate and sync.
	override fun setAudioDelay(delayMs: Long) = Unit

	// Only 0 is kept: the pause of PlaybackService.setSpeed, left by a positive speed.
	override fun setSpeed(speed: Float) = publish { it.copy(speed = if (speed > 0f) 1f else 0f) }

	override fun setVolume(volume: Float) {
		post { transport?.setVolume(volume.coerceIn(0f, 1f)) }
	}

	// The receiver's size is CastSubtitleScale.
	override fun setSubtitleScale(scale: Int) = Unit

	override fun generateSubtitles(
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		lookaheadMs: Int
	) {
		producer.generateSubtitles(modelPath, vadModelPath, lang, useGpu, lookaheadMs)
		post {
			val started = !generating && modelPath.isNotEmpty()
			generating = modelPath.isNotEmpty()
			// A session produces far ahead of the playback: the part produced before has no cues.
			if (started && selection.fromGenerated) reload()
		}
	}

	override fun addSubTrack(uri: String, lang: String, headers: Map<String, String>, name: String): TrackId {
		val sub = SubTrack(TrackId.external(uri), lang, isText = true, name = name)
		synchronized(lock) {
			if (extSubs.none { it.id == sub.id }) {
				extSubs += sub
				mutableState.update { it.copy(subTracks = it.subTracks + sub) }
			}
		}
		producer.addSubTrack(sub.id, uri.toNativeUri(), lang, headers)
		return sub.id
	}

	override fun translateSubtitles(translator: String, modelsDir: String, lang: String, src: TrackId, srcLang: String) =
		producer.translateSubtitles(translator, modelsDir, lang, src, srcLang)

	override fun addCues(trackId: TrackId, cues: List<SubCue>) = producer.addCues(trackId, cues)

	override fun setTrackFile(trackId: TrackId, uri: String) = producer.setTrackFile(trackId, uri.toNativeUri())

	override fun cues(trackId: TrackId, fromIndex: Int, generation: Long) = producer.cues(trackId, fromIndex, generation)

	override fun release() {
		synchronized(lock) {
			if (released) return
			released = true
			mutableState.update { it.copy(seekTargetMs = null) }
		}
		connected.cancel()
		post {
			try {
				job?.cancel()
				media("STOP")
				transport?.close()
			} finally {
				// Deleted once the producer no longer writes the sessions.
				producer.release { root.deleteRecursively() }
				lane.cancel()
			}
		}
	}

	// -- sessions ----------------------------------------------------------------

	/** The next session of the opened media, after [delayMs]. Lane. */
	private fun restart(e: Long, delayMs: Long = 0L) {
		job?.cancel()
		job =
			lane.launch {
				delay(delayMs.milliseconds)
				session(e)
			}
	}

	/** Publishes the probe of the opened media, then LOADs it. Lane. */
	private suspend fun opened(e: Long, probing: Deferred<CastProducer.Media>) {
		media =
			try {
				probing.await().also { m ->
					update(e) {
						it.copy(
							durationMs = m.durationMs,
							seekable = m.seekable,
							live = m.live,
							videoTracks = m.videoTracks,
							audioTracks = m.audioTracks,
							subTracks = m.subTracks + synchronized(lock) { extSubs.toList() }
						)
					}
				}
			} catch (ex: CastException) {
				// The receiver may still play it as is (C6).
				openError = ex
				CastProducer.Media(0L)
			}
		session(e)
	}

	/** LOADs the opened media from [startMs] as [castMode] decides; a failed direct LOAD falls back to HLS. Lane. */
	private suspend fun session(e: Long) {
		val item = item ?: return
		val m = media ?: return
		try {
			val t = connected.await()
			t.unshareAll()
			while (true) {
				val file = sharedFile(item.uri)
				val http = item.uri.startsWith("http://") || item.uri.startsWith("https://")
				val next =
					castMode(
						item.headers.isNotEmpty(),
						file != null,
						http,
						item.uri in failed,
						selection,
						mutableState.value.subTracks,
						BURN_IN_SUBTITLES
					) { contentType(item.uri) }
				mode = next
				rendition = false
				if (next is CastMode.Direct) {
					producer.idle(m)
					val type = contentType(item.uri)!!
					val url = if (http) item.uri else t.share(file!!, type)
					val dir = nextDir()
					val sidecar = if (next.sidecar) sidecar(t, dir) else null
					if (load(t, e, dir, url, type, startMs, sidecar)) return
					Log.w { "Cast: direct playback failed, transcoding" }
					failed += item.uri
					continue
				}
				openError?.let { throw it }
				val start = if (m.seekable) startMs else 0L
				val dir = nextDir()
				val s = settings()
				sessionStartMs = producer.produce(
					m,
					CastProducer.Session(
						dir,
						start,
						selection,
						(next as CastMode.Hls).burnIn,
						YELLOW_SECONDARY,
						s.subScale,
						maxFiles()
					)
				)
				rendition = !next.burnIn && selection.subPrimary != null
				// Else a LIVE stream starts at its live edge, anywhere in the window produced by then.
				val pos = if (m.seekable) (start - sessionStartMs).coerceAtLeast(0L) else -1L
				if (!load(t, e, dir, "${t.baseUrl}${dir.name}/master.m3u8", HLS, pos, null)) {
					throw CastException(PlayerError(PlayerError.Domain.Network, recoverable = true, message = "Cast LOAD failed"))
				}
				return
			}
		} catch (ex: CastException) {
			fail(e, ex.error)
		}
	}

	/** The receiver's type for [uri], probed once per media. */
	private suspend fun contentType(uri: String): String? {
		format?.let { (u, type) -> if (u == uri) return type }
		val f = settings().formats
		return CastFormat.contentType(uri, probe(uri) ?: emptyList(), f.maxHeight, f.hevc, f.uhd).also { format = uri to it }
	}

	/**
	 * The opened media as a regular file the HTTP server can serve with ranges, else null (pipes, remote). Its source
	 * stays open while the producer idles. Lane.
	 */
	private fun sharedFile(uri: String): File? = try {
		val u = src?.uri ?: uri
		when {
			u.startsWith("fd://") -> File("/proc/self/fd/${u.removePrefix("fd://")}")
			u.startsWith("file:") -> File(URI(u.toNativeUri()))
			"://" in u -> null
			else -> File(u)
		}?.takeIf(File::isFile)
	} catch (ex: Exception) {
		Log.w(ex) { "Cast: cannot share $uri" }
		null
	}

	private fun nextDir() = File(root, "${++sessionId}")

	/** Session dir files kept: within the free space, 2 LIVE windows at most. */
	private fun maxFiles(): Int {
		root.mkdirs()
		return (root.usableSpace / SEGMENT_BYTES).coerceIn(PLAYLIST_LENGTH + 1L, 2L * PLAYLIST_LENGTH).toInt()
	}

	/** The shown tracks merged into dir/subs.vtt, its URL. */
	private suspend fun sidecar(t: CastTransport, dir: File): String? {
		val primary = selection.subPrimary ?: return null
		val vtt = producer.sidecar(primary, selection.subSecondary, YELLOW_SECONDARY)
		dir.mkdirs()
		File(dir, SIDECAR).writeText(vtt)
		return "${t.baseUrl}${dir.name}/$SIDECAR"
	}

	/** LOADs [url] of [type] from [posMs] (< 0: the live edge); true once the receiver has it. Lane. */
	private suspend fun load(
		t: CastTransport,
		e: Long,
		dir: File,
		url: String,
		type: String,
		posMs: Long,
		sidecar: String?
	): Boolean {
		mediaSession = null
		val m = item?.meta
		val image =
			m?.coverUrl?.takeIf { it.startsWith("http") } ?: m?.cover?.let { b ->
				val png =
					b.size > 3 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() &&
						b[3] == 'G'.code.toByte()
				val f = File(dir, if (png) "cover.png" else "cover.jpg")
				runCatching {
					dir.mkdirs()
					f.writeBytes(b)
				}.getOrNull()?.let { "${t.baseUrl}${dir.name}/${f.name}" }
			}
		val hls = mode is CastMode.Hls
		val subScale = settings().subScale
		Log.i { "Cast LOAD $url ($type), image: $image, subtitles: $sidecar" }
		val reply =
			t.request(
				buildJsonObject {
					put("type", "LOAD")
					// The intent at LOAD: no autoplay race with a pause meanwhile (C5).
					put("autoplay", wantPlay)
					putJsonObject("media") {
						put("contentId", url)
						put("contentUrl", url)
						put("contentType", type)
						if (hls) {
							put("streamType", "LIVE")
							put("hlsSegmentFormat", "fmp4")
							put("hlsVideoSegmentFormat", "fmp4")
						} else {
							put("streamType", if (mutableState.value.durationMs > 0) "BUFFERED" else "LIVE")
						}
						putJsonObject("metadata") {
							put("metadataType", 0)
							put("title", m?.title ?: mutableState.value.title)
							m?.subtitle?.let { put("subtitle", it) }
							image?.let { putJsonArray("images") { addJsonObject { put("url", it) } } }
						}
						sidecar?.let { s ->
							putJsonArray("tracks") {
								addJsonObject {
									put("trackId", SIDECAR_TRACK)
									put("type", "TEXT")
									put("subtype", "SUBTITLES")
									put("trackContentId", s)
									put("trackContentType", "text/vtt")
									put("name", "Subtitles")
								}
							}
						}
						putJsonObject("textTrackStyle") { put("fontScale", subScale / 100.0) }
					}
					sidecar?.let { putJsonArray("activeTrackIds") { add(SIDECAR_TRACK) } }
					if (posMs >= 0) put("currentTime", posMs / 1000.0)
				},
				LOAD_TIMEOUT_MS
			)
		if (reply?.get("type")?.jsonPrimitive?.contentOrNull != "MEDIA_STATUS") {
			Log.w { "Cast LOAD failed: $reply" }
			return false
		}
		mediaStatus(e, reply, load = true)
		update(e) { it.copy(seekTargetMs = null) }
		// Older sessions only: the receiver played them until now, newer ones are being written.
		val id = dir.name.toInt()
		root.listFiles()?.forEach { if ((it.name.toIntOrNull() ?: id) < id) it.deleteRecursively() }
		return true
	}

	/** Sends [type] to the receiver's media session, if any. */
	private fun media(type: String, extra: JsonObjectBuilder.() -> Unit = {}) {
		val id = mediaSession ?: return
		transport?.send(
			buildJsonObject {
				put("type", type)
				put("mediaSessionId", id)
				put("requestId", 0)
				extra()
			}
		)
	}

	// -- receiver ----------------------------------------------------------------

	override fun onMessage(namespace: String, json: JsonObject) {
		post {
			runCatching {
				when (json["type"]?.jsonPrimitive?.contentOrNull) {
					"MEDIA_STATUS" -> mediaStatus(currentEpoch, json, load = false)

					"RECEIVER_STATUS" -> if (namespace == NS_RECEIVER) json.volume()?.let { v -> publish { it.copy(volume = v) } }

					// The app was stopped or another sender replaced it.
					"CLOSE" -> if (namespace == NS_CONNECTION) closed()

					"LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST" -> Log.w { "Cast: $json" }
				}
			}.onFailure { Log.w(it) { "Cast message failed: $json" } }
		}
	}

	override fun onClose() {
		post { closed() }
	}

	/** Lane: once, also when both the connection and the channel report it. */
	private fun closed() {
		if (gone || synchronized(lock) { released }) return
		gone = true
		Log.i { "Cast receiver gone" }
		fail(currentEpoch, PlayerError(PlayerError.Domain.Network, message = "Cast connection lost"))
		onClosed()
	}

	/**
	 * The LOAD reply sets the media session; other statuses apply only to it. Position: direct, the receiver's
	 * currentTime; HLS, the session start plus it [S2]. Lane.
	 */
	private fun mediaStatus(e: Long, json: JsonObject, load: Boolean) {
		val status = (json["status"] as? JsonArray)?.firstOrNull()?.jsonObject ?: return
		val id = status["mediaSessionId"]?.jsonPrimitive?.intOrNull
		if (load) {
			mediaSession = id
		} else if (id == null || id != mediaSession) {
			return
		}
		val direct = mode is CastMode.Direct
		val next =
			when (status["playerState"]?.jsonPrimitive?.contentOrNull) {
				"PLAYING" -> {
					Status.Playing
				}

				"PAUSED" -> {
					Status.Paused
				}

				"IDLE" -> {
					when (status["idleReason"]?.jsonPrimitive?.contentOrNull) {
						"FINISHED" -> {
							Status.Ended
						}

						"ERROR" -> {
							Log.w { "Cast receiver error: $json" }
							if (direct) {
								Log.w { "Cast: direct playback failed, transcoding" }
								item?.uri?.let(failed::add)
								startMs = mutableState.value.currentPositionMs(nanos())
								restart(e)
							} else {
								fail(e, PlayerError(PlayerError.Domain.Pipeline, message = "Cast receiver error"))
							}
							return
						}

						else -> {
							return
						}
					}
				}

				else -> {
					Status.Buffering
				}
			}
		if (!load && (next == Status.Playing || next == Status.Paused)) wantPlay = next == Status.Playing
		val time = status["currentTime"]?.jsonPrimitive?.doubleOrNull?.let { (it * 1000).toLong() }
		val duration =
			status["media"]
				?.jsonObject
				?.get("duration")
				?.jsonPrimitive
				?.doubleOrNull
				?.let { (it * 1000).toLong() }
				?.takeIf { direct && it > 0L }
		if (!direct && time != null) producer.updateReceiver(time, next != Status.Playing)
		if (rendition) activateTextTrack(status)
		val now = nanos()
		update(e) { s ->
			// Ended once per epoch; failed until the next open or stop.
			if (s.status == Status.Ended || s.status == Status.Error) return@update s
			val dur = duration ?: s.durationMs
			// Statuses of the session before the seek target: its position stays until the new session LOADs.
			if (!load && s.seekTargetMs != null) return@update s.copy(status = next, durationMs = dur)
			val pos =
				when {
					next == Status.Ended && dur > 0L -> dur
					time != null -> if (direct) time else sessionStartMs + time
					else -> s.currentPositionMs(now)
				}
			s.copy(status = next, positionMs = pos, positionAtNanos = now, durationMs = dur, error = null, errorInfo = null)
		}
	}

	/** Shows the HLS session's WebVTT rendition [S1]: the receiver lists it, but may not select it. */
	private fun activateTextTrack(status: JsonObject) {
		val tracks = status["media"]?.jsonObject?.get("tracks") as? JsonArray ?: return
		val text =
			tracks
				.map { it.jsonObject }
				.firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "TEXT" }
				?.get("trackId")
				?.jsonPrimitive
				?.intOrNull ?: return
		rendition = false
		media("EDIT_TRACKS_INFO") { putJsonArray("activeTrackIds") { add(text) } }
	}

	private fun JsonObject.volume() = get("status")
		?.jsonObject
		?.get("volume")
		?.jsonObject
		?.get("level")
		?.jsonPrimitive
		?.floatOrNull

	// -- producer ----------------------------------------------------------------

	override fun onCues(version: Long) = publish { it.copy(cuesVersion = version) }

	override fun onError(error: PlayerError) {
		post { fail(currentEpoch, error) }
	}

	override fun onTranslationMissing(src: String) = publish { it.copy(translationMissing = src.ifEmpty { null }) }

	override fun onSubtitleError(message: String) = publish { it.copy(subtitleError = message.ifEmpty { null }) }

	companion object {
		const val HLS = "application/x-mpegurl"

		/** [S1] fallback: text subtitles burnt into a transcoded video instead of a WebVTT rendition. */
		const val BURN_IN_SUBTITLES = false

		/** [S3]: the secondary subtitle lines are marked <c.yellow>, else <i>: the Default Media Receiver ignores colors. */
		const val YELLOW_SECONDARY = false

		private const val SEEK_DEBOUNCE_MS = 300L
		private const val LOAD_TIMEOUT_MS = 30_000L
		private const val PLAYLIST_LENGTH = 15
		private const val SIDECAR = "subs.vtt"
		private const val SIDECAR_TRACK = 1

		// A passed through segment: 6 s at up to 20 Mbit/s.
		private const val SEGMENT_BYTES = 6L * 20_000_000 / 8
	}
}
