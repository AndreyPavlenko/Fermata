package me.aap.fermata.player

import java.io.Closeable
import java.net.URI
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.monotonicNanos

/**
 * Commands are queued on the native player's actor and return at once; the actor pushes immutable snapshots
 * ([onSnapshot]) from its own thread. The core never sets [Player.State.title] or [Player.State.uri].
 */
class GstPlayer(private val source: (String) -> PlaybackSource? = { null }) : Player {
	private val _state = MutableStateFlow(Player.State())
	override val state: StateFlow<Player.State> = _state.asStateFlow()

	private val lock = Any()
	private val extSubTracks = mutableListOf<SubTrack>()

	// The requested selection: select sends only its changes.
	private var selection = TrackSelection()
	private var released = false

	// Snapshots below minEpoch predate the latest open or stop.
	private var minEpoch = 0L
	private var lastEpoch = 0L

	// The media source of the latest open failed: kept over the snapshots of the stop issued instead.
	private var sourceError: PlayerError? = null

	// Track lists of the last snapshot that carried them: the native side sends them on change only.
	private var videoTracks = emptyList<String>()
	private var audioTracks = emptyList<AudioTrack>()
	private var subTracks = emptyList<SubTrack>()

	// Opened media by token, closed once the native pipeline no longer reads them.
	private val sources = HashMap<Long, PlaybackSource>()
	private var lastToken = 0L
	private var createError: String? = null

	// Last: the actor may call back once it exists. Surface calls read it from any thread.
	private val nativeHandle: Long =
		try {
			nativeCreate().also { check(it != 0L) { "Failed to create GStreamer player" } }
		} catch (e: Throwable) {
			Log.e(e) { "Native create failed" }
			createError = e.toString()
			_state.value = Player.State().withError(PlayerError.Domain.Pipeline, e.toString())
			0L
		}

	private inline fun publish(crossinline update: (Player.State) -> Player.State) = _state.update { update(it) }

	private inline fun command(action: (Long) -> Unit) {
		val handle = nativeHandle
		if (handle != 0L) action(handle)
	}

	private fun Player.State.withError(domain: PlayerError.Domain, message: String) =
		PlayerError(domain, message = message).let {
			copy(status = Player.State.Status.Error, error = it.message, errorInfo = it, seekTargetMs = null)
		}

	@Suppress("unused", "LongParameterList")
	private fun onSnapshot(
		epoch: Long,
		status: Int,
		positionMs: Long,
		speed: Float,
		volume: Float,
		audioDelayMs: Long,
		durationMs: Long,
		seekable: Boolean,
		live: Boolean,
		seekTargetMs: Long,
		bufferingPct: Int,
		videoTracks: List<String>?,
		videoTrack: Int,
		audioTracks: List<AudioTrack>?,
		audioTrack: Int,
		subTracks: List<SubTrack>?,
		subTrack: String?,
		subTrack2: String?,
		errorDomain: Int,
		errorCode: Int,
		errorRecoverable: Boolean,
		errorMessage: String?,
		subtitleError: String?,
		translationMissing: String?,
		cuesVersion: Long,
		videoWidth: Int,
		videoHeight: Int,
		stalled: Boolean
	) {
		val at = monotonicNanos()
		synchronized(lock) {
			// Kept even from a stale snapshot: they are not sent again until they change.
			videoTracks?.let { this.videoTracks = it }
			audioTracks?.let { this.audioTracks = it }
			subTracks?.let { this.subTracks = it }
			lastEpoch = maxOf(lastEpoch, epoch)
			if (released || epoch < minEpoch) return
			val failed = sourceError
			val next = if (failed != null) Player.State.Status.Error else Player.State.Status.entries[status]
			val error =
				failed ?: errorMessage?.let {
					PlayerError(
						PlayerError.Domain.entries.getOrElse(errorDomain - 1) {
							PlayerError.Domain.Pipeline
						},
						errorCode,
						errorRecoverable,
						it
					)
				}
			val prev = _state.value.status
			if (next != prev) Log.i { "Status: $prev -> $next" + (error?.let { " error=${it.message}" } ?: "") }
			val subs = this.subTracks.filterNot { it.id.isExternal } + extSubTracks
			publish {
				it.copy(
					epoch = epoch,
					status = next,
					positionMs = positionMs,
					positionAtNanos = at,
					speed = speed,
					volume = volume,
					audioDelayMs = audioDelayMs,
					durationMs = durationMs,
					seekable = seekable,
					live = live,
					seekTargetMs = seekTargetMs.takeIf { t -> t >= 0L && failed == null },
					bufferingPct = bufferingPct,
					videoTracks = this.videoTracks,
					videoTrack = videoTrack,
					audioTracks = this.audioTracks,
					audioTrack = audioTrack,
					subTracks = subs,
					subTrack = subTrack?.let(::TrackId),
					subTrack2 = subTrack2?.let(::TrackId),
					error = error?.message,
					errorInfo = error,
					subtitleError = subtitleError,
					translationMissing = translationMissing,
					cuesVersion = cuesVersion,
					videoWidth = videoWidth,
					videoHeight = videoHeight,
					stalled = stalled
				)
			}
		}
	}

	/** Stall monitor thread: the actor has been stuck in one call for seconds, or recovered. */
	@Suppress("unused")
	private fun onStalled(stalled: Boolean) {
		if (stalled) Log.w { "Player stalled" } else Log.i { "Player recovered" }
		synchronized(lock) { if (!released) publish { it.copy(stalled = stalled) } }
	}

	/** The pipeline no longer reads the media opened with [token]. */
	@Suppress("unused")
	private fun onSourceClosed(token: Long) {
		synchronized(lock) { sources.remove(token) }?.let(::closeSource)
	}

	/** The native player reached NULL and its actor stopped. */
	@Suppress("unused")
	private fun onNativeReleased() {
		synchronized(lock) { sources.values.toList().also { sources.clear() } }.forEach(::closeSource)
		Log.i { "Player release finished" }
		runCatching { onReleased?.invoke(this) }.onFailure { Log.w(it) { "Release hook failed" } }
	}

	private fun closeSource(source: PlaybackSource) {
		runCatching { source.close() }.onFailure { Log.w(it) { "SAF cleanup failed" } }
	}

	/** Blocks until the native player ran every command issued before. Tests only. */
	internal fun sync() = command(::nativeSync)

	// Never queued: a busy actor must not stall the UI thread's surface callbacks.
	override fun attach(handle: Long, parkingHandle: Long): Player.Attachment? {
		val id = nativeHandle
		if (handle == 0L || id == 0L || synchronized(lock) { released }) return null
		nativeAttachSurface(id, handle)
		return object : Player.Attachment {
			override fun expose() = nativeExposeSurface(id)

			override fun detach(timeoutMs: Long) = nativeDetachSurface(id, handle, parkingHandle, timeoutMs)
		}
	}

	override fun open(item: MediaItem) {
		val uri = item.uri
		val sel = item.selection
		val native = item.headers.toNativeHeaders()
		val token: Long
		synchronized(lock) {
			if (released) {
				publish { it.withError(PlayerError.Domain.Released, "Player released") }
				return
			}
			token = ++lastToken
			minEpoch = maxOf(minEpoch, lastEpoch) + 1
			sourceError = null
			selection = sel
			extSubTracks.clear()
			publish {
				it.copy(
					uri = uri,
					status = Player.State.Status.Buffering,
					durationMs = 0L,
					seekTargetMs = null,
					positionMs = 0L,
					positionAtNanos = 0L,
					seekable = false,
					live = false,
					bufferingPct = 100,
					error = null,
					errorInfo = null,
					subtitleError = null,
					translationMissing = null,
					speed = 1f,
					videoTracks = emptyList(),
					videoTrack = sel.videoTrack,
					audioTracks = emptyList(),
					audioTrack = sel.audioTrack ?: 0,
					subTrack = sel.subPrimary,
					subTrack2 = sel.subSecondary,
					subTracks = emptyList()
				)
			}
		}
		if (nativeHandle == 0L) {
			publish { it.withError(PlayerError.Domain.Pipeline, createError ?: "No native player") }
			return
		}
		val next =
			try {
				source(uri)
			} catch (e: Exception) {
				Log.e(e) { "Media source failed: $uri" }
				synchronized(lock) {
					if (released) return
					publish { it.withError(PlayerError.Domain.Source, e.toString()) }
					sourceError = _state.value.errorInfo
				}
				// Stops the previous media in the epoch reserved for this open.
				return nativeStop(nativeHandle)
			}
		if (next != null) {
			val closed = synchronized(lock) { released.also { if (!it) sources[token] = next } }
			if (closed) return closeSource(next)
		}
		nativeOpen(
			nativeHandle,
			next?.uri ?: uri.toNativeUri(),
			native,
			if (next != null) token else 0L,
			item.startMs,
			item.cuesKey,
			sel.videoTrack,
			sel.audioTrack ?: DEFAULT_AUDIO,
			sel.subPrimary?.value,
			sel.subSecondary?.value
		)
	}

	override fun play() = command(::nativePlay)

	override fun pause() = command(::nativePause)

	override fun stop() {
		synchronized(lock) {
			if (released) return
			minEpoch = maxOf(minEpoch, lastEpoch) + 1
			sourceError = null
			selection = TrackSelection()
			extSubTracks.clear()
			if (nativeHandle == 0L) publish { Player.State(title = it.title, subtitle = it.subtitle) }
		}
		command(::nativeStop)
	}

	override fun seekTo(posMs: Long) {
		synchronized(lock) {
			if (released || nativeHandle == 0L) return
			val duration = _state.value.durationMs
			val target = posMs.coerceAtLeast(0L).let { if (duration > 0L) it.coerceAtMost(duration) else it }
			// The native snapshot settles it, also when the seek is refused.
			publish { it.copy(seekTargetMs = target) }
			command { nativeSeek(it, target, false) }
		}
	}

	override fun select(selection: TrackSelection) {
		val prev = synchronized(lock) { this.selection.also { this.selection = selection } }
		if (selection.videoTrack != prev.videoTrack) command { nativeSetVideoTrack(it, selection.videoTrack) }
		if (selection.audioTrack != prev.audioTrack) command { nativeSetAudioTrack(it, selection.audioTrack ?: 0) }
		if (selection.subPrimary != prev.subPrimary || selection.subSecondary != prev.subSecondary) {
			publish { it.copy(subTrack = selection.subPrimary, subTrack2 = selection.subSecondary) }
			command { nativeSetSubTracks(it, selection.subPrimary?.value, selection.subSecondary?.value) }
		}
	}

	override fun setMaxBitrate(bps: Int) = command { nativeSetMaxBitrate(it, bps) }

	override fun setMaxVideoSize(width: Int, height: Int) = command { nativeSetMaxVideoSize(it, width, height) }

	override fun setAudioDelay(delayMs: Long) {
		publish { it.copy(audioDelayMs = delayMs) }
		command { nativeSetAudioDelay(it, delayMs * 1_000_000L) }
	}

	override fun setSpeed(speed: Float) {
		if (speed !in 0f..5f) return
		publish { it.copy(speed = speed) }
		command { nativeSetSpeed(it, speed) }
	}

	override fun setVolume(volume: Float) {
		publish { it.copy(volume = volume) }
		command { nativeSetVolume(it, volume) }
	}

	override fun setSubtitleScale(scale: Int) = command { nativeSetSubtitleScale(it, scale) }

	override fun setVideoScale(scale: VideoScale) = command { nativeSetVideoScale(it, scale.id) }

	override fun addSubTrack(uri: String, lang: String, headers: Map<String, String>, name: String): TrackId {
		val sub = SubTrack(TrackId.external(uri), lang, isText = true, name = name)
		val added = synchronized(lock) { extSubTracks.none { it.id == sub.id }.also { if (it) extSubTracks += sub } }
		if (added) publish { it.copy(subTracks = it.subTracks + sub) }
		val native = headers.toNativeHeaders()
		command { nativeAddSubTrack(it, sub.id.value, uri.toNativeUri(), native, lang) }
		return sub.id
	}

	override fun addCues(trackId: TrackId, cues: List<SubCue>) {
		if (cues.isEmpty()) return
		val times = LongArray(cues.size * 2)
		cues.forEachIndexed { i, c ->
			times[2 * i] = c.startMs
			times[2 * i + 1] = c.endMs
		}
		val texts = Array(cues.size) { cues[it].text }
		command { nativeAddCues(it, trackId.value, times, texts) }
	}

	override fun setTrackFile(trackId: TrackId, uri: String) = command {
		nativeSetTrackFile(it, trackId.value, uri.toNativeUri())
	}

	// Reads the native store directly: never waits for the actor.
	override fun cues(trackId: TrackId, fromIndex: Int, generation: Long): Player.CueSlice {
		val r = nativeHandle.takeIf { it != 0L }?.let { nativeReadCues(it, trackId.value, fromIndex, generation) }
			?: return Player.CueSlice(generation, fromIndex, emptyList())
		val t = r[0] as LongArray
		val texts = r[1] as Array<*>
		return Player.CueSlice(
			t[0],
			t[1].toInt(),
			texts.mapIndexed { i, s ->
				SubCue(0, t[2 + 2 * i], t[3 + 2 * i], s as String)
			}
		)
	}

	override fun generateSubtitles(
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		lookaheadMs: Int
	) = command { nativeGenerateSubtitles(it, modelPath, vadModelPath, lang, useGpu, lookaheadMs) }

	override fun translateSubtitles(translator: String, modelsDir: String, lang: String, src: TrackId, srcLang: String) =
		command { nativeTranslateSubtitles(it, translator, modelsDir, lang, src.value, srcLang) }

	override fun release() {
		synchronized(lock) {
			if (released) return
			released = true
			publish { it.copy(seekTargetMs = null) }
		}
		Log.i { "Player release queued" }
		// The pipeline's NULL state releases the attached windows; onNativeReleased follows.
		if (nativeHandle != 0L) nativeRelease(nativeHandle) else onNativeReleased()
	}

	private external fun nativeCreate(): Long

	private external fun nativeAttachSurface(handle: Long, wh: Long)

	private external fun nativeDetachSurface(handle: Long, expected: Long, fallback: Long, timeoutMs: Long): Boolean

	private external fun nativeExposeSurface(handle: Long)

	@Suppress("LongParameterList")
	private external fun nativeOpen(
		handle: Long,
		uri: String,
		headers: Array<String>,
		sourceToken: Long,
		startMs: Long,
		cuesKey: String,
		videoTrack: Int,
		audioTrack: Int,
		subPrimary: String?,
		subSecondary: String?
	)

	private external fun nativePlay(handle: Long)

	private external fun nativePause(handle: Long)

	private external fun nativeStop(handle: Long)

	private external fun nativeSeek(handle: Long, posMs: Long, accurate: Boolean)

	private external fun nativeSync(handle: Long)

	private external fun nativeSetVideoTrack(handle: Long, index: Int)

	private external fun nativeSetMaxBitrate(handle: Long, bps: Int)

	private external fun nativeSetMaxVideoSize(handle: Long, width: Int, height: Int)

	private external fun nativeSetAudioTrack(handle: Long, index: Int)

	private external fun nativeSetAudioDelay(handle: Long, delayNs: Long)

	private external fun nativeSetSpeed(handle: Long, speed: Float)

	private external fun nativeSetVolume(handle: Long, volume: Float)

	private external fun nativeSetSubTracks(handle: Long, primary: String?, secondary: String?)

	private external fun nativeSetSubtitleScale(handle: Long, scale: Int)

	private external fun nativeSetVideoScale(handle: Long, scale: Int)

	private external fun nativeAddSubTrack(handle: Long, track: String, uri: String, headers: Array<String>, lang: String)

	private external fun nativeAddCues(handle: Long, track: String, times: LongArray, texts: Array<String>)

	private external fun nativeSetTrackFile(handle: Long, track: String, uri: String)

	private external fun nativeReadCues(handle: Long, track: String, fromIndex: Int, generation: Long): Array<Any>?

	private external fun nativeGenerateSubtitles(
		handle: Long,
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		lookaheadMs: Int
	)

	private external fun nativeTranslateSubtitles(
		handle: Long,
		translator: String,
		modelsDir: String,
		lang: String,
		src: String,
		srcLang: String
	)

	private external fun nativeRelease(handle: Long)

	companion object {
		private const val DEFAULT_AUDIO = -2

		init {
			System.loadLibrary("Fermata")
		}

		/** Runs once a player's native side is released (e.g. to destroy a platform window host); any thread. */
		@Volatile var onReleased: ((GstPlayer) -> Unit)? = null

		fun preload() = Unit

		/** Releases every live native player and joins them; true iff all finished within [timeoutMs]. */
		fun shutdownAll(timeoutMs: Long): Boolean = nativeShutdownAll(timeoutMs)

		@JvmStatic
		private external fun nativeShutdownAll(timeoutMs: Long): Boolean

		external fun nativeKeepScreenOn(active: Boolean)

		external fun nativeWhisperLanguages(): Array<String>

		external fun nativeIso639Alias(code: String): String

		external fun nativeMaxLookahead(): Int
	}
}

class PlaybackSource(val uri: String, private val cleanup: () -> Unit) : Closeable {
	private val closed = AtomicBoolean()

	override fun close() {
		if (closed.compareAndSet(false, true)) cleanup()
	}
}

/** Name/value pairs, as the native player and download engine take the HTTP headers. */
internal fun Map<String, String>.toNativeHeaders() = entries.flatMap { listOf(it.key, it.value) }.toTypedArray()

/** Converts raw paths and unencoded `file://` strings into valid RFC 3986 URIs for GStreamer. */
internal fun String.toNativeUri(): String {
	if (isEmpty()) return this
	val path =
		when {
			startsWith("file://") -> removePrefix("file://")
			"://" !in this && !startsWith("file:") -> this
			else -> return this
		}
	if (startsWith("file://")) runCatching { Paths.get(URI(this)) }.onSuccess { return this }
	return runCatching { Paths.get(path).toUri().toString() }.getOrDefault(this)
}
