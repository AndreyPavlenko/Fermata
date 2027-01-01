package me.aap.fermata.cast

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import me.aap.fermata.core.util.Log
import me.aap.fermata.player.AudioTrack
import me.aap.fermata.player.GstPlayer
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.PlaybackSource
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerError
import me.aap.fermata.player.SubCue
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.toNativeHeaders
import me.aap.fermata.player.toNativeUri

/**
 * [CastProducer] by the native CastPipeline. Every open and produce is a generation: its probe, readiness or error
 * comes back with it on the pipeline's actor thread; errors of the ready session go to the [listener].
 */
internal class NativeCastProducer : CastProducer {
	override var listener: CastProducer.Listener? = null

	// Guards the fields below.
	private val lock = Any()
	private var gen = 0L
	private var probing: Pair<Long, CompletableDeferred<CastProducer.Media>>? = null
	private var producing: Pair<Long, CompletableDeferred<Long>>? = null
	private var session = 0L // generation of the ready session
	private var released = false
	private var onReleased: (() -> Unit)? = null

	// Opened media by token, closed once the pipeline no longer reads them.
	private val sources = HashMap<Long, PlaybackSource>()
	private var lastToken = 0L

	// Loaded external tracks, see sidecar.
	private val loaded = MutableSharedFlow<String>(extraBufferCapacity = 16)

	// Last: the actor may call back once it exists.
	private val handle: Long =
		try {
			nativeCreate()
		} catch (e: Throwable) {
			Log.e(e) { "Native cast pipeline create failed" }
			0L
		}

	private inline fun command(action: (Long) -> Unit) {
		if (handle != 0L) action(handle)
	}

	override fun open(
		item: MediaItem,
		source: PlaybackSource?,
		formats: CastProducer.Formats
	): Deferred<CastProducer.Media> {
		val probe = CompletableDeferred<CastProducer.Media>()
		val g: Long
		val token: Long
		synchronized(lock) {
			val failure = when {
				released -> PlayerError(PlayerError.Domain.Released, message = "Cast pipeline released")
				handle == 0L -> PlayerError(PlayerError.Domain.Pipeline, message = "No cast pipeline")
				else -> null
			}
			if (failure != null) {
				source?.close()
				probe.completeExceptionally(CastException(failure))
				return probe
			}
			g = ++gen
			probing?.second?.cancel()
			producing?.second?.cancel()
			probing = g to probe
			producing = null
			token = if (source != null) (++lastToken).also { sources[it] = source } else 0L
		}
		val sel = item.selection
		nativeOpen(
			handle,
			g,
			source?.uri ?: item.uri.toNativeUri(),
			item.headers.toNativeHeaders(),
			token,
			item.cuesKey,
			sel.videoTrack,
			sel.audioTrack ?: 0,
			sel.subPrimary?.value,
			sel.subSecondary?.value,
			formats.maxHeight,
			formats.hevc,
			formats.uhd
		)
		return probe
	}

	override suspend fun produce(media: CastProducer.Media, session: CastProducer.Session): Long {
		val ready = CompletableDeferred<Long>()
		val g =
			synchronized(lock) {
				if (released || handle == 0L) {
					throw CastException(PlayerError(PlayerError.Domain.Released, message = "Cast pipeline released"))
				}
				producing?.second?.cancel()
				(++gen).also { producing = it to ready }
			}
		val s = session.selection
		nativeProduce(
			handle,
			g,
			media.id,
			session.dir.path,
			session.startMs,
			s.videoTrack,
			s.audioTrack ?: 0,
			s.subPrimary?.value,
			s.subSecondary?.value,
			session.burnIn,
			session.yellow,
			session.subScale,
			session.maxFiles
		)
		try {
			return ready.await()
		} finally {
			synchronized(lock) { if (producing?.second === ready) producing = null }
		}
	}

	override fun idle(media: CastProducer.Media) {
		synchronized(lock) {
			producing?.second?.cancel()
			producing = null
		}
		command { nativeIdle(it, media.id) }
	}

	override fun stop() {
		synchronized(lock) {
			probing?.second?.cancel()
			producing?.second?.cancel()
			probing = null
			producing = null
			session = 0L
		}
		command(::nativeStop)
	}

	override fun setSubTracks(primary: TrackId?, secondary: TrackId?) =
		command { nativeSetSubTracks(it, primary?.value, secondary?.value) }

	override fun updateReceiver(positionMs: Long, paused: Boolean) = command {
		nativeUpdateReceiver(it, positionMs, paused)
	}

	// Selecting the tracks reports the loaded ones again and loads the others.
	override suspend fun sidecar(primary: TrackId, secondary: TrackId?, yellow: Boolean): String {
		val pending = listOfNotNull(primary, secondary).filter(TrackId::isExternal).mapTo(HashSet(), TrackId::value)
		if (pending.isNotEmpty()) {
			coroutineScope {
				val loads =
					async(start = CoroutineStart.UNDISPATCHED) {
						withTimeoutOrNull(LOAD_TIMEOUT) {
							loaded.first {
								pending.remove(it)
								pending.isEmpty()
							}
						}
					}
				setSubTracks(primary, secondary)
				if (loads.await() == null) Log.w { "Cast: subtitles not loaded: $pending" }
			}
		}
		return handle.takeIf { it != 0L }?.let { nativeSidecar(it, primary.value, secondary?.value, yellow) }.orEmpty()
	}

	override fun addSubTrack(id: TrackId, uri: String, lang: String, headers: Map<String, String>) =
		command { nativeAddSubTrack(it, id.value, uri, headers.toNativeHeaders(), lang) }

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

	override fun setTrackFile(trackId: TrackId, uri: String) = command { nativeSetTrackFile(it, trackId.value, uri) }

	// Reads the shared store directly: never waits for the actor.
	override fun cues(trackId: TrackId, fromIndex: Int, generation: Long): Player.CueSlice {
		val r = handle.takeIf { it != 0L }?.let { nativeReadCues(it, trackId.value, fromIndex, generation) }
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

	override fun release(onReleased: () -> Unit) {
		synchronized(lock) {
			if (released) return
			released = true
			this.onReleased = onReleased
			probing?.second?.cancel()
			producing?.second?.cancel()
			probing = null
			producing = null
		}
		// The pipeline's NULL state closes the sources; onNativeReleased follows.
		if (handle != 0L) nativeRelease(handle) else onNativeReleased()
	}

	// -- actor callbacks ---------------------------------------------------------

	@Suppress("unused", "LongParameterList")
	private fun onProbed(
		gen: Long,
		durationMs: Long,
		seekable: Boolean,
		live: Boolean,
		videoTracks: List<String>,
		audioTracks: List<AudioTrack>,
		subTracks: List<SubTrack>
	) {
		synchronized(lock) { probing?.takeIf { it.first == gen }?.second?.also { probing = null } }
			?.complete(CastProducer.Media(gen, durationMs, seekable, live, videoTracks, audioTracks, subTracks))
	}

	@Suppress("unused")
	private fun onEvent(gen: Long, type: Int, text: String) {
		when (type) {
			READY -> {
				synchronized(lock) {
					producing?.takeIf { it.first == gen }?.second?.also {
						producing = null
						session = gen
					}
				}?.complete(text.toLong())
			}

			TRACK_LOADED -> {
				loaded.tryEmit(text)
			}

			TRANSLATION_MISSING -> {
				listener?.onTranslationMissing(text)
			}

			SUBTITLE_ERROR -> {
				listener?.onSubtitleError(text)
			}
		}
	}

	@Suppress("unused")
	private fun onError(gen: Long, domain: Int, code: Int, recoverable: Boolean, message: String) {
		val error =
			PlayerError(
				PlayerError.Domain.entries.getOrElse(domain - 1) {
					PlayerError.Domain.Pipeline
				},
				code,
				recoverable,
				message
			)
		val waiting: CompletableDeferred<*>?
		val current: Boolean
		synchronized(lock) {
			waiting =
				when (gen) {
					probing?.first -> probing?.second.also { probing = null }
					producing?.first -> producing?.second.also { producing = null }
					else -> null
				}
			current = waiting == null && gen == session
		}
		if (waiting != null) {
			waiting.completeExceptionally(CastException(error))
		} else if (current) {
			listener?.onError(error)
		}
	}

	@Suppress("unused")
	private fun onCues(version: Long) {
		listener?.onCues(version)
	}

	/** The pipeline no longer reads the media opened with [token]. */
	@Suppress("unused")
	private fun onSourceClosed(token: Long) {
		synchronized(lock) { sources.remove(token) }?.let(::closeSource)
	}

	/** The native pipeline reached NULL and its actor stopped. */
	@Suppress("unused")
	private fun onNativeReleased() {
		val (closing, hook) = synchronized(lock) { sources.values.toList().also { sources.clear() } to onReleased }
		closing.forEach(::closeSource)
		runCatching { hook?.invoke() }.onFailure { Log.w(it) { "Cast release hook failed" } }
	}

	private fun closeSource(source: PlaybackSource) {
		runCatching { source.close() }.onFailure { Log.w(it) { "Cast source cleanup failed" } }
	}

	private external fun nativeCreate(): Long

	@Suppress("LongParameterList")
	private external fun nativeOpen(
		handle: Long,
		gen: Long,
		uri: String,
		headers: Array<String>,
		sourceToken: Long,
		cuesKey: String,
		videoTrack: Int,
		audioTrack: Int,
		subPrimary: String?,
		subSecondary: String?,
		maxHeight: Int,
		hevc: Boolean,
		uhd: Boolean
	)

	@Suppress("LongParameterList")
	private external fun nativeProduce(
		handle: Long,
		gen: Long,
		media: Long,
		dir: String,
		startMs: Long,
		videoTrack: Int,
		audioTrack: Int,
		subPrimary: String?,
		subSecondary: String?,
		burnIn: Boolean,
		yellow: Boolean,
		subScale: Int,
		maxFiles: Int
	)

	private external fun nativeIdle(handle: Long, media: Long)

	private external fun nativeStop(handle: Long)

	private external fun nativeSetSubTracks(handle: Long, primary: String?, secondary: String?)

	private external fun nativeUpdateReceiver(handle: Long, positionMs: Long, paused: Boolean)

	private external fun nativeAddSubTrack(handle: Long, track: String, uri: String, headers: Array<String>, lang: String)

	private external fun nativeAddCues(handle: Long, track: String, times: LongArray, texts: Array<String>)

	private external fun nativeSetTrackFile(handle: Long, track: String, uri: String)

	private external fun nativeReadCues(handle: Long, track: String, fromIndex: Int, generation: Long): Array<Any>?

	private external fun nativeSidecar(handle: Long, primary: String, secondary: String?, yellow: Boolean): String?

	private external fun nativeTranslateSubtitles(
		handle: Long,
		translator: String,
		modelsDir: String,
		lang: String,
		src: String,
		srcLang: String
	)

	private external fun nativeGenerateSubtitles(
		handle: Long,
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		lookaheadMs: Int
	)

	private external fun nativeRelease(handle: Long)

	private companion object {
		init {
			GstPlayer.preload()
		}

		// CastEvent of CastPipeline.h.
		const val READY = 0
		const val TRACK_LOADED = 1
		const val TRANSLATION_MISSING = 2
		const val SUBTITLE_ERROR = 3
		val LOAD_TIMEOUT = 10.seconds
	}
}
